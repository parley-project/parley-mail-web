package us.bringardner.parley.mail.web;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.viewer.web.FavoritesStore;
import us.bringardner.parley.files.viewer.web.FileRoot;
import us.bringardner.parley.files.viewer.web.FilesAccess;
import us.bringardner.parley.files.viewer.web.FilesHost;
import us.bringardner.parley.files.viewer.web.FilesViewerWeb;
import us.bringardner.parley.iam.AuthenticationResult;
import us.bringardner.parley.iam.AuthorizationResult;
import us.bringardner.parley.iam.Requester;
import us.bringardner.parley.iam.UserRegistry;
import us.bringardner.parley.iam.permission.BasicParleyPermission;
import us.bringardner.parley.iam.permission.StandardPermissions;
import us.bringardner.parley.files.viewer.web.ConnectPolicy;
import us.bringardner.parley.mail.store.FtpArea;

/**
 * Manage files: an administrator of the suite sees the files of the user's folder in the FTP area, as the FTP
 * server gives them, in the Parley Files viewer ({@code parley-files-viewer-web}). Who is an administrator is the
 * registry's say: the user holds the permission {@value StandardPermissions#ADMIN} (the permission the suite's admin
 * uses). The user's folder is the registry's {@code userRoot} attribute, as for the FTP server and fsh-web. The
 * viewer has no login of its own: this class answers from the web mail's login session.
 *
 * @author Tony Bringardner
 */
class ManageFiles implements FilesHost {

	/** servlet context attribute: the {@link FtpArea}, when the settings name the mail store */
	static final String AREA = "parley.mail.web.ftpArea";
	/** servlet context attribute: the {@link ManageConnect} rule (the file of trusted ssh keys is named by {@value ManageConnect#KNOWN_HOSTS}) */
	static final String CONNECT = "parley.mail.web.connect";

	private final ServletContext ctx;

	ManageFiles(ServletContext ctx) {
		this.ctx = ctx;
	}

	/** Makes the viewer's API when the mail store is named in the settings (else there is no Manage files). */
	static void install(ServletContext ctx, WebSettings settings) {
		try {
			ctx.setAttribute(AREA, FtpArea.of(settings.properties()));
		} catch (IOException e) {
			MailLog.LOG.log(System.Logger.Level.INFO, "mail: no Manage files: " + e.getMessage());
			return;
		}
		try {
			ctx.setAttribute(CONNECT, new ManageConnect(FileSource.of(settings.get(ManageConnect.KNOWN_HOSTS, ManageConnect.DEFAULT_KNOWN_HOSTS)), false));
		} catch (IOException e) {
			MailLog.LOG.log(System.Logger.Level.WARNING, "mail: Connect in Manage files is off, the known hosts file can't be used: " + e.getMessage());
		}
		FilesViewerWeb.install(ctx, new ManageFiles(ctx));
	}

	/**
	 * @return the user's folder in the FTP area when the user may manage files: the area is known, the user holds
	 *         the admin permission and has a usable {@code userRoot}; else null
	 */
	static String userRootOf(ServletContext ctx, UserRegistry registry, Requester requester, AuthenticationResult result) {
		if( ctx.getAttribute(AREA) == null ) {
			return null;
		}
		AuthorizationResult admin = registry.checkPermission(requester.loggedIn(result),
				new BasicParleyPermission(StandardPermissions.ADMIN, null), null);
		if( admin.getStatus() != AuthorizationResult.Status.ALLOWED ) {
			return null;
		}
		Object root = result.getPrincipal().getAttribute(FtpArea.USER_ROOT);
		if( root == null || root.toString().trim().isEmpty() || !FtpArea.usableRoot(root.toString()) ) {
			MailLog.LOG.log(System.Logger.Level.INFO, "mail: " + result.getPrincipal().getName() + " is an administrator with no usable "
					+ FtpArea.USER_ROOT + ": no Manage files");
			return null;
		}
		return root.toString();
	}

	/** true when the user's folder is the top of the FTP area: the primary domain's users have it (the suite's rule) */
	static boolean isTop(String userRoot) {
		for(String seg : userRoot.trim().replace('\\', '/').split("/")) {
			if( !seg.isEmpty() ) {
				return false;
			}
		}
		return true;
	}

	@Override
	public FilesAccess access(HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		Object ms = session == null ? null : session.getAttribute(AuthServlet.SESSION);
		if( !(ms instanceof MailSession) || ((MailSession) ms).filesRoot() == null ) {
			return null;
		}
		MailSession mail = (MailSession) ms;
		String csrf = (String) session.getAttribute(AuthServlet.CSRF);
		FtpArea area = (FtpArea) ctx.getAttribute(AREA);
		// (only an administrator of the primary domain, whose folder is the top of the FTP area, may connect elsewhere)
		ConnectPolicy connect = isTop(mail.filesRoot()) ? (ConnectPolicy) ctx.getAttribute(CONNECT) : null;
		return new FilesAccess() {

			@Override
			public ConnectPolicy getConnectPolicy() {
				return connect;
			}

			@Override
			public FavoritesStore getFavoritesStore() {
				// (in the user registry, as attributes of the user: they go when the user does)
				Object registry = ctx.getAttribute(MailWebListener.REGISTRY);
				return registry instanceof UserRegistry ? new RegistryFavorites((UserRegistry) registry, mail.user()) : null;
			}

			@Override
			public String getUser() {
				return mail.user();
			}

			@Override
			public String getCsrfToken() {
				return csrf;
			}

			@Override
			public List<FileRoot> getRoots() {
				try {
					FileSource top = area.filesOf(mail.filesRoot());
					return List.of(new FileRoot("FTP files", top, false));
				} catch (IOException e) {
					MailLog.LOG.log(System.Logger.Level.WARNING, "mail: the files of " + mail.user() + ": " + e.getMessage());
					return List.of();
				}
			}
		};
	}
}
