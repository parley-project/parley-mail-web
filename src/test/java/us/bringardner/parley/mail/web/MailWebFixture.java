package us.bringardner.parley.mail.web;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.CookieManager;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.imap.server.ImapServer;
import us.bringardner.parley.json.JsonValue;
import us.bringardner.parley.json.ParleyJson;
import us.bringardner.parley.mail.test.MailTestSupport;
import us.bringardner.parley.net.lock.Sharing;
import us.bringardner.parley.net.server.FileUserRegistry;
import us.bringardner.parley.smtp.queue.MailQueue;
import us.bringardner.parley.smtp.server.SmtpServer;

/**
 * A real IMAP server and a real SMTP submission server on one mail store, two users (ann and bob at
 * example.test), and the web application in an embedded Tomcat that finds them through settings. It counts the
 * server lookups the web application makes.
 */
final class MailWebFixture implements AutoCloseable {

	static final String DOMAIN = "example.test";
	static final String ANN = "ann@" + DOMAIN;
	static final String BOB = "bob@" + DOMAIN;
	/** an administrator with a folder in the FTP area */
	static final String ROOT = "root@" + DOMAIN;
	/** an administrator of the primary domain: its folder is the top of the FTP area */
	static final String BOSS = "boss@" + DOMAIN;

	final FileSource root;
	final ImapServer imap;
	final SmtpServer smtp;
	final DevServer web;
	final AtomicInteger lookups = new AtomicInteger();
	final String base;
	final FileSource users;

	MailWebFixture() throws Exception {
		FileSourceFactory f = FileSourceFactory.getDefaultFactory();
		root = f.createTempDirectory("mailweb");
		users = root.getChild("users.txt");
		try (OutputStream out = users.getOutputStream()) {
			out.write(("ann@example.test , secret , READ|WRITE\nbob@example.test , secret , READ|WRITE\n"
					+ "carol@example.test , secret , READ|WRITE\n"
					+ "root@example.test , secret , READ|WRITE|ADMIN , userRoot=/example.test\n"
					+ "boss@example.test , secret , READ|WRITE|ADMIN , userRoot=/\n").getBytes(StandardCharsets.UTF_8));
		}
		FileSource store = root.getChild("store");
		store.mkdirs();
		us.bringardner.parley.mail.store.MailLocks.writeStoreSettings(store, Sharing.HOST);
		Properties q = new Properties();
		q.setProperty("hostname", "mx.example.test");
		q.setProperty("domains", DOMAIN);
		MailQueue.writeSettings(store.getChild(SmtpServer.QUEUE_DIRECTORY), q);

		FileUserRegistry registry = new FileUserRegistry();
		registry.initialize(users);

		imap = new ImapServer(0, ImapServer.IMAP_NAME, false);
		imap.setMaildropRoot(store);
		imap.setUserRegistry(registry);
		imap.setLoginFailureDelay(0);
		imap.startAndWait(10000);

		smtp = new SmtpServer(0, SmtpServer.SMTP_NAME, false, true);
		smtp.setMaildropRoot(store);
		smtp.setHostname("mx.example.test");
		smtp.addLocalDomain(DOMAIN);
		smtp.setUserRegistry(registry);
		smtp.setLoginFailureDelay(0);
		smtp.startAndWait(10000);

		System.setProperty(WebSettings.REGISTRY, FileUserRegistry.class.getName());
		System.setProperty(WebSettings.REGISTRY_FILE, users.getAbsolutePath());
		System.setProperty(WebSettings.IMAP_HOST, "localhost");
		System.setProperty(WebSettings.IMAP_PORT, Integer.toString(imap.getLocalPort()));
		System.setProperty(WebSettings.IMAP_SECURITY, "NONE");
		System.setProperty(WebSettings.SMTP_HOST, "localhost");
		System.setProperty(WebSettings.SMTP_PORT, Integer.toString(smtp.getLocalPort()));
		System.setProperty(WebSettings.SMTP_SECURITY, "NONE");

		// the mail store's FTP area, for Manage files: the administrator's folder has a file in it
		FileSource ftpStore = root.getChild("ftpstore");
		FileSource adminFolder = ftpStore.getChild(".ftp").getChild(DOMAIN);
		adminFolder.mkdirs();
		try (OutputStream out = adminFolder.getChild("hello.txt").getOutputStream()) {
			out.write("hello".getBytes(StandardCharsets.UTF_8));
		}
		System.setProperty("parley.mail.root", ftpStore.getAbsolutePath());

		System.setProperty(WebSettings.MAX_ATTACHMENT_MB, "1");
		web = new DevServer(0, "/mail", DevServer.webappDirectory(), f.createTempDirectory("mailwebtomcat"));
		// the web application finds its servers through this: it counts the questions
		ServerLocator fixed = new FixedServerLocator(new WebSettings().imap(), new WebSettings().submission(), null);
		web.getContext().getServletContext().setAttribute(MailWebListener.LOCATOR, new ServerLocator() {
			@Override
			public Endpoint imap(String domain) throws IOException {
				lookups.incrementAndGet();
				return fixed.imap(domain);
			}

			@Override
			public Endpoint submission(String domain) throws IOException {
				lookups.incrementAndGet();
				return fixed.submission(domain);
			}
		});
		web.start();
		base = "http://localhost:" + web.getPort() + "/mail";
	}

	@Override
	public void close() throws Exception {
		web.stop();
		smtp.stop();
		imap.stop();
		for(String k : new String[] { WebSettings.REGISTRY, WebSettings.REGISTRY_FILE, WebSettings.IMAP_HOST, WebSettings.IMAP_PORT, WebSettings.IMAP_SECURITY,
				WebSettings.SMTP_HOST, WebSettings.SMTP_PORT, WebSettings.SMTP_SECURITY, WebSettings.MAX_ATTACHMENT_MB, "parley.mail.root" }) {
			System.clearProperty(k);
		}
		MailTestSupport.deleteAll(root);
	}

	/** a browser: keeps its cookies, follows nothing */
	static final class Browser {
		final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
		final String base;
		String csrf;

		Browser(String base) {
			this.base = base;
		}

		HttpResponse<String> get(String path) throws IOException, InterruptedException {
			return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(), HttpResponse.BodyHandlers.ofString());
		}

		HttpResponse<byte[]> getBytes(String path) throws IOException, InterruptedException {
			return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
		}

		HttpResponse<String> login(String name, String password) throws IOException, InterruptedException {
			String form = "name=" + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8) + "&password="
					+ java.net.URLEncoder.encode(password, StandardCharsets.UTF_8);
			HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/login"))
					.header("X-Mail-Web", "1").header("Content-Type", "application/x-www-form-urlencoded")
					.POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
			if( r.statusCode() == 200 ) {
				csrf = ParleyJson.parse(new java.io.StringReader(r.body())).get("csrf").string();
			}
			return r;
		}

		HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
			return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("X-Mail-Csrf", csrf == null ? "" : csrf)
					.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build(),
					HttpResponse.BodyHandlers.ofString());
		}

		HttpResponse<String> postBytes(String path, byte[] body) throws IOException, InterruptedException {
			return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("X-Mail-Csrf", csrf == null ? "" : csrf)
					.header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
					HttpResponse.BodyHandlers.ofString());
		}

		JsonValue json(HttpResponse<String> r) throws IOException {
			return ParleyJson.parse(new java.io.StringReader(r.body()));
		}
	}

	Browser browser() {
		return new Browser(base);
	}
}
