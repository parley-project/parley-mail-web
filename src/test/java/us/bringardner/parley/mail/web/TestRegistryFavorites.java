package us.bringardner.parley.mail.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.net.server.FileUserRegistry;

/** The Favorites of Manage files in the user registry: an attribute of the user for each */
public class TestRegistryFavorites {

	private FileSource dir;
	private FileUserRegistry registry;

	@BeforeEach
	public void setUp() throws Exception {
		dir = FileSourceFactory.getDefaultFactory().createTempDirectory("favs");
		FileSource file = dir.getChild("users.txt");
		try (OutputStream out = file.getOutputStream()) {
			out.write("ann@example.test , secret , READ|WRITE\nbob@example.test , secret , READ|WRITE\n".getBytes(StandardCharsets.UTF_8));
		}
		registry = new FileUserRegistry();
		registry.initialize(file);
	}

	@AfterEach
	public void tearDown() throws Exception {
		registry.close();
		for(FileSource f : dir.listFiles()) {
			f.delete();
		}
		dir.delete();
	}

	@Test
	void eachNameIsItsOwnAttributeAndEachUserHasTheirOwnList() throws Exception {
		RegistryFavorites ann = new RegistryFavorites(registry, "ann@example.test");
		RegistryFavorites bob = new RegistryFavorites(registry, "bob@example.test");
		ann.save("prod one", "{\"name\":\"prod one\",\"host\":\"h\",\"auth\":\"keyfile\",\"keyPath\":\"/.ssh/k\"}");
		ann.save("backup/2", "{\"name\":\"backup/2\"}");
		assertEquals(2, ann.load().size());
		assertTrue(registry.findPrincipal("ann@example.test").getAttributeNames().contains(RegistryFavorites.attributeOf("prod one")));
		assertEquals(0, bob.load().size(), "a list is the user's own");

		ann.save("prod one", "{\"name\":\"prod one\",\"host\":\"h2\"}");
		assertEquals(2, ann.load().size(), "the same name replaces");
		assertTrue(ann.load().stream().anyMatch(t -> t.contains("\"h2\"")));

		assertTrue(ann.remove("backup/2"));
		assertFalse(ann.remove("backup/2"));
		assertEquals(1, ann.load().size());
		assertEquals(0, bob.load().size());
	}

	@Test
	void otherAttributesOfTheUserAreNotFavoritesAndTooLongOnesAreRefused() throws Exception {
		RegistryFavorites ann = new RegistryFavorites(registry, "ann@example.test");
		ann.save("a", "{\"name\":\"a\"}");
		registry.apply(registry.findPrincipal("ann@example.test"), new us.bringardner.parley.iam.PrincipalChanges().setAttribute("ann@example.test", "alias.x", "true"));
		registry.apply(registry.findPrincipal("ann@example.test"), new us.bringardner.parley.iam.PrincipalChanges().setAttribute("ann@example.test", RegistryFavorites.PREFIX + "junk", "not-base64!"));
		assertEquals(1, ann.load().size(), "only the favorites' attributes are read");
		assertThrows(IOException.class, () -> ann.save("a", "x".repeat(RegistryFavorites.MAX_TEXT + 1)));
		assertThrows(IOException.class, () -> ann.save("n".repeat(RegistryFavorites.MAX_NAME), "{}"));
		assertEquals(1, ann.load().size());
	}

	@Test
	void aUserTheRegistryDoesNotKnowHasNoFavoritesAndKeepsNone() throws Exception {
		RegistryFavorites gone = new RegistryFavorites(registry, "gone@example.test");
		assertEquals(List.of(), gone.load());
		assertFalse(gone.remove("x"));
		assertThrows(IOException.class, () -> gone.save("x", "{}"));
		assertEquals(List.of(), gone.load());
	}
}
