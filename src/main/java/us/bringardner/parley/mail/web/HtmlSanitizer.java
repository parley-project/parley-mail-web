package us.bringardner.parley.mail.web;

import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/**
 * Makes the HTML of a mail safe to show: an allow-list of tags and attributes, no scripts, no styles that
 * load anything, links only to http, https and mailto, images only from the message itself ({@code cid:} parts,
 * which the caller turns into {@code data:} images) until the reader allows remote images. It is the first of two
 * defences: the page that shows the result is also served with a strict Content-Security-Policy in a sandboxed
 * frame.
 *
 * @author Tony Bringardner
 */
public final class HtmlSanitizer {

	/** What the sanitizer made of a mail */
	public static final class Result {
		public final String html;
		/** remote images that were left out (true: the reader can allow them) */
		public final boolean remoteImagesBlocked;

		Result(String html, boolean blocked) {
			this.html = html;
			this.remoteImagesBlocked = blocked;
		}
	}

	private static final Set<String> TAGS = Set.of("a", "abbr", "address", "b", "big", "blockquote", "br", "caption", "center",
			"cite", "code", "col", "colgroup", "dd", "div", "dl", "dt", "em", "font", "h1", "h2", "h3", "h4", "h5", "h6", "hr",
			"i", "img", "li", "ol", "p", "pre", "q", "s", "small", "span", "strike", "strong", "sub", "sup", "table", "tbody",
			"td", "tfoot", "th", "thead", "tr", "tt", "u", "ul");

	/** the tags whose content goes with them */
	private static final Set<String> DROP_WITH_CONTENT = Set.of("script", "style", "head", "title", "iframe", "frame", "frameset",
			"object", "embed", "applet", "noscript", "template", "svg", "math", "form", "select", "textarea", "button", "audio",
			"video", "canvas", "xmp", "plaintext", "noembed", "noframes");

	private static final Set<String> VOID = Set.of("br", "hr", "img", "col");

	private static final Set<String> ATTRIBUTES = Set.of("align", "valign", "width", "height", "bgcolor", "color", "face", "size",
			"colspan", "rowspan", "border", "cellpadding", "cellspacing", "dir", "lang", "title", "alt", "nowrap", "span");

	private final Function<String, String> cid;
	private final boolean remoteImages;

	/**
	 * @param cid          the {@code data:} URL for a content id ("cid:x" gives "x"), or null when the message has no such part
	 * @param remoteImages true to keep images from http and https
	 */
	public HtmlSanitizer(Function<String, String> cid, boolean remoteImages) {
		this.cid = cid;
		this.remoteImages = remoteImages;
	}

	public Result sanitize(String html) {
		StringBuilder out = new StringBuilder(html.length());
		boolean[] blocked = new boolean[1];
		int n = html.length();
		int i = 0;
		while( i < n ) {
			char c = html.charAt(i);
			if( c != '<' ) {
				out.append(c);
				i++;
				continue;
			}
			if( html.startsWith("<!--", i) ) {
				int end = html.indexOf("-->", i + 4);
				i = end < 0 ? n : end + 3;
				continue;
			}
			if( i + 1 < n && (html.charAt(i + 1) == '!' || html.charAt(i + 1) == '?') ) {
				int end = html.indexOf('>', i);
				i = end < 0 ? n : end + 1;
				continue;
			}
			boolean closing = i + 1 < n && html.charAt(i + 1) == '/';
			int nameStart = i + (closing ? 2 : 1);
			int j = nameStart;
			while( j < n && (Character.isLetterOrDigit(html.charAt(j))) ) {
				j++;
			}
			if( j == nameStart ) {
				// a "<" that starts no tag is text
				out.append("&lt;");
				i++;
				continue;
			}
			String name = html.substring(nameStart, j).toLowerCase(Locale.ROOT);
			int end = tagEnd(html, j);
			boolean closed = end <= n;
			String attrs = html.substring(j, closed ? end - 1 : n);
			if( !closed ) {
				end = n;
			}
			if( DROP_WITH_CONTENT.contains(name) ) {
				i = closing ? end : skipContent(html, name, end);
				continue;
			}
			if( TAGS.contains(name) ) {
				if( closing ) {
					if( !VOID.contains(name) ) {
						out.append("</").append(name).append('>');
					}
				} else {
					appendTag(out, name, attrs, blocked);
				}
			}
			i = end;
		}
		return new Result(out.toString(), blocked[0]);
	}

	/** the index after the ">" that ends the tag whose attributes start at FROM (quotes can hold a ">") */
	private static int tagEnd(String s, int from) {
		char quote = 0;
		for(int i = from; i < s.length(); i++) {
			char c = s.charAt(i);
			if( quote != 0 ) {
				if( c == quote ) {
					quote = 0;
				}
			} else if( c == '"' || c == '\'' ) {
				quote = c;
			} else if( c == '>' ) {
				return i + 1;
			}
		}
		return s.length() + 1;
	}

	/** the index after the closing tag of NAME (or the end of the mail when it has none) */
	private static int skipContent(String s, String name, int from) {
		String lower = s.toLowerCase(Locale.ROOT);
		int k = lower.indexOf("</" + name, from);
		if( k < 0 ) {
			return s.length();
		}
		int e = lower.indexOf('>', k);
		return e < 0 ? s.length() : e + 1;
	}

	private void appendTag(StringBuilder out, String name, String attrs, boolean[] blocked) {
		StringBuilder a = new StringBuilder();
		String href = null;
		String src = null;
		int i = 0;
		int n = attrs.length();
		while( i < n ) {
			char c = attrs.charAt(i);
			if( Character.isWhitespace(c) || c == '/' ) {
				i++;
				continue;
			}
			int s = i;
			while( i < n && !Character.isWhitespace(attrs.charAt(i)) && attrs.charAt(i) != '=' && attrs.charAt(i) != '/' ) {
				i++;
			}
			String an = attrs.substring(s, i).toLowerCase(Locale.ROOT);
			while( i < n && Character.isWhitespace(attrs.charAt(i)) ) {
				i++;
			}
			String value = "";
			if( i < n && attrs.charAt(i) == '=' ) {
				i++;
				while( i < n && Character.isWhitespace(attrs.charAt(i)) ) {
					i++;
				}
				if( i < n && (attrs.charAt(i) == '"' || attrs.charAt(i) == '\'') ) {
					char q = attrs.charAt(i++);
					int vs = i;
					while( i < n && attrs.charAt(i) != q ) {
						i++;
					}
					value = attrs.substring(vs, Math.min(i, n));
					i++;
				} else {
					int vs = i;
					while( i < n && !Character.isWhitespace(attrs.charAt(i)) ) {
						i++;
					}
					value = attrs.substring(vs, i);
				}
			}
			if( an.isEmpty() ) {
				continue;
			}
			if( an.equals("href") && name.equals("a") ) {
				href = value;
			} else if( an.equals("src") && name.equals("img") ) {
				src = value;
			} else if( an.equals("style") ) {
				String st = safeStyle(value);
				if( st != null ) {
					a.append(" style=\"").append(escape(st)).append('"');
				}
			} else if( ATTRIBUTES.contains(an) ) {
				a.append(' ').append(an).append("=\"").append(escape(decode(value))).append('"');
			}
		}
		if( name.equals("a") ) {
			String h = href == null ? null : safeLink(href);
			if( h != null ) {
				a.append(" href=\"").append(escape(h)).append("\" target=\"_blank\" rel=\"noopener noreferrer\"");
			}
		}
		if( name.equals("img") ) {
			String s = src == null ? null : safeImage(src, blocked);
			if( s == null ) {
				// an image that can't be shown is its alt text, or nothing
				return;
			}
			a.append(" src=\"").append(escape(s)).append('"');
		}
		out.append('<').append(name).append(a).append('>');
	}

	private String safeImage(String raw, boolean[] blocked) {
		String v = normalize(raw);
		String lower = v.toLowerCase(Locale.ROOT);
		if( lower.startsWith("cid:") ) {
			return cid == null ? null : cid.apply(v.substring(4));
		}
		if( lower.startsWith("data:image/png") || lower.startsWith("data:image/jpeg") || lower.startsWith("data:image/gif")
				|| lower.startsWith("data:image/webp") ) {
			return v;
		}
		if( lower.startsWith("http://") || lower.startsWith("https://") ) {
			if( remoteImages ) {
				return v;
			}
			blocked[0] = true;
		}
		return null;
	}

	private static String safeLink(String raw) {
		String v = normalize(raw);
		String lower = v.toLowerCase(Locale.ROOT);
		if( lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:") ) {
			return v;
		}
		return null;
	}

	/** a style attribute with nothing that loads or runs anything; null when it has */
	private static String safeStyle(String raw) {
		String v = decode(raw).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
		if( v.contains("url(") || v.contains("expression") || v.contains("@import") || v.contains("behavior")
				|| v.contains("javascript:") || v.contains("-moz-binding") || v.contains("position:fixed") || v.contains("\\") ) {
			return null;
		}
		return decode(raw);
	}

	/** decode the entities, then drop what a browser ignores in a URL (a "java&#x09;script:" is "javascript:") */
	private static String normalize(String raw) {
		String d = decode(raw);
		StringBuilder sb = new StringBuilder(d.length());
		for(int i = 0; i < d.length(); i++) {
			char c = d.charAt(i);
			if( c > 0x20 && c != 0x7f ) {
				sb.append(c);
			}
		}
		return sb.toString();
	}

	/** the numeric entities and the few named ones that matter in an attribute */
	static String decode(String s) {
		if( s.indexOf('&') < 0 ) {
			return s;
		}
		StringBuilder sb = new StringBuilder(s.length());
		int i = 0;
		while( i < s.length() ) {
			char c = s.charAt(i);
			if( c != '&' ) {
				sb.append(c);
				i++;
				continue;
			}
			int semi = s.indexOf(';', i);
			if( semi < 0 || semi - i > 10 ) {
				sb.append(c);
				i++;
				continue;
			}
			String ent = s.substring(i + 1, semi);
			String rep = null;
			try {
				if( ent.startsWith("#x") || ent.startsWith("#X") ) {
					rep = new String(Character.toChars(Integer.parseInt(ent.substring(2), 16)));
				} else if( ent.startsWith("#") ) {
					rep = new String(Character.toChars(Integer.parseInt(ent.substring(1))));
				} else {
					switch (ent.toLowerCase(Locale.ROOT)) {
					case "amp": rep = "&"; break;
					case "lt": rep = "<"; break;
					case "gt": rep = ">"; break;
					case "quot": rep = "\""; break;
					case "apos": rep = "'"; break;
					case "colon": rep = ":"; break;
					case "tab": rep = "\t"; break;
					case "newline": rep = "\n"; break;
					case "nbsp": rep = " "; break;
					default: break;
					}
				}
			} catch (IllegalArgumentException e) {
				rep = null;
			}
			if( rep == null ) {
				sb.append(c);
				i++;
			} else {
				sb.append(rep);
				i = semi + 1;
			}
		}
		return sb.toString();
	}

	static String escape(String s) {
		StringBuilder sb = new StringBuilder(s.length() + 8);
		for(int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
			case '&': sb.append("&amp;"); break;
			case '"': sb.append("&quot;"); break;
			case '<': sb.append("&lt;"); break;
			case '>': sb.append("&gt;"); break;
			default: sb.append(c);
			}
		}
		return sb.toString();
	}
}
