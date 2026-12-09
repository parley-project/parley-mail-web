package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

public class TestHtmlSanitizer {

	private static HtmlSanitizer.Result clean(String html, boolean remote) {
		return new HtmlSanitizer(id -> id.equals("logo") ? "data:image/gif;base64,AAAA" : null, remote).sanitize(html);
	}

	private static String clean(String html) {
		return clean(html, false).html;
	}

	@Test
	void plainTextAndKeptTags() {
		assertEquals("<p>Hello <b>there</b></p>", clean("<p>Hello <b>there</b></p>"));
	}

	@Test
	void scriptsAndTheirContentGo() {
		assertEquals("ab", clean("a<script>alert(1)</script>b"));
		assertEquals("ab", clean("a<SCRIPT type=text/javascript>alert(1)</ScRiPt >b"));
		assertEquals("a", clean("a<script>never closed"));
		assertEquals("ab", clean("a<iframe src=x>inside</iframe>b"));
		assertEquals("ab", clean("a<style>p{}</style>b"));
	}

	@Test
	void eventHandlersAndUnknownAttributesGo() {
		assertEquals("<p>x</p>", clean("<p onclick=\"x()\" onmouseover=y id=z class=c>x</p>"));
		assertEquals("<div>x</div>", clean("<div/onload=alert(1)>x</div>"));
	}

	@Test
	void unknownTagsKeepTheirText() {
		assertEquals("x", clean("<blink>x</blink>"));
		assertEquals("x", clean("<o:p>x</o:p>"));
	}

	@Test
	void linksOnlyToWebAndMail() {
		String out = clean("<a href=\"javascript:alert(1)\">a</a><a href=\" JaVa\tScRiPt:x\">b</a><a href=\"jav&#x61;script:x\">c</a>"
				+ "<a href=\"data:text/html,x\">d</a><a href=\"https://ok.example/p?a=1&amp;b=2\">e</a><a href=\"mailto:x@y.test\">f</a>");
		assertFalse(out.contains("javascript"), out);
		assertFalse(out.toLowerCase().contains("script"), out);
		assertFalse(out.contains("data:"), out);
		assertTrue(out.contains("<a href=\"https://ok.example/p?a=1&amp;b=2\" target=\"_blank\" rel=\"noopener noreferrer\">e</a>"), out);
		assertTrue(out.contains("href=\"mailto:x@y.test\""), out);
	}

	@Test
	void imagesFromTheMessageAreKeptAndRemoteOnesWaitForTheReader() {
		HtmlSanitizer.Result blocked = clean("<img src=\"cid:logo\"><img src=\"https://t.example/p.gif\">", false);
		assertTrue(blocked.html.contains("src=\"data:image/gif;base64,AAAA\""), blocked.html);
		assertFalse(blocked.html.contains("t.example"), blocked.html);
		assertTrue(blocked.remoteImagesBlocked);
		HtmlSanitizer.Result allowed = clean("<img src=\"https://t.example/p.gif\">", true);
		assertTrue(allowed.html.contains("src=\"https://t.example/p.gif\""), allowed.html);
		assertFalse(allowed.remoteImagesBlocked);
		assertEquals("", clean("<img src=\"cid:unknown\">"));
		assertEquals("", clean("<img src=\"data:image/svg+xml,<svg onload=alert(1)>\">"));
		assertEquals("", clean("<img src=\"javascript:x\">"));
	}

	@Test
	void stylesThatLoadAreDropped() {
		assertEquals("<p style=\"color:red\">x</p>", clean("<p style=\"color:red\">x</p>"));
		assertEquals("<p>x</p>", clean("<p style=\"background:url(http://t.example/x)\">x</p>"));
		assertEquals("<p>x</p>", clean("<p style=\"width:expression(alert(1))\">x</p>"));
		assertEquals("<p>x</p>", clean("<p style=\"b\\61ckground:u\\72l(x)\">x</p>"));
	}

	@Test
	void commentsDoctypesAndFormsGo() {
		assertEquals("ab", clean("a<!-- <script>x</script> -->b"));
		assertEquals("ab", clean("<!DOCTYPE html>a<?xml version=\"1.0\"?>b"));
		assertEquals("ab", clean("a<form action=\"http://evil\"><input name=p></form>b"));
	}

	@Test
	void aQuoteCanHoldAGreaterThanSign() {
		assertEquals("<p title=\"a&gt;b\">x</p>", clean("<p title=\"a>b\">x</p>"));
	}

	@Test
	void strayLessThanSignsAreText() {
		assertEquals("1 &lt; 2 and 3 > 2", clean("1 < 2 and 3 > 2"));
	}

	@Test
	void anUnfinishedTagIsHarmless() {
		String out = clean("text <a href=\"https://x.example\" onclick=\"alert(1)");
		assertFalse(out.contains("onclick"), out);
	}
}
