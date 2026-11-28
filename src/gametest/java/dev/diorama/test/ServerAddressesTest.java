package dev.diorama.test;

import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.MapsScreen;
import dev.diorama.Projection;
import dev.diorama.ServerAddresses;
import dev.diorama.ServerAddressesScreen;
import dev.diorama.WorldKey;
import dev.diorama.bake.TileKey;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockPos;

/**
 * One server at two addresses (#489), as a server that moved or has one per region: localhost and
 * 127.0.0.1. The second starts blank; pointed at the first's map from the Maps screen's Server
 * addresses, it shows that map and its waypoint at once, and again on the next visit after a
 * restart reads the choice back. Pointed back at itself through the same screen, it has its own
 * map and waypoint again.
 */
final class ServerAddressesTest {
	private static final String WAYPOINT = "Home Base";
	private static final String OWN_WAYPOINT = "Regional Camp";

	private ServerAddressesTest() {
	}

	static void run(ClientGameTestContext context) {
		int port = Integer.parseInt(DioramaClientTest.serverProperties().getProperty("server-port"));
		String home = WorldKey.key("server", "localhost:" + port);
		String regional = WorldKey.key("server", "127.0.0.1:" + port);
		context.runOnClient(mc -> {
			// Start from nothing saved for either address, and no address pointed anywhere.
			try (Stream<Path> old = Files.list(WorldKey.folder("."))) {
				for (Path folder : old.filter(p -> p.getFileName().toString().startsWith(home) || p.getFileName().toString().startsWith(regional)).toList()) {
					org.apache.commons.io.FileUtils.deleteDirectory(folder.toFile());
				}
				Files.deleteIfExists(WorldKey.folder(".").resolve("server-addresses.json"));
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			ServerAddresses.reloadForTests();
		});
		try (TestDedicatedServerContext server = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> s.setSeed("diorama-addresses"))
			.createServer(DioramaClientTest.serverProperties())) {
			// The first address: a waypoint at spawn, and a walk 600 blocks east.
			String homeKey = join(context, server, "localhost", port);
			if (!homeKey.startsWith(home + "-")) {
				throw new AssertionError("The first address's world isn't under its address: " + homeKey);
			}
			context.runOnClient(mc -> {
				BlockPos at = mc.player.blockPosition();
				WaypointStore.get().add(new Waypoint(WAYPOINT, at.getX(), at.getY(), at.getZ(), mc.level.dimension().identifier().toString(), Waypoint.PALETTE[3]));
			});
			for (int x = 200; x <= 600; x += 200) {
				server.runCommand("tp @a " + x + " 200 0");
				context.waitTicks(20);
				DioramaClientTest.settle(context, 60);
			}
			RealServer.leave(context);

			// The second address starts blank: the player comes back at x 600, so spawn is the first visit's alone.
			String regionalKey = join(context, server, "127.0.0.1", port);
			if (!regionalKey.startsWith(regional + "-")) {
				throw new AssertionError("The second address's world isn't under its address: " + regionalKey);
			}
			context.setScreen(MapScreen::new);
			DioramaClientTest.lookAtPlayer(context, 0.25, TileKey.SURFACE);
			DioramaClientTest.settle(context, 40);
			context.takeScreenshot("server-addresses-01-second-address");
			expectHome(context, "the second address before it was pointed anywhere", false);
			context.runOnClient(mc -> {
				BlockPos at = mc.player.blockPosition();
				WaypointStore.get().add(new Waypoint(OWN_WAYPOINT, at.getX(), at.getY(), at.getZ(), mc.level.dimension().identifier().toString(), Waypoint.PALETTE[5]));
			});

			// Pointed at the first address's map, through the Maps screen, with the mouse.
			DioramaClientTest.clickButton(context, "diorama.map.maps");
			context.waitFor(mc -> mc.gui.screen() instanceof MapsScreen, 40);
			context.takeScreenshot("server-addresses-02-maps-screen");
			DioramaClientTest.clickButton(context, "diorama.maps.addresses");
			context.waitFor(mc -> mc.gui.screen() instanceof ServerAddressesScreen, 40);
			// The address joined at first, then the first address, saved just now.
			double[] row = context.computeOnClient(mc -> new double[] {mc.gui.screen().width / 2.0 - 100, 48 + 2 + 26 + 12});
			DioramaClientTest.clickAtGui(context, row[0], row[1]);
			context.waitTicks(4);
			context.takeScreenshot("server-addresses-03-picked");
			DioramaClientTest.clickButton(context, "diorama.addresses.use");
			context.waitTicks(4);
			String pointed = context.computeOnClient(mc -> ServerAddresses.mapOf(regional));
			if (!pointed.equals(home)) {
				throw new AssertionError("Use its map on the second row pointed the address at " + pointed + ", not " + home);
			}
			context.takeScreenshot("server-addresses-04-in-use");
			DioramaClientTest.clickButton(context, "gui.done");
			context.waitFor(mc -> mc.gui.screen() instanceof MapsScreen, 40);
			DioramaClientTest.clickButton(context, "gui.done");
			context.waitFor(mc -> mc.gui.screen() instanceof MapScreen, 40);
			waitForMap(context, homeKey);
			DioramaClientTest.lookAtPlayer(context, 0.25, TileKey.SURFACE);
			DioramaClientTest.settle(context, 40);
			context.takeScreenshot("server-addresses-05-first-address-map");
			expectHome(context, "the second address pointed at the first", true);
			context.setScreen(() -> null);
			RealServer.leave(context);

			// After a restart, which reads the choice back, the next visit opens the same map.
			context.runOnClient(mc -> ServerAddresses.reloadForTests());
			String again = join(context, server, "127.0.0.1", port);
			if (!again.equals(homeKey)) {
				throw new AssertionError("The next visit at the second address opened " + again + ", not " + homeKey);
			}
			context.setScreen(MapScreen::new);
			DioramaClientTest.lookAtPlayer(context, 0.25, TileKey.SURFACE);
			DioramaClientTest.settle(context, 40);
			expectHome(context, "the next visit at the second address", true);

			if (names(context).contains(OWN_WAYPOINT)) {
				throw new AssertionError("The second address's own waypoint shows on the first address's map");
			}

			// Pointed back at itself, the row it was joined at, it has its own map again, and the first address's is kept.
			DioramaClientTest.clickButton(context, "diorama.map.maps");
			context.waitFor(mc -> mc.gui.screen() instanceof MapsScreen, 40);
			DioramaClientTest.clickButton(context, "diorama.maps.addresses");
			context.waitFor(mc -> mc.gui.screen() instanceof ServerAddressesScreen, 40);
			double[] own = context.computeOnClient(mc -> new double[] {mc.gui.screen().width / 2.0 - 100, 48 + 2 + 12});
			DioramaClientTest.clickAtGui(context, own[0], own[1]);
			context.waitTicks(4);
			DioramaClientTest.clickButton(context, "diorama.addresses.use");
			context.waitTicks(4);
			context.takeScreenshot("server-addresses-06-own-again");
			DioramaClientTest.clickButton(context, "gui.done");
			context.waitFor(mc -> mc.gui.screen() instanceof MapsScreen, 40);
			DioramaClientTest.clickButton(context, "gui.done");
			context.waitFor(mc -> mc.gui.screen() instanceof MapScreen, 40);
			waitForMap(context, regionalKey);
			DioramaClientTest.settle(context, 40);
			expectHome(context, "the second address pointed back at itself", false);
			if (!names(context).contains(OWN_WAYPOINT)) {
				throw new AssertionError("The second address's own waypoint didn't come back: " + names(context));
			}
			context.setScreen(() -> null);
			boolean homeKept = context.computeOnClient(mc -> Files.isDirectory(WorldKey.folder(homeKey)));
			if (!homeKept) {
				throw new AssertionError("The first address's map went when the second stopped using it");
			}
			RealServer.leave(context);
		}
	}

	/** Joins at this host, waits for the map, and returns the world's folder. */
	private static String join(ClientGameTestContext context, TestDedicatedServerContext server, String host, int port) {
		RealServer.joinAt(context, host, port);
		server.runCommand("time set noon");
		server.runCommand("weather clear");
		context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 150, 2400);
		DioramaClientTest.settle(context, 60);
		String key = context.computeOnClient(mc -> WorldKey.current());
		dev.diorama.Diorama.LOGGER.info("Joined at {}: folder {}", host, key);
		return key;
	}

	/** Waits for the map to open again under this folder, as it does after the address is pointed elsewhere. */
	private static void waitForMap(ClientGameTestContext context, String key) {
		context.waitFor(mc -> key.equals(WorldKey.current()) && MapSession.get() != null && MapSession.get().map().chunkCount() > 150, 2400);
	}

	private static List<String> names(ClientGameTestContext context) {
		return context.computeOnClient(mc -> WaypointStore.get().all().stream().map(w -> w.name).toList());
	}

	/** Whether the first address's waypoint and its map near spawn show, as {@code shown} says they should. */
	private static void expectHome(ClientGameTestContext context, String when, boolean shown) {
		List<String> names = names(context);
		float known = context.computeOnClient(mc -> DioramaClientTest.overviewKnown(100, Projection.v(70, 0)));
		dev.diorama.Diorama.LOGGER.info("Server addresses, {}: waypoints {}, strip near spawn {} known", when, names, known);
		if (names.contains(WAYPOINT) != shown) {
			throw new AssertionError("The first address's waypoint " + (shown ? "is missing on " : "shows on ") + when + ": " + names);
		}
		if (shown ? known < 0.5F : known > 0.1F) {
			throw new AssertionError("The first address's map near spawn is " + known + " known on " + when);
		}
	}
}
