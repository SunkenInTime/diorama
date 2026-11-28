package dev.diorama.test;

import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.TrackedPlayers;
import dev.diorama.bake.TileKey;
import dev.diorama.render.Radar;
import dev.diorama.share.FarPlayers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * Teammates on the map from any distance, on a real server with Diorama (opt-in: {@code
 * far-players}, with {@code --env DIORAMA_REAL_SERVER=1}; with {@code --mods ftb} it has FTB Teams).
 * A second player stands 600 blocks away, far past what the game sends: a vanilla client, or with
 * FTB's mods a second game with them ({@link SecondPlayer}).
 *
 * <ul>
 * <li>The server adds {@code far-players=team} to its settings file. With that, and the two in no
 *     team together, the map shows no one.
 * <li>With FTB Teams: the player makes a party with its own command and the other is added to it.
 *     Now the map has them where they stand, follows them when they move, drops them while they're
 *     in the Nether, and drops them when they leave the party.
 * <li>With Open Parties and Claims ({@code --mods opac}): the same with its party, joined by the
 *     other player's own command, and each player's own setting for sharing and receiving locations.
 * <li>{@code far-players=everyone} shows them with no team at all, and {@code off} no one.
 * </ul>
 */
final class FarPlayersTest {
	private static final String OTHER = "Alice";
	private static final int FAR = 600;

	private FarPlayersTest() {
	}

	static void run(ClientGameTestContext context) {
		if (System.getenv("DIORAMA_REAL_SERVER") == null) {
			throw new AssertionError("far-players needs a real server: run it with --env DIORAMA_REAL_SERVER=1");
		}
		Path home = Path.of(System.getProperty("user.home"), "real-servers", System.getenv("DIORAMA_NODE"));
		Path config = home.resolve("config").resolve("diorama-server.properties");
		boolean ftb = context.computeOnClient(mc -> dev.diorama.compat.FtbChunks.installed());
		boolean opac = context.computeOnClient(mc -> dev.diorama.compat.OpenPartiesAndClaims.installed());
		boolean modded = ftb || opac;
		List<String> wrong = new ArrayList<>();
		Settings.NameTags names = context.computeOnClient(mc -> Settings.get().playerNames);
		context.runOnClient(mc -> Settings.get().playerNames = Settings.NameTags.ALWAYS);

		// As a server owner finds it: nothing set.
		delete(config);
		try (RealServer server = RealServer.start(true)) {
			// Written as the server finishes starting, which is when the test hears it's up.
			for (int i = 0; i < 40 && !(Files.exists(config) && read(config).contains("\nfar-players=team\n")); i++) {
				context.waitTicks(5);
			}
			if (!Files.exists(config) || !read(config).contains("\nfar-players=team\n")) {
				wrong.add("the server didn't add far-players=team to its settings file:\n" + (Files.exists(config) ? read(config) : "(no file)"));
			}
			server.command("time set noon");
			server.join(context);
			String me = context.computeOnClient(mc -> mc.player.getScoreboardName());
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 50, 2400);
			int[] at = context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getY(), mc.player.blockPosition().getZ()});
			AutoCloseable other = joins(server, modded);
			server.command("gamemode creative " + OTHER);
			int x = at[0] + FAR;
			server.commandAndWait("tp " + OTHER + " " + x + " 200 " + at[2], "Teleported " + OTHER, 120);
			// Long enough for several sends: the two share no team.
			context.waitTicks(100);
			expect(wrong, far(context) == null, "with far-players=team and no team, the map has " + OTHER + " at " + far(context));
			expect(wrong, context.computeOnClient(mc -> TrackedPlayers.fromDiorama().isEmpty()), "with far-players=team and no team, the server says where someone is");
			photograph(context, at, "far-players-01-no-team");

			if (ftb) {
				context.runOnClient(mc -> mc.getConnection().sendCommand("ftbteams party create Crew"));
				// The party's name for commands ends in the start of its ID, which is its file's name.
				Path parties = home.resolve("world").resolve("ftbteams").resolve("party");
				String[] id = {null};
				for (int i = 0; i < 20 && id[0] == null; i++) {
					server.commandAndWait("save-all flush", "Saved the game", 300);
					if (Files.isDirectory(parties)) {
						try (Stream<Path> files = Files.list(parties)) {
							id[0] = files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".snbt")).findFirst().orElse(null);
						} catch (IOException e) {
							throw new UncheckedIOException(e);
						}
					}
				}
				if (id[0] == null) {
					throw new AssertionError("FTB Teams saved no party after /ftbteams party create Crew, in " + parties);
				}
				String party = "Crew#" + id[0].substring(0, 8);
				// One of the two is this version's spelling; the other isn't a command.
				server.command("ftbteams force-add " + party + " " + OTHER + "\nftbteams force add " + party + " " + OTHER);
				waitForFar(context, x, at[2], "after joining " + me + "'s FTB party", wrong);
				photograph(context, at, "far-players-02-ftb-party");

				server.commandAndWait("tp " + OTHER + " " + (x - 200) + " 200 " + (at[2] + 150), "Teleported " + OTHER, 120);
				waitForFar(context, x - 200, at[2] + 150, "after moving", wrong);
				photograph(context, at, "far-players-03-moved");

				server.command("execute in minecraft:the_nether run tp " + OTHER + " 0 200 0");
				waitForNone(context, "in the Nether", wrong);
				server.command("execute in minecraft:overworld run tp " + OTHER + " " + x + " 200 " + at[2]);
				waitForFar(context, x, at[2], "back in the Overworld", wrong);

				server.command("ftbteams force-remove " + party + " " + OTHER + "\nftbteams force remove " + party + " " + OTHER);
				waitForUntold(context, "out of the party", wrong);
			}
			if (opac) {
				SecondPlayer alice = (SecondPlayer) other;
				context.runOnClient(mc -> mc.getConnection().sendCommand("oparties create"));
				context.waitTicks(40);
				context.runOnClient(mc -> mc.getConnection().sendCommand("oparties member invite " + OTHER));
				// The invitation is accepted by the party's ID, which the owner's own game knows.
				String[] id = {null};
				try {
					context.waitFor(mc -> (id[0] = opacParty()) != null, 600);
				} catch (AssertionError e) {
					throw new AssertionError("Open Parties and Claims made no party after /oparties create", e);
				}
				alice.command("oparties join " + id[0]);
				waitForFar(context, x, at[2], "after joining " + me + "'s party", wrong);
				photograph(context, at, "far-players-02-opac-party");

				server.commandAndWait("tp " + OTHER + " " + (x - 200) + " 200 " + (at[2] + 150), "Teleported " + OTHER, 120);
				waitForFar(context, x - 200, at[2] + 150, "after moving", wrong);
				photograph(context, at, "far-players-03-moved");

				// Their own setting, "Share Location With Party", which Xaero's Minimap follows too.
				alice.command("opac player-config set parties.shareLocationWithParty false");
				waitForUntold(context, "not sharing their location with the party", wrong);
				alice.command("opac player-config set parties.shareLocationWithParty true");
				waitForFar(context, x - 200, at[2] + 150, "sharing their location again", wrong);
				// And the player's own, "Receive Locations From Party".
				context.runOnClient(mc -> mc.getConnection().sendCommand("opac player-config set parties.receiveLocationsFromParty false"));
				waitForUntold(context, "in the party of a player who receives no locations", wrong);
				context.runOnClient(mc -> mc.getConnection().sendCommand("opac player-config set parties.receiveLocationsFromParty true"));
				waitForFar(context, x - 200, at[2] + 150, "with locations received again", wrong);

				alice.command("oparties leave");
				waitForUntold(context, "out of the party", wrong);
			}
			leaves(other);
			RealServer.leave(context);
		}

		// Everyone, the owner's pick: no team needed.
		write(config, "far-players=everyone\n");
		try (RealServer server = RealServer.start(true)) {
			server.join(context);
			int[] at = context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getY(), mc.player.blockPosition().getZ()});
			AutoCloseable other = joins(server, modded);
			server.command("gamemode creative " + OTHER);
			server.commandAndWait("tp " + OTHER + " " + (at[0] + FAR) + " 200 " + at[2], "Teleported " + OTHER, 120);
			waitForFar(context, at[0] + FAR, at[2], "with far-players=everyone", wrong);
			photograph(context, at, "far-players-04-everyone");
			leaves(other);
			waitForUntold(context, "offline", wrong);
			RealServer.leave(context);
		}

		write(config, "far-players=off\n");
		try (RealServer server = RealServer.start(true)) {
			server.join(context);
			int[] at = context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getY(), mc.player.blockPosition().getZ()});
			AutoCloseable other = joins(server, modded);
			server.command("gamemode creative " + OTHER);
			server.commandAndWait("tp " + OTHER + " " + (at[0] + FAR) + " 200 " + at[2], "Teleported " + OTHER, 120);
			context.waitTicks(100);
			expect(wrong, far(context) == null, "with far-players=off, the map has " + OTHER + " at " + far(context));
			expect(wrong, context.computeOnClient(mc -> TrackedPlayers.fromDiorama().isEmpty()), "with far-players=off, the server says where someone is");
			leaves(other);
			RealServer.leave(context);
		}

		delete(config);
		context.runOnClient(mc -> Settings.get().playerNames = names);
		if (!wrong.isEmpty()) {
			throw new AssertionError("Players shown from afar are wrong:\n" + String.join("\n", wrong));
		}
	}

	/**
	 * {@code far-players-lan}: a singleplayer world opened to LAN, with a second game like this one
	 * ({@link SecondPlayer}) joining it and standing 600 blocks away. As on a server, by the same
	 * rule, with no settings file unless a modpack put one there.
	 *
	 * <ul>
	 * <li>Before the world is open, far players don't wake the host's server, though they run. It
	 *     writes no settings file of its own.
	 * <li>Opened, the server looks who to tell, and the host's own Diorama listens.
	 * <li>Open, with no file: teammates only. With no team, the map shows no one; with FTB Teams
	 *     ({@code --mods ftb}), the host makes a party and the other joins it: the map has them, and
	 *     drops them when they leave it.
	 * <li>With {@code far-players=everyone} in the file, as a modpack might ship it: the map has
	 *     them with no team at all, the other's own map has the host, and once they leave the map
	 *     drops them.
	 * </ul>
	 *
	 * The second game, and so everything with the other player in it, runs on Fabric only: it's this
	 * game started again, which only Fabric's launch allows as it is ({@link Puppet#WORKS}).
	 */
	static void lan(ClientGameTestContext context) {
		Path config = context.computeOnClient(mc -> mc.gameDirectory.toPath().resolve("config").resolve("diorama-server.properties"));
		String before = Files.exists(config) ? read(config) : null;
		boolean ftb = ftbTeams();
		List<String> wrong = new ArrayList<>();
		Settings.NameTags names = context.computeOnClient(mc -> Settings.get().playerNames);
		context.runOnClient(mc -> Settings.get().playerNames = Settings.NameTags.ALWAYS);
		try {
			delete(config);
			try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(false).create()) {
				int[] at = arrive(context, world);
				if (ftb) {
					// Running, as FTB Teams is there, but alone in singleplayer: the server isn't woken.
					context.waitTicks(60);
					int wakes = world.getServer().computeOnServer(FarPlayers::wakes);
					expect(wrong, wakes == 0, "singleplayer, not open to LAN, had its server look for far players " + wakes + " times (-1: none running)");
				}
				expect(wrong, !Files.exists(config), "singleplayer wrote a diorama-server.properties of its own:\n" + (Files.exists(config) ? read(config) : ""));
				if (Puppet.WORKS) {
					try (SecondPlayer other = joinLan(context, world, openLan(world))) {
						int x = at[0] + FAR;
						world.getServer().runCommand("gamemode creative " + OTHER);
						world.getServer().runCommand("tp " + OTHER + " " + x + " 200 " + at[2]);
						context.waitTicks(100);
						expect(wrong, far(context) == null, "on LAN with no team, the map has " + OTHER + " at " + far(context));
						expect(wrong, context.computeOnClient(mc -> TrackedPlayers.fromDiorama().isEmpty()), "on LAN with no team, the host's server says where someone is");
						photograph(context, at, "far-players-lan-01-no-team");
						if (ftb) {
							ftbParty(context, world, other, x, at, wrong);
						}
					}
				}
			}

			// A modpack's file: everyone.
			write(config, "far-players=everyone\n");
			try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(false).create()) {
				int[] at = arrive(context, world);
				context.waitTicks(60);
				int wakes = world.getServer().computeOnServer(FarPlayers::wakes);
				expect(wrong, wakes == 0, "with far-players=everyone, singleplayer not open to LAN had its server look for far players " + wakes + " times (-1: none running)");
				int port = openLan(world);
				context.waitTicks(20);
				int opened = world.getServer().computeOnServer(FarPlayers::wakes);
				expect(wrong, opened > 0, "open to LAN, the host's server never looked for far players");
				java.util.UUID host = context.computeOnClient(mc -> mc.player.getUUID());
				expect(wrong, world.getServer().computeOnServer(FarPlayers::listeners).contains(host), "open to LAN, the host's own Diorama isn't told about far players");
				if (Puppet.WORKS) {
					try (SecondPlayer other = joinLan(context, world, port)) {
						world.getServer().runCommand("gamemode creative " + OTHER);
						world.getServer().runCommand("tp " + OTHER + " " + (at[0] + FAR) + " 200 " + at[2]);
						waitForFar(context, at[0] + FAR, at[2], "on LAN with far-players=everyone", wrong);
						photograph(context, at, "far-players-lan-03-everyone");
						guestSeesHost(context, other, wrong);
					}
					waitForUntold(context, "gone from the LAN world", wrong);
				}
			}
		} finally {
			if (before == null) {
				delete(config);
			} else {
				write(config, before);
			}
			context.runOnClient(mc -> Settings.get().playerNames = names);
		}
		if (!wrong.isEmpty()) {
			throw new AssertionError("Players shown from afar on LAN are wrong:\n" + String.join("\n", wrong));
		}
	}

	private static boolean ftbTeams() {
		try {
			Class.forName("dev.ftb.mods.ftbteams.api.FTBTeamsAPI");
			return true;
		} catch (ClassNotFoundException e) {
			return false;
		}
	}

	/** The host makes an FTB party and the other joins it: the map has them; once they leave, it drops them. */
	private static void ftbParty(ClientGameTestContext context, TestSingleplayerContext world, SecondPlayer other, int x, int[] at, List<String> wrong) {
		context.runOnClient(mc -> mc.getConnection().sendCommand("ftbteams party create Crew"));
		Path parties = world.getServer().computeOnServer(s -> s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)).resolve("ftbteams").resolve("party");
		String id = null;
		for (int i = 0; i < 20 && id == null; i++) {
			world.getServer().runCommand("save-all flush");
			context.waitTicks(20);
			if (Files.isDirectory(parties)) {
				try (Stream<Path> files = Files.list(parties)) {
					id = files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".snbt")).findFirst().orElse(null);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			}
		}
		if (id == null) {
			throw new AssertionError("FTB Teams saved no party after /ftbteams party create Crew, in " + parties);
		}
		// The party's name for commands ends in the start of its ID, which is its file's name.
		String party = "Crew#" + id.substring(0, 8);
		// As players do it: the host invites, the other accepts. FTB Teams for 1.20.1 has no
		// force-add; later ones have it under one of two spellings, which go too in case the
		// invitation's spelling changed.
		context.runOnClient(mc -> mc.getConnection().sendCommand("ftbteams party invite " + OTHER));
		context.waitTicks(20);
		other.command("ftbteams party join " + party);
		world.getServer().runCommand("ftbteams force-add " + party + " " + OTHER);
		world.getServer().runCommand("ftbteams force add " + party + " " + OTHER);
		waitForFar(context, x, at[2], "on LAN, after joining the host's FTB party", wrong);
		photograph(context, at, "far-players-lan-02-ftb-party");
		other.command("ftbteams party leave");
		waitForUntold(context, "out of the host's party", wrong);
	}

	/** The other player's own map has the host where they stand, 600 blocks from them: the guest's side, asked of their game. */
	private static void guestSeesHost(ClientGameTestContext context, SecondPlayer other, List<String> wrong) {
		String host = context.computeOnClient(mc -> mc.player.getScoreboardName() + " " + mc.player.blockPosition().getX() + " " + mc.player.blockPosition().getZ());
		String seen = null;
		for (int i = 0; i < 10 && (seen == null || !seen.lines().anyMatch(host::equals)); i++) {
			seen = other.farPlayers(() -> context.waitTicks(10));
		}
		if (seen == null || !seen.lines().anyMatch(host::equals)) {
			wrong.add(OTHER + "'s own map should have the host from afar as \"" + host + "\"; it has " + (seen == null ? "(no answer)" : "\"" + seen.strip() + "\""));
		}
	}

	/** In the new world with the map filled in near the player; where they stand. */
	private static int[] arrive(ClientGameTestContext context, TestSingleplayerContext world) {
		world.getServer().runCommand("time set noon");
		context.waitFor(mc -> mc.player != null && MapSession.get() != null && MapSession.get().map().chunkCount() > 50, 2400);
		return context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getY(), mc.player.blockPosition().getZ()});
	}

	/**
	 * Opens the world to LAN, as Open to LAN does, and returns its port. The test's players have no
	 * accounts, so the world lets in players without one.
	 */
	private static int openLan(TestSingleplayerContext world) {
		int port;
		try (java.net.ServerSocket free = new java.net.ServerSocket(0)) {
			port = free.getLocalPort();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		world.getServer().runOnServer(s -> s.setUsesAuthentication(false));
		// One of the two is this version's: the game mode went from the command in 26.x.
		world.getServer().runCommand("publish true " + port);
		world.getServer().runCommand("publish true creative " + port);
		if (!world.getServer().computeOnServer(s -> s.isPublished())) {
			throw new AssertionError("/publish didn't open the world to LAN on port " + port);
		}
		return port;
	}

	/** The other player joins the world open to LAN on {@code port}. */
	private static SecondPlayer joinLan(ClientGameTestContext context, TestSingleplayerContext world, int port) {
		SecondPlayer other = SecondPlayer.start(OTHER, port);
		other.waitUntil(() -> world.getServer().computeOnServer(s -> s.getPlayerList().getPlayerByName(OTHER) != null), () -> context.waitTicks(20));
		return other;
	}

	/**
	 * The other player joins: a vanilla client, or with the server's mods a second game like this
	 * one, since a server with FTB's mods turns a vanilla client away.
	 */
	private static AutoCloseable joins(RealServer server, boolean modded) {
		if (modded) {
			return SecondPlayer.join(OTHER, server);
		}
		server.vanillaPlayerJoins(OTHER);
		return () -> server.vanillaPlayerLeaves(OTHER);
	}

	/** The ID of the party this player is in, from Open Parties and Claims in this game; null for none. */
	private static String opacParty() {
		try {
			Object api = Class.forName("xaero.pac.client.api.OpenPACClientAPI").getMethod("get").invoke(null);
			Object storage = api.getClass().getMethod("getClientPartyStorage").invoke(api);
			Object party = Class.forName("xaero.pac.client.parties.party.api.IClientPartyStorageAPI").getMethod("getParty").invoke(storage);
			return party == null ? null : Class.forName("xaero.pac.common.parties.party.api.IPartyAPI").getMethod("getId").invoke(party).toString();
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static void leaves(AutoCloseable other) {
		try {
			other.close();
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	/** Where the map's radar would draw the other player though the client hasn't loaded them: "x, z", or null. */
	private static String far(ClientGameTestContext context) {
		return context.computeOnClient(mc -> TrackedPlayers.unloaded(mc.level).stream()
			.filter(player -> player.getScoreboardName().equals(OTHER))
			.map(player -> player.blockPosition().getX() + ", " + player.blockPosition().getZ())
			.findFirst().orElse(null));
	}

	private static void waitForFar(ClientGameTestContext context, int x, int z, String when, List<String> wrong) {
		try {
			context.waitFor(mc -> (x + ", " + z).equals(TrackedPlayers.unloaded(mc.level).stream()
				.filter(player -> player.getScoreboardName().equals(OTHER))
				.map(player -> player.blockPosition().getX() + ", " + player.blockPosition().getZ())
				.findFirst().orElse(null)), 2400);
		} catch (AssertionError e) {
			wrong.add(OTHER + " should be on the map at " + x + ", " + z + " " + when + "; the map has them at " + far(context));
		}
	}

	private static void waitForNone(ClientGameTestContext context, String why, List<String> wrong) {
		try {
			context.waitFor(mc -> TrackedPlayers.unloaded(mc.level).stream().noneMatch(player -> player.getScoreboardName().equals(OTHER)), 2400);
		} catch (AssertionError e) {
			wrong.add(OTHER + " is " + why + " and still on the map at " + far(context));
		}
	}

	/** As {@link #waitForNone}, and the server has stopped saying where anyone is: not only undrawn, but untold. */
	private static void waitForUntold(ClientGameTestContext context, String why, List<String> wrong) {
		waitForNone(context, why, wrong);
		try {
			context.waitFor(mc -> TrackedPlayers.fromDiorama().isEmpty(), 200);
		} catch (AssertionError e) {
			wrong.add(OTHER + " is " + why + " and the server still says where " + context.computeOnClient(mc -> TrackedPlayers.fromDiorama()) + " is");
		}
	}

	/** The map over both players, and whether its radar has the other one. */
	private static void photograph(ClientGameTestContext context, int[] at, String name) {
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> {
			if (mc.gui.screen() instanceof MapScreen screen) {
				screen.lookAt(Projection.u(at[0] + FAR / 2.0, at[2]), Projection.v(at[0] + FAR / 2.0, at[1], at[2]), 0.6, TileKey.SURFACE);
			}
		});
		context.waitTicks(20);
		context.getInput().setCursorPos(0, 0);
		context.waitTicks(3);
		context.takeScreenshot(name);
		boolean drawn = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).blips().stream()
			.anyMatch(blip -> blip.kind() == Radar.Kind.PLAYER && blip.entity().getScoreboardName().equals(OTHER)));
		boolean tracked = far(context) != null;
		context.setScreen(() -> null);
		if (drawn != tracked) {
			throw new AssertionError("In " + name + " the map " + (drawn ? "draws " : "doesn't draw ") + OTHER + ", and the server " + (tracked ? "says" : "doesn't say") + " where they are");
		}
	}

	private static void expect(List<String> wrong, boolean right, String otherwise) {
		if (!right) {
			wrong.add(otherwise);
		}
	}

	private static String read(Path file) {
		try {
			return Files.readString(file);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void write(Path file, String text) {
		try {
			Files.createDirectories(file.getParent());
			Files.writeString(file, text);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void delete(Path file) {
		try {
			Files.deleteIfExists(file);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
