package us.bringardner.parley.mail.web;

import java.io.IOException;

/**
 * Finds the mail servers of a mail domain: the IMAP server a user reads mail from and the submission
 * server a user sends it through.
 *
 * @author Tony Bringardner
 */
public interface ServerLocator {

	/** the IMAP server of DOMAIN */
	Endpoint imap(String domain) throws IOException;

	/** the SMTP submission server of DOMAIN */
	Endpoint submission(String domain) throws IOException;
}
