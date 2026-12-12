package us.bringardner.parley.mail.web;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import us.bringardner.parley.core.BaseObject;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.mail.web.Endpoint.Security;
import us.bringardner.parley.net.server.ServerMain;

/**
 * The settings of the web mail. They are read the way the mail suite's servers, its admin and fsh-web read
 * theirs: a setting is the environment variable (the name in upper case, dots as underscores), else the system
 * property, else the settings files ({@code parley-mail.properties}, then {@code parley-mail-web.properties}
 * in the suite's settings folder, a later file wins). The web mail and the suite share the users file
 * ({@value #USERS}): one list of users.
 * <ul>
 * <li>{@value #USERS}: the suite's users file (a path or a {@code filesource:} URL); needed</li>
 * <li>{@value #IMAP_HOST}, {@value #IMAP_PORT}, {@value #IMAP_SECURITY}: the IMAP server, in place of DNS</li>
 * <li>{@value #SMTP_HOST}, {@value #SMTP_PORT}, {@value #SMTP_SECURITY}: the submission server, in place of DNS</li>
 * <li>{@value #TRUST_ALL}: accept any server certificate (never in production; default false)</li>
 * <li>{@value #MAX_ATTACHMENT_MB}: the most in attachments of one message, in MB (default 25)</li>
 * <li>{@value #PAGE_SIZE}: messages in a page of a folder (default 50)</li>
 * <li>{@value #TIMEOUT_MS}: the connect and read timeout of the servers, in ms (default 30000)</li>
 * </ul>
 *
 * @author Tony Bringardner
 */
public final class WebSettings {

	public static final String SETTINGS_PARAM = "parley.mail.web.settings";
	/** the prefix of this application's own settings, the one its user registry is initialized with */
	public static final String PREFIX = "parley.mail.web";
	/** the class of the suite's user registry */
	public static final String REGISTRY = "parley.iam.registry";
	/** the users file of a file registry */
	public static final String REGISTRY_FILE = "parley.iam.registry.file";
	public static final String IMAP_HOST = "parley.mail.web.imap.host";
	public static final String IMAP_PORT = "parley.mail.web.imap.port";
	public static final String IMAP_SECURITY = "parley.mail.web.imap.security";
	public static final String SMTP_HOST = "parley.mail.web.smtp.host";
	public static final String SMTP_PORT = "parley.mail.web.smtp.port";
	public static final String SMTP_SECURITY = "parley.mail.web.smtp.security";
	public static final String TRUST_ALL = "parley.mail.web.trustAllCertificates";
	public static final String MAX_ATTACHMENT_MB = "parley.mail.web.maxAttachmentMb";
	public static final String PAGE_SIZE = "parley.mail.web.pageSize";
	public static final String TIMEOUT_MS = "parley.mail.web.timeoutMs";
	public static final String SUITE_FILE = "parley-mail.properties";
	public static final String WEB_FILE = "parley-mail-web.properties";

	private final Properties file;

	/** a copy of what the settings files say (not the environment or system properties) */
	public Properties properties() {
		Properties copy = new Properties();
		copy.putAll(file);
		return copy;
	}

	/** settings with no file: the environment and the system properties only (tests) */
	public WebSettings() {
		this(new Properties());
	}

	public WebSettings(Properties file) {
		this.file = file;
	}

	/**
	 * Reads the settings files NAMES lists (comma separated, a later one wins; each must be there), or, when
	 * NAMES is empty, the suite's two files in its settings folder (the ones that are there).
	 */
	public static WebSettings read(String names) throws IOException {
		Properties p = new Properties();
		if( names != null && !names.trim().isEmpty() ) {
			for(String n : names.split(",")) {
				if( !n.trim().isEmpty() ) {
					FileSource f = fileOf(n);
					if( !f.isFile() ) {
						throw new IOException("The settings file " + FileSourceFactory.safe(n.trim()) + " isn't there");
					}
					load(p, f);
				}
			}
		} else {
			FileSource dir = ServerMain.confDir();
			if( dir != null && dir.isDirectory() ) {
				for(String n : List.of(SUITE_FILE, WEB_FILE)) {
					FileSource f = dir.getChild(n);
					if( f.isFile() ) {
						load(p, f);
					}
				}
			}
		}
		return new WebSettings(p);
	}

	private static void load(Properties p, FileSource f) throws IOException {
		try (Reader r = new InputStreamReader(f.getInputStream(), StandardCharsets.UTF_8)) {
			p.load(r);
		}
	}

	/** a setting, or null: the environment variable, then the system property, then the files */
	public String get(String key) {
		String env = BaseObject.environmentName(key);
		String v = env == null ? null : System.getenv(env);
		if( v == null ) {
			v = System.getProperty(key);
		}
		if( v == null ) {
			v = file.getProperty(key);
		}
		return v == null || v.trim().isEmpty() ? null : v.trim();
	}

	public String get(String key, String dflt) {
		String v = get(key);
		return v == null ? dflt : v;
	}

	public int getInt(String key, int dflt) {
		String v = get(key);
		if( v == null ) {
			return dflt;
		}
		try {
			return Integer.parseInt(v);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("The setting " + key + " is not a number: " + v);
		}
	}

	public boolean getBoolean(String key, boolean dflt) {
		String v = get(key);
		return v == null ? dflt : Boolean.parseBoolean(v);
	}

	/** the IMAP server the settings name, or null (find it with DNS) */
	public Endpoint imap() {
		return endpoint(IMAP_HOST, IMAP_PORT, IMAP_SECURITY, Security.TLS, 993);
	}

	/** the submission server the settings name, or null (find it with DNS) */
	public Endpoint submission() {
		return endpoint(SMTP_HOST, SMTP_PORT, SMTP_SECURITY, Security.STARTTLS, 587);
	}

	private Endpoint endpoint(String hostKey, String portKey, String securityKey, Security dflt, int dfltPort) {
		String host = get(hostKey);
		if( host == null ) {
			return null;
		}
		return new Endpoint(host, getInt(portKey, dfltPort), Security.parse(get(securityKey), dflt));
	}

	public boolean trustAll() {
		return getBoolean(TRUST_ALL, false);
	}

	public long maxAttachmentBytes() {
		return Math.max(0, getInt(MAX_ATTACHMENT_MB, 25)) * 1024L * 1024L;
	}

	public int pageSize() {
		return Math.max(1, Math.min(500, getInt(PAGE_SIZE, 50)));
	}

	public int timeoutMs() {
		return Math.max(1000, getInt(TIMEOUT_MS, 30000));
	}

	private static boolean isUrl(String text) {
		return text.regionMatches(true, 0, "filesource:", 0, 11);
	}

	/** a file a setting names: a {@code filesource:} URL (given its handler here: Tomcat's class loader can't find it) or a path */
	static FileSource fileOf(String text) throws IOException {
		String v = text.trim();
		if( !isUrl(v) ) {
			return FileSource.of(v);
		}
		try {
			return FileSourceFactory.getFileSource(new URL(null, v, new us.bringardner.parley.files.filesource.Handler()));
		} catch (IOException | RuntimeException e) {
			// (a URL's query holds the connection's secrets: never in a message)
			String why = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
			IOException clean = new IOException(why.replace(v, FileSourceFactory.safe(v)));
			clean.setStackTrace(e.getStackTrace());
			throw clean;
		}
	}
}
