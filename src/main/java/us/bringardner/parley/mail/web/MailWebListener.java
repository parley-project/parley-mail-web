package us.bringardner.parley.mail.web;

import java.io.IOException;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

import us.bringardner.parley.iam.UserRegistry;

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
	/** the system properties this listener set for the registry's sake, cleared when the application stops */
	private final java.util.List<String> published = new java.util.ArrayList<>();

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
		// Manage files, for an administrator, when the settings name the mail store
		ManageFiles.install(ctx, settings);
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

	/**
	 * The suite's users: one list of users for the mail suite, its admin, FTP, fsh and the web mail. The registry is the
	 * class {@code parley.iam.registry} names, made with its no-argument constructor and initialized with the prefix
	 * {@code parley.mail.web}, so it reads its own settings (a file registry: {@code parley.mail.web.file}, else
	 * {@code parley.iam.registry.file}). The settings files of the application are given to it as system properties
	 * until the application stops. A registry that isn't named or can't be made stops the application.
	 */
	private UserRegistry loadRegistry(ServletContext ctx, WebSettings settings) {
		publishIfUnset(settings, WebSettings.REGISTRY);
		publishIfUnset(settings, WebSettings.REGISTRY_FILE);
		String className = settings.get(WebSettings.REGISTRY);
		if( className == null ) {
			throw fail("no user registry: set " + WebSettings.REGISTRY + " (the class) and, for a file registry, " + WebSettings.REGISTRY_FILE, null);
		}
		try {
			UserRegistry registry = (UserRegistry) Class.forName(className).getDeclaredConstructor().newInstance();
			try {
				registry.initialize(WebSettings.PREFIX);
			} catch (IOException | RuntimeException e) {
				try {
					registry.close();
				} catch (IOException | RuntimeException ignore) {
					// the first failure is the one to report
				}
				throw e;
			}
			return registry;
		} catch (ReflectiveOperationException | IOException | RuntimeException e) {
			throw fail("can't make the user registry " + className + ": " + e, e);
		}
	}

	private static IllegalStateException fail(String why, Throwable cause) {
		MailLog.LOG.log(System.Logger.Level.ERROR, "mail: " + why);
		return new IllegalStateException("mail: " + why, cause);
	}

	/** a setting the application's settings files give is given to the registry, which reads system properties */
	private void publishIfUnset(WebSettings settings, String name) {
		String value = settings.get(name);
		if( value != null && System.getProperty(name) == null ) {
			System.setProperty(name, value);
			published.add(name);
		}
	}

	@Override
	public void contextDestroyed(ServletContextEvent event) {
		ServletContext ctx = event.getServletContext();
		for (String name : published) {
			System.clearProperty(name);
		}
		published.clear();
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
