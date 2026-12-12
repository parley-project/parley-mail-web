package us.bringardner.parley.mail.web;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.TreeSet;

import us.bringardner.parley.files.viewer.web.FavoritesStore;
import us.bringardner.parley.iam.ParleyPrincipal;
import us.bringardner.parley.iam.PrincipalChanges;
import us.bringardner.parley.iam.UserRegistry;

/**
 * The Favorites of Manage files, kept in the user registry as attributes of the user: one attribute for each
 * favorite, {@code viewer.favorite.<name>}, holding the favorite's JSON as base64 (the file registry keeps no ',' or '=' in a value, and base64url has neither). They belong to the user, so they go when
 * the user does. The user writes their own attributes, as for the aliases of the account page. A favorite never holds a
 * password or a key (the viewer sees to that).
 *
 * @author Tony Bringardner
 */
class RegistryFavorites implements FavoritesStore {

	/** the start of the name of the attribute of a favorite */
	static final String PREFIX = "viewer.favorite.";
	/** most that the registry's attribute keeps (the JDBC registry: 4000) */
	static final int MAX_VALUE = 4000;
	/** most that a favorite's JSON may be (base64 is a third longer) */
	static final int MAX_TEXT = MAX_VALUE / 4 * 3;
	/** most that the registry's attribute name keeps (the JDBC registry: 320) */
	static final int MAX_NAME = 320;

	private final UserRegistry registry;
	private final String user;

	RegistryFavorites(UserRegistry registry, String user) {
		this.registry = registry;
		this.user = user;
	}

	static String attributeOf(String name) {
		return PREFIX + URLEncoder.encode(name, StandardCharsets.UTF_8);
	}

	private ParleyPrincipal principal() throws IOException {
		ParleyPrincipal p = registry.findPrincipal(user);
		return p != null && p.getKind() == UserRegistry.Kind.USER ? p : null;
	}

	@Override
	public List<String> load() throws IOException {
		ParleyPrincipal p = principal();
		List<String> ret = new ArrayList<>();
		if( p != null ) {
			for(String attr : new TreeSet<>(p.getAttributeNames())) {
				Object v = p.getAttribute(attr);
				if( attr.startsWith(PREFIX) && v != null ) {
					try {
						ret.add(new String(Base64.getUrlDecoder().decode(v.toString()), StandardCharsets.UTF_8));
					} catch (IllegalArgumentException e) {
						// (not written by the viewer: left alone)
					}
				}
			}
		}
		return ret;
	}

	@Override
	public void save(String name, String place) throws IOException {
		String attr = attributeOf(name);
		if( attr.length() > MAX_NAME ) {
			throw new IOException("That name is too long for a favorite");
		}
		byte[] text = place.getBytes(StandardCharsets.UTF_8);
		if( text.length > MAX_TEXT ) {
			throw new IOException("That favorite is too long to keep");
		}
		change(attr, Base64.getUrlEncoder().withoutPadding().encodeToString(text));
	}

	@Override
	public boolean remove(String name) throws IOException {
		ParleyPrincipal p = principal();
		String attr = attributeOf(name);
		if( p == null || p.getAttribute(attr) == null ) {
			return false;
		}
		change(attr, null);
		return true;
	}

	private void change(String attr, String value) throws IOException {
		ParleyPrincipal p = principal();
		if( p == null ) {
			throw new IOException("The user list does not know you");
		}
		try {
			if( !registry.apply(p, new PrincipalChanges().setAttribute(p.getName(), attr, value)) ) {
				throw new IOException("The user list does not let you keep favorites");
			}
		} catch (IllegalArgumentException e) {
			throw new IOException("The user list can't keep that favorite");
		}
	}
}
