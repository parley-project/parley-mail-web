package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import us.bringardner.parley.json.JsonValue;

/**
 * The web application in an embedded Tomcat, on a real IMAP server and a real SMTP submission server.
 */
public class TestMailWeb {

	private static MailWebFixture fx;

	@BeforeAll
	static void start() throws Exception {
		fx = new MailWebFixture();
	}

	@AfterAll
	static void stop() throws Exception {
		if( fx != null ) {
			fx.close();
		}
	}

	@Test
	void loginAndFolders() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		assertFalse(b.json(b.get("/api/session")).get("loggedIn").bool());
		HttpResponse<String> r = b.login(MailWebFixture.ANN, "secret");
		assertEquals(200, r.statusCode(), r.body());
		HttpResponse<String> f = b.get("/api/mail/folders");
		assertEquals(200, f.statusCode(), f.body());
		assertTrue(f.body().contains("INBOX"), f.body());
	}
}
