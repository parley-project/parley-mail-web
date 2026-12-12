package us.bringardner.parley.mail.web;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import us.bringardner.parley.imap.client.ImapException;
import us.bringardner.parley.iam.AuthenticationResult;
import us.bringardner.parley.iam.Requester;
import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.iam.credential.PasswordCredential;
import us.bringardner.parley.json.ParleyJson;

/**
 * Login, logout and who is logged in:
 * <ul>
 * <li>GET /api/session: {"loggedIn":false} or {"loggedIn":true,"user":"..","csrf":".."}</li>
 * <li>POST /api/login (form fields name and password, header X-Mail-Web): only a user of the suite's user
 * registry logs in (an unknown user is refused by the registry, with no DNS lookup); the mail servers of the
 * user's domain are then found and the user's login to the IMAP server is checked</li>
 * <li>POST /api/logout (header X-Mail-Csrf): ends the login</li>
 * </ul>
 * A client that fails to log in five times is locked out for a minute, a failure is answered slowly and the
 * same way for every cause, and the session id is new at login.
 *
 * @author Tony Bringardner
 */
public class AuthServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;

	static final String SESSION = "mail.session";
	static final String CSRF = "mail.csrf";
	static final String SERVER_NAME = "parley-mail-web";
	static final String LOGIN_HEADER = "X-Mail-Web";
	static final String CSRF_HEADER = "X-Mail-Csrf";

	private static final int MAX_FAILURES = 5;
	private static final long LOCK_MS = 60_000;
	private static final long FAILURE_DELAY_MS = 400;

	private static final SecureRandom RANDOM = new SecureRandom();

	private static final class Failures {
		int count;
		long until;
	}

	private final transient ConcurrentHashMap<String, Failures> failures = new ConcurrentHashMap<>();

	@Override
	protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		if( !"/api/session".equals(path(req)) ) {
			resp.sendError(404);
			return;
		}
		HttpSession session = req.getSession(false);
		Object ms = session == null ? null : session.getAttribute(SESSION);
		if( ms == null ) {
			json(resp, 200, "{\"loggedIn\":false}");
		} else {
			json(resp, 200, loggedIn((MailSession) ms, (String) session.getAttribute(CSRF)));
		}
	}

	@Override
	protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String path = path(req);
		if( "/api/login".equals(path) ) {
			login(req, resp);
		} else if( "/api/logout".equals(path) ) {
			logout(req, resp);
		} else {
			resp.sendError(404);
		}
	}

	private static String path(HttpServletRequest req) {
		String p = req.getServletPath();
		return p == null ? "" : p;
	}

	private void login(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		// a custom header can't be sent by a form on another site
		if( req.getHeader(LOGIN_HEADER) == null || !sameOrigin(req) ) {
			json(resp, 403, "{\"error\":\"not allowed\"}");
			return;
		}
		String key = req.getRemoteAddr();
		Failures f = failures.computeIfAbsent(key, k -> new Failures());
		synchronized (f) {
			if( f.until > System.currentTimeMillis() ) {
				json(resp, 429, "{\"error\":\"too many failed logins: try again in a minute\"}");
				return;
			}
		}
		String name = req.getParameter("name");
		// a mail address is not case sensitive and a phone may capitalize the first letter: the user is its lower case form
		name = name == null ? null : name.trim().toLowerCase(java.util.Locale.ROOT);
		String password = req.getParameter("password");
		UserRegistry registry = (UserRegistry) getServletContext().getAttribute(MailWebListener.REGISTRY);
		ServerLocator locator = (ServerLocator) getServletContext().getAttribute(MailWebListener.LOCATOR);
		WebSettings settings = (WebSettings) getServletContext().getAttribute(MailWebListener.SETTINGS);
		boolean refused = false;
		MailSession ms = null;
		String filesRoot = null;
		if( name == null || name.isEmpty() || password == null || password.isEmpty() || registry == null ) {
			refused = true;
		} else {
			char[] pw = password.toCharArray();
			try {
				// the registry decides first: an unknown user or a wrong password ends here, with no lookup of any server
				PasswordCredential credential = new PasswordCredential(name, pw.clone(), requester(req));
				AuthenticationResult result;
				try {
					result = registry.authenticate(credential);
				} finally {
					credential.clear();
				}
				switch (result.getStatus()) {
				case AUTHENTICATED:
					filesRoot = ManageFiles.userRootOf(getServletContext(), registry, requester(req), result);
					break;
				case UNAVAILABLE:
					json(resp, 503, "{\"error\":\"logins are not available now\"}");
					return;
				default:
					refused = true;
				}
				if( !refused ) {
					String user = result.getPrincipal().getName();
					int at = user.lastIndexOf('@');
					String domain = at < 0 ? "" : user.substring(at + 1);
					try {
						Endpoint imap = locator.imap(domain);
						Endpoint submission = locator.submission(domain);
						ms = new MailSession(user, pw.clone(), imap, submission);
						// the mail server has the last word: it must accept the user too
						MailClients.imap(ms, settings, c -> null);
					} catch (ImapException e) {
						refused = true;
					} catch (IOException e) {
						MailLog.LOG.log(System.Logger.Level.WARNING, "mail: no mail server for " + user + ": " + e.getMessage());
						json(resp, 503, "{\"error\":\"the mail server is not available\"}");
						return;
					}
				}
			} finally {
				Arrays.fill(pw, '\0');
			}
		}
		if( refused ) {
			synchronized (f) {
				if( ++f.count >= MAX_FAILURES ) {
					f.count = 0;
					f.until = System.currentTimeMillis() + LOCK_MS;
				}
			}
			try {
				Thread.sleep(FAILURE_DELAY_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			// the same answer for an unknown user, a wrong password and a user the mail server refuses
			json(resp, 401, "{\"error\":\"login refused\"}");
			return;
		}
		ms.filesRoot(filesRoot);
		failures.remove(key);
		// a new session id at login (no session fixation)
		HttpSession old = req.getSession(false);
		if( old != null ) {
			old.invalidate();
		}
		HttpSession session = req.getSession(true);
		String csrf = newToken();
		session.setAttribute(SESSION, ms);
		session.setAttribute(CSRF, csrf);
		json(resp, 200, loggedIn(ms, csrf));
	}

	private static String loggedIn(MailSession ms, String csrf) {
		return ParleyJson.object().put("loggedIn", true).put("user", ms.user()).put("csrf", csrf).put("files", ms.filesRoot() != null).build().toString();
	}

	private void logout(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		HttpSession session = req.getSession(false);
		if( session != null && session.getAttribute(SESSION) != null ) {
			if( !csrfOk(session, req.getHeader(CSRF_HEADER)) ) {
				json(resp, 403, "{\"error\":\"not allowed\"}");
				return;
			}
			session.invalidate();
		}
		json(resp, 200, "{\"loggedIn\":false}");
	}

	private static Requester requester(HttpServletRequest req) {
		InetAddress address = null;
		try {
			address = InetAddress.getByName(req.getRemoteAddr());
		} catch (UnknownHostException e) {
			// no address
		}
		return Requester.connected(address, req.getLocalPort(), req.isSecure(), Requester.Transport.TCP, SERVER_NAME);
	}

	/**
	 * An Origin header, when the browser sends one, names this site. The name and port come from the
	 * container's view of the request, with the Host header as a second chance behind a proxy.
	 */
	static boolean sameOrigin(HttpServletRequest req) {
		String origin = req.getHeader("Origin");
		if( origin == null ) {
			return true;
		}
		String base = req.getScheme() + "://" + req.getServerName();
		int port = req.getServerPort();
		boolean standard = (req.isSecure() && port == 443) || (!req.isSecure() && port == 80);
		if( origin.equals(standard || port <= 0 ? base : base + ":" + port) ) {
			return true;
		}
		String host = req.getHeader("Host");
		return host != null && (origin.equals("http://" + host) || origin.equals("https://" + host));
	}

	static boolean csrfOk(HttpSession session, String given) {
		Object expected = session == null ? null : session.getAttribute(CSRF);
		return expected != null && given != null
				&& MessageDigest.isEqual(expected.toString().getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
	}

	private static String newToken() {
		byte[] b = new byte[32];
		RANDOM.nextBytes(b);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
	}

	static void json(HttpServletResponse resp, int status, String body) throws IOException {
		resp.setStatus(status);
		resp.setContentType("application/json");
		resp.setCharacterEncoding("UTF-8");
		resp.setHeader("Cache-Control", "no-store");
		resp.getWriter().write(body);
	}
}
