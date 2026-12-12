package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.net.server.FileUserRegistry;

/** A user's own aliases and forwards, kept in the user registry as the settings page asks for them */
public class TestAccountService {

	private static final String USERS = "root@b.test , pw , ADMIN\n" + "tony@b.test , pw , READ|WRITE\n" + "pat@b.test , pw , READ|WRITE\n"
			+ "lee@c.test , pw , READ|WRITE\n" + "off@b.test , pw , READ|WRITE , enabled=false\n" + "group: sales\n" + "domain: b.test , accessList=deny bulk.test;junk 203.0.113.0/24\n" + "domain: c.test\n";

	private FileSource dir;
	private FileSource file;
	private FileUserRegistry registry;
	private AccountService service;
	private final AtomicLong now = new AtomicLong(1_000_000L);

	@BeforeEach
	public void setUp() throws Exception {
		dir = FileSourceFactory.getDefaultFactory().createTempDirectory("account");
		file = dir.getChild("users.txt");
		try (OutputStream out = file.getOutputStream()) {
			out.write(USERS.getBytes(StandardCharsets.UTF_8));
		}
		registry = new FileUserRegistry();
		registry.initialize(file);
		service = new AccountService(registry, now::get);
	}

	@AfterEach
	public void tearDown() throws Exception {
		registry.close();
		for(FileSource f : dir.listFiles()) {
			f.delete();
		}
		dir.delete();
	}

	private String text() throws IOException {
		return new String(file.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
	}

	@Test
	public void anAliasIsAlwaysInTheUsersOwnDomain() throws Exception {
		assertEquals("info@b.test", service.addAlias("tony@b.test", "Info"));
		assertEquals("info2@b.test", service.addAlias("tony@b.test", "info2@B.test"));
		assertTrue(text().contains("alias.info@b.test=true"), text());
		assertFalse(text().contains("alias.info=") || text().contains("alias.info,"), "never the bare name, which would catch it in every domain");
		assertEquals(List.of("info2@b.test", "info@b.test"), service.account("tony@b.test").aliases);
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("tony@b.test", "info@c.test"), "another domain");
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("tony@b.test", "bad name"));
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("tony@b.test", ""));
		service.removeAlias("tony@b.test", "info");
		assertEquals(List.of("info2@b.test"), service.account("tony@b.test").aliases);
		service.removeAlias("tony@b.test", "nothing"); // nothing to remove: no error
	}

	@Test
	public void aNameInUseOrReservedIsRefused() throws Exception {
		service.addAlias("tony@b.test", "info");
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.addAlias("pat@b.test", "info"));
		assertTrue(e.getMessage().contains("in use"), e.getMessage());
		service.addAlias("tony@b.test", "info"); // again, by the same user: fine
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("pat@b.test", "tony"), "a user's name");
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("pat@b.test", "sales"), "a group's name");
		for(String r : new String[] { "postmaster", "Abuse", "root", "admin" }) {
			assertThrows(IllegalArgumentException.class, () -> service.addAlias("pat@b.test", r), r);
		}
		// at most MAX_ALIASES
		for(int i = 1; i <= AccountService.MAX_ALIASES; i++) {
			service.addAlias("pat@b.test", "p" + i);
		}
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("pat@b.test", "onetoomany"));
	}

	@Test
	public void aForwardToAUserOfTheRegistryAlsoWaitsForItsOwnerToConfirm() throws Exception {
		AccountService.ForwardResult r = service.addForward("tony@b.test", "pat@b.test");
		assertFalse(r.active);
		assertTrue(r.pendingId.matches("[0-9a-f]{32}"), r.pendingId);
		assertTrue(service.account("tony@b.test").forwards.isEmpty(), "not used yet");
		assertFalse(text().contains("forward=pat@b.test"), text());
		assertThrows(IllegalArgumentException.class, () -> service.addForward("tony@b.test", "pat@b.test"), "already waiting");
		assertTrue(service.confirm("tony@b.test", r.pendingId));
		assertEquals(List.of("pat@b.test"), service.account("tony@b.test").forwards);
		assertTrue(text().contains("forward=pat@b.test"), text());
		AccountService.ForwardResult again = service.addForward("tony@b.test", "pat@b.test"); // already used: nothing to confirm
		assertTrue(again.active);
		assertNull(again.pendingId);
		assertEquals(1, service.account("tony@b.test").forwards.size());
		service.removeForward("tony@b.test", "PAT@b.test");
		assertTrue(service.account("tony@b.test").forwards.isEmpty());
		assertFalse(text().contains("forward="), text());
	}

	@Test
	public void aForwardOutsideWaitsForItsOwnerToConfirm() throws Exception {
		AccountService.ForwardResult r = service.addForward("tony@b.test", "tony@home.example");
		assertFalse(r.active);
		assertTrue(r.pendingId.matches("[0-9a-f]{32}"), r.pendingId);
		AccountService.Account a = service.account("tony@b.test");
		assertTrue(a.forwards.isEmpty(), "not used yet");
		assertEquals(1, a.pending.size());
		assertEquals("tony@home.example", a.pending.get(0).address);
		assertThrows(IllegalArgumentException.class, () -> service.addForward("tony@b.test", "tony@home.example"), "already waiting");
		// the link: wrong id, wrong user, then the right one, once
		assertFalse(service.confirm("tony@b.test", "0123456789abcdef0123456789abcdef"));
		assertFalse(service.confirm("pat@b.test", r.pendingId));
		assertNull(service.find("tony@b.test", "not an id"));
		assertNotNull(service.find("tony@b.test", r.pendingId));
		assertTrue(service.confirm("tony@b.test", r.pendingId));
		assertEquals(List.of("tony@home.example"), service.account("tony@b.test").forwards);
		assertTrue(service.account("tony@b.test").pending.isEmpty());
		assertFalse(service.confirm("tony@b.test", r.pendingId), "the link works once");
	}

	@Test
	public void aWaitingForwardRunsOutOrIsCancelled() throws Exception {
		AccountService.ForwardResult r = service.addForward("tony@b.test", "a@home.example");
		now.addAndGet(AccountService.PENDING_MS + 1);
		assertNull(service.find("tony@b.test", r.pendingId), "the link has run out");
		assertFalse(service.confirm("tony@b.test", r.pendingId));
		assertTrue(service.account("tony@b.test").pending.isEmpty(), "and it is dropped from the user");
		assertFalse(text().contains("forward.pending."), text());
		AccountService.ForwardResult again = service.addForward("tony@b.test", "a@home.example");
		service.cancelPending("tony@b.test", again.pendingId);
		assertTrue(service.account("tony@b.test").pending.isEmpty());
		assertFalse(service.confirm("tony@b.test", again.pendingId));
	}

	@Test
	public void forwardsAreLimitedAndChecked() throws Exception {
		assertThrows(IllegalArgumentException.class, () -> service.addForward("tony@b.test", "tony@b.test"), "your own address");
		assertThrows(IllegalArgumentException.class, () -> service.addForward("tony@b.test", "TONY@B.TEST"), "your own address, in any case");
		for(String bad : new String[] { "", "nobody", "a b@x.example", "a@x.example;b@y.example", "a,b@x.example", "a@x.example\nBcc: z@y.example" }) {
			assertThrows(IllegalArgumentException.class, () -> service.addForward("tony@b.test", bad), bad);
		}
		for(int i = 1; i < AccountService.MAX_FORWARDS; i++) {
			service.addForward("tony@b.test", "a" + i + "@home.example");
		}
		service.addForward("tony@b.test", "pat@b.test"); // the fifth, waiting with the others
		assertThrows(IllegalArgumentException.class, () -> service.addForward("tony@b.test", "six@home.example"));
	}

	@Test
	public void onlyAnActiveUserChangesTheirAccountAndOnlyTheirOwn() throws Exception {
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("off@b.test", "x"), "turned off");
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("nobody@b.test", "x"), "not a user");
		assertThrows(IllegalArgumentException.class, () -> service.addAlias("sales", "x"), "a group");
		service.addAlias("tony@b.test", "info");
		assertTrue(text().contains("pat@b.test , pw , READ|WRITE\n"), "no one else's line changed: " + text());
		assertNull(service.find("sales", "0123456789abcdef0123456789abcdef"));
	}

	@Test
	public void aUserChangesTheirOwnPasswordAndOnlyWithAGoodOne() throws Exception {
		assertThrows(IllegalArgumentException.class, () -> service.changePassword("tony@b.test", "pw".toCharArray(), "short".toCharArray()));
		assertThrows(IllegalArgumentException.class, () -> service.changePassword("tony@b.test", "pw".toCharArray(), "has\ncontrol1".toCharArray()));
		assertThrows(IllegalArgumentException.class, () -> service.changePassword("tony@b.test", "longenough".toCharArray(), "longenough".toCharArray()));
		assertThrows(IllegalArgumentException.class, () -> service.changePassword("nobody@b.test", "pw".toCharArray(), "longenough".toCharArray()));
		service.changePassword("tony@b.test", "pw".toCharArray(), "a new password".toCharArray());
		assertNotNull(registry.authenticate(new us.bringardner.parley.iam.credential.PasswordCredential("tony@b.test", "a new password".toCharArray(),
				us.bringardner.parley.iam.Requester.withoutAddress("test"))));
		assertEquals(us.bringardner.parley.iam.AuthenticationResult.Status.AUTHENTICATED, registry.authenticate(new us.bringardner.parley.iam.credential.PasswordCredential(
				"tony@b.test", "a new password".toCharArray(), us.bringardner.parley.iam.Requester.withoutAddress("test"))).getStatus());
		assertFalse(registry.authenticate(new us.bringardner.parley.iam.credential.PasswordCredential("tony@b.test", "pw".toCharArray(),
				us.bringardner.parley.iam.Requester.withoutAddress("test"))).getStatus() == us.bringardner.parley.iam.AuthenticationResult.Status.AUTHENTICATED);
		// nobody else's password changes
		assertEquals(us.bringardner.parley.iam.AuthenticationResult.Status.AUTHENTICATED, registry.authenticate(new us.bringardner.parley.iam.credential.PasswordCredential(
				"pat@b.test", "pw".toCharArray(), us.bringardner.parley.iam.Requester.withoutAddress("test"))).getStatus());
	}

	@Test
	public void aSessionChecksTheCurrentPasswordAndStopsGuessing() {
		MailSession ms = new MailSession("tony@b.test", "pw".toCharArray(), null, null);
		assertFalse(ms.passwordIs("nope".toCharArray()));
		assertTrue(ms.passwordIs("pw".toCharArray()));
		ms.password("another one".toCharArray());
		assertTrue(ms.passwordIs("another one".toCharArray()));
		for(int i = 0; i < MailSession.MAX_WRONG; i++) {
			assertFalse(ms.passwordIs("wrong".toCharArray()));
		}
		assertFalse(ms.passwordIs("another one".toCharArray()), "after too many wrong tries even the right one is refused");
	}

	@Test
	public void aUserKeepsAnAllowAndDenyListOfTheirOwn() throws Exception {
		AccountService.Account a = service.account("tony@b.test");
		assertTrue(a.access.isEmpty());
		assertEquals(List.of("deny bulk.test", "junk 203.0.113.0/24"), a.domainAccess, "the domain's list is shown, not changed here");
		service.addAccess("tony@b.test", "DENY Spam.Example.org");
		service.addAccess("tony@b.test", "allow friend@example.net");
		service.addAccess("tony@b.test", "deny spam.example.org"); // there already
		assertEquals(List.of("deny spam.example.org", "allow friend@example.net"), service.account("tony@b.test").access);
		assertTrue(text().contains("accessList=deny spam.example.org;allow friend@example.net"), text());
		assertTrue(service.account("pat@b.test").access.isEmpty(), "only tony's");
		assertThrows(IllegalArgumentException.class, () -> service.addAccess("tony@b.test", "block x.test"));
		assertThrows(IllegalArgumentException.class, () -> service.addAccess("tony@b.test", "deny"));
		service.removeAccess("tony@b.test", "deny SPAM.example.org");
		assertEquals(List.of("allow friend@example.net"), service.account("tony@b.test").access);
		service.removeAccess("tony@b.test", "allow nothing.test"); // nothing to remove: no error
		service.removeAccess("tony@b.test", "allow friend@example.net");
		assertFalse(text().contains("tony@b.test , pw , READ|WRITE , accessList"), text());
		assertTrue(service.account("tony@b.test").access.isEmpty());
		// at most MAX_ENTRIES
		for(int i = 0; i < us.bringardner.parley.smtp.abuse.AccessList.MAX_ENTRIES; i++) {
			service.addAccess("pat@b.test", "deny d" + i + ".test");
		}
		assertThrows(IllegalArgumentException.class, () -> service.addAccess("pat@b.test", "deny one-more.test"));
	}
}
