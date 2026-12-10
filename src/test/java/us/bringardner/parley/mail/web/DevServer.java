package us.bringardner.parley.mail.web;

import java.io.IOException;

import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.core.StandardContext;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.scan.StandardJarScanner;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;

/**
 * Runs the web application in an embedded Tomcat, straight from the project: Run As (or Debug As)
 * &gt; Java Application in Eclipse, then open http://localhost:8080/mail/. The settings are the system
 * properties and environment variables the suite uses ({@code parley.iam.registry} ...). The pages
 * (src/main/webapp) are served from the project, so a change to them shows on the next reload; the classes
 * come from the launch's class path. Tomcat's folders are on the local disk (FileProxies): Tomcat reads
 * them itself, by their paths.
 *
 * @author Tony Bringardner
 */
public final class DevServer {

	static {
		// Parley's file sources have a URL handler factory of their own: Tomcat's must not take its place
		org.apache.catalina.webresources.TomcatURLStreamHandlerFactory.disable();
	}

	private final Tomcat tomcat = new Tomcat();
	private final Context context;

	public DevServer(int port, String contextPath, FileSource webapp, FileSource baseDir) {
		tomcat.setBaseDir(baseDir.getAbsolutePath());
		tomcat.setPort(port);
		tomcat.getConnector(); // make the HTTP connector
		context = tomcat.addWebapp(contextPath, webapp.getAbsolutePath());
		// one copy of every class: all from the launch's class path (as one war would have them)
		context.setParentClassLoader(DevServer.class.getClassLoader());
		((StandardContext) context).setDelegate(true);
		StandardJarScanner scanner = (StandardJarScanner) context.getJarScanner();
		scanner.setScanClassPath(false);
		scanner.setScanManifest(false);
	}

	public void start() throws LifecycleException {
		tomcat.start();
	}

	public void stop() throws LifecycleException {
		tomcat.stop();
		tomcat.destroy();
	}

	public int getPort() {
		return tomcat.getConnector().getLocalPort();
	}

	public Context getContext() {
		return context;
	}

	/** The project's src/main/webapp (the working directory is the project in Eclipse and Maven). */
	public static FileSource webappDirectory() throws IOException {
		FileSource f = FileSourceFactory.fileProxyFactory.createFileSource("src/main/webapp");
		if( !f.isDirectory() ) {
			throw new IllegalStateException("Run DevServer with the parley-mail-web project as the working directory (can't find " + f.getAbsolutePath() + ")");
		}
		return f;
	}

	public static void main(String[] args) throws Exception {
		int port = Integer.getInteger("port", 8080);
		String path = System.getProperty("contextPath", "/mail");
		FileSource base = FileSourceFactory.fileProxyFactory.getTempDirectory().getChild("parley-mail-web-tomcat");
		DevServer server = new DevServer(port, path, webappDirectory(), base);
		server.start();
		System.out.println("Parley Mail: http://localhost:" + server.getPort() + path + "/");
		server.tomcat.getServer().await();
	}
}
