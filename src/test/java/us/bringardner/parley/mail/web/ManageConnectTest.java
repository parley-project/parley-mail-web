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
import java.security.spec.ECGenParameterSpec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.parley.files.viewer.web.HostKeyOffer;
import us.bringardner.parley.files.viewer.web.UntrustedHostKeyException;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.fileproxy.FileProxyFactory;
import us.bringardner.parley.files.viewer.web.FileConnection;
import us.bringardner.parley.ssh.SshFiles;
import us.bringardner.parley.ssh.keys.SshKeyWriter;
import us.bringardner.parley.ssh.algorithms.SshPublicKeys;
import us.bringardner.parley.ssh.server.AuthorizedKeysAuthenticator;
import us.bringardner.parley.ssh.server.HostKeyProviders;
import us.bringardner.parley.ssh.sftp.server.SftpSubsystemFactory;
import us.bringardner.parley.ssh.server.SshServer;

/** The rules of Connect in Manage files: which servers, and how an ssh server's key becomes trusted. */
class ManageConnectTest {

	@TempDir
	File temp;

	/** a server whose key the test says (no network) */
	private static class Server extends ManageConnect {
		PublicKey key;

		Server(File knownHosts) throws IOException {
			super(FileSource.of(knownHosts), false);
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
		ManageConnect c = new ManageConnect(FileSource.of(new File(temp, "known_hosts")), false);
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
			ManageConnect c = new ManageConnect(FileSource.of(known), true);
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

	/** an ssh server on this machine with sftp: user "u" logs in with a password or with the key in authorized_keys */
	private SshServer sftpServer(String password, KeyPair authorized, File folder) throws Exception {
		File keys = new File(temp, "authorized_keys");
		Files.write(keys.toPath(), (SshPublicKeys.toOpenSsh(authorized.getPublic()) + "\n").getBytes(StandardCharsets.UTF_8));
		SshServer server = new SshServer(0);
		server.setHostKeyProvider(HostKeyProviders.ephemeral());
		server.setUserRegistry(new ConnectTestUsers(password, "u"));
		server.setPublicKeyAuthenticator(AuthorizedKeysAuthenticator.forFile(SshFiles.local(keys.getPath())));
		server.addSubsystem(new SftpSubsystemFactory(env -> new FileProxyFactory().createFileSource(folder.getCanonicalPath())));
		server.setLoginFailureDelay(0);
		server.startAndWait(5000);
		return server;
	}

	private static KeyPair newEcKey() throws Exception {
		KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
		g.initialize(new ECGenParameterSpec("secp256r1"));
		return g.generateKeyPair();
	}

	private String keyFileText(KeyPair pair) throws Exception {
		File f = new File(temp, "key" + System.nanoTime());
		SshKeyWriter.write(pair, SshFiles.local(f.getPath()), "u", true);
		return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
	}

	/** the names in the top folder of a connection, which is closed */
	private static String namesIn(FileConnection c) throws IOException {
		try {
			StringBuilder b = new StringBuilder();
			for(FileSource f : c.getRoot().listFiles()) {
				b.append(f.getName()).append(' ');
			}
			return b.toString();
		} finally {
			c.close();
		}
	}

	@Test
	void aPrivateKeyLogsIn() throws Exception {
		File folder = new File(temp, "served");
		assertTrue(folder.mkdirs());
		Files.write(new File(folder, "hello.txt").toPath(), "hi".getBytes(StandardCharsets.UTF_8));
		KeyPair mine = newEcKey();
		SshServer server = sftpServer("pw", mine, folder);
		try {
			ManageConnect c = new ManageConnect(FileSource.of(new File(temp, "known_hosts")), true);
			int port = server.getLocalPort();
			c.trustHostKey("sftp", "127.0.0.1", port, c.fetchHostKey("sftp", "127.0.0.1", port).getFingerprint());
			assertTrue(c.offersKeys("sftp"));
			assertFalse(c.offersKeys("ftp"));

			byte[] key = keyFileText(mine).getBytes(StandardCharsets.UTF_8);
			assertTrue(namesIn(c.connect("sftp", "127.0.0.1", port, "u", null, key, null)).contains("hello.txt"));

			// somebody else's key is refused, and the reason does not carry the key
			String other = keyFileText(newEcKey());
			IOException e = assertThrows(IOException.class, () -> c.connect("sftp", "127.0.0.1", port, "u", null, other.getBytes(StandardCharsets.UTF_8), null));
			assertFalse(e instanceof UntrustedHostKeyException, String.valueOf(e));
			String body = other.split("\n")[1];
			assertFalse(String.valueOf(e).contains(body), "the key is not in the message");
			for(Throwable t : e.getSuppressed()) {
				assertFalse(String.valueOf(t).contains(body), "nor in what was suppressed");
			}
		} finally {
			server.stop();
		}
	}

	@Test
	void aPasswordThatStartsWithAtIsAPasswordNotAReferenceToASecretOfThisServer() throws Exception {
		File folder = new File(temp, "served");
		assertTrue(folder.mkdirs());
		Files.write(new File(folder, "hello.txt").toPath(), "hi".getBytes(StandardCharsets.UTF_8));
		String password = "@file:" + new File(temp, "secret.txt").getPath();
		Files.write(new File(temp, "secret.txt").toPath(), "not-the-password".getBytes(StandardCharsets.UTF_8));
		SshServer server = sftpServer(password, newEcKey(), folder);
		try {
			ManageConnect c = new ManageConnect(FileSource.of(new File(temp, "known_hosts")), true);
			int port = server.getLocalPort();
			c.trustHostKey("sftp", "127.0.0.1", port, c.fetchHostKey("sftp", "127.0.0.1", port).getFingerprint());
			// (the server's password is the text, as typed: the file is not read)
			assertTrue(namesIn(c.connect("sftp", "127.0.0.1", port, "u", password.toCharArray(), null)).contains("hello.txt"));
		} finally {
			server.stop();
		}
	}

	@Test
	void onlyTheTextOfAKeyIsTakenAsAKey() throws Exception {
		ManageConnect c = new ManageConnect(FileSource.of(new File(temp, "known_hosts")), true);
		String[] notKeys = { "@file:/etc/parley/mail-db.password", "hello", "", "  @keychain:x\n-----BEGIN OPENSSH PRIVATE KEY-----" };
		for(String text : notKeys) {
			IOException e = assertThrows(IOException.class, () -> c.connect("sftp", "203.0.113.5", 0, "u", null, text.getBytes(StandardCharsets.UTF_8), null), text);
			assertTrue(e.getMessage().contains("not a private key"), e.getMessage());
		}
		String encrypted = "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,00112233445566778899AABBCCDDEEFF\n\nAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\n-----END RSA PRIVATE KEY-----\n";
		IOException e = assertThrows(IOException.class, () -> c.connect("sftp", "203.0.113.5", 0, "u", null, encrypted.getBytes(StandardCharsets.UTF_8), null));
		assertTrue(e.getMessage().contains("passphrase"), e.getMessage());
		// (nothing was sent anywhere: the checks come first, so no server was needed)
		IOException ftp = assertThrows(IOException.class, () -> c.connect("ftp", "203.0.113.5", 0, "u", null, "-----BEGIN X PRIVATE KEY-----".getBytes(StandardCharsets.UTF_8), null));
		assertTrue(ftp.getMessage().contains("no keys"), ftp.getMessage());
	}
}
