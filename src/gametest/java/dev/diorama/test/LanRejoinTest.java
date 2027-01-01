package dev.diorama.test;

import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.ServerAddresses;
import dev.diorama.WorldKey;
import dev.diorama.bake.TileKey;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerSelectionList;

/**
 * {@code lan-rejoin}: a world played over LAN keeps its map from one session to the next, though
 * Open to LAN picks another port each time unless the host types one.
 *
 * <ul>
 * <li>Hosting: this game's world, opened to LAN, saved and quit, then opened to LAN again on
 *     another port, still has the land it saw east of spawn.
 * <li>Joining, on Fabric ({@link Puppet#WORKS}): a second game hosts a copy of that world and opens
 *     it to LAN, and this game joins it from the multiplayer screen's LAN list, as players do. The
 *     first session sees land east of spawn. The host quits and opens the world on another port:
 *     the map has that land, and the second session sees land west of spawn. The host opens it on
 *     the same port again: the map has both. Moved to the folder a Diorama that kept the port named,
 *     as a host who always opens on one port has it from before, the map still has both.
 * </ul>
 */
final class LanRejoinTest {
	private static final int FAR = 600;

	private LanRejoinTest() {
	}

	static void run(ClientGameTestContext context) {
		List<String> wrong = new ArrayList<>();
		TestWorldSave save;
		int[] at;
		String hostKey;
		try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(s -> s.setSeed("diorama-lan")).create()) {
			at = arrive(context);
			hostKey = context.computeOnClient(mc -> WorldKey.current());
			FarPlayersTest.openLan(world);
			world.getServer().runCommand("gamemode creative @a");
			walk(context, world.getServer()::runCommand, "@a", at, FAR);
			save = world.getWorldSave();
		}
		try (TestSingleplayerContext again = save.open()) {
			arrive(context);
			FarPlayersTest.openLan(again);
			String key = context.computeOnClient(mc -> WorldKey.current());
			expect(wrong, hostKey.equals(key), "hosting again on another port opened map " + key + ", not " + hostKey);
			expectKnown(context, wrong, at, FAR, "lan-rejoin-01-host-again", "hosting again on another port");
		}

		if (Puppet.WORKS) {
			Path world = save.getSaveDirectory();
			int first = freePort();
			int second = freePort();
			while (second == first) {
				second = freePort();
			}
			int[] ports = {first, second, second, second};
			String[] keys = new String[ports.length];
			String[] when = {null, "joining on another port", "joining on the same port again", "joining after a Diorama that kept the port"};
			for (int visit = 0; visit < ports.length; visit++) {
				try (SecondPlayer host = SecondPlayer.host("Host", world)) {
					host.openToLan(ports[visit]);
					joinFromLanList(context, host, ports[visit]);
					keys[visit] = context.computeOnClient(mc -> WorldKey.current());
					String address = context.computeOnClient(mc -> mc.getCurrentServer().ip);
					String joined = context.computeOnClient(mc -> ServerAddresses.joined());
					dev.diorama.Diorama.LOGGER.info("lan-rejoin visit {}: joined {} from the LAN list, map {}", visit, address, keys[visit]);
					// On 26.4 a world opened to LAN with commands doesn't let a guest teleport: the host does.
					String me = context.computeOnClient(mc -> mc.player.getScoreboardName());
					host.onServer("gamemode creative " + me);
					context.waitTicks(10);
					if (visit == 0) {
						walk(context, host::onServer, me, at, FAR);
					} else {
						expect(wrong, keys[0].equals(keys[visit]), when[visit] + " opened map " + keys[visit] + ", not " + keys[0]);
						expectKnown(context, wrong, at, FAR, "lan-rejoin-0" + (2 * visit) + "-east", when[visit] + ", land seen east of spawn the first time");
						if (visit == 1) {
							walk(context, host::onServer, me, at, -FAR);
						} else {
							expectKnown(context, wrong, at, -FAR, "lan-rejoin-0" + (2 * visit + 1) + "-west", when[visit] + ", land seen west of spawn the time before");
						}
					}
					RealServer.leave(context);
					if (visit == 2) {
						keptPort(context, keys[visit], joined, address);
					}
				}
			}
		}
		if (!wrong.isEmpty()) {
			throw new AssertionError("A world played over LAN lost its map:\n" + String.join("\n", wrong));
		}
	}

	/**
	 * Moves the map to the folder a Diorama that kept the port named, as a host who opens on the
	 * same port each time has it from before the update.
	 */
	private static void keptPort(ClientGameTestContext context, String key, String joined, String address) {
		if (!key.startsWith(joined + "-") || joined.equals(WorldKey.key("server", address))) {
			// This Diorama keeps the port: the map is in that folder already.
			return;
		}
		Path from = context.computeOnClient(mc -> WorldKey.folder(key));
		Path to = context.computeOnClient(mc -> WorldKey.folder(WorldKey.key("server", address) + key.substring(joined.length())));
		// The next client tick starts the background save that awaitFolder waits for.
		context.waitFor(mc -> MapSession.get() == null, 1200);
		dev.diorama.render.MapLevel.awaitFolder(from);
		try {
			java.nio.file.Files.move(from, to);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		dev.diorama.Diorama.LOGGER.info("lan-rejoin: map moved to {}, as a Diorama that kept the port left it", to.getFileName());
	}

	/** In the world with the map filled in near the player; where they stand. */
	private static int[] arrive(ClientGameTestContext context) {
		context.waitFor(mc -> mc.player != null && MapSession.get() != null && MapSession.get().map().chunkCount() > 150, 2400);
		DioramaClientTest.settle(context, 60);
		return context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getY(), mc.player.blockPosition().getZ()});
	}

	/** Flies {@code far} blocks east (or west) of spawn and back, letting the map save what it saw. */
	private static void walk(ClientGameTestContext context, java.util.function.Consumer<String> command, String who, int[] at, int far) {
		int step = far / 3;
		for (int x = step; Math.abs(x) <= Math.abs(far); x += step) {
			command.accept("tp " + who + " " + (at[0] + x) + " 200 " + at[2]);
			context.waitTicks(20);
			DioramaClientTest.settle(context, 60);
		}
		command.accept("tp " + who + " " + at[0] + " 200 " + at[2]);
		context.waitTicks(20);
		DioramaClientTest.settle(context, 60);
	}

	/** Joins the world the host opened to LAN on {@code port} from the multiplayer screen's LAN list, with Join Server. */
	private static void joinFromLanList(ClientGameTestContext context, SecondPlayer host, int port) {
		context.setScreen(() -> new JoinMultiplayerScreen(new TitleScreen()));
		host.waitUntil(() -> context.computeOnClient(LanRejoinTest::selectLanEntry), () -> context.waitTicks(20));
		context.takeScreenshot("lan-rejoin-00-lan-list");
		DioramaClientTest.clickButton(context, "selectServer.select");
		context.waitFor(mc -> mc.level != null && mc.player != null && mc.gui.screen() == null, 6000);
		String joined = context.computeOnClient(mc -> mc.getCurrentServer().ip);
		if (!joined.endsWith(":" + port)) {
			throw new AssertionError("The LAN list's entry joined " + joined + ", not the host's world on port " + port);
		}
		arrive(context);
	}

	/**
	 * Selects the LAN list's entry, once the host's ping put it there. The only host is the one
	 * running now: the list is the new screen's own.
	 */
	private static boolean selectLanEntry(Minecraft mc) {
		if (!(mc.gui.screen() instanceof JoinMultiplayerScreen screen)) {
			return false;
		}
		for (var child : screen.children()) {
			if (child instanceof ServerSelectionList list) {
				for (ServerSelectionList.Entry entry : list.children()) {
					if (entry instanceof ServerSelectionList.NetworkServerEntry) {
						list.setSelected(entry);
						return true;
					}
				}
			}
		}
		return false;
	}

	/** Whether the map has the land {@code far} blocks east (or west) of spawn, with a picture of it. */
	private static void expectKnown(ClientGameTestContext context, List<String> wrong, int[] at, int far, String picture, String when) {
		double u = Projection.u(at[0] + far, at[2]);
		double v = Projection.v(at[0] + far, 70, at[2]);
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(Projection.u(at[0] + far / 2.0, at[2]), v, 0.25, TileKey.SURFACE));
		DioramaClientTest.settle(context, 40);
		context.takeScreenshot(picture);
		float seen = context.computeOnClient(mc -> DioramaClientTest.overviewKnown(u, v));
		dev.diorama.Diorama.LOGGER.info("lan-rejoin, {}: land {} blocks from spawn {} known", when, far, seen);
		expect(wrong, seen >= 0.5F, when + ": the land " + far + " blocks from spawn is " + seen + " known");
		context.setScreen(() -> null);
	}

	private static int freePort() {
		try (java.net.ServerSocket free = new java.net.ServerSocket(0)) {
			return free.getLocalPort();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void expect(List<String> wrong, boolean ok, String what) {
		if (!ok) {
			wrong.add(what);
		}
	}
}
