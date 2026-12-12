package us.bringardner.parley.mail.web;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;

/**
 * What a logged-in session holds: the user, the user's password (the mail servers need it for each connection;
 * it is wiped when the session ends), the servers found at login and the attachments the user has uploaded for a
 * message not yet sent. It is only ever in the {@code HttpSession}.
 *
 * @author Tony Bringardner
 */
final class MailSession implements HttpSessionBindingListener {

	/** a file the user uploaded for a message */
	static final class Upload {
		final String id;
		final String name;
		final String type;
		final byte[] data;

		Upload(String id, String name, String type, byte[] data) {
			this.id = id;
			this.name = name;
			this.type = type;
			this.data = data;
		}
	}

	private final String user;
	private char[] password;
	private final Endpoint imap;
	private final Endpoint submission;
	private final Map<String, Upload> uploads = new LinkedHashMap<>();
	private long uploaded;
	private int nextUpload = 1;

	MailSession(String user, char[] password, Endpoint imap, Endpoint submission) {
		this.user = user;
		this.password = password;
		this.imap = imap;
		this.submission = submission;
	}

	String user() {
		return user;
	}

	/** a copy: the caller wipes it */
	synchronized char[] password() {
		return password == null ? new char[0] : password.clone();
	}

	/** the user changed the password: the mail servers get the new one from now on */
	synchronized void password(char[] replacement) {
		if( password != null ) {
			Arrays.fill(password, '\0');
		}
		password = replacement.clone();
		wrongPasswords = 0;
	}

	/** the user's folder in the FTP area when the user may manage files (an administrator with one), else null */
	private volatile String filesRoot;

	String filesRoot() {
		return filesRoot;
	}

	void filesRoot(String userRoot) {
		this.filesRoot = userRoot;
	}

	private int wrongPasswords;

	/**
	 * @return true when the password is the one this session logged in with; after {@value #MAX_WRONG} wrong tries
	 *         in one session it is false for every try, so a stolen session cannot guess the password
	 */
	synchronized boolean passwordIs(char[] given) {
		if( password == null || wrongPasswords >= MAX_WRONG ) {
			return false;
		}
		byte[] a = new String(password).getBytes(java.nio.charset.StandardCharsets.UTF_8);
		byte[] b = new String(given).getBytes(java.nio.charset.StandardCharsets.UTF_8);
		boolean same = java.security.MessageDigest.isEqual(a, b);
		Arrays.fill(a, (byte) 0);
		Arrays.fill(b, (byte) 0);
		if( !same ) {
			wrongPasswords++;
		}
		return same;
	}

	static final int MAX_WRONG = 5;

	Endpoint imap() {
		return imap;
	}

	Endpoint submission() {
		return submission;
	}

	/** the part of the user's name after the last @, or "" */
	String domain() {
		int at = user.lastIndexOf('@');
		return at < 0 ? "" : user.substring(at + 1);
	}

	/** @return the new upload, or null when it would take the session's uploads over LIMIT bytes */
	synchronized Upload addUpload(String name, String type, byte[] data, long limit) {
		if( uploaded + data.length > limit ) {
			return null;
		}
		Upload u = new Upload("u" + nextUpload++, name, type, data);
		uploads.put(u.id, u);
		uploaded += data.length;
		return u;
	}

	synchronized Upload upload(String id) {
		return uploads.get(id);
	}

	synchronized boolean removeUpload(String id) {
		Upload u = uploads.remove(id);
		if( u != null ) {
			uploaded -= u.data.length;
		}
		return u != null;
	}

	synchronized void clearUploads() {
		uploads.clear();
		uploaded = 0;
	}

	@Override
	public void valueBound(HttpSessionBindingEvent event) {
		// nothing to do
	}

	@Override
	public synchronized void valueUnbound(HttpSessionBindingEvent event) {
		if( password != null ) {
			Arrays.fill(password, '\0');
			password = null;
		}
		clearUploads();
	}
}
