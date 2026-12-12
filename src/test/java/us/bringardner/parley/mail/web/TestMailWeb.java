package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import us.bringardner.parley.imap.client.ImapClient;
import us.bringardner.parley.imap.client.ImapClientConfig;
import us.bringardner.parley.imap.client.ImapClientConfig.Security;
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

	private static MailWebFixture.Browser loggedIn(String user) throws Exception {
		MailWebFixture.Browser b = fx.browser();
		HttpResponse<String> r = b.login(user, "secret");
		assertEquals(200, r.statusCode(), r.body());
		return b;
	}

	/** puts a message in a user's folder straight through IMAP (as a delivery would) */
	private static void deliver(String user, String folder, String message) throws Exception {
		ImapClientConfig config = new ImapClientConfig("localhost", Security.NONE).setPort(fx.imap.getLocalPort()).setReadTimeout(30000);
		try (ImapClient c = new ImapClient(config)) {
			c.connect();
			c.login(user, "secret");
			byte[] b = message.getBytes(StandardCharsets.UTF_8);
			c.append(folder, new ByteArrayInputStream(b), b.length, List.of(), null, null);
			c.logout();
		}
	}

	private static JsonValue messages(MailWebFixture.Browser b, String folder) throws Exception {
		HttpResponse<String> r = b.get("/api/mail/messages?folder=" + folder);
		assertEquals(200, r.statusCode(), r.body());
		return b.json(r);
	}

	private static JsonValue waitForMessages(MailWebFixture.Browser b, String folder, int count) throws Exception {
		long end = System.currentTimeMillis() + 30000;
		JsonValue m;
		do {
			m = messages(b, folder);
			if( m.get("messages").elements().size() >= count ) {
				return m;
			}
			Thread.sleep(200);
		} while( System.currentTimeMillis() < end );
		throw new AssertionError("no " + count + " messages in " + folder + ": " + m);
	}

	@Test
	void loginAndFolders() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		assertFalse(b.json(b.get("/api/session")).get("loggedIn").bool());
		HttpResponse<String> r = b.login(MailWebFixture.ANN, "secret");
		assertEquals(200, r.statusCode(), r.body());
		assertTrue(b.json(b.get("/api/session")).get("loggedIn").bool());
		HttpResponse<String> f = b.get("/api/mail/folders");
		assertEquals(200, f.statusCode(), f.body());
		assertTrue(f.body().contains("INBOX"), f.body());
	}

	@Test
	void loginIgnoresCaseAndSpaces() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		String name = " " + Character.toUpperCase(MailWebFixture.ANN.charAt(0)) + MailWebFixture.ANN.substring(1) + " ";
		HttpResponse<String> r = b.login(name, "secret");
		assertEquals(200, r.statusCode(), r.body());
		assertTrue(b.json(b.get("/api/session")).get("loggedIn").bool());
	}

	@Test
	void unknownUserIsRefusedWithoutAnyServerLookup() throws Exception {
		int before = fx.lookups.get();
		MailWebFixture.Browser b = fx.browser();
		HttpResponse<String> unknown = b.login("anyone@evil.example", "secret");
		HttpResponse<String> wrong = b.login(MailWebFixture.ANN, "wrong");
		assertEquals(401, unknown.statusCode());
		assertEquals(401, wrong.statusCode());
		assertEquals(unknown.body(), wrong.body(), "the same answer for an unknown user and a wrong password");
		assertEquals(before, fx.lookups.get(), "the registry refuses before any lookup");
	}

	@Test
	void noSessionNoMail() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		assertEquals(401, b.get("/api/mail/folders").statusCode());
		assertEquals(401, b.post("/api/mail/send", "{}").statusCode());
	}

	@Test
	void changesNeedTheCsrfToken() throws Exception {
		MailWebFixture.Browser b = loggedIn(MailWebFixture.ANN);
		String good = b.csrf;
		b.csrf = "wrong";
		assertEquals(403, b.post("/api/mail/folder", "{\"action\":\"create\",\"name\":\"x\"}").statusCode());
		b.csrf = good;
		assertEquals(200, b.post("/api/mail/folder", "{\"action\":\"create\",\"name\":\"csrf-ok\"}").statusCode());
	}

	@Test
	void loginNeedsTheHeader() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		HttpResponse<String> r = b.http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(b.base + "/api/login"))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(java.net.http.HttpRequest.BodyPublishers.ofString("name=" + MailWebFixture.ANN + "&password=secret")).build(),
				java.net.http.HttpResponse.BodyHandlers.ofString());
		assertEquals(403, r.statusCode());
	}

	@Test
	void logoutEndsTheSession() throws Exception {
		MailWebFixture.Browser b = loggedIn(MailWebFixture.ANN);
		assertEquals(200, b.post("/api/logout", "").statusCode());
		assertEquals(401, b.get("/api/mail/folders").statusCode());
	}

	@Test
	void sendReadAndKeepACopy() throws Exception {
		MailWebFixture.Browser ann = loggedIn(MailWebFixture.ANN);
		byte[] data = new byte[3000];
		for(int i = 0; i < data.length; i++) {
			data[i] = (byte) i;
		}
		HttpResponse<String> up = ann.postBytes("/api/mail/upload?name=notes.bin&type=application/octet-stream", data);
		assertEquals(200, up.statusCode(), up.body());
		String id = ann.json(up).get("id").string();
		String send = "{\"to\":\"" + MailWebFixture.BOB + "\",\"bcc\":\"" + "carol@example.test" + "\",\"subject\":\"Lunch\\nBcc: evil@x.test\","
				+ "\"text\":\"Noon at the usual place.\",\"attachments\":[\"" + id + "\"]}";
		HttpResponse<String> sent = ann.post("/api/mail/send", send);
		assertEquals(200, sent.statusCode(), sent.body());
		assertTrue(ann.json(sent).get("saved").bool(), "a copy in Sent");

		MailWebFixture.Browser bob = loggedIn(MailWebFixture.BOB);
		JsonValue inbox = waitForMessages(bob, "INBOX", 1);
		JsonValue first = inbox.get("messages").elements().get(0);
		assertEquals("Lunch Bcc: evil@x.test", first.get("subject").string(), "a new line in the subject can't add a header");
		assertFalse(first.get("seen").bool());
		assertTrue(first.get("attachments").bool());
		long uid = first.get("uid").toLong();
		HttpResponse<String> m = bob.get("/api/mail/message?folder=INBOX&uid=" + uid);
		assertEquals(200, m.statusCode(), m.body());
		JsonValue msg = bob.json(m);
		assertTrue(msg.get("text").string().contains("Noon at the usual place."));
		assertEquals(MailWebFixture.ANN, msg.get("from").element(0).get("address").string());
		JsonValue att = msg.get("attachmentList").element(0);
		assertEquals("notes.bin", att.get("name").string());
		HttpResponse<byte[]> file = bob.getBytes("/api/mail/part?folder=INBOX&uid=" + uid + "&part=" + att.get("part").string());
		assertEquals(200, file.statusCode());
		assertTrue(Arrays.equals(data, file.body()), "the bytes arrive as they were sent");
		assertTrue(file.headers().firstValue("Content-Disposition").get().startsWith("attachment"));
		assertTrue(bob.json(bob.get("/api/mail/messages?folder=INBOX")).get("messages").element(0).get("seen").bool(), "reading marks it seen");
		HttpResponse<byte[]> source = bob.getBytes("/api/mail/source?folder=INBOX&uid=" + uid);
		assertEquals(200, source.statusCode());
		assertTrue(source.headers().firstValue("Content-Type").get().startsWith("text/plain"), "shown as text, never as a page");
		assertTrue(source.headers().firstValue("Content-Disposition").get().startsWith("inline"));
		String raw = new String(source.body(), java.nio.charset.StandardCharsets.UTF_8);
		assertTrue(raw.startsWith("Received:") || raw.contains("\nSubject: Lunch") || raw.startsWith("From:"), raw);
		assertTrue(raw.contains("Noon at the usual place."), "the whole message, parts included");
		HttpResponse<byte[]> eml = bob.getBytes("/api/mail/source?folder=INBOX&uid=" + uid + "&download=1");
		assertTrue(eml.headers().firstValue("Content-Disposition").get().startsWith("attachment"));
		assertTrue(Arrays.equals(source.body(), eml.body()));
		assertEquals(400, bob.getBytes("/api/mail/source?folder=INBOX&uid=999999").statusCode(), "no such message");

		JsonValue sentFolder = waitForMessages(ann, "Sent", 1);
		assertNotNull(sentFolder);
		JsonValue carol = waitForMessages(loggedIn("carol@example.test"), "INBOX", 1);
		assertEquals(1, carol.get("messages").elements().size(), "the Bcc recipient got it");
		assertFalse(msg.toString().contains("carol@example.test"), "and the others can't see it");
	}

	@Test
	void htmlIsMadeSafe() throws Exception {
		String html = "<html><head><script>alert(1)</script></head><body><p onclick=\"x()\">Hello <b>there</b></p>"
				+ "<a href=\"javascript:alert(2)\">bad</a> <a href=\"https://example.org/x\">good</a>"
				+ "<img src=\"https://tracker.example/p.gif\"><img src=\"cid:logo\"><style>p{background:url(//x)}</style></body></html>";
		// a tiny GIF as the cid part
		String gif = "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7";
		String message = "From: sender@other.test\r\nTo: " + MailWebFixture.BOB + "\r\nSubject: html mail\r\nMIME-Version: 1.0\r\n"
				+ "Content-Type: multipart/related; boundary=\"b1\"\r\n\r\n--b1\r\nContent-Type: text/html; charset=utf-8\r\n\r\n" + html
				+ "\r\n--b1\r\nContent-Type: image/gif\r\nContent-Transfer-Encoding: base64\r\nContent-ID: <logo>\r\n\r\n" + gif + "\r\n--b1--\r\n";
		deliver(MailWebFixture.BOB, "INBOX", message);
		MailWebFixture.Browser bob = loggedIn(MailWebFixture.BOB);
		JsonValue list = waitForMessages(bob, "INBOX", 1);
		long uid = -1;
		for(JsonValue v : list.get("messages").elements()) {
			if( v.get("subject").string().equals("html mail") ) {
				uid = v.get("uid").toLong();
			}
		}
		assertTrue(uid > 0);
		JsonValue msg = bob.json(bob.get("/api/mail/message?folder=INBOX&uid=" + uid));
		assertTrue(msg.get("hasHtml").bool());
		HttpResponse<String> page = bob.get("/api/mail/html?folder=INBOX&uid=" + uid);
		assertEquals(200, page.statusCode(), page.body());
		String body = page.body();
		assertFalse(body.contains("script"), body);
		assertFalse(body.contains("onclick"), body);
		assertFalse(body.contains("javascript:"), body);
		assertFalse(body.contains("tracker.example"), body);
		assertFalse(body.contains("url("), body);
		assertTrue(body.contains("<b>there</b>"), body);
		assertTrue(body.contains("href=\"https://example.org/x\""), body);
		assertTrue(body.contains("src=\"data:image/gif;base64,"), "the message's own image is shown");
		assertEquals("1", page.headers().firstValue("X-Remote-Images-Blocked").get());
		String csp = page.headers().firstValue("Content-Security-Policy").get();
		assertTrue(csp.contains("sandbox") && csp.contains("default-src 'none'") && !csp.contains("https:"), csp);
		HttpResponse<String> withImages = bob.get("/api/mail/html?folder=INBOX&uid=" + uid + "&images=1");
		assertTrue(withImages.body().contains("tracker.example"));
		assertTrue(withImages.headers().firstValue("Content-Security-Policy").get().contains("img-src data: https: http:"));
	}

	@Test
	void flagsMoveAndDelete() throws Exception {
		deliver(MailWebFixture.BOB, "INBOX", "From: x@other.test\r\nTo: " + MailWebFixture.BOB + "\r\nSubject: manage me\r\n\r\nbody\r\n");
		MailWebFixture.Browser bob = loggedIn(MailWebFixture.BOB);
		JsonValue list = waitForMessages(bob, "INBOX", 1);
		long uid = -1;
		for(JsonValue v : list.get("messages").elements()) {
			if( v.get("subject").string().equals("manage me") ) {
				uid = v.get("uid").toLong();
			}
		}
		assertTrue(uid > 0);
		assertEquals(200, bob.post("/api/mail/flags", "{\"folder\":\"INBOX\",\"uids\":[" + uid + "],\"add\":[\"\\\\Flagged\"]}").statusCode());
		boolean flagged = false;
		for(JsonValue v : messages(bob, "INBOX").get("messages").elements()) {
			if( v.get("uid").toLong() == uid ) {
				flagged = v.get("flagged").bool();
			}
		}
		assertTrue(flagged);
		assertEquals(400, bob.post("/api/mail/flags", "{\"folder\":\"INBOX\",\"uids\":[" + uid + "],\"add\":[\"bad flag\"]}").statusCode());
		assertEquals(200, bob.post("/api/mail/folder", "{\"action\":\"create\",\"name\":\"Keep\"}").statusCode());
		assertEquals(200, bob.post("/api/mail/move", "{\"folder\":\"INBOX\",\"to\":\"Keep\",\"uids\":[" + uid + "]}").statusCode());
		JsonValue keep = waitForMessages(bob, "Keep", 1);
		long kept = keep.get("messages").element(0).get("uid").toLong();
		assertEquals(200, bob.post("/api/mail/delete", "{\"folder\":\"Keep\",\"uids\":[" + kept + "]}").statusCode());
		JsonValue trash = waitForMessages(bob, "Trash", 1);
		long inTrash = trash.get("messages").element(0).get("uid").toLong();
		assertEquals(200, bob.post("/api/mail/delete", "{\"folder\":\"Trash\",\"uids\":[" + inTrash + "]}").statusCode());
		assertEquals(0, messages(bob, "Trash").get("messages").elements().size(), "deleted from the trash for good");
		assertEquals(400, bob.post("/api/mail/folder", "{\"action\":\"delete\",\"name\":\"INBOX\"}").statusCode());
	}

	@Test
	void badRequestsAreRefused() throws Exception {
		MailWebFixture.Browser ann = loggedIn(MailWebFixture.ANN);
		assertEquals(400, ann.post("/api/mail/send", "{\"to\":\"not an address\",\"subject\":\"s\",\"text\":\"t\"}").statusCode());
		assertEquals(400, ann.post("/api/mail/send", "{\"subject\":\"no one\",\"text\":\"t\"}").statusCode());
		assertEquals(400, ann.post("/api/mail/send", "not json").statusCode());
		assertEquals(413, ann.postBytes("/api/mail/upload?name=big.bin", new byte[2 * 1024 * 1024]).statusCode());
		assertEquals(404, ann.get("/api/mail/nothing").statusCode());
	}

	@Test
	void draftsAreSavedInTheDraftsFolder() throws Exception {
		MailWebFixture.Browser ann = loggedIn(MailWebFixture.ANN);
		HttpResponse<String> r = ann.post("/api/mail/draft", "{\"to\":\"" + MailWebFixture.BOB + "\",\"subject\":\"later\",\"text\":\"not yet\"}");
		assertEquals(200, r.statusCode(), r.body());
		JsonValue drafts = waitForMessages(ann, "Drafts", 1);
		assertEquals("later", drafts.get("messages").element(0).get("subject").string());
	}
}
