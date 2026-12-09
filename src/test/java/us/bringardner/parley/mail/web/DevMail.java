package us.bringardner.parley.mail.web;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import us.bringardner.parley.imap.client.ImapClient;
import us.bringardner.parley.imap.client.ImapClientConfig;
import us.bringardner.parley.imap.client.ImapClientConfig.Security;

/**
 * Runs the web mail on a real IMAP and SMTP server with two users, ann@example.test and bob@example.test
 * (password secret) and a few messages in ann's inbox: Run As &gt; Java Application, then open the URL it
 * prints. It stops when the process does.
 */
public final class DevMail {

	public static void main(String[] args) throws Exception {
		try (MailWebFixture fx = new MailWebFixture()) {
			ImapClientConfig config = new ImapClientConfig("localhost", Security.NONE).setPort(fx.imap.getLocalPort()).setReadTimeout(30000);
			try (ImapClient c = new ImapClient(config)) {
				c.connect();
				c.login(MailWebFixture.ANN, "secret");
				put(c, "From: Bob <bob@example.test>\r\nTo: ann@example.test\r\nSubject: Lunch on Friday?\r\nDate: Tue, 08 Dec 2026 10:00:00 +0000\r\n\r\nAre you free at noon?\r\n");
				put(c, "From: News <news@other.test>\r\nTo: ann@example.test\r\nSubject: A formatted message\r\nMIME-Version: 1.0\r\nContent-Type: text/html; charset=utf-8\r\n\r\n"
						+ "<h2>Hello</h2><p>This is <b>formatted</b> with a <a href=\"https://example.org\">link</a> and a remote image <img src=\"https://example.org/x.png\"></p><script>alert(1)</script>\r\n");
				c.logout();
			}
			System.out.println("Parley Mail: " + fx.base + "/  (ann@example.test or bob@example.test, password secret)");
			Thread.sleep(Long.MAX_VALUE);
		}
	}

	private static void put(ImapClient c, String message) throws Exception {
		byte[] b = message.getBytes(StandardCharsets.UTF_8);
		c.append("INBOX", new ByteArrayInputStream(b), b.length, List.of(), null, null);
	}
}
