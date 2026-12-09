package us.bringardner.parley.mail.web;

import java.io.IOException;

/**
 * Servers the settings name, used in place of DNS for the kinds they name: a deployment whose mail servers are
 * not in DNS, and the tests. A kind with no setting is found by the locator behind this one.
 *
 * @author Tony Bringardner
 */
public final class FixedServerLocator implements ServerLocator {

	private final Endpoint imap;
	private final Endpoint submission;
	private final ServerLocator next;

	/** @param imap null to find it with NEXT; @param submission null to find it with NEXT */
	public FixedServerLocator(Endpoint imap, Endpoint submission, ServerLocator next) {
		this.imap = imap;
		this.submission = submission;
		this.next = next;
	}

	@Override
	public Endpoint imap(String domain) throws IOException {
		return imap != null ? imap : next.imap(domain);
	}

	@Override
	public Endpoint submission(String domain) throws IOException {
		return submission != null ? submission : next.submission(domain);
	}
}
