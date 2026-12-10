package us.bringardner.parley.mail.web;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;

import us.bringardner.parley.imap.client.ImapClient;
import us.bringardner.parley.imap.client.ImapClientConfig;
import us.bringardner.parley.imap.client.ImapClientConfig.Security;
import us.bringardner.parley.mail.Address;
import us.bringardner.parley.smtp.queue.SmtpClient;

/**
 * Connections to the mail servers for the user of a session: one connection for each piece of work, closed
 * when it is done.
 *
 * @author Tony Bringardner
 */
final class MailClients {

	private MailClients() {
	}

	/** work on an open, logged-in IMAP connection */
	@FunctionalInterface
	interface ImapWork<T> {
		T run(ImapClient client) throws IOException;
	}

	static <T> T imap(MailSession session, WebSettings settings, ImapWork<T> work) throws IOException {
		Endpoint e = session.imap();
		Security security = e.getSecurity() == Endpoint.Security.TLS ? Security.TLS
				: e.getSecurity() == Endpoint.Security.STARTTLS ? Security.STARTTLS : Security.NONE;
		ImapClientConfig config = new ImapClientConfig(e.getHost(), security).setPort(e.getPort())
				.setConnectTimeout(settings.timeoutMs()).setReadTimeout(settings.timeoutMs())
				.setTrustAllCertificates(settings.trustAll());
		char[] pw = session.password();
		try (ImapClient client = new ImapClient(config)) {
			client.connect();
			client.login(session.user(), new String(pw));
			try {
				return work.run(client);
			} finally {
				try {
					client.logout();
				} catch (IOException ex) {
					// the connection is closed next
				}
			}
		} finally {
			Arrays.fill(pw, '\0');
		}
	}

	/**
	 * Sends MESSAGE (the bytes of the message) from the user to RECIPIENTS through the submission server:
	 * STARTTLS (certificate checked unless the settings trust all), then the user's login.
	 */
	static void send(MailSession session, WebSettings settings, byte[] message, List<Address> recipients) throws IOException {
		Endpoint e = session.submission();
		if( recipients.isEmpty() ) {
			throw new IOException("No recipients");
		}
		char[] pw = session.password();
		try (SmtpClient c = new SmtpClient(e.getHost(), e.getPort(), settings.timeoutMs(), settings.timeoutMs())) {
			expect("the greeting", c.readReply()); // the client doesn't read it itself
			expect("EHLO", c.hello(localName()));
			if( e.getSecurity() != Endpoint.Security.NONE ) {
				expect("STARTTLS", c.startTls(!settings.trustAll()));
				expect("EHLO", c.hello(localName()));
			}
			expect("AUTH", c.authPlain(session.user(), new String(pw)));
			expect("MAIL", c.command("MAIL FROM:<" + session.user() + ">"));
			for(Address a : recipients) {
				expect("RCPT", c.command("RCPT TO:<" + a.getUser() + "@" + a.getDomain() + ">"));
			}
			expect("DATA", c.data(new ByteArrayInputStream(message)));
			c.quit();
		} finally {
			Arrays.fill(pw, '\0');
		}
	}

	private static void expect(String step, SmtpClient.Reply r) throws IOException {
		if( !r.isPositive() ) {
			throw new IOException("The mail server refused " + step + ": " + r);
		}
	}

	private static String localName() {
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (UnknownHostException e) {
			return "localhost";
		}
	}
}
