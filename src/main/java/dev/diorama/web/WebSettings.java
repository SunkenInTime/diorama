package dev.diorama.web;

import dev.diorama.Diorama;
import dev.diorama.share.ServerProperties;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import org.jspecify.annotations.Nullable;

/**
 * The web map's settings, from {@code config/diorama-server.properties}, beside the shared map's.
 *
 * @param enabled whether the server draws the web map at all (off unless the owner turns it on)
 * @param port the built-in web server's port; 0 for none, when another web server serves the folder
 * @param address the address the built-in web server listens on; empty for every address
 * @param folder where the tiles go; null for {@code diorama-web} in the world folder
 * @param everyChunk whether every finished chunk is drawn, rather than only land players spent time near
 * @param players whether the page shows where online players are
 * @param claims whether the page shows FTB Chunks' and Open Parties and Claims' land claims
 */
public record WebSettings(boolean enabled, int port, String address, @Nullable Path folder, boolean everyChunk, boolean players, boolean claims) {
	public static final String FILE = ServerProperties.FILE;
	public static final int DEFAULT_PORT = 8100;
	public static final WebSettings DEFAULTS = new WebSettings(false, DEFAULT_PORT, "", null, false, true, true);

	/** Reads the settings from {@code configFolder}, adding the web map's to the file if it lacks them. */
	public static WebSettings load(Path configFolder) {
		Path file = ServerProperties.path(configFolder);
		Properties properties = ServerProperties.load(
			configFolder,
			SETTINGS,
			true,
			e -> Diorama.LOGGER.warn("Couldn't read the web map settings in {}; the web map stays off", file, e),
			e -> Diorama.LOGGER.warn("Couldn't add the web map settings to {}", file, e)
		);
		if (properties == null) {
			return DEFAULTS;
		}
		if (!properties.containsKey("web-map")) {
			return DEFAULTS;
		}
		boolean enabled = properties.getProperty("web-map", "false").trim().equalsIgnoreCase("true");
		int port = DEFAULT_PORT;
		String portText = properties.getProperty("web-map-port", String.valueOf(DEFAULT_PORT)).trim();
		try {
			port = Integer.parseInt(portText);
			if (port < 0 || port > 65535) {
				throw new NumberFormatException();
			}
		} catch (NumberFormatException e) {
			Diorama.LOGGER.warn("web-map-port in {} is {}, which isn't a port; using {}", file, portText, DEFAULT_PORT);
			port = DEFAULT_PORT;
		}
		String address = properties.getProperty("web-map-address", "").trim();
		String folderText = properties.getProperty("web-map-folder", "").trim();
		Path folder = folderText.isEmpty() ? null : Path.of(folderText);
		boolean everyChunk = properties.getProperty("share-land", "visited").trim().toLowerCase(Locale.ROOT).equals("generated");
		boolean players = !properties.getProperty("web-map-players", "true").trim().equalsIgnoreCase("false");
		boolean claims = !properties.getProperty("web-map-claims", "true").trim().equalsIgnoreCase("false");
		return new WebSettings(enabled, port, address, folder, everyChunk, players, claims);
	}

	/** Each of the web map's settings: its key, what it means, its default. */
	private static final List<ServerProperties.Entry> SETTINGS = List.of(
		new ServerProperties.Entry("web-map", """
			# The web map: this server draws its map, in vanilla colours, for anyone to see in a browser.
			# Off unless set to true. It covers the same land as the shared map (share-land).
			""", "false"),
		new ServerProperties.Entry("web-map-port", """
			# The port of the web map's own web server, at http://<this server>:<port>/. Set it to 0
			# to only write the map's files to web-map-folder, for a web server of your own to serve.
			""", Integer.toString(DEFAULT_PORT)),
		new ServerProperties.Entry("web-map-address", """
			# The address the web map's server listens on: empty for every address, or 127.0.0.1 to
			# reach it only through a web server of your own on this machine.
			""", ""),
		new ServerProperties.Entry("web-map-folder", """
			# Where the web map's files go. Empty: diorama-web in the world folder.
			""", ""),
		new ServerProperties.Entry("web-map-players", """
			# true: the web map shows where online players are, with their names. Anyone sneaking,
			# invisible or spectating isn't shown, and no one is while radar-allowed is false.
			# false: the web map shows no players. Players come from the web map's own web server
			# (web-map-port), never from a file; behind a web server of your own, pass /players.json
			# on to that port.
			""", "true"),
		new ServerProperties.Entry("web-map-claims", """
			# true: the web map shows land claimed with FTB Chunks or Open Parties and Claims, in each
			# owner's colour and with their name, as the map in the game does. Only claims every player
			# is shown in the game: not an FTB team's whose claim visibility isn't public, nor other
			# players' while Open Parties and Claims' claimsSynchronization isn't ALL. They come from
			# Diorama's own web server (web-map-port), never from a file; behind a web server of your
			# own, pass /claims.json on to that port.
			# false: no claims on the web map.
			""", "true")
	);
}
