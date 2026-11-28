package dev.diorama.test;

import com.mojang.blaze3d.platform.InputConstants;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.bake.TileKey;
import dev.diorama.drawing.Drawing;
import dev.diorama.drawing.DrawingStore;
import dev.diorama.drawing.ServerDrawings;
import dev.diorama.render.MapViewport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.components.AbstractWidget;

/**
 * Drawings shared on a real server with Diorama (opt-in: {@code shared-drawings}, with
 * {@code --env DIORAMA_REAL_SERVER=1}), as friends drawing their countries' borders use them. The
 * server's file starts with a border {@value #OTHER} drew round the middle of the world.
 *
 * <ul>
 * <li>The server adds {@code share-drawings=everyone} to its settings file, and sends the border
 *     as the player joins: it's on their map, and the right-click menu on it says who drew it.</li>
 * <li>The player's eraser leaves it alone, and a Diorama that took it off anyway gets it back from
 *     the server.</li>
 * <li>With the draw column's Shared button on, a pen stroke drawn with the mouse goes to the server
 *     and comes back shared; the player's own copy goes.</li>
 * <li>On Fabric, {@value #OTHER} joins with Diorama ({@link SecondPlayer}): their map has the
 *     player's stroke, and a note they share shows on the player's map.</li>
 * <li>An operator can erase anyone's drawing.</li>
 * <li>Restarted with {@code share-drawings=ops}, the drawings are still there. A share by a player
 *     who is no longer an operator is refused, and the stroke stays theirs, with the reason where
 *     the help line was.</li>
 * </ul>
 */
final class SharedDrawingsTest {
	private static final String OTHER = "Bob";
	private static final String OVERWORLD = "minecraft:overworld";
	/** The border's corners round 0, 0, in blocks. */
	private static final int SIDE = 24;

	private SharedDrawingsTest() {
	}

	static void run(ClientGameTestContext context) {
		if (System.getenv("DIORAMA_REAL_SERVER") == null) {
			throw new AssertionError("shared-drawings needs a real server: run it with --env DIORAMA_REAL_SERVER=1");
		}
		Path home = Path.of(System.getProperty("user.home"), "real-servers", System.getenv("DIORAMA_NODE"));
		Path config = home.resolve("config").resolve("diorama-server.properties");
		Path file = home.resolve("world").resolve("diorama-drawings.json");
		List<String> wrong = new ArrayList<>();
		context.getInput().resizeWindow(1600, 900);
		Settings.DrawingsShown shown = context.computeOnClient(mc -> Settings.get().drawings);
		context.runOnClient(mc -> Settings.get().drawings = Settings.DrawingsShown.ALWAYS);

		// As a server owner finds it: nothing set. The world has the friend's border already.
		delete(config);
		UUID border = UUID.randomUUID();
		UUID other = UUID.nameUUIDFromBytes(("OfflinePlayer:" + OTHER).getBytes(StandardCharsets.UTF_8));
		write(file, "[{\"id\":\"" + border + "\",\"owner\":\"" + other + "\",\"ownerName\":\"" + OTHER + "\",\"kind\":0,\"dimension\":\"" + OVERWORLD
			+ "\",\"color\":-65536,\"turns\":0,\"text\":\"\",\"points\":" + square() + "}]");
		String me;
		Drawing mine;
		try (RealServer server = RealServer.start(true)) {
			for (int i = 0; i < 40 && !(Files.exists(config) && read(config).contains("\nshare-drawings=everyone\n")); i++) {
				context.waitTicks(5);
			}
			expect(wrong, Files.exists(config) && read(config).contains("\nshare-drawings=everyone\n"),
				"the server didn't add share-drawings=everyone to its settings file:\n" + (Files.exists(config) ? read(config) : "(no file)"));
			server.command("time set noon");
			server.join(context);
			me = context.computeOnClient(mc -> mc.player.getScoreboardName());
			server.command("deop " + me);
			server.commandAndWait("tp " + me + " 0 140 0", "Teleported " + me, 120);
			context.waitFor(mc -> ServerDrawings.available() && find(border) != null, 1200);
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 100, 2400);
			expect(wrong, context.computeOnClient(mc -> OTHER.equals(find(border).ownerName) && !ServerDrawings.mine(find(border))),
				"the border came as " + context.computeOnClient(mc -> find(border).ownerName) + "'s, and mine " + context.computeOnClient(mc -> ServerDrawings.mine(find(border))));

			open(context);
			context.takeScreenshot("shared-drawings-01-friends-border");
			// Right-click on the border's west side: the menu says who drew it, and offers nothing to do with it.
			float[] west = screen(context, -SIDE, 0);
			moveTo(context, west[0], west[1]);
			context.getInput().pressMouse(InputConstants.MOUSE_BUTTON_RIGHT);
			context.waitFor(mc -> ((MapScreen) mc.gui.screen()).menu() != null && !((MapScreen) mc.gui.screen()).menu().labels().contains(net.minecraft.client.resources.language.I18n.get("diorama.menu.finding")), 200);
			List<String> labels = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).menu().labels());
			expect(wrong, labels.contains("Shared by " + OTHER) && !labels.contains("Stop sharing") && !labels.contains("Share drawing"),
				"the menu on " + OTHER + "'s border has " + labels);
			context.takeScreenshot("shared-drawings-02-menu");
			context.getInput().pressKey(InputConstants.KEY_ESCAPE);
			context.waitTicks(2);

			// Draw mode: the Shared button is there on this server. The eraser dragged over the
			// friend's border leaves it.
			click(context, widget(context, s -> s.drawButton()));
			AbstractWidget shareButton = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).drawMode().shareButton());
			if (shareButton == null) {
				throw new AssertionError("Draw mode has no Shared button on a server that shares drawings");
			}
			click(context, widget(context, s -> s.drawMode().toolButtons().get(4)));
			float[] north = screen(context, 0, -SIDE);
			moveTo(context, north[0] - 3, north[1] + 3);
			context.getInput().holdMouse(InputConstants.MOUSE_BUTTON_LEFT);
			moveTo(context, north[0], north[1]);
			moveTo(context, north[0] + 3, north[1] - 3);
			context.getInput().releaseMouse(InputConstants.MOUSE_BUTTON_LEFT);
			context.waitTicks(40);
			expect(wrong, context.computeOnClient(mc -> find(border) != null), "my eraser took " + OTHER + "'s border off my map");
			// A Diorama that takes it off anyway (an old or changed one) gets it back: the server decides.
			context.runOnClient(mc -> ServerDrawings.remove(find(border)));
			waitFor(context, () -> find(border) != null, 400, "the server to put back " + OTHER + "'s border after I removed it without the right", wrong);
			expect(wrong, read(file).contains(border.toString()), "the server's file lost " + OTHER + "'s border after I removed it without the right");

			// The pen with Shared on: a stroke across the middle, drawn with the mouse.
			click(context, widget(context, s -> s.drawMode().shareButton()));
			click(context, widget(context, s -> s.drawMode().toolButtons().get(0)));
			int ownBefore = context.computeOnClient(mc -> DrawingStore.get().in(OVERWORLD).size());
			float[] from = screen(context, -SIDE + 6, -6);
			float[] to = screen(context, SIDE - 6, 6);
			moveTo(context, from[0], from[1]);
			context.getInput().holdMouse(InputConstants.MOUSE_BUTTON_LEFT);
			for (int i = 1; i <= 16; i++) {
				double t = i / 16.0;
				moveTo(context, from[0] + (to[0] - from[0]) * t, from[1] + (to[1] - from[1]) * t + Math.sin(t * Math.PI * 2) * 8);
			}
			context.getInput().releaseMouse(InputConstants.MOUSE_BUTTON_LEFT);
			waitFor(context, () -> ServerDrawings.in(OVERWORLD).stream().anyMatch(ServerDrawings::mine), 400, "my shared stroke to come back from the server", wrong);
			mine = context.computeOnClient(mc -> ServerDrawings.in(OVERWORLD).stream().filter(ServerDrawings::mine).findFirst().orElse(null));
			Drawing sent = mine;
			expect(wrong, sent != null && context.computeOnClient(mc -> DrawingStore.get().in(OVERWORLD).size() == ownBefore
					&& DrawingStore.get().in(OVERWORLD).stream().noneMatch(d -> d.id.equals(sent.id))),
				"my own copy of the shared stroke is still among my drawings");
			expect(wrong, sent != null && read(file).contains(sent.id.toString()), "my shared stroke came back before the server's file had it");
			moveTo(context, 800, 10);
			context.waitTicks(3);
			context.takeScreenshot("shared-drawings-03-shared-stroke");
			String help = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).drawMode().help().getString());
			expect(wrong, help.startsWith("Shared · "), "the help line while sharing is \"" + help + "\"");
			context.setScreen(() -> null);

			// The menu on the player's own shared stroke: Stop sharing makes it theirs alone again,
			// and Share drawing on it shares it once more.
			if (sent != null) {
				open(context);
				List<String> onMine = menuOn(context, sent.id);
				expect(wrong, onMine.contains("Shared by " + me) && onMine.contains("Stop sharing"), "the menu on my shared stroke has " + onMine);
				choose(context, "Stop sharing");
				waitFor(context, () -> find(sent.id) == null && DrawingStore.get().in(OVERWORLD).stream().anyMatch(d -> d.id.equals(sent.id)), 400,
					"Stop sharing to make my stroke my own again", wrong);
				waitFor(context, () -> !read(file).contains(sent.id.toString()), 400, "the server's file to drop the stroke I stopped sharing", wrong);
				List<String> onOwn = menuOn(context, sent.id);
				expect(wrong, onOwn.contains("Share drawing") && onOwn.stream().noneMatch(label -> label.startsWith("Shared by")), "the menu on my own stroke has " + onOwn);
				choose(context, "Share drawing");
				waitFor(context, () -> find(sent.id) != null && DrawingStore.get().in(OVERWORLD).stream().noneMatch(d -> d.id.equals(sent.id)), 400,
					"Share drawing to share my stroke again", wrong);
				expect(wrong, read(file).contains(sent.id.toString()), "the server's file hasn't the stroke shared again");
				context.setScreen(() -> null);
			}

			if (Puppet.WORKS && mine != null) {
				// The friend, with Diorama: they have the stroke, and a note they share comes to this map.
				try (SecondPlayer bob = SecondPlayer.join(OTHER, server)) {
					String theirs = bob.drawings(() -> context.waitTicks(20));
					expect(wrong, theirs != null && theirs.contains(sent.id + " " + me), OTHER + "'s map has these shared drawings:\n" + theirs);
					bob.note(SIDE / 2, SIDE / 2, "Bob's country");
					waitFor(context, () -> ServerDrawings.in(OVERWORLD).stream().anyMatch(d -> d.kind == Drawing.Kind.NOTE && d.text.equals("Bob's country") && OTHER.equals(d.ownerName)),
						1200, OTHER + "'s shared note to reach my map", wrong);
					open(context);
					context.takeScreenshot("shared-drawings-04-friends-note");
					context.setScreen(() -> null);
				}
			}

			// Dying makes the game a new player object on the same connection: sharing still works after.
			server.command("kill " + me);
			context.waitFor(mc -> mc.player != null && mc.player.isDeadOrDying(), 400);
			context.runOnClient(mc -> mc.player.respawn());
			context.waitFor(mc -> mc.player != null && mc.player.isAlive() && !(mc.gui.screen() instanceof net.minecraft.client.gui.screens.DeathScreen), 400);
			context.waitTicks(20);
			UUID respawned = context.computeOnClient(mc -> {
				Drawing note = new Drawing(Drawing.Kind.NOTE, OVERWORLD, 0xFFFFFFFF,
					new double[] {Projection.u(-SIDE / 2.0, -SIDE / 2.0), Projection.v(-SIDE / 2.0, 64, -SIDE / 2.0)}, "After respawning");
				DrawingStore.get().add(note);
				ServerDrawings.share(note);
				return note.id;
			});
			waitFor(context, () -> find(respawned) != null, 400, "a share after respawning to come back from the server", wrong);

			// An operator erases anyone's.
			server.command("op " + me);
			context.waitTicks(40);
			context.runOnClient(mc -> ServerDrawings.remove(find(border)));
			waitFor(context, () -> !read(file).contains(border.toString()), 400, "the server's file to drop " + OTHER + "'s border an operator erased", wrong);
			expect(wrong, context.computeOnClient(mc -> find(border) == null), "an operator couldn't erase " + OTHER + "'s border");
			RealServer.leave(context);
		}

		// Only operators share now; the drawings are still there after the restart.
		write(config, "share-drawings=ops\n");
		try (RealServer server = RealServer.start(true)) {
			server.join(context);
			context.waitFor(mc -> ServerDrawings.available(), 1200);
			context.waitTicks(40);
			UUID kept = mine == null ? null : mine.id;
			expect(wrong, kept != null && context.computeOnClient(mc -> find(kept) != null && find(border) == null),
				"after a restart, my stroke " + (kept != null && context.computeOnClient(mc -> find(kept) != null) ? "is" : "isn't") + " shared and the erased border "
					+ (context.computeOnClient(mc -> find(border) != null) ? "is back" : "is gone"));
			expect(wrong, context.computeOnClient(mc -> ServerDrawings.canShare()), "an operator can't share drawings with share-drawings=ops");
			// No longer an operator: the server refuses what's drawn next, and it stays the player's own.
			server.command("deop " + me);
			context.waitTicks(40);
			open(context);
			click(context, widget(context, s -> s.drawButton()));
			// Shared starts off on each server: turned on on the last one, it waits to be turned on here.
			expect(wrong, !context.computeOnClient(mc -> ServerDrawings.shareNew()), "Shared was still on after joining the server again");
			click(context, widget(context, s -> s.drawMode().shareButton()));
			click(context, widget(context, s -> s.drawMode().toolButtons().get(0)));
			int ownBefore = context.computeOnClient(mc -> DrawingStore.get().in(OVERWORLD).size());
			float[] from = screen(context, -SIDE, SIDE / 2.0);
			float[] to = screen(context, SIDE, SIDE / 2.0);
			moveTo(context, from[0], from[1]);
			context.getInput().holdMouse(InputConstants.MOUSE_BUTTON_LEFT);
			for (int i = 1; i <= 8; i++) {
				moveTo(context, from[0] + (to[0] - from[0]) * i / 8.0, from[1]);
			}
			context.getInput().releaseMouse(InputConstants.MOUSE_BUTTON_LEFT);
			waitFor(context, () -> ((MapScreen) net.minecraft.client.Minecraft.getInstance().gui.screen()).drawMode().help().getString().startsWith("Not shared"), 400,
				"the refusal on the help line", wrong);
			moveTo(context, 800, 10);
			context.waitTicks(3);
			context.takeScreenshot("shared-drawings-05-refused");
			List<Drawing> own = context.computeOnClient(mc -> DrawingStore.get().in(OVERWORLD));
			expect(wrong, own.size() == ownBefore + 1 && own.get(own.size() - 1).owner == null
					&& context.computeOnClient(mc -> ServerDrawings.in(OVERWORLD).stream().noneMatch(d -> d.id.equals(own.get(own.size() - 1).id))),
				"the refused stroke isn't kept as my own: " + own.size() + " own drawings, " + ownBefore + " before");
			Drawing refused = own.get(own.size() - 1);
			context.runOnClient(mc -> DrawingStore.get().remove(refused));
			context.setScreen(() -> null);
			RealServer.leave(context);
		}

		delete(config);
		delete(file);
		context.runOnClient(mc -> Settings.get().drawings = shown);
		if (!wrong.isEmpty()) {
			throw new AssertionError("Shared drawings are wrong:\n" + String.join("\n", wrong));
		}
	}

	/** The border: a square of side {@code 2 * SIDE} round 0, 0, at y 64, in map space. */
	private static String square() {
		int[][] corners = {{-SIDE, -SIDE}, {SIDE, -SIDE}, {SIDE, SIDE}, {-SIDE, SIDE}, {-SIDE, -SIDE}};
		StringBuilder out = new StringBuilder("[");
		for (int[] c : corners) {
			if (out.length() > 1) {
				out.append(',');
			}
			out.append(c[0]).append(',').append(Projection.v(c[0], 64, c[1]));
		}
		return out.append(']').toString();
	}

	private static Drawing find(UUID id) {
		return ServerDrawings.in(OVERWORLD).stream().filter(d -> d.id.equals(id)).findFirst().orElse(null);
	}

	/** Opens the map on the middle of the world. */
	private static void open(ClientGameTestContext context) {
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(0, Projection.v(0, 64, 0), 4.0, TileKey.SURFACE));
		context.waitTicks(60);
		moveTo(context, 800, 10);
		context.waitTicks(3);
	}

	/** Right-clicks the middle point of a drawing, shared or the player's own, and returns the menu's lines. */
	private static List<String> menuOn(ClientGameTestContext context, UUID id) {
		float[] at = context.computeOnClient(mc -> {
			MapViewport.View view = ((MapScreen) mc.gui.screen()).view();
			Drawing drawing = find(id);
			if (drawing == null) {
				drawing = DrawingStore.get().in(OVERWORLD).stream().filter(d -> d.id.equals(id)).findFirst().orElseThrow();
			}
			double[] p = drawing.shown();
			int k = drawing.pointCount() / 2 * 2;
			return new float[] {view.screenX(p[k]), view.screenY(p[k + 1])};
		});
		moveTo(context, at[0], at[1]);
		context.getInput().pressMouse(InputConstants.MOUSE_BUTTON_RIGHT);
		String finding = net.minecraft.client.resources.language.I18n.get("diorama.menu.finding");
		context.waitFor(mc -> ((MapScreen) mc.gui.screen()).menu() != null && !((MapScreen) mc.gui.screen()).menu().labels().contains(finding), 200);
		return context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).menu().labels());
	}

	/** Clicks a line of the open menu. */
	private static void choose(ClientGameTestContext context, String label) {
		float[] at = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).menu().centreOf(label));
		if (at == null) {
			throw new AssertionError("The menu has no " + label);
		}
		click(context, at);
		context.waitTicks(2);
	}

	/** Where a place at y 64 is on the map screen, in GUI pixels. */
	private static float[] screen(ClientGameTestContext context, double x, double z) {
		return context.computeOnClient(mc -> {
			MapViewport.View view = ((MapScreen) mc.gui.screen()).view();
			return new float[] {view.screenX(Projection.u(x, z)), view.screenY(Projection.v(x, 64, z))};
		});
	}

	private interface WidgetOf {
		AbstractWidget get(MapScreen screen);
	}

	private static float[] widget(ClientGameTestContext context, WidgetOf of) {
		return context.computeOnClient(mc -> {
			AbstractWidget w = of.get((MapScreen) mc.gui.screen());
			return new float[] {w.getX() + w.getWidth() / 2.0F, w.getY() + w.getHeight() / 2.0F};
		});
	}

	private static void click(ClientGameTestContext context, float[] at) {
		moveTo(context, at[0], at[1]);
		context.getInput().pressMouse(InputConstants.MOUSE_BUTTON_LEFT);
		context.waitTick();
	}

	private static void moveTo(ClientGameTestContext context, double x, double y) {
		double scale = context.computeOnClient(mc -> mc.getWindow().getGuiScale());
		context.getInput().setCursorPos(x * scale, y * scale);
		context.waitTick();
	}

	private static void waitFor(ClientGameTestContext context, java.util.function.BooleanSupplier done, int ticks, String what, List<String> wrong) {
		try {
			context.waitFor(mc -> done.getAsBoolean(), ticks);
		} catch (AssertionError e) {
			wrong.add("waited in vain for " + what);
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
