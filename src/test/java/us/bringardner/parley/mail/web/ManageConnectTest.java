package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.parley.files.viewer.web.HostKeyOffer;
import us.bringardner.parley.files.viewer.web.UntrustedHostKeyException;
import us.bringardner.parley.ssh.server.HostKeyProviders;
import us.bringardner.parley.ssh.server.SshServer;

/** The rules of Connect in Manage files: which servers, and how an ssh server's key becomes trusted. */
class ManageConnectTest {

	@TempDir
	File temp;

	/** a server whose key the test says (no network) */
	private static class Server extends ManageConnect {
		PublicKey key;

		Server(File knownHosts) {
			super(knownHosts, false);
		}

		@Override
		protected PublicKey keyOf(String host, int port) {
			return key;
		}
	}

	private static PublicKey newKey() throws Exception {
		KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
		g.initialize(2048);
		KeyPair p = g.generateKeyPair();
		return p.getPublic();
	}

	@Test
	void aServerThatIsThisMachineOrNextToItIsRefused() {
		ManageConnect c = new ManageConnect(new File(temp, "known_hosts"), false);
		for(String host : new String[] { "127.0.0.1", "localhost", "::1", "169.254.169.254", "0.0.0.0", "224.0.0.1", "", "a b", "x/y", "u@host" }) {
			assertThrows(IOException.class, () -> c.checkHost(host), host);
		}
		// (an address anyone may reach, and the private networks, are the host's own affair: they are allowed)
		for(String host : new String[] { "203.0.113.5", "172.31.5.219", "10.1.2.3" }) {
			try {
				c.checkHost(host);
			} catch (IOException e) {
				throw new AssertionError(host + ": " + e.getMessage(), e);
			}
		}
	}

	@Test
	void anUnknownKeyIsTrustedOnlyWhenTheFingerprintIsTheOneShown() throws Exception {
		File known = new File(temp, "known_hosts");
		Server s = new Server(known);
		s.key = newKey();
		HostKeyOffer offer = s.fetchHostKey("sftp", "203.0.113.5", 0);
		assertEquals(HostKeyOffer.State.UNKNOWN, offer.getState());
		assertEquals(22, offer.getPort());
		assertTrue(offer.getFingerprint().startsWith("SHA256:"), offer.getFingerprint());
		assertEquals("ssh-rsa", offer.getType());
		assertFalse(known.exists() && known.length() > 0, "looking at a key trusts nothing");

		assertThrows(IOException.class, () -> s.trustHostKey("sftp", "203.0.113.5", 0, "SHA256:notthekey"));
		assertFalse(known.exists() && known.length() > 0);

		s.trustHostKey("sftp", "203.0.113.5", 0, offer.getFingerprint());
		assertTrue(new String(Files.readAllBytes(known.toPath()), StandardCharsets.UTF_8).contains("203.0.113.5"));
		assertEquals(HostKeyOffer.State.TRUSTED, s.fetchHostKey("sftp", "203.0.113.5", 0).getState());
		// (trusting it again changes nothing)
		long size = known.length();
		s.trustHostKey("sftp", "203.0.113.5", 0, offer.getFingerprint());
		assertEquals(size, known.length());
	}

	@Test
	void aKeyThatChangedIsNeverReplaced() throws Exception {
		File known = new File(temp, "known_hosts");
		Server s = new Server(known);
		s.key = newKey();
		s.trustHostKey("sftp", "203.0.113.5", 2222, us.bringardner.parley.ssh.algorithms.SshPublicKeys.fingerprint(s.key));
		byte[] before = Files.readAllBytes(known.toPath());

		s.key = newKey();
		HostKeyOffer offer = s.fetchHostKey("sftp", "203.0.113.5", 2222);
		assertEquals(HostKeyOffer.State.CHANGED, offer.getState());
		assertEquals(2222, offer.getPort());
		IOException e = assertThrows(IOException.class, () -> s.trustHostKey("sftp", "203.0.113.5", 2222, offer.getFingerprint()));
		assertTrue(e.getMessage().contains("not replaced"), e.getMessage());
		assertEquals(new String(before, StandardCharsets.UTF_8), new String(Files.readAllBytes(known.toPath()), StandardCharsets.UTF_8));
	}

	@Test
	void onlySftpHasKeys() throws Exception {
		Server s = new Server(new File(temp, "known_hosts"));
		s.key = newKey();
		assertNull(s.fetchHostKey("ftp", "203.0.113.5", 0));
		assertThrows(IOException.class, () -> s.trustHostKey("ftp", "203.0.113.5", 0, "SHA256:x"));
	}

	@Test
	void aRealSshServerIsTrustedByItsFingerprintThenTheConnectionGetsPastTheKey() throws Exception {
		SshServer server = new SshServer(0);
		server.setHostKeyProvider(HostKeyProviders.ephemeral());
		server.setLoginFailureDelay(0);
		server.startAndWait(5000);
		try {
			File known = new File(temp, "known_hosts");
			// (the server is on this machine: only a test may use it)
			ManageConnect c = new ManageConnect(known, true);
			int port = server.getLocalPort();
			HostKeyOffer offer = c.fetchHostKey("sftp", "127.0.0.1", port);
			assertEquals(HostKeyOffer.State.UNKNOWN, offer.getState());
			assertEquals(port, offer.getPort());
			assertTrue(offer.getFingerprint().startsWith("SHA256:"));

			// an unknown server: the user is asked, whatever else is wrong
			IOException e = assertThrows(IOException.class, () -> c.connect("sftp", "127.0.0.1", port, "u", "p".toCharArray(), null));
			assertTrue(e instanceof UntrustedHostKeyException, String.valueOf(e));

			c.trustHostKey("sftp", "127.0.0.1", port, offer.getFingerprint());
			assertEquals(HostKeyOffer.State.TRUSTED, c.fetchHostKey("sftp", "127.0.0.1", port).getState());
			// the key is trusted now: what fails is the login (no such user), not the key
			IOException login = assertThrows(IOException.class, () -> c.connect("sftp", "127.0.0.1", port, "nobody", "wrong".toCharArray(), null));
			assertFalse(login instanceof UntrustedHostKeyException, String.valueOf(login));
		} finally {
			server.stop();
		}
	}
}
