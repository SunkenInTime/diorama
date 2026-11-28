package dev.diorama.test;

import com.mojang.blaze3d.platform.InputConstants;
import dev.diorama.MapSession;
import dev.diorama.waypoint.ServerWaypoints;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointListScreen;
import dev.diorama.waypoint.WaypointStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import org.jspecify.annotations.Nullable;

/**
 * The waypoints a server's operators place for everyone (#96; opt-in: {@code server-waypoints},
 * on a real server: {@code --env DIORAMA_REAL_SERVER=1}). Placed from the console while the
 * player is on, they come at once, in the Server folder, where a row has Hide and no Edit or
 * Delete. One the player hid stays hidden when the operator moves it; one removed goes. The old
 * {@code /diorama-web marker} command reaches the same list. Leaving forgets them; after a
 * restart with the Nether's map off, joining brings them back without the Nether's.
 */
final class ServerWaypointsTest {
	private static final String OVERWORLD = "minecraft:overworld";
	private static final String NETHER = "minecraft:the_nether";

	private ServerWaypointsTest() {
	}

	static void run(ClientGameTestContext context) {
		if (System.getenv("DIORAMA_REAL_SERVER") == null) {
			throw new AssertionError("server-waypoints needs a real server: run it with --env DIORAMA_REAL_SERVER=1");
		}
		Path config = Path.of(System.getProperty("user.home"), "real-servers", System.getenv("DIORAMA_NODE"), "config", "diorama-server.properties");
		List<String> wrong = new ArrayList<>();
		WebMapMarkersTest.write(config, "share-land=visited\n");
		int[] at;
		try (RealServer server = RealServer.start(true)) {
			server.command("time set noon");
			server.command("gamerule doDaylightCycle false");
			server.join(context);
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 50, 2400);
			at = context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getY(), mc.player.blockPosition().getZ()});
			if (!context.computeOnClient(mc -> names()).isEmpty()) {
				throw new AssertionError("A server with no waypoints sent some: " + context.computeOnClient(mc -> names()));
			}

			// Placed while the player is on: they come at once, in the Server folder, the player's to hide only.
			place(server, OVERWORLD, at[0] + 7, at[1], at[2] - 5, "Spawn Town");
			place(server, OVERWORLD, at[0] - 9, at[1], at[2] + 4, "Mine");
			place(server, NETHER, 10, 70, 10, "Nether Hub");
			waitForNames(context, Set.of("Spawn Town", "Mine", "Nether Hub"));
			context.runOnClient(mc -> {
				for (Waypoint waypoint : WaypointStore.get().serverWaypoints()) {
					if (waypoint.kind != Waypoint.Kind.SERVER || waypoint.editable() || !WaypointStore.get().folderKey(waypoint).equals(WaypointStore.SERVER_KEY)) {
						wrong.add(waypoint.name + " is a " + waypoint.kind + " in " + WaypointStore.get().folderKey(waypoint) + (waypoint.editable() ? ", editable" : ""));
					}
				}
				Waypoint spawn = named("Spawn Town");
				if (spawn.x != at[0] + 7 || spawn.y != at[1] || spawn.z != at[2] - 5 || !spawn.dimension.equals(OVERWORLD)) {
					wrong.add("Spawn Town is at " + spawn.x + ", " + spawn.y + ", " + spawn.z + " in " + spawn.dimension);
				}
				if (WaypointStore.get().in(OVERWORLD).stream().noneMatch(w -> w.name.equals("Spawn Town"))) {
					wrong.add("Spawn Town isn't among the Overworld's waypoints the maps and the world show");
				}
			});
			DioramaClientTest.settle(context, 60);
			context.takeScreenshot("server-waypoints-01-world");
			DioramaClientTest.openMapOnPlayer(context);
			context.takeScreenshot("server-waypoints-02-map");
			context.setScreen(() -> null);

			// The list's Server folder: a row has Hide, Face and Teleport, no Edit or Delete.
			context.setScreen(() -> new WaypointListScreen(null));
			context.waitTicks(3);
			for (int i = 0; i < 8 && !context.computeOnClient(mc -> DioramaClientTest.folderTitle(mc).equals("Server")); i++) {
				DioramaClientTest.clickButton(context, ">");
			}
			int[] row = context.computeOnClient(mc -> ((WaypointListScreen) mc.gui.screen()).rowCentre(named("Spawn Town")));
			if (row == null) {
				throw new AssertionError("The list has no Server folder with Spawn Town in it: " + context.computeOnClient(DioramaClientTest::folderTitle));
			}
			double scale = context.computeOnClient(mc -> mc.getWindow().getGuiScale());
			context.getInput().setCursorPos(row[0] * scale, row[1] * scale);
			context.getInput().pressMouse(InputConstants.MOUSE_BUTTON_LEFT);
			context.waitTicks(3);
			List<String> buttons = context.computeOnClient(DioramaClientTest::visibleButtons);
			context.takeScreenshot("server-waypoints-03-list");
			Waypoint picked = context.computeOnClient(mc -> ((WaypointListScreen) mc.gui.screen()).selected());
			if (picked == null || !picked.name.equals("Spawn Town")) {
				throw new AssertionError("Clicking Spawn Town's row selected " + (picked == null ? "nothing" : picked.name));
			}
			// The folder's own Hide, and the row's.
			if (buttons.contains("Edit") || buttons.contains("Delete") || buttons.stream().filter("Hide"::equals).count() != 2) {
				wrong.add("A server waypoint's row should have Hide and no Edit or Delete: " + buttons);
			}
			context.setScreen(() -> null);

			// Hidden here, then moved by the operator: still hidden. Removed: gone.
			context.runOnClient(mc -> WaypointStore.get().setVisible(named("Mine"), false));
			place(server, OVERWORLD, at[0] - 12, at[1], at[2] + 9, "mine");
			context.waitFor(mc -> named("Mine").x == at[0] - 12, 2400);
			if (context.computeOnClient(mc -> named("Mine").visible)) {
				wrong.add("Mine, hidden here, shows again once the operator moved it");
			}
			List<String> listed = context.computeOnClient(mc -> WaypointStore.get().serverWaypoints().stream().map(w -> w.name).sorted().toList());
			if (!listed.equals(List.of("Mine", "Nether Hub", "Spawn Town"))) {
				wrong.add("Adding Mine again under another case didn't move it: " + listed);
			}
			server.command("diorama-server waypoint remove Spawn Town");
			waitForNames(context, Set.of("Mine", "Nether Hub"));

			// The web map's old marker command reaches the same list.
			server.command("diorama-web marker list");
			server.command("diorama-server waypoint remove Nowhere");
			context.waitTicks(40);
			String console = server.console();
			for (String said : List.of("Added Spawn Town at " + (at[0] + 7) + ", " + at[1] + ", " + (at[2] - 5) + " for every player with Diorama",
				"Moved Mine at", "Removed the server's waypoint Spawn Town", "Mine: " + (at[0] - 12) + ", " + at[1] + ", " + (at[2] + 9) + " in minecraft:overworld",
				"The server has no waypoint named Nowhere")) {
				if (!console.contains(said)) {
					wrong.add("The console never said \"" + said + "\"");
				}
			}
			RealServer.leave(context);
			if (context.computeOnClient(mc -> ServerWaypoints.has(ServerWaypoints.id("Mine")))) {
				wrong.add("The server's waypoints outlived leaving it");
			}
		}

		// After a restart with the Nether's map off, joining brings them back, the Nether's left out, Mine still hidden.
		WebMapMarkersTest.write(config, "share-land=visited\nmap-off-dimensions=" + NETHER + "\n");
		try (RealServer server = RealServer.start(true)) {
			server.join(context);
			waitForNames(context, Set.of("Mine"));
			if (context.computeOnClient(mc -> named("Mine").visible)) {
				wrong.add("Mine, hidden here, shows again after joining again");
			}
			context.setScreen(() -> new WaypointListScreen(null));
			context.waitTicks(3);
			for (int i = 0; i < 8 && !context.computeOnClient(mc -> DioramaClientTest.folderTitle(mc).equals("Server")); i++) {
				DioramaClientTest.clickButton(context, ">");
			}
			context.takeScreenshot("server-waypoints-04-rejoined-list");
			context.setScreen(() -> null);
			server.command("diorama-server waypoint list");
			context.waitTicks(40);
			if (!server.console().contains("Nether Hub: 10, 70, 10 in minecraft:the_nether (not shown: the map is off in that dimension)")) {
				wrong.add("The list doesn't say the Nether's waypoint is kept but not shown");
			}
			server.command("diorama-server waypoint remove Mine");
			server.command("diorama-server waypoint remove Nether Hub");
			context.waitFor(mc -> names().isEmpty(), 2400);
			RealServer.leave(context);
		}

		try {
			Files.deleteIfExists(config);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		if (!wrong.isEmpty()) {
			throw new AssertionError("The server's waypoints are wrong:\n" + String.join("\n", wrong));
		}
	}

	private static void place(RealServer server, String dimension, int x, int y, int z, String name) {
		server.command("execute in " + dimension + " positioned " + x + " " + y + " " + z + " run diorama-server waypoint add " + name);
	}

	/** The names of the server's waypoints the client knows. Client thread. */
	private static Set<String> names() {
		WaypointStore store = WaypointStore.get();
		return store == null ? Set.of() : store.serverWaypoints().stream().map(w -> w.name).collect(Collectors.toSet());
	}

	/** The server's waypoint of this name. Client thread. */
	private static Waypoint named(String name) {
		Waypoint found = find(name);
		if (found == null) {
			throw new AssertionError("The server has no waypoint " + name + " here: " + names());
		}
		return found;
	}

	private static @Nullable Waypoint find(String name) {
		for (Waypoint waypoint : WaypointStore.get().serverWaypoints()) {
			if (waypoint.name.equals(name)) {
				return waypoint;
			}
		}
		return null;
	}

	/** A real test server can take half a minute to get to a console command while it saves. */
	private static void waitForNames(ClientGameTestContext context, Set<String> names) {
		try {
			context.waitFor(mc -> names().equals(names), 2400);
		} catch (AssertionError e) {
			throw new AssertionError("The client never had the server's waypoints " + names + ": " + context.computeOnClient(mc -> names()), e);
		}
	}
}
