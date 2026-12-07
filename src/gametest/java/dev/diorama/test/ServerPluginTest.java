package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.ServerRules;
import dev.diorama.Settings;
import dev.diorama.addon.AddonLayers;
import dev.diorama.bake.BlockLooks;
import dev.diorama.bake.Looks;
import dev.diorama.bake.TileKey;
import dev.diorama.render.Radar;
import dev.diorama.serverapi.ServerApi;
import dev.diorama.serverapi.ServerFilters;
import dev.diorama.serverapi.ServerMarkers;
import dev.diorama.serverapi.ServerOverlays;
import dev.diorama.serverapi.ServerRadar;
import dev.diorama.waypoint.WaypointStore;
import java.util.List;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Issue #499, as a server owner meets it: a Paper (or Folia) server, which can't run Diorama, with
 * the Diorama Bridge plugin and its example plugin, driving each of the plugin messages from the
 * server's console: overlays on the ground, markers, filters that leave out a spawner patch, pigs
 * and portals, and radar rules with a vanilla player beside the tester, the fair-play chat code
 * over them and a radar request answered. Then leaving forgets all of it, and joining again brings
 * back what the plugin shows everyone. Needs {@code DIORAMA_REAL_SERVER=1 REAL_SERVER_KIND=paper
 * REAL_SERVER_BRIDGE=1} ({@code folia} for Folia, where the world-editing steps are left out:
 * Folia's console can't edit the world).
 */
final class ServerPluginTest {
	private static final String OTHER = "Alice";
	private static final String HOME = "Home (yours)";
	/** The overlays' colours: ARGB, as the plugin sends them. */
	private static final int GREEN_FILL = 0x5533CC33;
	private static final int RED_FILL = 0x55E03030;

	private ServerPluginTest() {
	}

	static void run(ClientGameTestContext context) {
		boolean folia = "folia".equals(System.getenv("REAL_SERVER_KIND"));
		String kind = folia ? "folia" : "paper";
		context.runOnClient(mc -> {
			Settings s = Settings.get();
			s.radarOnMinimap = true;
			s.radarOnMap = true;
			s.radarPlayers = true;
			s.radarPassive = true;
			s.portalMarkers = true;
			s.save();
		});
		try (RealServer server = RealServer.start(false)) {
			if (!server.console().contains("DioramaBridge") || !server.console().contains("DioramaBridgeExample")) {
				throw new AssertionError("The server started without the bridge plugins:\n" + tail(server));
			}
			server.join(context);
			String me = context.computeOnClient(mc -> mc.player.getName().getString());
			// Hello: the plugin says it first, and this Diorama answers with what it takes.
			waitFor(context, mc -> ServerApi.serverTakes("radar_request"), 1200, "the plugin's hello", server);
			server.commandAndWait("dioramaexample status " + me, "overlays", 60);
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 100, 2400);
			server.command("op " + me);
			server.command("time set noon");
			server.command("difficulty peaceful");
			BlockPos at = context.computeOnClient(mc -> mc.player.blockPosition());
			int x = at.getX();
			int z = at.getZ();

			// Overlays: a green rectangle round the player, and a red polygon over part of it.
			server.command("dioramaexample overlay " + me + " rect home " + (x - 24) + " " + (z - 24) + " " + (x + 8) + " " + (z + 8)
				+ " " + hex(GREEN_FILL) + " E633CC33 0 " + HOME);
			server.command("dioramaexample overlay " + me + " poly keepout " + hex(RED_FILL) + " E6E03030 " + (x + 2) + "," + (z - 30) + " "
				+ (x + 30) + "," + (z - 30) + " " + (x + 30) + "," + (z + 2) + " " + (x + 16) + "," + (z + 14));
			waitFor(context, mc -> ServerOverlays.get().in(x - 30, z - 30, x + 30, z + 30).size() == 2, 1200, "two overlays", server);
			assertTint(context, x - 12, z - 12, GREEN_FILL, "inside the green rectangle");
			assertTint(context, x + 20, z - 20, RED_FILL, "inside the red polygon");
			assertTint(context, x - 40, z - 40, 0, "outside both");
			// And the minimap draws them: its tile under the player has the overlays' texture.
			waitFor(context, mc -> {
				TileKey key = tileAt(mc, x - 12, z - 12);
				dev.diorama.render.MapTile tile = MapSession.get().map().peek(key);
				return tile != null && tile.serverOverlays() != null;
			}, 1200, "the overlays painted on the tile the minimap shows", server);
			DioramaClientTest.settle(context, 60);
			context.takeScreenshot(kind + "-overlays-minimap");
			// The radar off while the tooltip is read: a bat in a cave under the mouse would take it.
			context.runOnClient(mc -> Settings.get().radarOnMap = false);
			mapAt(context, x - 12, z - 12, 2.0);
			List<String> tooltip = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).tooltipText());
			context.takeScreenshot(kind + "-overlays-map");
			context.runOnClient(mc -> Settings.get().radarOnMap = true);
			if (tooltip.stream().noneMatch(line -> line.contains(HOME))) {
				throw new AssertionError("The map's tooltip over the green rectangle should name it \"" + HOME + "\", but it says " + tooltip);
			}
			context.setScreen(() -> null);

			// Markers: an icon, a dot, and one that goes after 4 seconds.
			int y = context.computeOnClient(mc -> mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x + 12, z + 12));
			server.command("dioramaexample marker " + me + " raid " + (x + 12) + " " + y + " " + (z + 12) + " diorama:danger FF3030 0 Raid");
			server.command("dioramaexample marker " + me + " shop " + (x - 12) + " " + y + " " + (z - 4) + " - 3080FF 0 Shop");
			server.command("dioramaexample marker " + me + " flash " + x + " " + y + " " + (z - 12) + " - FFFF30 4 Soon gone");
			waitFor(context, mc -> ServerMarkers.count() == 3, 1200, "three markers", server);
			if (context.computeOnClient(mc -> AddonLayers.open().stream().noneMatch(layer -> layer.modId().equals("server") && layer.content().markers().size() == 3))) {
				throw new AssertionError("The server's markers aren't in a layer the maps draw");
			}
			mapAt(context, x, z, 2.0);
			context.takeScreenshot(kind + "-markers-map");
			context.setScreen(() -> null);
			waitFor(context, mc -> ServerMarkers.count() == 2, 200, "the 4-second marker to go", server);
			// The same event again: the plugin sends the same bytes, and the marker shows for another 4 seconds.
			server.command("dioramaexample marker " + me + " flash " + x + " " + y + " " + (z - 12) + " - FFFF30 4 Soon gone");
			waitFor(context, mc -> ServerMarkers.count() == 3, 200, "the 4-second marker sent again", server);
			waitFor(context, mc -> ServerMarkers.count() == 2, 200, "the 4-second marker to go again", server);

			if (!folia) {
				filters(context, server, me, x, z);
			}
			radar(context, server, me, kind);

			if (!folia) {
				// The plugins reloaded (Paper's /reload; Folia has none): a disabled bridge can't send
				// anything as it goes, and the new one's hello takes away what the old one showed.
				server.command("dioramaexample radar " + me + " none");
				waitFor(context, mc -> ServerRadar.any() && ServerMarkers.count() > 0 && !ServerOverlays.get().isEmpty(), 1200, "state before the reload", server);
				// Bukkit's own: from 1.21.11 a plain "reload" is the game's, which reloads data packs.
				String before = server.console();
				try {
					server.commandAndWait("bukkit:reload confirm", "Reload complete", 120);
				} catch (AssertionError e) {
					String after = server.console().substring(before.length());
					if (!after.contains("Unknown or incomplete command")) {
						throw e;
					}
					Diorama.LOGGER.warn("[server-plugin] this Paper has no /reload; the reload check is left out");
				}
				if (!server.console().substring(before.length()).contains("Unknown or incomplete command")) {
					waitFor(context, mc -> ServerMarkers.count() == 0 && ServerOverlays.get().isEmpty() && !ServerRadar.any(), 600,
						"what the plugins showed before /reload to go", server);
					waitFor(context, mc -> ServerApi.serverTakes("radar_request"), 1200, "the hello after the reload", server);
				}
			}

			// Something for everyone, which the plugin keeps across a player's leaving; the player's
			// own state goes back to it, and then gets every kind of their own again, so leaving has
			// all of them to forget.
			server.command("dioramaexample marker * hub " + x + " " + y + " " + (z + 20) + " diorama:home 30C0FF 0 Hub");
			server.command("dioramaexample reset " + me);
			waitFor(context, mc -> ServerMarkers.count() == 1, 1200, "the hub marker, after the player's own are reset", server);
			server.command("dioramaexample overlay " + me + " rect home " + (x - 24) + " " + (z - 24) + " " + (x + 8) + " " + (z + 8)
				+ " " + hex(GREEN_FILL) + " E633CC33 0 " + HOME);
			server.command("dioramaexample filter " + me + " blocks minecraft:spawner entities minecraft:pig portals true");
			server.command("dioramaexample radar " + me + " none");
			// The player's own markers replace everyone's: theirs alone, which shouldn't come back.
			server.command("dioramaexample marker " + me + " mine " + x + " " + y + " " + (z - 20) + " diorama:home FF80C0 0 Mine");
			waitFor(context, mc -> !ServerOverlays.get().isEmpty() && ServerFilters.hidePortals() && ServerFilters.blocks().any() && ServerRadar.any()
				&& ServerMarkers.count() == 1 && AddonLayers.open().stream().anyMatch(layer -> layer.content().markers().stream().anyMatch(m -> m.label().equals("Mine"))),
				400, "every kind at once before leaving", server);

			RealServer.leave(context);
			// Leaving forgets everything the server sent.
			String left = context.computeOnClient(mc -> {
				StringBuilder wrong = new StringBuilder();
				if (!ServerOverlays.get().isEmpty()) {
					wrong.append(" overlays;");
				}
				if (ServerMarkers.count() != 0 || AddonLayers.open().stream().anyMatch(layer -> layer.modId().equals("server"))) {
					wrong.append(" markers;");
				}
				if (ServerFilters.blocks() != ServerFilters.Blocks.NONE || ServerFilters.hidePortals()) {
					wrong.append(" filters;");
				}
				if (ServerRadar.any()) {
					wrong.append(" radar rules;");
				}
				if (ServerApi.serverTakes("radar_request")) {
					wrong.append(" the hello;");
				}
				return wrong.toString();
			});
			if (!left.isEmpty()) {
				throw new AssertionError("After leaving, Diorama still has the server's" + left);
			}

			// Back again: the plugin says hello again and sends what it shows everyone, and nothing of the last visit's own.
			server.join(context);
			waitFor(context, mc -> ServerApi.serverTakes("radar_request"), 1200, "the hello after joining again", server);
			waitFor(context, mc -> ServerMarkers.count() == 1 && AddonLayers.open().stream().anyMatch(layer -> layer.content().markers().stream().anyMatch(m -> m.label().equals("Hub"))),
				400, "the hub marker, not the player's own, after joining again", server);
			context.waitTicks(40);
			if (!context.computeOnClient(mc -> ServerOverlays.get().isEmpty() && !ServerFilters.hidePortals() && !ServerRadar.any())) {
				throw new AssertionError("Joining again brought back what the plugin sent the player alone last time");
			}
			RealServer.leave(context);
		}
		context.runOnClient(mc -> {
			Settings.get().portalMarkers = false;
			Settings.get().save();
		});
	}

	/** Filters: a patch of spawners, pigs and a Nether portal, before and after the plugin hides them. */
	private static void filters(ClientGameTestContext context, RealServer server, String me, int x, int z) {
		// All at the player's own height, so the radar's height range takes in the pigs: a floor of
		// spawners with the air cleared over it, a portal standing on it, and the pigs beside them.
		int y = context.computeOnClient(mc -> mc.player.blockPosition().getY()) - 1;
		server.command("fill " + (x - 18) + " " + (y + 1) + " " + z + " " + (x + 14) + " " + (y + 6) + " " + (z + 21) + " minecraft:air");
		server.command("fill " + (x - 18) + " " + y + " " + z + " " + (x + 14) + " " + y + " " + (z + 21) + " minecraft:sandstone");
		server.command("fill " + (x - 18) + " " + y + " " + z + " " + (x - 10) + " " + y + " " + (z + 8) + " minecraft:spawner");
		int py = y + 1;
		server.command("fill " + (x + 10) + " " + py + " " + (z + 20) + " " + (x + 13) + " " + (py + 4) + " " + (z + 20) + " minecraft:obsidian");
		server.command("fill " + (x + 11) + " " + (py + 1) + " " + (z + 20) + " " + (x + 12) + " " + (py + 3) + " " + (z + 20) + " minecraft:nether_portal[axis=x]");
		// Only these three: pigs the world spawned would throw the count off.
		server.command("kill @e[type=minecraft:pig]");
		for (int i = 0; i < 3; i++) {
			server.command("summon minecraft:pig " + (x - 4 + i * 3) + " " + py + " " + (z + 6) + " {NoAI:1b}");
		}
		waitFor(context, mc -> WaypointStore.get().all().stream().anyMatch(w -> w.kind.isPortal()), 1200, "a pin on the portal", server);
		waitFor(context, mc -> look(Blocks.SPAWNER.defaultBlockState()), 1200, "spawners in the block colour table", server);
		mapAt(context, x - 4, z + 8, 8.0, false);
		DioramaClientTest.settle(context, 80);
		waitFor(context, mc -> pigs(mc) == 3, 1200, "three pigs on the map's radar", server);
		context.takeScreenshot("paper-filters-before");
		context.setScreen(() -> null);

		server.command("dioramaexample filter " + me + " blocks minecraft:spawner entities minecraft:pig portals true");
		waitFor(context, mc -> ServerFilters.hidePortals(), 1200, "the filters", server);
		// The table is made again without them, and the map draws its tiles again.
		waitFor(context, mc -> BlockLooks.get() != null && !BlockLooks.isStale() && !look(Blocks.SPAWNER.defaultBlockState()), 1200, "spawners left out", server);
		if (context.computeOnClient(mc -> WaypointStore.get().all().stream().anyMatch(w -> w.kind.isPortal()))) {
			throw new AssertionError("The plugin asked for no portals, but the portal's pin is still listed");
		}
		mapAt(context, x - 4, z + 8, 8.0, false);
		DioramaClientTest.settle(context, 120);
		int pigs = context.computeOnClient(ServerPluginTest::pigs);
		context.takeScreenshot("paper-filters-after");
		context.setScreen(() -> null);
		if (pigs != 0) {
			throw new AssertionError("The plugin hid pigs, but the map's radar shows " + pigs);
		}
		server.command("dioramaexample filter " + me + " clear");
		waitFor(context, mc -> !ServerFilters.hidePortals() && ServerFilters.blocks() == ServerFilters.Blocks.NONE, 1200, "the filters to clear", server);
		waitFor(context, mc -> WaypointStore.get().all().stream().anyMatch(w -> w.kind.isPortal()), 1200, "the portal's pin back", server);
		server.command("kill @e[type=minecraft:pig]");
	}

	/** Whether the block colour table draws a block as anything but air. */
	private static boolean look(net.minecraft.world.level.block.state.BlockState state) {
		BlockLooks looks = BlockLooks.get();
		return looks == null || looks.kind[looks.ensure(BlockLooks.id(state))] != Looks.AIR;
	}

	/** Radar rules, with a vanilla player beside the tester. */
	private static void radar(ClientGameTestContext context, RealServer server, String me, String kind) {
		server.vanillaPlayerJoins(OTHER);
		try {
			server.command("tp " + OTHER + " " + me);
			waitFor(context, mc -> mc.level.players().stream().anyMatch(p -> p.getScoreboardName().equals(OTHER)), 1200, OTHER + " beside the player", server);
			expectOther(context, server, true, "with no rule");

			server.command("dioramaexample radar " + me + " none");
			expectOther(context, server, false, "with every player hidden");
			context.setScreen(MapScreen::new);
			DioramaClientTest.settle(context, 20);
			context.takeScreenshot(kind + "-radar-none");
			context.setScreen(() -> null);

			server.command("dioramaexample radar " + me + " only " + OTHER);
			expectOther(context, server, true, "listed");
			context.setScreen(MapScreen::new);
			DioramaClientTest.settle(context, 20);
			context.takeScreenshot(kind + "-radar-only-" + OTHER.toLowerCase(java.util.Locale.ROOT));
			context.setScreen(() -> null);

			// Someone else, who isn't online: a UUID, as a plugin would keep in its own list.
			server.command("dioramaexample radar " + me + " only 00000000-0000-0000-0000-0000000000b0");
			expectOther(context, server, false, "left off the list");

			// Fair play hides the radar whatever a plugin's list says, and the player's settings can't bring it back.
			server.command("dioramaexample radar " + me + " only " + OTHER);
			expectOther(context, server, true, "listed again");
			server.command(chatCode("fairxaero"));
			waitFor(context, mc -> !ServerRules.radarAllowed(), 200, "fair play", server);
			expectOther(context, server, false, "listed, under fair play");
			server.command(chatCode("resetxaero"));
			waitFor(context, mc -> ServerRules.radarAllowed(), 200, "fair play to end", server);

			// A request: the example plugin lets an operator see everyone.
			server.command("dioramaexample radar " + me + " none");
			expectOther(context, server, false, "hidden before the request");
			// Through the command, as a player types it.
			context.runOnClient(mc -> mc.player.connection.sendCommand("diorama radar request"));
			expectOther(context, server, true, "after the plugin answered the request");
			if (!server.console().contains("radar request")) {
				throw new AssertionError("The plugin never heard the radar request:\n" + tail(server));
			}
		} finally {
			server.vanillaPlayerLeaves(OTHER);
		}
	}

	/**
	 * Waits until the map's radar does or doesn't show the other player. Not shown counts only once
	 * the map has been open a while, so it isn't the empty radar of a map that has just opened.
	 */
	private static void expectOther(ClientGameTestContext context, RealServer server, boolean shown, String when) {
		context.setScreen(MapScreen::new);
		try {
			if (!shown) {
				context.waitTicks(40);
			}
			waitFor(context, mc -> other(mc) == shown, 1200, OTHER + (shown ? " on" : " off") + " the radar " + when, server);
			if (!shown) {
				context.waitTicks(20);
				if (context.computeOnClient(ServerPluginTest::other)) {
					throw new AssertionError(OTHER + " came back on the radar " + when);
				}
			}
		} finally {
			context.setScreen(() -> null);
		}
	}

	private static boolean other(net.minecraft.client.Minecraft mc) {
		return mc.gui.screen() instanceof MapScreen screen && screen.blips().stream()
			.anyMatch(blip -> blip.kind() == Radar.Kind.PLAYER && blip.entity().getScoreboardName().equals(OTHER));
	}

	private static int pigs(net.minecraft.client.Minecraft mc) {
		if (!(mc.gui.screen() instanceof MapScreen screen)) {
			return -1;
		}
		return (int) screen.blips().stream().filter(blip -> net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(blip.entity().getType()).toString().equals("minecraft:pig")).count();
	}

	/** Opens the map with the block at (x, z) in its middle, and the mouse there. */
	private static void mapAt(ClientGameTestContext context, int x, int z, double zoom) {
		mapAt(context, x, z, zoom, true);
	}

	/** Opens the map with the block at (x, z) in its middle, and the mouse there or, without {@code hover}, low on the left, over nothing. */
	private static void mapAt(ClientGameTestContext context, int x, int z, double zoom, boolean hover) {
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> {
			int top = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
			((MapScreen) mc.gui.screen()).lookAt(Projection.u(x + 0.5, z + 0.5), Projection.v(x + 0.5, top, z + 0.5), zoom, TileKey.SURFACE);
		});
		DioramaClientTest.settle(context, 40);
		double[] middle = context.computeOnClient(mc -> {
			double scale = mc.getWindow().getGuiScale();
			return hover ? new double[] {mc.gui.screen().width / 2.0 * scale, mc.gui.screen().height / 2.0 * scale}
				: new double[] {mc.gui.screen().width * 0.1 * scale, mc.gui.screen().height * 0.6 * scale};
		});
		context.getInput().setCursorPos(middle[0], middle[1]);
		context.waitTicks(5);
	}

	/**
	 * Waits until the saved tile under the top of the block at (x, z) has the server's overlays
	 * painted with {@code argb} there (0: none), as the map draws them.
	 */
	private static void assertTint(ClientGameTestContext context, int x, int z, int argb, String where) {
		int expected = argb == 0 ? 0 : (argb & 0xFF00FF00) | (argb & 0xFF) << 16 | (argb >> 16 & 0xFF);
		int[] last = {Integer.MIN_VALUE};
		for (int i = 0; ; i++) {
			int pixel = context.computeOnClient(mc -> {
				int top = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
				double u = Projection.u(x + 0.5, z + 0.5);
				double v = Projection.v(x + 0.5, top, z + 0.5);
				TileKey key = new TileKey(TileKey.SURFACE, Math.floorDiv((int) Math.floor(u), Projection.TILE_UNITS), Math.floorDiv((int) Math.floor(v), Projection.TILE_UNITS));
				if (!MapSession.get().map().hasSavedSpots(key)) {
					// Not saved yet: nothing to paint on, which isn't the same as unpainted.
					return Integer.MIN_VALUE;
				}
				int[] pixels = MapSession.get().map().serverOverlayPixels(key);
				if (pixels == null) {
					return 0;
				}
				int px = (int) Math.floor((u - key.minU()) * Projection.PIXELS_PER_UNIT);
				int py = (int) Math.floor((v - key.minV() - 0.1) * Projection.PIXELS_PER_UNIT);
				return pixels[py * Projection.TILE_PIXELS + px];
			});
			last[0] = pixel;
			if (pixel == expected) {
				return;
			}
			if (i > 600) {
				throw new AssertionError(String.format("The ground %s at %d, %d should be painted %08X, but it's %08X", where, x, z, expected, last[0]));
			}
			context.waitTicks(2);
		}
	}

	/** The surface tile showing the top of the block at (x, z). */
	private static TileKey tileAt(net.minecraft.client.Minecraft mc, int x, int z) {
		int top = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
		double u = Projection.u(x + 0.5, z + 0.5);
		double v = Projection.v(x + 0.5, top, z + 0.5);
		return new TileKey(TileKey.SURFACE, Math.floorDiv((int) Math.floor(u), Projection.TILE_UNITS), Math.floorDiv((int) Math.floor(v), Projection.TILE_UNITS));
	}

	/**
	 * Waits as long as a real server can take to run a console command: one on a busy VM has been
	 * seen to read its console 25 seconds late.
	 */
	private static void waitFor(ClientGameTestContext context, Predicate<net.minecraft.client.Minecraft> done, int ticks, String what, RealServer server) {
		try {
			context.waitFor(done, ticks);
		} catch (AssertionError | RuntimeException e) {
			throw new AssertionError("Waited " + ticks + " ticks for " + what + "\n" + tail(server), e);
		}
	}

	/**
	 * A tellraw of one of Xaero's chat codes ({@code fairxaero} is the fair-play one), each letter
	 * after a section sign. Written with JSON's escapes: Paper's console turns away the sign itself.
	 */
	private static String chatCode(String letters) {
		StringBuilder text = new StringBuilder();
		for (char c : letters.toCharArray()) {
			text.append("\\u00a7").append(c);
		}
		return "tellraw @a {\"text\":\"" + text + "\"}";
	}

	private static String hex(int argb) {
		return String.format("%08X", argb);
	}

	private static String tail(RealServer server) {
		String console = server.console();
		Diorama.LOGGER.info("[server-plugin] console:\n{}", console);
		return console.substring(Math.max(0, console.length() - 3000));
	}
}
