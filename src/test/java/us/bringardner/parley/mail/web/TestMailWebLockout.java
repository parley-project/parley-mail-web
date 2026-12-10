package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** the lock after five failed logins from one address (its own class: the lock would stop the other tests' logins) */
public class TestMailWebLockout {

	@Test
	void fiveFailuresLockTheAddress() throws Exception {
		try (MailWebFixture fx = new MailWebFixture()) {
			MailWebFixture.Browser b = fx.browser();
			for(int i = 0; i < 5; i++) {
				assertEquals(401, b.login(MailWebFixture.ANN, "wrong" + i).statusCode());
			}
			assertEquals(429, b.login(MailWebFixture.ANN, "secret").statusCode(), "even the right password waits");
		}
	}
}
