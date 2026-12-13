package us.bringardner.parley.mail.web;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import javax.naming.NameNotFoundException;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;

import us.bringardner.parley.core.cache.ExpiringCache;
import us.bringardner.parley.mail.web.Endpoint.Security;

/**
 * Finds a domain's servers with DNS, as mail clients do (RFC 6186 and 8314):
 * <ol>
 * <li>IMAP: the SRV records {@code _imaps._tcp.DOMAIN} (TLS), then {@code _imap._tcp.DOMAIN} (STARTTLS)</li>
 * <li>submission: the SRV record {@code _submission._tcp.DOMAIN} (STARTTLS)</li>
 * <li>with no SRV record: the host {@code mail.DOMAIN} when it has an address, else the domain's first MX
 * host, with IMAP over TLS on 993 and submission with STARTTLS on 587</li>
 * </ol>
 * The answers are kept for a time ({@value #DEFAULT_TTL_MS} ms by default), so a login makes few lookups.
 * The lookups use the JDK's JNDI DNS provider (the system's resolvers).
 *
 * @author Tony Bringardner
 */
public class DnsServerLocator implements ServerLocator {

	public static final long DEFAULT_TTL_MS = 5 * 60 * 1000L;
	/** At most this many answers are kept; past it the one used least recently is dropped. */
	private static final int MAX_CACHED = 1000;
	public static final int IMAPS_PORT = 993;
	public static final int SUBMISSION_PORT = 587;

	/** One DNS question: the records of TYPE ("SRV", "MX") at NAME, as their text, in the order DNS gave them */
	@FunctionalInterface
	public interface Lookup {
		List<String> records(String name, String type) throws IOException;
	}

	/** does a host name have an address? */
	@FunctionalInterface
	public interface Resolver {
		boolean resolves(String host);
	}

	private final Lookup lookup;
	private final Resolver resolver;
	private final long ttlNanos;
	/** The answer for each domain asked about (a domain comes from what a user types at login, so the number is bounded). */
	private final ExpiringCache<String, Endpoint> cache = new ExpiringCache<>(MAX_CACHED);

	public DnsServerLocator() {
		this(DnsServerLocator::jndiLookup, DnsServerLocator::hasAddress, DEFAULT_TTL_MS);
	}

	public DnsServerLocator(Lookup lookup, Resolver resolver, long ttlMs) {
		this.lookup = lookup;
		this.resolver = resolver;
		this.ttlNanos = TimeUnit.MILLISECONDS.toNanos(ttlMs);
	}

	@Override
	public Endpoint imap(String domain) throws IOException {
		return cached("imap:" + domain, k -> findImap(domain));
	}

	@Override
	public Endpoint submission(String domain) throws IOException {
		return cached("submission:" + domain, k -> findSubmission(domain));
	}

	private Endpoint cached(String key, ExpiringCache.Loader<String, Endpoint, IOException> finder) throws IOException {
		// a lookup that fails is not kept, so the next login asks again
		return cache.get(key.toLowerCase(Locale.ROOT), ttlNanos, ttlNanos, finder);
	}

	private Endpoint findImap(String domain) throws IOException {
		check(domain);
		Endpoint e = srv("_imaps._tcp." + domain, Security.TLS);
		if( e == null ) {
			e = srv("_imap._tcp." + domain, Security.STARTTLS);
		}
		if( e == null ) {
			e = new Endpoint(fallbackHost(domain), IMAPS_PORT, Security.TLS);
		}
		return e;
	}

	private Endpoint findSubmission(String domain) throws IOException {
		check(domain);
		Endpoint e = srv("_submission._tcp." + domain, Security.STARTTLS);
		if( e == null ) {
			e = new Endpoint(fallbackHost(domain), SUBMISSION_PORT, Security.STARTTLS);
		}
		return e;
	}

	private static void check(String domain) throws IOException {
		if( domain == null || domain.isEmpty() || domain.length() > 253 || !domain.matches("[A-Za-z0-9._-]+") ) {
			throw new IOException("Not a mail domain");
		}
	}

	/** the SRV record with the lowest priority (the highest weight among them); null when there is none or it says "not offered" */
	private Endpoint srv(String name, Security security) throws IOException {
		Endpoint best = null;
		int bestPriority = Integer.MAX_VALUE;
		int bestWeight = -1;
		for(String record : lookup.records(name, "SRV")) {
			String[] f = record.trim().split("\\s+");
			if( f.length < 4 ) {
				continue;
			}
			try {
				int priority = Integer.parseInt(f[0]);
				int weight = Integer.parseInt(f[1]);
				int port = Integer.parseInt(f[2]);
				String host = stripDot(f[3]);
				if( host.isEmpty() || port <= 0 || port > 65535 ) {
					continue; // a target of "." means the service is not offered
				}
				if( priority < bestPriority || (priority == bestPriority && weight > bestWeight) ) {
					best = new Endpoint(host, port, security);
					bestPriority = priority;
					bestWeight = weight;
				}
			} catch (NumberFormatException e) {
				// not a record we can use
			}
		}
		return best;
	}

	/** mail.DOMAIN when it has an address, else the domain's first MX host */
	private String fallbackHost(String domain) throws IOException {
		String mail = "mail." + domain;
		if( resolver.resolves(mail) ) {
			return mail;
		}
		String host = null;
		int pref = Integer.MAX_VALUE;
		for(String record : lookup.records(domain, "MX")) {
			String[] f = record.trim().split("\\s+");
			if( f.length < 2 ) {
				continue;
			}
			try {
				int p = Integer.parseInt(f[0]);
				String h = stripDot(f[1]);
				if( !h.isEmpty() && p < pref ) {
					pref = p;
					host = h;
				}
			} catch (NumberFormatException e) {
				// skip it
			}
		}
		if( host == null ) {
			throw new IOException("No mail server found for " + domain);
		}
		return host;
	}

	private static String stripDot(String s) {
		return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
	}

	static boolean hasAddress(String host) {
		try {
			InetAddress.getByName(host);
			return true;
		} catch (UnknownHostException e) {
			return false;
		}
	}

	/** the JDK's DNS provider; a name with no such record is an empty answer, a failure to ask is an IOException */
	static List<String> jndiLookup(String name, String type) throws IOException {
		java.util.Hashtable<String, String> env = new java.util.Hashtable<>();
		env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
		env.put("java.naming.provider.url", "dns:");
		env.put("com.sun.jndi.dns.timeout.initial", "2000");
		env.put("com.sun.jndi.dns.timeout.retries", "2");
		DirContext ctx = null;
		try {
			ctx = new InitialDirContext(env);
			Attributes attrs = ctx.getAttributes(name, new String[] { type });
			Attribute a = attrs.get(type);
			List<String> ret = new ArrayList<>();
			if( a != null ) {
				for(int i = 0; i < a.size(); i++) {
					ret.add(String.valueOf(a.get(i)));
				}
			}
			return ret;
		} catch (NameNotFoundException e) {
			return new ArrayList<>();
		} catch (NamingException e) {
			throw new IOException("DNS lookup of " + type + " " + name + " failed: " + e.getMessage(), e);
		} finally {
			if( ctx != null ) {
				try {
					ctx.close();
				} catch (NamingException e) {
					// closing only
				}
			}
		}
	}
}
