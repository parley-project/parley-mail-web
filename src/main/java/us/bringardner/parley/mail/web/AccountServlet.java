package us.bringardner.parley.mail.web;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.json.JsonArrayBuilder;
import us.bringardner.parley.json.JsonValue;
import us.bringardner.parley.json.ParleyJson;
import us.bringardner.parley.mail.Address;
import us.bringardner.parley.mail.Message;
import us.bringardner.parley.mail.Rfc2822Date;

/**
 * The logged-in user's own aliases and forwards (everything below /api/account/):
 * <ul>
 * <li>GET (nothing more): {"user","aliases":[..],"forwards":[..],"pending":[{"id","address","expires"}],"limits":{..}}</li>
 * <li>POST alias {"name"} and alias-remove {"name"}; access {"entry"} and access-remove {"entry"} (an allow, deny or junk entry of the user's own list, with "access" and "domainAccess" in the GET); forward {"address"} and forward-remove {"address"}; pending-cancel {"id"}
 * (header X-Mail-Csrf). A forward is not used until the owner of the address uses the link in the message this mails to
 * it, whether the address is a user of the registry or not.</li>
 * <li>GET confirm?u=&amp;id= and POST confirm (u, id): the page the link opens and its button. No login: the id is the secret.</li>
 * </ul>
 *
 * @author Tony Bringardner
 */
public class AccountServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;

	private AccountService service() {
		UserRegistry registry = (UserRegistry) getServletContext().getAttribute(MailWebListener.REGISTRY);
		return new AccountService(registry, System::currentTimeMillis);
	}

	private WebSettings settings() {
		return (WebSettings) getServletContext().getAttribute(MailWebListener.SETTINGS);
	}

	private static String path(HttpServletRequest req) {
		String p = req.getPathInfo();
		return p == null ? "" : p;
	}

	@Override
	protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String path = path(req);
		try {
			if( path.equals("/confirm") ) {
				confirmPage(req, resp);
				return;
			}
			if( !path.isEmpty() && !path.equals("/") ) {
				resp.sendError(404);
				return;
			}
			MailSession ms = login(req, resp);
			if( ms == null ) {
				return;
			}
			AuthServlet.json(resp, 200, view(service().account(ms.user())));
		} catch (IllegalArgumentException e) {
			fail(resp, 400, e.getMessage());
		} catch (IOException e) {
			MailLog.LOG.log(System.Logger.Level.WARNING, "mail: the account: " + e.getMessage(), e);
			fail(resp, 502, "the user list could not do that");
		}
	}

	@Override
	protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String path = path(req);
		try {
			if( path.equals("/confirm") ) {
				confirm(req, resp);
				return;
			}
			MailSession ms = login(req, resp);
			if( ms == null ) {
				return;
			}
			HttpSession session = req.getSession(false);
			if( !AuthServlet.sameOrigin(req) || !AuthServlet.csrfOk(session, req.getHeader(AuthServlet.CSRF_HEADER)) ) {
				fail(resp, 403, "not allowed");
				return;
			}
			JsonValue body = readJson(req);
			AccountService s = service();
			switch (path) {
			case "/alias":
				s.addAlias(ms.user(), text(body, "name"));
				break;
			case "/alias-remove":
				s.removeAlias(ms.user(), text(body, "name"));
				break;
			case "/forward":
				forward(ms, s, text(body, "address"), req);
				break;
			case "/forward-remove":
				s.removeForward(ms.user(), text(body, "address"));
				break;
			case "/access":
				s.addAccess(ms.user(), text(body, "entry"));
				break;
			case "/access-remove":
				s.removeAccess(ms.user(), text(body, "entry"));
				break;
			case "/password":
				password(ms, s, body);
				break;
			case "/pending-cancel":
				s.cancelPending(ms.user(), text(body, "id"));
				break;
			default:
				resp.sendError(404);
				return;
			}
			AuthServlet.json(resp, 200, view(s.account(ms.user())));
		} catch (IllegalArgumentException e) {
			fail(resp, 400, e.getMessage());
		} catch (IOException e) {
			MailLog.LOG.log(System.Logger.Level.WARNING, "mail: the account: " + e.getMessage(), e);
			fail(resp, 502, "that could not be done: " + e.getMessage());
		}
	}

	private void password(MailSession ms, AccountService s, JsonValue body) throws IOException {
		char[] current = text(body, "current") == null ? new char[0] : text(body, "current").toCharArray();
		char[] next = text(body, "password") == null ? new char[0] : text(body, "password").toCharArray();
		try {
			if( !ms.passwordIs(current) ) {
				throw new IllegalArgumentException("the current password is wrong");
			}
			s.changePassword(ms.user(), current, next);
			ms.password(next);
			MailLog.LOG.log(System.Logger.Level.INFO, "mail: " + ms.user() + " changed their password");
		} finally {
			java.util.Arrays.fill(current, '\0');
			java.util.Arrays.fill(next, '\0');
		}
	}

	private void forward(MailSession ms, AccountService s, String address, HttpServletRequest req) throws IOException {
		AccountService.ForwardResult r = s.addForward(ms.user(), address);
		if( r.active ) {
			return;
		}
		try {
			String link = base(req) + "/api/account/confirm?u=" + java.net.URLEncoder.encode(ms.user(), StandardCharsets.UTF_8) + "&id=" + r.pendingId;
			Message m = new Message();
			m.setFrom(Address.parseAddress(ms.user()));
			m.setTo(new Address[] { Address.parseAddress(r.address) });
			m.setSubject("Please confirm: mail from " + ms.user() + " forwarded to you");
			m.setDate(new Rfc2822Date());
			m.setMessageId("<" + UUID.randomUUID() + "@" + (ms.domain().isEmpty() ? "localhost" : ms.domain()) + ">");
			m.setText(ms.user() + " asked to have the mail sent to them forwarded to this address.\r\n\r\n"
					+ "If you agree, open this link and press Confirm:\r\n" + link + "\r\n\r\n"
					+ "The link works until " + Instant.ofEpochMilli(r.expires) + ". If you don't know this person, do nothing: "
					+ "no mail is forwarded to you until you confirm.\r\n");
			List<Address> to = new ArrayList<>();
			to.add(Address.parseAddress(r.address));
			MailClients.send(ms, settings(), m.toByteArray(), to);
		} catch (IOException | RuntimeException e) {
			// the address is not waiting for a message that never went
			s.cancelPending(ms.user(), r.pendingId);
			throw new IOException("the message asking " + r.address + " to confirm could not be sent", e);
		}
	}

	/** the address of this web application as the browser asked for it */
	private static String base(HttpServletRequest req) {
		int port = req.getServerPort();
		boolean dflt = port == 80 && "http".equals(req.getScheme()) || port == 443 && "https".equals(req.getScheme());
		return req.getScheme() + "://" + req.getServerName() + (dflt ? "" : ":" + port) + req.getContextPath();
	}

	private void confirmPage(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String u = req.getParameter("u");
		String id = req.getParameter("id");
		AccountService.Pending p = service().find(u, id);
		if( p == null ) {
			page(resp, 404, "This link is not good any more", "<p>It was already used, was cancelled, or has run out. Nothing is forwarded to you.</p>");
			return;
		}
		// the page's own button posts back to this site: with the site's usual no-referrer policy a browser sends
		// "Origin: null" for that post, which the same-origin check has to refuse
		resp.setHeader("Referrer-Policy", "same-origin");
		page(resp, 200, "Confirm forwarding", "<p>" + escape(u) + " asked to have their mail forwarded to <b>" + escape(p.address) + "</b>.</p>"
				+ "<form method=\"post\" action=\"confirm\"><input type=\"hidden\" name=\"u\" value=\"" + escape(u) + "\">"
				+ "<input type=\"hidden\" name=\"id\" value=\"" + escape(id) + "\"><button type=\"submit\">Confirm</button></form>"
				+ "<p>If you don't know this person, close this page.</p>");
	}

	private void confirm(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		if( !AuthServlet.sameOrigin(req) ) {
			fail(resp, 403, "not allowed");
			return;
		}
		boolean done = service().confirm(req.getParameter("u"), req.getParameter("id"));
		if( done ) {
			page(resp, 200, "Confirmed", "<p>Mail will be forwarded to this address from now on.</p>");
		} else {
			page(resp, 404, "This link is not good any more", "<p>It was already used, was cancelled, or has run out. Nothing is forwarded to you.</p>");
		}
	}

	private static void page(HttpServletResponse resp, int status, String title, String html) throws IOException {
		resp.setStatus(status);
		resp.setContentType("text/html;charset=UTF-8");
		resp.getWriter().write("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>" + escape(title) + "</title></head><body><h1>" + escape(title)
				+ "</h1>" + html + "</body></html>");
	}

	static String escape(String s) {
		return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
	}

	private static String view(AccountService.Account a) {
		JsonArrayBuilder aliases = ParleyJson.array();
		for(String x : a.aliases) {
			aliases.add(x);
		}
		JsonArrayBuilder forwards = ParleyJson.array();
		for(String x : a.forwards) {
			forwards.add(x);
		}
		JsonArrayBuilder access = ParleyJson.array();
		for(String x : a.access) {
			access.add(x);
		}
		JsonArrayBuilder domainAccess = ParleyJson.array();
		for(String x : a.domainAccess) {
			domainAccess.add(x);
		}
		JsonArrayBuilder pending = ParleyJson.array();
		for(AccountService.Pending p : a.pending) {
			pending.add(ParleyJson.object().put("id", p.id).put("address", p.address).put("expires", Instant.ofEpochMilli(p.expires).toString()).build());
		}
		return ParleyJson.object().put("user", a.user).put("aliases", aliases.build()).put("forwards", forwards.build()).put("pending", pending.build())
				.put("access", access.build()).put("domainAccess", domainAccess.build())
				.put("limits", ParleyJson.object().put("forwards", AccountService.MAX_FORWARDS).put("aliases", AccountService.MAX_ALIASES).build()).build().toString();
	}

	private MailSession login(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		HttpSession session = req.getSession(false);
		Object ms = session == null ? null : session.getAttribute(AuthServlet.SESSION);
		if( ms == null ) {
			fail(resp, 401, "not logged in");
			return null;
		}
		return (MailSession) ms;
	}

	private static void fail(HttpServletResponse resp, int status, String message) throws IOException {
		if( resp.isCommitted() ) {
			return;
		}
		resp.reset();
		AuthServlet.json(resp, status, ParleyJson.object().put("error", message).build().toString());
	}

	private static JsonValue readJson(HttpServletRequest req) throws IOException {
		try (InputStream in = req.getInputStream()) {
			byte[] b = in.readNBytes(64 * 1024 + 1);
			if( b.length > 64 * 1024 ) {
				throw new IllegalArgumentException("the request is too big");
			}
			return ParleyJson.parse(new java.io.ByteArrayInputStream(b));
		} catch (IllegalArgumentException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("not JSON");
		}
	}

	private static String text(JsonValue v, String name) {
		try {
			java.util.Optional<JsonValue> o = v.getOrAbsent(name);
			if( o.isPresent() && o.get().string() != null ) {
				return o.get().string();
			}
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("bad " + name);
		}
		throw new IllegalArgumentException("missing " + name);
	}
}
