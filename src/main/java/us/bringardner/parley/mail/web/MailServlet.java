package us.bringardner.parley.mail.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import us.bringardner.parley.imap.client.BodyPart;
import us.bringardner.parley.imap.client.Envelope;
import us.bringardner.parley.imap.client.ImapClient;
import us.bringardner.parley.imap.client.ImapException;
import us.bringardner.parley.imap.client.MailboxInfo;
import us.bringardner.parley.imap.client.MailboxStatus;
import us.bringardner.parley.imap.client.MessageSummary;
import us.bringardner.parley.imap.client.SearchCriteria;
import us.bringardner.parley.json.JsonArrayBuilder;
import us.bringardner.parley.json.JsonValue;
import us.bringardner.parley.json.ParleyJson;
import us.bringardner.parley.mail.Address;
import us.bringardner.parley.mail.Message;
import us.bringardner.parley.mail.Rfc2822Date;

/**
 * The mail of the logged-in user, as JSON (everything below /api/mail/):
 * <ul>
 * <li>GET folders; GET messages?folder&amp;page&amp;q; GET message?folder&amp;uid</li>
 * <li>GET source?folder&amp;uid[&amp;download=1]: the whole message as stored, as text to read or an .eml to save;
 * GET html?folder&amp;uid[&amp;images=1]: the message's HTML, made safe, for a sandboxed frame; GET part?folder&amp;uid&amp;part: an attachment</li>
 * <li>POST folder, flags, move, delete, upload, upload-remove, send, draft (header X-Mail-Csrf)</li>
 * </ul>
 *
 * @author Tony Bringardner
 */
public class MailServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;

	/** the most bytes of a JSON request */
	static final int MAX_JSON = 4 * 1024 * 1024;
	static final int MAX_RECIPIENTS = 100;
	/** the largest image the message's own parts put in its HTML */
	static final long MAX_INLINE_IMAGE = 1024 * 1024;

	@Override
	protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		MailSession ms = login(req, resp);
		if( ms == null ) {
			return;
		}
		String path = path(req);
		try {
			switch (path) {
			case "/folders":
				folders(ms, resp);
				break;
			case "/messages":
				messages(ms, req, resp);
				break;
			case "/message":
				message(ms, req, resp);
				break;
			case "/html":
				html(ms, req, resp);
				break;
			case "/part":
				part(ms, req, resp);
				break;
			case "/source":
				source(ms, req, resp);
				break;
			default:
				resp.sendError(404);
			}
		} catch (BadRequest e) {
			fail(resp, 400, e.getMessage());
		} catch (IOException e) {
			serverFailed(resp, e);
		}
	}

	@Override
	protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		MailSession ms = login(req, resp);
		if( ms == null ) {
			return;
		}
		HttpSession session = req.getSession(false);
		if( !AuthServlet.sameOrigin(req) || !AuthServlet.csrfOk(session, req.getHeader(AuthServlet.CSRF_HEADER)) ) {
			fail(resp, 403, "not allowed");
			return;
		}
		String path = path(req);
		try {
			if( path.equals("/upload") ) {
				upload(ms, req, resp);
				return;
			}
			JsonValue body = readJson(req);
			switch (path) {
			case "/folder":
				folder(ms, body, resp);
				break;
			case "/flags":
				flags(ms, body, resp);
				break;
			case "/move":
				move(ms, body, resp);
				break;
			case "/delete":
				delete(ms, body, resp);
				break;
			case "/upload-remove":
				ms.removeUpload(string(body, "id"));
				ok(resp);
				break;
			case "/send":
				send(ms, body, resp);
				break;
			case "/draft":
				draft(ms, body, resp);
				break;
			default:
				resp.sendError(404);
			}
		} catch (BadRequest e) {
			fail(resp, 400, e.getMessage());
		} catch (IOException e) {
			serverFailed(resp, e);
		}
	}

	/** a request that is wrong, not the server */
	static final class BadRequest extends IOException {
		private static final long serialVersionUID = 1L;

		BadRequest(String message) {
			super(message);
		}
	}

	private WebSettings settings() {
		return (WebSettings) getServletContext().getAttribute(MailWebListener.SETTINGS);
	}

	private static String path(HttpServletRequest req) {
		String p = req.getPathInfo();
		return p == null ? "" : p;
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

	private void serverFailed(HttpServletResponse resp, IOException e) throws IOException {
		MailLog.LOG.log(System.Logger.Level.WARNING, "mail: " + e.getMessage(), e);
		String why = "the mail server could not do that";
		if( e instanceof ImapException && ((ImapException) e).getServerText() != null ) {
			why = ((ImapException) e).getServerText();
		}
		fail(resp, e instanceof ImapException ? 409 : 502, why);
	}

	private static void fail(HttpServletResponse resp, int status, String message) throws IOException {
		if( resp.isCommitted() ) {
			return;
		}
		resp.reset();
		AuthServlet.json(resp, status, ParleyJson.object().put("error", message).build().toString());
	}

	private static void ok(HttpServletResponse resp) throws IOException {
		AuthServlet.json(resp, 200, "{\"ok\":true}");
	}

	private static String param(HttpServletRequest req, String name) throws BadRequest {
		String v = req.getParameter(name);
		if( v == null || v.isEmpty() ) {
			throw new BadRequest("missing " + name);
		}
		return v;
	}

	private static long uidParam(HttpServletRequest req) throws BadRequest {
		try {
			long uid = Long.parseLong(param(req, "uid"));
			if( uid <= 0 ) {
				throw new BadRequest("bad uid");
			}
			return uid;
		} catch (NumberFormatException e) {
			throw new BadRequest("bad uid");
		}
	}

	private static JsonValue readJson(HttpServletRequest req) throws IOException {
		try (InputStream in = req.getInputStream()) {
			byte[] b = in.readNBytes(MAX_JSON + 1);
			if( b.length > MAX_JSON ) {
				throw new BadRequest("the request is too big");
			}
			return ParleyJson.parse(new java.io.ByteArrayInputStream(b));
		} catch (BadRequest e) {
			throw e;
		} catch (RuntimeException e) {
			throw new BadRequest("not JSON");
		}
	}

	private static String string(JsonValue v, String name) throws BadRequest {
		return optString(v, name, null, true);
	}

	private static String optString(JsonValue v, String name) {
		try {
			return optString(v, name, "", false);
		} catch (BadRequest e) {
			return "";
		}
	}

	private static String optString(JsonValue v, String name, String dflt, boolean required) throws BadRequest {
		try {
			java.util.Optional<JsonValue> o = v.getOrAbsent(name);
			if( o.isPresent() ) {
				String s = o.get().string();
				if( s != null && (!required || !s.isEmpty()) ) {
					return s;
				}
			}
		} catch (RuntimeException e) {
			throw new BadRequest("bad " + name);
		}
		if( required ) {
			throw new BadRequest("missing " + name);
		}
		return dflt;
	}

	private static List<Long> uids(JsonValue v) throws BadRequest {
		List<Long> ret = new ArrayList<>();
		try {
			for(JsonValue e : v.get("uids").elements()) {
				long u = e.toLong();
				if( u <= 0 ) {
					throw new BadRequest("bad uid");
				}
				ret.add(u);
			}
		} catch (BadRequest e) {
			throw e;
		} catch (RuntimeException e) {
			throw new BadRequest("bad uids");
		}
		if( ret.isEmpty() ) {
			throw new BadRequest("no messages");
		}
		return ret;
	}

	private static List<String> strings(JsonValue v, String name) {
		List<String> ret = new ArrayList<>();
		try {
			java.util.Optional<JsonValue> o = v.getOrAbsent(name);
			if( o.isPresent() ) {
				for(JsonValue e : o.get().elements()) {
					ret.add(e.string());
				}
			}
		} catch (RuntimeException e) {
			// not a list: none
		}
		return ret;
	}

	/** a folder name from a request: not empty, no control characters */
	private static String folderName(String name) throws BadRequest {
		if( name == null || name.isEmpty() || name.length() > 255 ) {
			throw new BadRequest("bad folder");
		}
		for(int i = 0; i < name.length(); i++) {
			if( name.charAt(i) < 0x20 ) {
				throw new BadRequest("bad folder");
			}
		}
		return name;
	}

	private static String flagName(String f) throws BadRequest {
		if( !f.matches("\\\\?[A-Za-z0-9$_-]{1,40}") ) {
			throw new BadRequest("bad flag");
		}
		return f;
	}

	// ---- folders

	private void folders(MailSession ms, HttpServletResponse resp) throws IOException {
		String json = MailClients.imap(ms, settings(), c -> {
			JsonArrayBuilder list = ParleyJson.array();
			for(MailboxInfo m : c.listAll()) {
				var o = ParleyJson.object().put("name", m.getName()).put("shortName", m.getShortName())
						.put("selectable", m.isSelectable()).put("inbox", m.isInbox());
				String use = special(m);
				if( use != null ) {
					o.put("use", use);
				}
				if( m.getDelimiter() != null ) {
					o.put("delimiter", m.getDelimiter());
				}
				if( m.isSelectable() ) {
					try {
						MailboxStatus s = c.status(m.getName());
						o.put("total", s.getMessages()).put("unseen", s.getUnseen());
					} catch (ImapException e) {
						// a folder we can't count is listed without a count
					}
				}
				list.add(o.build());
			}
			return ParleyJson.object().put("folders", list.build()).build().toString();
		});
		AuthServlet.json(resp, 200, json);
	}

	/** sent, drafts, trash, junk, archive, all, flagged: from the server's special-use attribute or the usual name */
	private static String special(MailboxInfo m) {
		String use = m.getSpecialUse();
		if( use != null ) {
			String u = use.replace("\\", "").toLowerCase(Locale.ROOT);
			if( u.equals("sent") || u.equals("drafts") || u.equals("trash") || u.equals("junk") || u.equals("archive")
					|| u.equals("all") || u.equals("flagged") ) {
				return u;
			}
		}
		String n = m.getShortName() == null ? "" : m.getShortName().toLowerCase(Locale.ROOT);
		switch (n) {
		case "sent":
		case "sent items":
		case "sent mail":
			return "sent";
		case "drafts":
			return "drafts";
		case "trash":
		case "deleted items":
			return "trash";
		case "junk":
		case "spam":
			return "junk";
		case "archive":
			return "archive";
		default:
			return null;
		}
	}

	/** the name of the folder for USE ("sent", "drafts", "trash"), made when the server has none */
	private static String specialFolder(ImapClient c, String use, String dflt) throws IOException {
		for(MailboxInfo m : c.listAll()) {
			if( m.isSelectable() && use.equals(special(m)) ) {
				return m.getName();
			}
		}
		c.create(dflt);
		return dflt;
	}

	private void folder(MailSession ms, JsonValue body, HttpServletResponse resp) throws IOException {
		String action = string(body, "action");
		String name = folderName(string(body, "name"));
		MailClients.imap(ms, settings(), c -> {
			switch (action) {
			case "create":
				c.create(name);
				break;
			case "rename":
				c.rename(name, folderName(string(body, "newName")));
				break;
			case "delete":
				for(MailboxInfo m : c.listAll()) {
					if( m.getName().equals(name) && (m.isInbox() || special(m) != null) ) {
						throw new BadRequest("a special folder can't be deleted");
					}
				}
				c.delete(name);
				break;
			default:
				throw new BadRequest("bad action");
			}
			return null;
		});
		ok(resp);
	}

	// ---- message lists

	private void messages(MailSession ms, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String folder = folderName(param(req, "folder"));
		int page = 0;
		try {
			page = Math.max(0, Integer.parseInt(req.getParameter("page") == null ? "0" : req.getParameter("page")));
		} catch (NumberFormatException e) {
			throw new BadRequest("bad page");
		}
		String q = req.getParameter("q");
		int size = settings().pageSize();
		int pageNo = page;
		String json = MailClients.imap(ms, settings(), c -> {
			c.examine(folder);
			List<Long> found = q == null || q.trim().isEmpty() ? c.search(SearchCriteria.all())
					: c.search(SearchCriteria.or(SearchCriteria.subject(q.trim()), SearchCriteria.or(SearchCriteria.from(q.trim()), SearchCriteria.to(q.trim()))));
			List<Long> all = new ArrayList<>(found);
			Collections.sort(all, Collections.reverseOrder());
			int from = Math.min(all.size(), pageNo * size);
			int to = Math.min(all.size(), from + size);
			List<Long> slice = all.subList(from, to);
			JsonArrayBuilder list = ParleyJson.array();
			if( !slice.isEmpty() ) {
				List<MessageSummary> sums = new ArrayList<>(c.fetchSummaries(ImapClient.uidSet(slice)));
				sums.sort((a, b) -> Long.compare(b.getUid(), a.getUid()));
				for(MessageSummary s : sums) {
					list.add(listItem(s));
				}
			}
			return ParleyJson.object().put("messages", list.build()).put("total", all.size()).put("page", pageNo)
					.put("pageSize", size).build().toString();
		});
		AuthServlet.json(resp, 200, json);
	}

	private static JsonValue listItem(MessageSummary s) {
		Envelope e = s.getEnvelope();
		var o = ParleyJson.object().put("uid", s.getUid()).put("size", s.getSize()).put("seen", s.isSeen())
				.put("flagged", s.isFlagged()).put("answered", s.isAnswered()).put("attachments", s.hasAttachments())
				.put("subject", e == null || e.getSubject() == null ? "" : e.getSubject())
				.put("from", e == null ? "" : names(e.getFrom()));
		Instant d = e != null && e.getDate() != null ? e.getDate() : s.getInternalDate();
		if( d != null ) {
			o.put("date", d.toString());
		}
		return o.build();
	}

	private static String names(List<Address> list) {
		if( list == null ) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for(Address a : list) {
			if( sb.length() > 0 ) {
				sb.append(", ");
			}
			String n = a.getDisplayName();
			sb.append(n != null && !n.isEmpty() ? n : address(a));
		}
		return sb.toString();
	}

	private static String address(Address a) {
		String u = a.getUser() == null ? "" : a.getUser();
		String d = a.getDomain();
		return d == null || d.isEmpty() ? u : u + "@" + d;
	}

	private static JsonArrayBuilder addresses(List<Address> list) {
		JsonArrayBuilder ret = ParleyJson.array();
		if( list != null ) {
			for(Address a : list) {
				var o = ParleyJson.object().put("address", address(a));
				if( a.getDisplayName() != null && !a.getDisplayName().isEmpty() ) {
					o.put("name", a.getDisplayName());
				}
				ret.add(o.build());
			}
		}
		return ret;
	}

	// ---- one message

	private static MessageSummary summary(ImapClient c, long uid) throws IOException {
		List<MessageSummary> l = c.fetchSummaries(Long.toString(uid));
		if( l.isEmpty() ) {
			throw new BadRequest("no such message");
		}
		return l.get(0);
	}

	private void message(MailSession ms, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String folder = folderName(param(req, "folder"));
		long uid = uidParam(req);
		String json = MailClients.imap(ms, settings(), c -> {
			c.select(folder);
			MessageSummary s = summary(c, uid);
			BodyPart root = s.getStructure();
			BodyPart text = root == null ? null : root.findText("plain");
			BodyPart htmlPart = root == null ? null : root.findText("html");
			Envelope e = s.getEnvelope();
			var o = ParleyJson.object().put("uid", uid).put("folder", folder).put("seen", true).put("flagged", s.isFlagged())
					.put("answered", s.isAnswered()).put("subject", e == null || e.getSubject() == null ? "" : e.getSubject());
			if( e != null ) {
				o.put("from", addresses(e.getFrom()).build()).put("to", addresses(e.getTo()).build())
						.put("cc", addresses(e.getCc()).build()).put("replyTo", addresses(e.getReplyTo()).build());
				if( e.getMessageId() != null ) {
					o.put("messageId", e.getMessageId());
				}
				if( e.getInReplyTo() != null ) {
					o.put("inReplyTo", e.getInReplyTo());
				}
			}
			Instant d = e != null && e.getDate() != null ? e.getDate() : s.getInternalDate();
			if( d != null ) {
				o.put("date", d.toString());
			}
			if( text != null ) {
				o.put("text", c.fetchText(uid, text));
			}
			o.put("hasHtml", htmlPart != null);
			JsonArrayBuilder atts = ParleyJson.array();
			if( root != null ) {
				for(BodyPart p : attachments(root, text, htmlPart)) {
					atts.add(ParleyJson.object().put("part", p.getPartNumber())
							.put("name", p.getFilename() == null ? "attachment" : p.getFilename())
							.put("type", p.getMimeType() == null ? "application/octet-stream" : p.getMimeType())
							.put("size", p.getSize()).build());
				}
			}
			o.put("attachmentList", atts.build());
			if( !s.isSeen() ) {
				c.addFlags(Long.toString(uid), "\\Seen");
			}
			return o.build().toString();
		});
		AuthServlet.json(resp, 200, json);
	}

	/** the parts a reader downloads: the attachments, and the files in the message that are not its text or an image the HTML shows */
	private static List<BodyPart> attachments(BodyPart root, BodyPart text, BodyPart html) {
		List<BodyPart> ret = new ArrayList<>();
		for(BodyPart p : root.flatten()) {
			if( p.isMultipart() || p == text || p == html || p.getPartNumber() == null ) {
				continue;
			}
			boolean inlineImage = html != null && p.getId() != null && !p.isAttachment() && p.getMimeType() != null
					&& p.getMimeType().toLowerCase(Locale.ROOT).startsWith("image/");
			if( inlineImage ) {
				continue;
			}
			if( p.isAttachment() || p.getFilename() != null ) {
				ret.add(p);
			}
		}
		return ret;
	}

	private static BodyPart findPart(BodyPart root, String number) {
		if( root == null ) {
			return null;
		}
		for(BodyPart p : root.flatten()) {
			if( number.equals(p.getPartNumber()) ) {
				return p;
			}
		}
		return null;
	}

	// ---- the HTML of a message

	private void html(MailSession ms, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String folder = folderName(param(req, "folder"));
		long uid = uidParam(req);
		boolean images = "1".equals(req.getParameter("images"));
		String[] page = new String[2];
		MailClients.imap(ms, settings(), c -> {
			c.examine(folder);
			MessageSummary s = summary(c, uid);
			BodyPart root = s.getStructure();
			BodyPart htmlPart = root == null ? null : root.findText("html");
			if( htmlPart == null ) {
				throw new BadRequest("no HTML in the message");
			}
			String raw = c.fetchText(uid, htmlPart);
			HtmlSanitizer.Result r = new HtmlSanitizer(id -> inlineImage(c, uid, root, id), images).sanitize(raw);
			page[0] = r.html;
			page[1] = r.remoteImagesBlocked ? "1" : "0";
			return null;
		});
		resp.setStatus(200);
		resp.setContentType("text/html");
		resp.setCharacterEncoding("UTF-8");
		resp.setHeader("Cache-Control", "no-store");
		resp.setHeader("X-Content-Type-Options", "nosniff");
		resp.setHeader("Referrer-Policy", "no-referrer");
		resp.setHeader("X-Remote-Images-Blocked", page[1]);
		// nothing runs, nothing loads but the message's own images (as data: URLs) and, if the reader said so, remote images
		resp.setHeader("Content-Security-Policy", "sandbox allow-popups allow-popups-to-escape-sandbox; default-src 'none'; img-src data:"
				+ (images ? " https: http:" : "") + "; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; frame-ancestors 'self'");
		resp.getWriter().write("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><style>body{font-family:system-ui,sans-serif;"
				+ "font-size:14px;margin:12px;overflow-wrap:anywhere}img{max-width:100%;height:auto}</style></head><body>" + page[0] + "</body></html>");
	}

	/** the data: URL of the image part with content id ID, or null */
	private static String inlineImage(ImapClient c, long uid, BodyPart root, String id) {
		if( root == null ) {
			return null;
		}
		String want = id.trim();
		if( want.startsWith("<") && want.endsWith(">") ) {
			want = want.substring(1, want.length() - 1);
		}
		for(BodyPart p : root.flatten()) {
			String pid = p.getId();
			if( pid == null || p.isMultipart() ) {
				continue;
			}
			if( pid.startsWith("<") && pid.endsWith(">") ) {
				pid = pid.substring(1, pid.length() - 1);
			}
			if( !pid.equals(want) ) {
				continue;
			}
			String type = p.getMimeType() == null ? "" : p.getMimeType().toLowerCase(Locale.ROOT);
			if( !(type.equals("image/png") || type.equals("image/jpeg") || type.equals("image/gif") || type.equals("image/webp")) ) {
				return null;
			}
			if( p.getSize() > MAX_INLINE_IMAGE * 2 ) {
				return null;
			}
			try {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				c.fetchPart(uid, p, out, null);
				if( out.size() > MAX_INLINE_IMAGE ) {
					return null;
				}
				return "data:" + type + ";base64," + Base64.getEncoder().encodeToString(out.toByteArray());
			} catch (IOException e) {
				return null;
			}
		}
		return null;
	}

	// ---- attachments

	private void part(MailSession ms, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String folder = folderName(param(req, "folder"));
		long uid = uidParam(req);
		String number = param(req, "part");
		MailClients.imap(ms, settings(), c -> {
			c.examine(folder);
			MessageSummary s = summary(c, uid);
			BodyPart p = findPart(s.getStructure(), number);
			if( p == null || p.isMultipart() ) {
				throw new BadRequest("no such part");
			}
			String type = p.getMimeType() == null ? "application/octet-stream" : p.getMimeType().toLowerCase(Locale.ROOT);
			String name = p.getFilename() == null ? "attachment" : p.getFilename();
			boolean image = type.equals("image/png") || type.equals("image/jpeg") || type.equals("image/gif") || type.equals("image/webp");
			resp.setStatus(200);
			// the type is the sender's word: only images are shown by the browser, everything else is saved
			resp.setContentType(image ? type : "application/octet-stream");
			resp.setHeader("Content-Disposition", (image && "1".equals(req.getParameter("inline")) ? "inline" : "attachment")
					+ "; filename*=UTF-8''" + URLEncoder.encode(safeName(name), StandardCharsets.UTF_8).replace("+", "%20"));
			resp.setHeader("X-Content-Type-Options", "nosniff");
			resp.setHeader("Content-Security-Policy", "sandbox; default-src 'none'");
			resp.setHeader("Cache-Control", "no-store");
			c.fetchPart(uid, p, resp.getOutputStream(), null);
			return null;
		});
	}

	/**
	 * The message as it is stored, headers and all parts, as plain text to read in the browser, or with
	 * {@code download=1} as an .eml file to save. Reading it does not mark the message seen.
	 */
	private void source(MailSession ms, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String folder = folderName(param(req, "folder"));
		long uid = uidParam(req);
		boolean download = "1".equals(req.getParameter("download"));
		MailClients.imap(ms, settings(), c -> {
			c.examine(folder);
			summary(c, uid);
			resp.setStatus(200);
			// always text (never HTML), so whatever the mail holds is shown and never run
			resp.setContentType(download ? "message/rfc822" : "text/plain; charset=UTF-8");
			resp.setHeader("Content-Disposition", (download ? "attachment" : "inline") + "; filename=\"message-" + uid + ".eml\"");
			resp.setHeader("X-Content-Type-Options", "nosniff");
			resp.setHeader("Content-Security-Policy", "sandbox; default-src 'none'");
			resp.setHeader("Cache-Control", "no-store");
			c.fetchMessage(uid, resp.getOutputStream(), false, null);
			return null;
		});
	}

	/** a file name without a path, control characters or the characters that end a header value */
	static String safeName(String name) {
		String n = name == null ? "" : name;
		int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
		n = slash >= 0 ? n.substring(slash + 1) : n;
		StringBuilder sb = new StringBuilder();
		for(int i = 0; i < n.length() && sb.length() < 200; i++) {
			char ch = n.charAt(i);
			if( ch >= 0x20 && ch != 0x7f && ch != '"' && ch != ';' ) {
				sb.append(ch);
			}
		}
		String r = sb.toString().trim();
		return r.isEmpty() || r.equals(".") || r.equals("..") ? "attachment" : r;
	}

	private void upload(MailSession ms, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		String name = safeName(param(req, "name"));
		String type = req.getParameter("type");
		if( type == null || !type.matches("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+") ) {
			type = "application/octet-stream";
		}
		long limit = settings().maxAttachmentBytes();
		if( req.getContentLengthLong() > limit ) {
			fail(resp, 413, "the attachments are too big");
			return;
		}
		byte[] data;
		try (InputStream in = req.getInputStream()) {
			data = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, limit + 1));
		}
		MailSession.Upload u = data.length > limit ? null : ms.addUpload(name, type, data, limit);
		if( u == null ) {
			fail(resp, 413, "the attachments are too big");
			return;
		}
		AuthServlet.json(resp, 200, ParleyJson.object().put("id", u.id).put("name", u.name).put("size", u.data.length).build().toString());
	}

	// ---- changing messages

	private void flags(MailSession ms, JsonValue body, HttpServletResponse resp) throws IOException {
		String folder = folderName(string(body, "folder"));
		List<Long> uids = uids(body);
		List<String> add = strings(body, "add");
		List<String> remove = strings(body, "remove");
		for(String f : add) {
			flagName(f);
		}
		for(String f : remove) {
			flagName(f);
		}
		MailClients.imap(ms, settings(), c -> {
			c.select(folder);
			String set = ImapClient.uidSet(uids);
			if( !add.isEmpty() ) {
				c.addFlags(set, add.toArray(new String[0]));
			}
			if( !remove.isEmpty() ) {
				c.removeFlags(set, remove.toArray(new String[0]));
			}
			return null;
		});
		ok(resp);
	}

	private void move(MailSession ms, JsonValue body, HttpServletResponse resp) throws IOException {
		String folder = folderName(string(body, "folder"));
		String to = folderName(string(body, "to"));
		List<Long> uids = uids(body);
		MailClients.imap(ms, settings(), c -> {
			c.select(folder);
			c.move(ImapClient.uidSet(uids), to);
			return null;
		});
		ok(resp);
	}

	/** a message in the trash is deleted; any other goes to the trash */
	private void delete(MailSession ms, JsonValue body, HttpServletResponse resp) throws IOException {
		String folder = folderName(string(body, "folder"));
		List<Long> uids = uids(body);
		MailClients.imap(ms, settings(), c -> {
			String trash = specialFolder(c, "trash", "Trash");
			c.select(folder);
			String set = ImapClient.uidSet(uids);
			if( folder.equals(trash) ) {
				c.addFlags(set, "\\Deleted");
				c.expunge();
			} else {
				c.move(set, trash);
			}
			return null;
		});
		ok(resp);
	}

	// ---- sending

	private static final class Built {
		Message message;
		final List<Address> recipients = new ArrayList<>();
		final List<Address> bcc = new ArrayList<>();
		final List<String> uploadIds = new ArrayList<>();
	}

	private static List<Address> recipients(String text, String what) throws BadRequest {
		List<Address> ret = new ArrayList<>();
		if( text.trim().isEmpty() ) {
			return ret;
		}
		if( text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\0') >= 0 ) {
			throw new BadRequest("bad " + what);
		}
		List<Address> list;
		try {
			list = Address.parseAddressList(text);
		} catch (RuntimeException e) {
			throw new BadRequest("bad " + what + " address");
		}
		for(Address a : list) {
			String u = a.getUser();
			String d = a.getDomain();
			if( u == null || u.isEmpty() || d == null || d.isEmpty() || !(u + "@" + d).matches("[^\\s<>(),;:\"\\\\\\[\\]]+@[A-Za-z0-9.-]+") ) {
				throw new BadRequest("bad " + what + " address: " + (u == null ? "" : u) + "@" + (d == null ? "" : d));
			}
			ret.add(a);
		}
		return ret;
	}

	private static String oneLine(String s) {
		return s.replace('\r', ' ').replace('\n', ' ').replace('\0', ' ').trim();
	}

	private Built build(MailSession ms, JsonValue body, boolean needRecipients) throws IOException {
		Built b = new Built();
		List<Address> to = recipients(optString(body, "to"), "to");
		List<Address> cc = recipients(optString(body, "cc"), "cc");
		b.bcc.addAll(recipients(optString(body, "bcc"), "bcc"));
		b.recipients.addAll(to);
		b.recipients.addAll(cc);
		b.recipients.addAll(b.bcc);
		if( needRecipients && b.recipients.isEmpty() ) {
			throw new BadRequest("add a recipient");
		}
		if( b.recipients.size() > MAX_RECIPIENTS ) {
			throw new BadRequest("too many recipients");
		}
		Message m = new Message();
		m.setFrom(Address.parseAddress(ms.user()));
		if( !to.isEmpty() ) {
			m.setTo(to.toArray(new Address[0]));
		}
		if( !cc.isEmpty() ) {
			m.setCc(cc.toArray(new Address[0]));
		}
		m.setSubject(oneLine(optString(body, "subject")));
		m.setDate(new Rfc2822Date());
		String domain = ms.domain().isEmpty() ? "localhost" : ms.domain();
		m.setMessageId("<" + UUID.randomUUID() + "@" + domain + ">");
		String inReplyTo = oneLine(optString(body, "inReplyTo"));
		if( inReplyTo.matches("<[^<>\\s]{1,200}>") ) {
			m.setHeader("In-Reply-To", inReplyTo);
			String refs = oneLine(optString(body, "references"));
			m.setHeader("References", refs.matches("(<[^<>\\s]{1,200}>\\s*){1,40}") ? refs + " " + inReplyTo : inReplyTo);
		}
		m.setText(optString(body, "text"));
		for(String id : strings(body, "attachments")) {
			MailSession.Upload u = ms.upload(id);
			if( u == null ) {
				throw new BadRequest("an attachment is gone: add it again");
			}
			m.addAttachment(u.name, u.type, u.data);
			b.uploadIds.add(id);
		}
		b.message = m;
		return b;
	}

	private void send(MailSession ms, JsonValue body, HttpServletResponse resp) throws IOException {
		Built b = build(ms, body, true);
		MailClients.send(ms, settings(), b.message.toByteArray(), b.recipients);
		boolean saved = true;
		try {
			// the copy for the Sent folder has the Bcc line the recipients' copies don't have
			Message copy = Message.parse(b.message.toByteArray());
			if( !b.bcc.isEmpty() ) {
				StringBuilder sb = new StringBuilder();
				for(Address a : b.bcc) {
					sb.append(sb.length() == 0 ? "" : ", ").append(address(a));
				}
				copy.setHeader("Bcc", sb.toString());
			}
			MailClients.imap(ms, settings(), c -> {
				c.append(specialFolder(c, "sent", "Sent"), copy, List.of("\\Seen"));
				return null;
			});
		} catch (IOException | RuntimeException e) {
			MailLog.LOG.log(System.Logger.Level.WARNING, "mail: the message was sent but not saved in Sent: " + e, e);
			saved = false;
		}
		for(String id : b.uploadIds) {
			ms.removeUpload(id);
		}
		String old = optString(body, "draftUid");
		if( !old.isEmpty() ) {
			removeDraft(ms, old);
		}
		AuthServlet.json(resp, 200, ParleyJson.object().put("sent", true).put("saved", saved).build().toString());
	}

	private void draft(MailSession ms, JsonValue body, HttpServletResponse resp) throws IOException {
		Built b = build(ms, body, false);
		long[] uid = new long[1];
		MailClients.imap(ms, settings(), c -> {
			uid[0] = c.append(specialFolder(c, "drafts", "Drafts"), b.message, List.of("\\Draft", "\\Seen"));
			return null;
		});
		String old = optString(body, "draftUid");
		if( !old.isEmpty() ) {
			removeDraft(ms, old);
		}
		AuthServlet.json(resp, 200, ParleyJson.object().put("saved", true).put("uid", uid[0]).build().toString());
	}

	/** a draft that was saved again, or sent, is gone from the drafts folder */
	private void removeDraft(MailSession ms, String uid) {
		try {
			long u = Long.parseLong(uid);
			MailClients.imap(ms, settings(), c -> {
				c.select(specialFolder(c, "drafts", "Drafts"));
				c.addFlags(Long.toString(u), "\\Deleted");
				c.expunge();
				return null;
			});
		} catch (IOException | RuntimeException e) {
			MailLog.LOG.log(System.Logger.Level.WARNING, "mail: can't remove the old draft: " + e, e);
		}
	}
}
