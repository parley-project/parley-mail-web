package us.bringardner.parley.mail.web;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletResponse;

/**
 * The headers every answer has: no sniffing of types, no referrer, framed only by this site (the sandboxed frame
 * that shows a message), and a Content-Security-Policy that lets the pages load only from this site. The
 * servlets that show a message's HTML or an attachment set a policy of their own, stricter still. Nothing is used from
 * a browser's cache without asking the server first (Cache-Control: no-cache).
 *
 * @author Tony Bringardner
 */
public class SecurityHeaders implements Filter {

	static final String POLICY = "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-src 'self'; "
			+ "connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

	@Override
	public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
		if( response instanceof HttpServletResponse ) {
			HttpServletResponse r = (HttpServletResponse) response;
			r.setHeader("X-Content-Type-Options", "nosniff");
			r.setHeader("Referrer-Policy", "no-referrer");
			r.setHeader("X-Frame-Options", "SAMEORIGIN");
			r.setHeader("Content-Security-Policy", POLICY);
			// a browser asks the server before it shows a page it kept, so a new version is seen at once (the ETag makes the ask cheap);
			// a servlet that sends an attachment can set a policy of its own
			r.setHeader("Cache-Control", "no-cache");
		}
		chain.doFilter(request, response);
	}
}
