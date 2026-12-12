package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;

import us.bringardner.parley.json.JsonValue;

/** Manage files: the Files viewer for an administrator, from the web mail's login session. */
public class TestManageFiles {

	private static HttpResponse<String> files(MailWebFixture fx, MailWebFixture.Browser b, String action, boolean change, String body) throws Exception {
		HttpRequest.Builder r = HttpRequest.newBuilder(URI.create(fx.base + "/files/api/" + action));
		if( change ) {
			r.header("X-Files-Web", "1").header("X-Files-Csrf", b.csrf).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
		} else {
			r.GET();
		}
		return b.http.send(r.build(), HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void anAdministratorManagesFilesAndOthersDoNot() throws Exception {
		try (MailWebFixture fx = new MailWebFixture()) {
			// the page learns it from the session: the option is for an administrator only
			MailWebFixture.Browser ann = fx.browser();
			assertEquals(200, ann.login(MailWebFixture.ANN, "secret").statusCode());
			assertFalse(ann.json(ann.get("/api/session")).get("files").bool());
			assertEquals(401, files(fx, ann, "session", false, null).statusCode(), "a user who isn't an administrator has no files");
			assertEquals(401, files(fx, ann, "mkdir", true, "{}").statusCode());

			MailWebFixture.Browser admin = fx.browser();
			assertEquals(200, admin.login(MailWebFixture.ROOT, "secret").statusCode());
			assertTrue(admin.json(admin.get("/api/session")).get("files").bool());
			HttpResponse<String> session = files(fx, admin, "session", false, null);
			assertEquals(200, session.statusCode());
			JsonValue s = admin.json(session);
			assertEquals(MailWebFixture.ROOT, s.get("user").string());
			String volume = s.get("volumes").element(0).get("id").string();
			// the folder is the user's folder in the FTP area: its file is there
			JsonValue list = admin.json(files(fx, admin, "list?v=" + volume + "&path=/", false, null));
			assertEquals("hello.txt", list.get("entries").element(0).get("name").string());

			// a change needs the web mail's token, which is the viewer's token too
			String made = "{\"v\":\"" + volume + "\",\"path\":\"/\",\"name\":\"made\"}";
			String saved = admin.csrf;
			admin.csrf = "wrong";
			assertEquals(403, files(fx, admin, "mkdir", true, made).statusCode());
			admin.csrf = saved;
			assertEquals(200, files(fx, admin, "mkdir", true, made).statusCode());
			list = admin.json(files(fx, admin, "list?v=" + volume + "&path=/", false, null));
			assertEquals("made", list.get("entries").element(0).get("name").string());
			// never above the user's folder
			assertEquals(400, files(fx, admin, "mkdir", true, "{\"v\":\"" + volume + "\",\"path\":\"/\",\"name\":\"../x\"}").statusCode());
		}
	}

	@Test
	void favoritesAreKeptInTheRegistryForTheUserAlone() throws Exception {
		try (MailWebFixture fx = new MailWebFixture()) {
			MailWebFixture.Browser admin = fx.browser();
			assertEquals(200, admin.login(MailWebFixture.ROOT, "secret").statusCode());
			JsonValue s = admin.json(files(fx, admin, "session", false, null));
			assertTrue(s.get("hasFavorites").bool());
			String volume = s.get("volumes").element(0).get("id").string();
			assertEquals(200, files(fx, admin, "favorites/add", true, "{\"name\":\"in files\",\"v\":\"" + volume + "\",\"path\":\"/\"}").statusCode());
			JsonValue list = admin.json(files(fx, admin, "favorites", false, null)).get("favorites");
			assertEquals(1, list.elements().size());
			assertEquals("in files", list.element(0).get("name").string());

			MailWebFixture.Browser boss = fx.browser();
			assertEquals(200, boss.login(MailWebFixture.BOSS, "secret").statusCode());
			assertEquals(0, boss.json(files(fx, boss, "favorites", false, null)).get("favorites").elements().size(), "the list is the user's own");

			assertEquals(200, files(fx, admin, "favorites/remove", true, "{\"name\":\"in files\"}").statusCode());
			assertEquals(0, admin.json(files(fx, admin, "favorites", false, null)).get("favorites").elements().size());
		}
	}

	@Test
	void onlyAnAdministratorOfThePrimaryDomainMayConnectToOtherServers() throws Exception {
		try (MailWebFixture fx = new MailWebFixture()) {
			MailWebFixture.Browser domainAdmin = fx.browser();
			assertEquals(200, domainAdmin.login(MailWebFixture.ROOT, "secret").statusCode());
			JsonValue s = domainAdmin.json(files(fx, domainAdmin, "session", false, null));
			assertFalse(s.get("canConnect").bool(), "an administrator of another domain has no Connect");
			assertEquals(403, files(fx, domainAdmin, "connect", true, "{\"scheme\":\"ftp\",\"host\":\"203.0.113.5\"}").statusCode());
			assertEquals(403, files(fx, domainAdmin, "hostkey", true, "{\"scheme\":\"sftp\",\"host\":\"203.0.113.5\"}").statusCode());

			MailWebFixture.Browser boss = fx.browser();
			assertEquals(200, boss.login(MailWebFixture.BOSS, "secret").statusCode());
			s = boss.json(files(fx, boss, "session", false, null));
			assertTrue(s.get("canConnect").bool());
			assertEquals("ftp", s.get("schemes").element(0).string());
			assertEquals("sftp", s.get("schemes").element(1).string());
			// the rule for hosts is applied to what the page asks for
			HttpResponse<String> local = files(fx, boss, "connect", true, "{\"scheme\":\"ftp\",\"host\":\"127.0.0.1\"}");
			assertEquals(400, local.statusCode());
			assertTrue(local.body().contains("can't be used here"), local.body());
			assertEquals(400, files(fx, boss, "connect", true, "{\"scheme\":\"sftp\",\"host\":\"169.254.169.254\"}").statusCode(), "the cloud's metadata address");
			assertEquals(400, files(fx, boss, "hostkey", true, "{\"scheme\":\"sftp\",\"host\":\"localhost\"}").statusCode());
			assertEquals(400, files(fx, boss, "connect", true, "{\"scheme\":\"webdav\",\"host\":\"203.0.113.5\"}").statusCode(), "WebDAV is not offered");
		}
	}

	@Test
	void theOptionIsInThePage() throws Exception {
		try (MailWebFixture fx = new MailWebFixture()) {
			MailWebFixture.Browser b = fx.browser();
			assertTrue(b.get("/index.html").body().contains("id=\"filesMenu\""));
		}
	}
}
