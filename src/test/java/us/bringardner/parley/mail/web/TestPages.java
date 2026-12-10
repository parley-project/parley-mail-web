package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** the pages are served, use the Parley look and only name elements that are in the page */
public class TestPages {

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
	void thePageUsesTheLook() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		HttpResponse<String> page = b.get("/");
		assertEquals(200, page.statusCode());
		assertTrue(page.body().contains("parley-look/look.css"));
		assertTrue(page.body().contains("parley-look/look.js"));
		assertTrue(page.body().contains("parley-look-page"));
		assertTrue(page.body().contains("Content-Security-Policy"));
		assertEquals(200, b.get("/app.js").statusCode());
		assertEquals(200, b.get("/app.css").statusCode());
	}

	@Test
	void aBrowserMustAskBeforeItReusesAPage() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		for(String path : new String[] { "/", "/app.js", "/app.css" }) {
			HttpResponse<String> r = b.get(path);
			assertEquals("no-cache", r.headers().firstValue("Cache-Control").orElse(""), path);
		}
	}

	@Test
	void everyElementTheScriptNamesIsInThePage() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		String html = b.get("/").body();
		String js = b.get("/app.js").body();
		Set<String> ids = new HashSet<>();
		Matcher m = Pattern.compile("id=\"([A-Za-z0-9_-]+)\"").matcher(html);
		while( m.find() ) {
			ids.add(m.group(1));
		}
		Matcher u = Pattern.compile("\\$\\('([A-Za-z0-9_-]+)'\\)").matcher(js);
		while( u.find() ) {
			assertTrue(ids.contains(u.group(1)), "app.js uses $('" + u.group(1) + "') and the page has no such id");
		}
	}

	@Test
	void theHeadersAreSet() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		HttpResponse<String> page = b.get("/");
		assertEquals("nosniff", page.headers().firstValue("X-Content-Type-Options").get());
		assertTrue(page.headers().firstValue("Content-Security-Policy").get().contains("frame-ancestors 'none'"));
		assertEquals("SAMEORIGIN", page.headers().firstValue("X-Frame-Options").get());
	}

	@Test
	void theApiIsNotThePage() throws Exception {
		MailWebFixture.Browser b = fx.browser();
		assertEquals(401, b.get("/api/mail/folders").statusCode());
		assertEquals(404, b.get("/WEB-INF/web.xml").statusCode());
	}
}
