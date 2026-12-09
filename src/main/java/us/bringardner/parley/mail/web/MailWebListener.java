package us.bringardner.parley.mail.web;

import java.io.IOException;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.net.server.FileUserRegistry;

/**
 * Starts the application: the settings, the user registry that logs users in and the finder of mail servers.
 * <p>
 * A test or another application can put its own {@link UserRegistry} ({@link #REGISTRY}), {@link WebSettings}
 * ({@link #SETTINGS}) or {@link ServerLocator} ({@link #LOCATOR}) in the servlet context before this runs.
 *
 * @author Tony Bringardner
 */
public class MailWebListener implements ServletContextListener {

	/** servlet context attribute: the {@link UserRegistry} that logs users in */
	public static final String REGISTRY = "parley.mail.web.registry";
	/** servlet context attribute: the {@link WebSettings} */
	public static final String SETTINGS = "parley.mail.web.settings";
	/** servlet context attribute: the {@link ServerLocator} */
	public static final String LOCATOR = "parley.mail.web.locator";

	private volatile boolean ownRegistry;

	@Override
	public void contextInitialized(ServletContextEvent event) {
		ServletContext ctx = event.getServletContext();
		ctx.getSessionCookieConfig().setHttpOnly(true);
		ctx.getSessionCookieConfig().setAttribute("SameSite", "Strict");

		if( ctx.getAttribute(SETTINGS) == null ) {
			ctx.setAttribute(SETTINGS, settings(ctx));
		}
		WebSettings settings = (WebSettings) ctx.getAttribute(SETTINGS);
		if( ctx.getAttribute(REGISTRY) == null ) {
			ctx.setAttribute(REGISTRY, loadRegistry(ctx, settings));
			ownRegistry = true;
		}
		if( ctx.getAttribute(LOCATOR) == null ) {
			ctx.setAttribute(LOCATOR, new FixedServerLocator(settings.imap(), settings.submission(), new DnsServerLocator()));
		}
	}

	private static WebSettings settings(ServletContext ctx) {
		String names = ctx.getInitParameter(WebSettings.SETTINGS_PARAM);
		if( names == null || names.trim().isEmpty() ) {
			names = System.getProperty(WebSettings.SETTINGS_PARAM);
		}
		try {
			return WebSettings.read(names);
		} catch (IOException | RuntimeException e) {
			// a settings file that is named and can't be read stops the application
			MailLog.LOG.log(System.Logger.Level.ERROR, "mail: can't read the settings " + names + ": " + e.getMessage());
			throw new IllegalStateException("mail: can't read the settings " + names + ": " + e.getMessage(), e);
		}
	}

	/** the suite's users: one list of users for the mail suite, its admin, FTP, fsh and the web mail */
	private static UserRegistry loadRegistry(ServletContext ctx, WebSettings settings) {
		try {
			FileSource users = settings.usersFile();
			if( users == null ) {
				throw new IOException("the setting " + WebSettings.USERS + " names no users file");
			}
			FileUserRegistry registry = new FileUserRegistry();
			registry.initialize(users);
			return registry;
		} catch (IOException | RuntimeException e) {
			// nobody can log in until the file is there and the application is started again
			MailLog.LOG.log(System.Logger.Level.ERROR, "mail: can't read the users: " + e.getMessage());
			return new us.bringardner.parley.iam.registry.BasicUserRegistry();
		}
	}

	@Override
	public void contextDestroyed(ServletContextEvent event) {
		ServletContext ctx = event.getServletContext();
		Object r = ctx.getAttribute(REGISTRY);
		if( ownRegistry && r instanceof UserRegistry ) {
			try {
				((UserRegistry) r).close();
			} catch (IOException e) {
				MailLog.LOG.log(System.Logger.Level.WARNING, "mail: closing the users: " + e.getMessage());
			}
		}
	}
}
