package us.bringardner.parley.mail.web;

import java.util.Locale;
import java.util.Objects;

/**
 * Where a mail server is and how to talk to it: a host, a port and how the connection is secured.
 *
 * @author Tony Bringardner
 */
public final class Endpoint {

	/** How a connection is secured */
	public enum Security {
		/** TLS from the first byte (IMAPS) */
		TLS,
		/** plain connection, then STARTTLS (required) */
		STARTTLS,
		/** no TLS at all (a test or a trusted network) */
		NONE;

		static Security parse(String text, Security dflt) {
			if( text == null || text.trim().isEmpty() ) {
				return dflt;
			}
			try {
				return valueOf(text.trim().toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("Unknown security '" + text + "': use TLS, STARTTLS or NONE");
			}
		}
	}

	private final String host;
	private final int port;
	private final Security security;

	public Endpoint(String host, int port, Security security) {
		this.host = Objects.requireNonNull(host, "host");
		this.port = port;
		this.security = Objects.requireNonNull(security, "security");
	}

	public String getHost() {
		return host;
	}

	public int getPort() {
		return port;
	}

	public Security getSecurity() {
		return security;
	}

	@Override
	public boolean equals(Object o) {
		if( !(o instanceof Endpoint) ) {
			return false;
		}
		Endpoint e = (Endpoint) o;
		return host.equalsIgnoreCase(e.host) && port == e.port && security == e.security;
	}

	@Override
	public int hashCode() {
		return Objects.hash(host.toLowerCase(Locale.ROOT), port, security);
	}

	@Override
	public String toString() {
		return host + ":" + port + " (" + security + ")";
	}
}
