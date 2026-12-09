package us.bringardner.parley.mail.web;

import java.lang.System.Logger;

/** The web mail's log: a System.Logger, which parley-logging (or the container's logging) takes. */
final class MailLog {

	static final Logger LOG = System.getLogger("us.bringardner.parley.mail.web");

	private MailLog() {
	}
}
