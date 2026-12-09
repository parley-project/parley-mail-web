package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Properties;

import org.junit.jupiter.api.Test;

import us.bringardner.parley.mail.web.Endpoint.Security;

public class TestWebSettings {

	@Test
	void settingsComeFromTheFile() {
		Properties p = new Properties();
		p.setProperty(WebSettings.IMAP_HOST, "imap.example.org");
		p.setProperty(WebSettings.SMTP_HOST, "smtp.example.org");
		p.setProperty(WebSettings.SMTP_PORT, "2525");
		p.setProperty(WebSettings.PAGE_SIZE, "20");
		WebSettings s = new WebSettings(p);
		assertEquals(new Endpoint("imap.example.org", 993, Security.TLS), s.imap());
		assertEquals(new Endpoint("smtp.example.org", 2525, Security.STARTTLS), s.submission());
		assertEquals(20, s.pageSize());
		assertEquals(25L * 1024 * 1024, s.maxAttachmentBytes());
	}

	@Test
	void aSystemPropertyWinsOverTheFile() {
		Properties p = new Properties();
		p.setProperty(WebSettings.PAGE_SIZE, "20");
		System.setProperty(WebSettings.PAGE_SIZE, "30");
		try {
			assertEquals(30, new WebSettings(p).pageSize());
		} finally {
			System.clearProperty(WebSettings.PAGE_SIZE);
		}
	}

	@Test
	void noHostMeansDns() {
		assertNull(new WebSettings().imap());
		assertNull(new WebSettings().submission());
	}

	@Test
	void badValuesAreSaid() {
		Properties p = new Properties();
		p.setProperty(WebSettings.IMAP_HOST, "h");
		p.setProperty(WebSettings.IMAP_SECURITY, "SSL3");
		assertThrows(IllegalArgumentException.class, () -> new WebSettings(p).imap());
		Properties q = new Properties();
		q.setProperty(WebSettings.PAGE_SIZE, "many");
		assertThrows(IllegalArgumentException.class, () -> new WebSettings(q).pageSize());
	}
}
