package us.bringardner.parley.mail.web;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import us.bringardner.parley.iam.ParleyPrincipal;
import us.bringardner.parley.iam.PrincipalChanges;
import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.smtp.abuse.AccessList;

/**
 * What a user manages about their own account: the aliases they receive mail for and the addresses their mail is
 * forwarded to. A user owns their data, so the registry lets an active user change their own attributes
 * ({@link PrincipalChanges.Step#isOwnData}); this class keeps to its rules:
 * <ul>
 * <li>an alias is an attribute {@code alias.<name>@<domain>=true} of the user, always with the user's own domain (so it
 * never catches the same name in another domain); a name already used by a user, a group or another account's alias is
 * refused, and so are the role names in {@link #RESERVED}; at most {@link #MAX_ALIASES} per user</li>
 * <li>a forward is the user's attribute {@code forward}, addresses separated by {@code ;}: at most {@link #MAX_FORWARDS}
 * (confirmed and waiting together), never the user's own address; every new address, a user of the registry or not,
 * waits as {@code forward.pending.<id>=<expires>;<address>} until its owner uses the link in the message mailed to it</li>
 * </ul>
 *
 * @author Tony Bringardner
 */
final class AccountService {

	static final String ALIAS_PREFIX = "alias.";
	static final String FORWARD = "forward";
	static final String PENDING_PREFIX = "forward.pending.";
	static final int MAX_FORWARDS = 5;
	static final int MAX_ALIASES = 10;
	static final int MIN_PASSWORD = 8;
	static final int MAX_PASSWORD = 256;
	static final long PENDING_MS = 3L * 24 * 60 * 60 * 1000;
	/** role names only an administrator gives out */
	static final Set<String> RESERVED = Collections.unmodifiableSet(new TreeSet<>(Arrays.asList("postmaster", "abuse", "root", "admin",
			"administrator", "webmaster", "hostmaster", "security", "mailer-daemon", "noc", "www", "ftp")));

	private static final Pattern ALIAS_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._%+-]{0,63}");
	private static final Pattern ADDRESS = Pattern.compile("[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
	private static final SecureRandom RANDOM = new SecureRandom();

	/** one forward waiting for its owner to confirm it */
	static final class Pending {
		final String id;
		final String address;
		final long expires;

		Pending(String id, String address, long expires) {
			this.id = id;
			this.address = address;
			this.expires = expires;
		}
	}

	/** what the settings page shows */
	static final class Account {
		final String user;
		final List<String> aliases = new ArrayList<>();
		final List<String> forwards = new ArrayList<>();
		final List<Pending> pending = new ArrayList<>();
		/** the user's own allow, deny and junk entries */
		final List<String> access = new ArrayList<>();
		/** the user's domain's entries, which hold when none of the user's matches (read only here) */
		final List<String> domainAccess = new ArrayList<>();

		Account(String user) {
			this.user = user;
		}
	}

	private final UserRegistry registry;
	private final LongSupplier clock;

	AccountService(UserRegistry registry, LongSupplier clock) {
		this.registry = registry;
		this.clock = clock;
	}

	/** @return the user, who must be an active user of the registry */
	private ParleyPrincipal user(String name) throws IOException {
		ParleyPrincipal p = registry.findPrincipal(name);
		if( p == null || p.getKind() != UserRegistry.Kind.USER ) {
			throw new IllegalArgumentException("not a user here");
		}
		return p;
	}

	private void apply(ParleyPrincipal who, PrincipalChanges changes) throws IOException {
		if( !registry.apply(who, changes) ) {
			throw new IllegalArgumentException("the user list does not let you change that");
		}
	}

	private static String domainOf(String user) {
		int at = user.lastIndexOf('@');
		return at < 0 ? "" : user.substring(at + 1).toLowerCase(Locale.ROOT);
	}

	private static String attribute(ParleyPrincipal p, String name) {
		Object v = p.getAttribute(name);
		return v == null ? null : v.toString();
	}

	static List<String> forwardList(String value) {
		List<String> ret = new ArrayList<>();
		if( value != null ) {
			for(String a : value.split(";")) {
				if( !a.trim().isEmpty() ) {
					ret.add(a.trim());
				}
			}
		}
		return ret;
	}

	/** the account as it is now; a forward whose time ran out is dropped */
	Account account(String name) throws IOException {
		ParleyPrincipal p = user(name);
		Account a = new Account(p.getName());
		PrincipalChanges drop = new PrincipalChanges();
		long now = clock.getAsLong();
		for(String attr : new TreeSet<>(p.getAttributeNames())) {
			if( attr.startsWith(ALIAS_PREFIX) && "true".equals(attribute(p, attr)) ) {
				a.aliases.add(attr.substring(ALIAS_PREFIX.length()));
			} else if( attr.startsWith(PENDING_PREFIX) ) {
				Pending pending = pending(attr.substring(PENDING_PREFIX.length()), attribute(p, attr));
				if( pending == null || pending.expires < now ) {
					drop.setAttribute(p.getName(), attr, null);
				} else {
					a.pending.add(pending);
				}
			}
		}
		a.forwards.addAll(forwardList(attribute(p, FORWARD)));
		a.access.addAll(AccessList.parse(attribute(p, AccessList.ATTRIBUTE)).toTexts());
		ParleyPrincipal d = registry.findDomain(domainOf(p.getName()));
		if( d != null ) {
			a.domainAccess.addAll(AccessList.parse(attribute(d, AccessList.ATTRIBUTE)).toTexts());
		}
		if( !drop.isEmpty() ) {
			apply(p, drop);
		}
		return a;
	}

	private static Pending pending(String id, String value) {
		if( value == null ) {
			return null;
		}
		int semi = value.indexOf(';');
		if( semi < 1 ) {
			return null;
		}
		try {
			return new Pending(id, value.substring(semi + 1), Long.parseLong(value.substring(0, semi)));
		} catch (NumberFormatException e) {
			return null;
		}
	}

	// ------------------------------------------------------------------ aliases

	/** @param name the part before the @, or the whole address at the user's own domain; @return the address that is now an alias */
	String addAlias(String user, String name) throws IOException {
		ParleyPrincipal p = user(user);
		String full = aliasAddress(p, name);
		String local = full.substring(0, full.indexOf('@'));
		if( RESERVED.contains(local.toLowerCase(Locale.ROOT)) ) {
			throw new IllegalArgumentException(local + " is a name only an administrator gives out");
		}
		if( registry.findPrincipal(full) != null || registry.findPrincipal(local) != null ) {
			throw new IllegalArgumentException(full + " is already in use");
		}
		String attr = ALIAS_PREFIX + full;
		if( "true".equals(attribute(p, attr)) ) {
			return full;
		}
		for(String taken : new String[] { attr, ALIAS_PREFIX + local }) {
			for(ParleyPrincipal holder : registry.findByAttribute(taken, "true")) {
				if( !holder.getId().equals(p.getId()) ) {
					throw new IllegalArgumentException(full + " is already in use");
				}
			}
		}
		int mine = 0;
		for(String attrName : p.getAttributeNames()) {
			if( attrName.startsWith(ALIAS_PREFIX) ) {
				mine++;
			}
		}
		if( mine >= MAX_ALIASES ) {
			throw new IllegalArgumentException("at most " + MAX_ALIASES + " aliases");
		}
		apply(p, new PrincipalChanges().setAttribute(p.getName(), attr, "true"));
		return full;
	}

	void removeAlias(String user, String name) throws IOException {
		ParleyPrincipal p = user(user);
		String full = aliasAddress(p, name);
		if( "true".equals(attribute(p, ALIAS_PREFIX + full)) ) {
			apply(p, new PrincipalChanges().setAttribute(p.getName(), ALIAS_PREFIX + full, null));
		}
	}

	private static String aliasAddress(ParleyPrincipal user, String name) {
		String n = name == null ? "" : name.trim();
		String domain = domainOf(user.getName());
		int at = n.lastIndexOf('@');
		if( at >= 0 ) {
			if( !n.substring(at + 1).toLowerCase(Locale.ROOT).equals(domain) ) {
				throw new IllegalArgumentException("an alias is a name in your own domain, " + domain);
			}
			n = n.substring(0, at);
		}
		if( domain.isEmpty() ) {
			throw new IllegalArgumentException("your user name has no domain");
		}
		if( !ALIAS_NAME.matcher(n).matches() ) {
			throw new IllegalArgumentException("a name is letters, digits and . _ % + - (up to 64)");
		}
		return n.toLowerCase(Locale.ROOT) + "@" + domain;
	}

	// ------------------------------------------------------------------ forwards

	/**
	 * A user sets their own password (the registry's own-data rule); the caller has checked the old one.
	 *
	 * @throws IllegalArgumentException when the new password is too short, too long, holds a control character or is the old one
	 */
	void changePassword(String user, char[] oldPassword, char[] newPassword) throws IOException {
		if( newPassword == null || newPassword.length < MIN_PASSWORD ) {
			throw new IllegalArgumentException("the new password needs at least " + MIN_PASSWORD + " characters");
		}
		if( newPassword.length > MAX_PASSWORD ) {
			throw new IllegalArgumentException("the new password has at most " + MAX_PASSWORD + " characters");
		}
		for(char c : newPassword) {
			if( Character.isISOControl(c) ) {
				throw new IllegalArgumentException("the new password can't hold control characters");
			}
		}
		if( java.util.Arrays.equals(oldPassword, newPassword) ) {
			throw new IllegalArgumentException("the new password is the old one");
		}
		ParleyPrincipal p = user(user);
		PrincipalChanges changes = new PrincipalChanges().setPassword(p.getName(), newPassword.clone());
		try {
			apply(p, changes);
		} finally {
			changes.clear();
		}
	}

	/** the result of asking to forward: the address waits for its owner to confirm it, unless it is already forwarded to */
	static final class ForwardResult {
		final boolean active;
		/** for an address that waits: the id for the link, else null */
		final String pendingId;
		final long expires;
		final String address;

		ForwardResult(boolean active, String pendingId, long expires, String address) {
			this.active = active;
			this.pendingId = pendingId;
			this.expires = expires;
			this.address = address;
		}
	}

	ForwardResult addForward(String user, String address) throws IOException {
		ParleyPrincipal p = user(user);
		String a = address == null ? "" : address.trim();
		if( a.length() > 254 || !ADDRESS.matcher(a).matches() ) {
			throw new IllegalArgumentException("not a mail address");
		}
		if( a.equalsIgnoreCase(p.getName()) ) {
			throw new IllegalArgumentException("that is your own address");
		}
		List<String> now = forwardList(attribute(p, FORWARD));
		for(String f : now) {
			if( f.equalsIgnoreCase(a) ) {
				return new ForwardResult(true, null, 0, f);
			}
		}
		long time = clock.getAsLong();
		int waiting = 0;
		for(String attr : p.getAttributeNames()) {
			if( attr.startsWith(PENDING_PREFIX) ) {
				Pending pend = pending(attr.substring(PENDING_PREFIX.length()), attribute(p, attr));
				if( pend != null && pend.expires >= time ) {
					if( pend.address.equalsIgnoreCase(a) ) {
						throw new IllegalArgumentException("that address is waiting for its owner to confirm it");
					}
					waiting++;
				}
			}
		}
		if( now.size() + waiting >= MAX_FORWARDS ) {
			throw new IllegalArgumentException("at most " + MAX_FORWARDS + " forwarding addresses (waiting ones count)");
		}
		String id = newId();
		long expires = time + PENDING_MS;
		apply(p, new PrincipalChanges().setAttribute(p.getName(), PENDING_PREFIX + id, expires + ";" + a));
		return new ForwardResult(false, id, expires, a);
	}

	// ------------------------------------------------------------------ allow and deny list

	/**
	 * Add an entry to the user's own list ({@code deny example.org}, see {@link AccessList}); one that is there already
	 * (the same text once read) changes nothing.
	 *
	 * @throws IllegalArgumentException if it can't be read or the list is full
	 */
	void addAccess(String user, String entry) throws IOException {
		ParleyPrincipal p = user(user);
		AccessList.Entry e = AccessList.parseEntry(entry);
		List<String> now = AccessList.parse(attribute(p, AccessList.ATTRIBUTE)).toTexts();
		if( now.contains(e.toString()) ) {
			return;
		}
		if( now.size() >= AccessList.MAX_ENTRIES ) {
			throw new IllegalArgumentException("at most " + AccessList.MAX_ENTRIES + " entries");
		}
		List<String> next = new ArrayList<>(now);
		next.add(e.toString());
		apply(p, new PrincipalChanges().setAttribute(p.getName(), AccessList.ATTRIBUTE, AccessList.parseStrict(next).toAttribute()));
	}

	void removeAccess(String user, String entry) throws IOException {
		ParleyPrincipal p = user(user);
		String gone = AccessList.parseEntry(entry).toString();
		List<String> now = AccessList.parse(attribute(p, AccessList.ATTRIBUTE)).toTexts();
		List<String> next = new ArrayList<>(now);
		if( next.remove(gone) ) {
			apply(p, new PrincipalChanges().setAttribute(p.getName(), AccessList.ATTRIBUTE, AccessList.parseStrict(next).toAttribute()));
		}
	}

	void removeForward(String user, String address) throws IOException {
		ParleyPrincipal p = user(user);
		String a = address == null ? "" : address.trim();
		List<String> now = forwardList(attribute(p, FORWARD));
		List<String> next = new ArrayList<>();
		for(String f : now) {
			if( !f.equalsIgnoreCase(a) ) {
				next.add(f);
			}
		}
		if( next.size() != now.size() ) {
			apply(p, new PrincipalChanges().setAttribute(p.getName(), FORWARD, next.isEmpty() ? null : String.join(";", next)));
		}
	}

	void cancelPending(String user, String id) throws IOException {
		ParleyPrincipal p = user(user);
		if( attribute(p, PENDING_PREFIX + checkId(id)) != null ) {
			apply(p, new PrincipalChanges().setAttribute(p.getName(), PENDING_PREFIX + id, null));
		}
	}

	/** what the link would confirm, or null when the link is not (or no longer) good */
	Pending find(String user, String id) throws IOException {
		ParleyPrincipal p = registry.findPrincipal(user == null ? "" : user);
		if( p == null || p.getKind() != UserRegistry.Kind.USER || !validId(id) ) {
			return null;
		}
		Pending pend = pending(id, attribute(p, PENDING_PREFIX + id));
		return pend == null || pend.expires < clock.getAsLong() ? null : pend;
	}

	/** the owner of the address used the link: the address is forwarded to from now on */
	boolean confirm(String user, String id) throws IOException {
		Pending pend = find(user, id);
		if( pend == null ) {
			return false;
		}
		ParleyPrincipal p = user(user);
		Set<String> next = new LinkedHashSet<>(forwardList(attribute(p, FORWARD)));
		boolean there = false;
		for(String f : next) {
			there |= f.equalsIgnoreCase(pend.address);
		}
		if( !there ) {
			next.add(pend.address);
		}
		if( next.size() > MAX_FORWARDS ) {
			return false;
		}
		apply(p, new PrincipalChanges().setAttribute(p.getName(), FORWARD, String.join(";", next))
				.setAttribute(p.getName(), PENDING_PREFIX + id, null));
		return true;
	}

	private static boolean validId(String id) {
		return id != null && id.matches("[0-9a-f]{32}");
	}

	private static String checkId(String id) {
		if( !validId(id) ) {
			throw new IllegalArgumentException("bad id");
		}
		return id;
	}

	private static String newId() {
		byte[] b = new byte[16];
		RANDOM.nextBytes(b);
		StringBuilder sb = new StringBuilder();
		for(byte x : b) {
			sb.append(String.format("%02x", x & 0xff));
		}
		return sb.toString();
	}
}
