package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import us.bringardner.parley.mail.web.Endpoint.Security;

public class TestDnsServerLocator {

	private static DnsServerLocator locator(Map<String, List<String>> records, boolean mailHostResolves, AtomicInteger questions) {
		return new DnsServerLocator((name, type) -> {
			questions.incrementAndGet();
			return records.getOrDefault(type + " " + name, new ArrayList<>());
		}, host -> mailHostResolves, 60000);
	}

	@Test
	void srvRecordsComeFirst() throws Exception {
		DnsServerLocator l = locator(Map.of(
				"SRV _imaps._tcp.example.org", List.of("20 5 993 backup.example.org.", "10 5 993 imap.example.org.", "10 50 993 heavy.example.org."),
				"SRV _submission._tcp.example.org", List.of("0 1 587 smtp.example.org.")), true, new AtomicInteger());
		assertEquals(new Endpoint("heavy.example.org", 993, Security.TLS), l.imap("example.org"), "lowest priority, then highest weight");
		assertEquals(new Endpoint("smtp.example.org", 587, Security.STARTTLS), l.submission("example.org"));
	}

	@Test
	void imapWithStarttlsWhenThereIsNoImaps() throws Exception {
		DnsServerLocator l = locator(Map.of("SRV _imap._tcp.example.org", List.of("0 1 143 imap.example.org.")), true, new AtomicInteger());
		assertEquals(new Endpoint("imap.example.org", 143, Security.STARTTLS), l.imap("example.org"));
	}

	@Test
	void aTargetOfDotMeansNotOffered() throws Exception {
		DnsServerLocator l = locator(Map.of("SRV _imaps._tcp.example.org", List.of("0 0 0 ."), "SRV _imap._tcp.example.org", List.of("0 1 143 imap.example.org.")),
				true, new AtomicInteger());
		assertEquals("imap.example.org", l.imap("example.org").getHost());
	}

	@Test
	void withoutSrvTheMailHostIsUsed() throws Exception {
		DnsServerLocator l = locator(Map.of(), true, new AtomicInteger());
		assertEquals(new Endpoint("mail.example.org", 993, Security.TLS), l.imap("example.org"));
		assertEquals(new Endpoint("mail.example.org", 587, Security.STARTTLS), l.submission("example.org"));
	}

	@Test
	void withoutSrvOrMailHostTheMxIsUsed() throws Exception {
		DnsServerLocator l = locator(Map.of("MX example.org", List.of("20 mx2.example.org.", "10 mx1.example.org.")), false, new AtomicInteger());
		assertEquals("mx1.example.org", l.imap("example.org").getHost());
	}

	@Test
	void aDomainWithNothingIsAnError() {
		DnsServerLocator l = locator(Map.of(), false, new AtomicInteger());
		assertThrows(IOException.class, () -> l.imap("nothing.example"));
	}

	@Test
	void aBadDomainIsNeverLookedUp() {
		AtomicInteger questions = new AtomicInteger();
		DnsServerLocator l = locator(Map.of(), true, questions);
		for(String bad : new String[] { "", "a b", "x;y", "evil.example\n", null }) {
			assertThrows(IOException.class, () -> l.imap(bad));
		}
		assertEquals(0, questions.get());
	}

	@Test
	void answersAreKeptForAWhile() throws Exception {
		AtomicInteger questions = new AtomicInteger();
		DnsServerLocator l = locator(Map.of("SRV _imaps._tcp.example.org", List.of("0 1 993 imap.example.org.")), true, questions);
		l.imap("example.org");
		int first = questions.get();
		l.imap("EXAMPLE.org");
		assertEquals(first, questions.get());
	}

	@Test
	void aFailureIsNotKept() {
		AtomicInteger questions = new AtomicInteger();
		DnsServerLocator l = new DnsServerLocator((name, type) -> {
			questions.incrementAndGet();
			throw new IOException("DNS is down");
		}, host -> false, 60000);
		assertThrows(IOException.class, () -> l.imap("example.org"));
		int first = questions.get();
		assertThrows(IOException.class, () -> l.imap("example.org"));
		assertEquals(first * 2, questions.get(), "the second login asked again");
	}

	@Test
	void withoutTimeNothingIsKept() throws Exception {
		AtomicInteger questions = new AtomicInteger();
		DnsServerLocator l = new DnsServerLocator((name, type) -> {
			questions.incrementAndGet();
			return new ArrayList<>();
		}, host -> true, 0);
		l.imap("example.org");
		int first = questions.get();
		l.imap("example.org");
		assertEquals(first * 2, questions.get());
	}

	@Test
	void manyDomainsDoNotGrowWithoutLimit() throws Exception {
		DnsServerLocator l = locator(Map.of(), true, new AtomicInteger());
		for (int i = 0; i < 5 * 1000; i++) {
			l.imap("d" + i + ".example.org");
		}
		assertEquals("mail.d4999.example.org", l.imap("d4999.example.org").getHost(), "still works past the limit");
	}

	@Test
	void fixedServersReplaceDns() throws Exception {
		Endpoint imap = new Endpoint("h", 1, Security.NONE);
		FixedServerLocator l = new FixedServerLocator(imap, null, locator(Map.of(), true, new AtomicInteger()));
		assertEquals(imap, l.imap("example.org"));
		assertEquals("mail.example.org", l.submission("example.org").getHost());
	}
}
