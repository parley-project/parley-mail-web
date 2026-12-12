package us.bringardner.parley.mail.web;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.credentials.CredentialRef;
import us.bringardner.parley.files.viewer.web.ConnectPolicy;
import us.bringardner.parley.files.viewer.web.FileConnection;
import us.bringardner.parley.files.viewer.web.HostKeyOffer;
import us.bringardner.parley.files.viewer.web.UntrustedHostKeyException;
import us.bringardner.parley.ssh.algorithms.SshPublicKeys;
import us.bringardner.parley.ssh.client.IHostKeyVerifier;
import us.bringardner.parley.ssh.client.KnownHosts;
import us.bringardner.parley.ssh.client.SshClient;
import us.bringardner.parley.ssh.keys.SshKeyLoader;

/**
 * Connect in Manage files: the administrator of the primary domain may open an ftp or sftp server from the web
 * server, as fsh's {@code connect} does. The rules are the host's, and they are these:
 * <ul>
 * <li>the protocols are ftp and sftp;</li>
 * <li>any host, except an address that only means this machine or the network around it (loopback, this host, a
 * link-local address such as the cloud's metadata address 169.254.169.254, a multicast address);</li>
 * <li>an sftp server's key must be in the suite's known_hosts file ({@value #KNOWN_HOSTS}, default
 * {@value #DEFAULT_KNOWN_HOSTS}); an unknown server shows its fingerprint and the user may trust it, as fsh's
 * {@code trust-host} does; a key that differs from the trusted one is never replaced;</li>
 * <li>an sftp login is a password, or a private key the user gives (the text of a key file, kept in memory for the
 * connection only): a key without a passphrase, and never a key file of this server.</li>
 * </ul>
 *
 * @author Tony Bringardner
 */
class ManageConnect implements ConnectPolicy {

	/** the settings name of the known_hosts file of the servers this web app may connect to */
	static final String KNOWN_HOSTS = "parley.mail.web.knownHosts";
	static final String DEFAULT_KNOWN_HOSTS = "/etc/parley/known_hosts";

	private final File knownHosts;
	private final boolean allowLocal;

	/**
	 * @param knownHosts the file of trusted ssh server keys (made when the first key is trusted)
	 * @param allowLocal true only in tests: a server on this machine
	 */
	ManageConnect(File knownHosts, boolean allowLocal) {
		this.knownHosts = knownHosts;
		this.allowLocal = allowLocal;
	}

	@Override
	public List<String> getSchemes() {
		return List.of("ftp", "sftp");
	}

	@Override
	public boolean offersKeys(String scheme) {
		return scheme.equals("sftp");
	}

	@Override
	public FileConnection connect(String scheme, String host, int port, String user, char[] password, String path) throws IOException {
		return connect(scheme, host, port, user, password, null, path);
	}

	@Override
	public FileConnection connect(String scheme, String host, int port, String user, char[] password, byte[] privateKey, String path) throws IOException {
		checkHost(host);
		if( privateKey != null ) {
			checkKey(scheme, privateKey);
		}
		FileSourceFactory factory = FileSourceFactory.getFileSourceFactory(scheme);
		if( factory == null ) {
			throw new IOException("There is no " + scheme + " support in this server");
		}
		Properties props = factory.getConnectProperties();
		props.setProperty("host", host);
		if( port > 0 ) {
			props.setProperty("port", Integer.toString(port));
		}
		if( user != null && !user.isEmpty() ) {
			props.setProperty("user", user);
		}
		boolean ssh = scheme.equals("sftp");
		if( password != null ) {
			// (an sftp password that starts with @ would be read as a reference to a secret of this server, and
			// the server read for it would be sent the secret: it is a password, as typed)
			props.setProperty("password", ssh ? CredentialRef.escape(new String(password)) : new String(password));
		}
		if( ssh ) {
			props.setProperty("implementation", "parley");
			props.setProperty("strictHostKeyChecking", "yes");
			if( privateKey != null ) {
				props.setProperty("auth", "Private Key");
				props.setProperty("privateKey", new String(privateKey, StandardCharsets.UTF_8));
			} else if( password != null ) {
				props.setProperty("auth", "Password");
			}
			// (the setting is the file itself: it can be in any file system)
			props.put("knownHosts", FileSource.of(knownHosts));
		}
		boolean connected;
		try {
			connected = factory.connect(props);
		} catch (IOException e) {
			if( ssh ) {
				untrusted(host, port, e);
			}
			throw e;
		}
		if( !connected ) {
			if( ssh ) {
				untrusted(host, port, null);
			}
			throw new IOException("Could not connect to " + host);
		}
		try {
			FileSource[] roots = factory.listRoots();
			if( roots == null || roots.length != 1 ) {
				throw new IOException(host + " has " + (roots == null ? 0 : roots.length) + " roots: it can't be shown");
			}
			FileSource top = roots[0];
			if( path != null && !path.trim().isEmpty() ) {
				FileSource start = factory.createFileSource(path.trim());
				if( start == null || !start.isDirectory() ) {
					throw new IOException(path.trim() + " is not a folder of " + host);
				}
				top = start;
			}
			return new FileConnection(top, () -> {
				try {
					factory.disConnect();
				} catch (IOException e) {
					// (the connection is gone either way)
				}
			});
		} catch (IOException | RuntimeException e) {
			try {
				factory.disConnect();
			} catch (IOException x) {
				// (what failed first is what matters)
			}
			throw e;
		}
	}

	/**
	 * A private key is the text of a key file, as the user chose it. The sftp engine would read a text that starts
	 * with @ as a reference to a secret of this server, so only a text that starts as a key file does is taken;
	 * and a key with a passphrase can't be used (there is no passphrase to give).
	 */
	private static void checkKey(String scheme, byte[] privateKey) throws IOException {
		if( !scheme.equals("sftp") ) {
			throw new IOException("A " + scheme + " server has no keys to log in with");
		}
		String text = new String(privateKey, StandardCharsets.UTF_8);
		if( !text.trim().startsWith("-----BEGIN ") ) {
			throw new IOException("That is not a private key (a text file that starts with -----BEGIN ... PRIVATE KEY-----)");
		}
		boolean encrypted;
		try {
			encrypted = SshKeyLoader.isEncrypted(text);
		} catch (IOException | RuntimeException e) {
			throw new IOException("That is not a private key this server can read");
		}
		if( encrypted ) {
			throw new IOException("That key has a passphrase: a key without one is needed here");
		}
	}

	/** a connection that failed: when the server's key is not a trusted one, that is why, and the user may be asked */
	private void untrusted(String host, int port, IOException cause) throws IOException {
		HostKeyOffer offer;
		try {
			offer = fetchHostKey("sftp", host, port);
		} catch (IOException | RuntimeException e) {
			return;
		}
		if( offer != null && offer.getState() != HostKeyOffer.State.TRUSTED ) {
			UntrustedHostKeyException e = new UntrustedHostKeyException(offer.getState() == HostKeyOffer.State.CHANGED
					? "The key of " + host + " is not the one trusted before"
					: "The key of " + host + " is not trusted yet");
			if( cause != null ) {
				e.addSuppressed(cause);
			}
			throw e;
		}
	}

	@Override
	public HostKeyOffer fetchHostKey(String scheme, String host, int port) throws IOException {
		if( !scheme.equals("sftp") ) {
			return null;
		}
		checkHost(host);
		int p = port > 0 ? port : 22;
		PublicKey key = keyOf(host, p);
		KnownHosts hosts = new KnownHosts(FileSource.of(knownHosts));
		String fingerprint = SshPublicKeys.fingerprint(key);
		String type = SshPublicKeys.toOpenSsh(key).split(" ")[0];
		HostKeyOffer.State state;
		switch( hosts.check(host, p, key) ) {
		case TRUSTED:
			state = HostKeyOffer.State.TRUSTED;
			break;
		case CHANGED:
		case REVOKED:
			state = HostKeyOffer.State.CHANGED;
			break;
		default:
			state = HostKeyOffer.State.UNKNOWN;
			break;
		}
		return new HostKeyOffer(host, p, type, fingerprint, state);
	}

	@Override
	public synchronized void trustHostKey(String scheme, String host, int port, String fingerprint) throws IOException {
		if( !scheme.equals("sftp") ) {
			throw new IOException("A " + scheme + " server has no key to trust");
		}
		checkHost(host);
		int p = port > 0 ? port : 22;
		PublicKey key = keyOf(host, p);
		if( !SshPublicKeys.fingerprint(key).equals(fingerprint) ) {
			throw new IOException("The key of " + host + " is not the one you were shown: nothing was trusted");
		}
		KnownHosts hosts = new KnownHosts(FileSource.of(knownHosts));
		switch( hosts.check(host, p, key) ) {
		case TRUSTED:
			return;
		case CHANGED:
		case REVOKED:
			throw new IOException("The key of " + host + " is not the one trusted before: it is not replaced here");
		default:
			break;
		}
		hosts.setHashNewHosts(false);
		hosts.add(host, p, key);
	}

	/**
	 * The key an ssh server offers. The client takes it and refuses it, so nothing but the start of the handshake
	 * is sent to the server (what fsh's trust-host does).
	 */
	protected PublicKey keyOf(String host, int port) throws IOException {
		PublicKey[] seen = new PublicKey[1];
		SshClient client = new SshClient();
		try {
			client.setConnectTimeout(15000);
			client.setHostKeyVerifier(new IHostKeyVerifier() {
				@Override
				public boolean verify(String h, int p, PublicKey key) {
					seen[0] = key;
					return false;
				}
			});
			try {
				client.connectAndWait(host, port).close();
			} catch (IOException | RuntimeException e) {
				if( seen[0] == null ) {
					throw new IOException("Can't reach " + host + ":" + port + ": " + e.getMessage());
				}
				// (refusing the key ends the connection: that is expected)
			}
		} finally {
			client.close();
		}
		if( seen[0] == null ) {
			throw new IOException(host + ":" + port + " didn't offer a host key");
		}
		return seen[0];
	}

	/** refuses a server that is this machine or the network next to it: every address the name has must be a usual one */
	void checkHost(String host) throws IOException {
		String name = host.trim().toLowerCase(Locale.ROOT);
		if( name.isEmpty() || name.indexOf('/') >= 0 || name.indexOf('@') >= 0 || name.indexOf(' ') >= 0 ) {
			throw new IOException("Not a server name: " + host);
		}
		InetAddress[] all;
		try {
			all = InetAddress.getAllByName(name);
		} catch (UnknownHostException e) {
			throw new IOException("There is no server " + host);
		}
		if( allowLocal ) {
			return;
		}
		for(InetAddress a : all) {
			if( a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress() ) {
				throw new IOException(host + " is an address of this machine or of the network next to it: it can't be used here");
			}
		}
	}
}
