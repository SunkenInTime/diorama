package dev.diorama.test;

import dev.diorama.MapScreen;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.bake.TileKey;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointListScreen;
import dev.diorama.waypoint.WaypointStore;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.components.Button;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * A dimension's waypoints switched off in it ({@code dimension-waypoints}, #452): two Overworld
 * waypoints ahead of the player, one in the Overworld's own folder and one in a folder of the
 * player's that holds a Nether waypoint too. Show here on the Overworld folder, clicked off with the
 * mouse, takes both out of the world, the minimap and the map, and leaves the folders' own Hide
 * alone; the other folder's Nether row stays bright. Saved with the world's folders, and the
 * Overworld's waypoints shown in the Nether as copies still show there. Clicked on again, both are
 * back.
 */
final class DimensionWaypointsTest {
	private static final String OVERWORLD = "minecraft:overworld";
	private static final String NETHER = "minecraft:the_nether";
	private static final String TRIPS = "Trips";
	/** Colours no block or other pin uses, to find each pin's head by. */
	private static final int CAMP = 0x00FFFF;
	private static final int MINE = 0xFF00FF;

	private DimensionWaypointsTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		world.getServer().runCommand("time set noon");
		world.getServer().runCommand("weather clear");
		context.setScreen(() -> null);
		context.waitFor(mc -> mc.player.onGround(), 600);
		BlockPos at = context.computeOnClient(mc -> mc.player.blockPosition());
		// Facing north, level, with both ahead, near enough for the minimap.
		world.getServer().runCommand("tp @a " + (at.getX() + 0.5) + " " + at.getY() + " " + (at.getZ() + 0.5) + " 180 0");
		Settings before = context.computeOnClient(mc -> Settings.get());
		boolean inWorld = before.waypointsInWorld;
		boolean onMap = before.waypointsOnMap;
		Settings.Beams beams = before.waypointBeams;
		int distance = before.waypointDistance;
		Waypoint camp = new Waypoint("Camp", at.getX() - 26, at.getY(), at.getZ() - 44, OVERWORLD, 0xFF000000 | CAMP);
		Waypoint mine = new Waypoint("Mine", at.getX() + 22, at.getY(), at.getZ() - 40, OVERWORLD, 0xFF000000 | MINE);
		mine.folder = TRIPS;
		Waypoint fortress = new Waypoint("Fortress", Math.floorDiv(at.getX(), 8), 70, Math.floorDiv(at.getZ(), 8), NETHER, Waypoint.PALETTE[1]);
		fortress.folder = TRIPS;
		context.runOnClient(mc -> {
			Settings s = Settings.get();
			s.waypointsInWorld = true;
			s.waypointsOnMap = true;
			// No beam: it's in the pin's colour too, and would count as the pin.
			s.waypointBeams = Settings.Beams.OFF;
			s.waypointDistance = 0;
			WaypointStore store = WaypointStore.get();
			store.all().stream().toList().forEach(store::remove);
			store.addFolder(TRIPS);
			store.add(camp);
			store.add(mine);
			store.add(fortress);
		});
		try {
			// Long enough for the commands' chat lines to fade.
			context.waitTicks(220);
			expect(context, camp, mine, "01-shown", true);

			// The Overworld's folder, where the player is: Show here reads on, and its tooltip says what it does.
			openList(context);
			Button on = showHere(context, true);
			context.takeScreenshot("dimension-waypoints-02-list-on");
			double scale = context.computeOnClient(mc -> mc.getWindow().getGuiScale());
			DioramaClientTest.moveCursor(context, (on.getX() + on.getWidth() / 2.0) * scale, (on.getY() + on.getHeight() / 2.0) * scale);
			context.waitTicks(25);
			context.takeScreenshot("dimension-waypoints-03-tooltip");

			// Clicked off.
			DioramaClientTest.clickWidget(context, on);
			context.waitTicks(5);
			context.getInput().setCursorPos(0, 0);
			context.waitTicks(2);
			showHere(context, false);
			context.takeScreenshot("dimension-waypoints-04-list-off");
			context.runOnClient(mc -> {
				WaypointStore store = WaypointStore.get();
				if (store.showsIn(OVERWORLD, OVERWORLD)) {
					throw new AssertionError("Show here on the Overworld folder didn't switch the Overworld's waypoints off");
				}
				if (store.folderHidden(WaypointStore.dimensionKey(OVERWORLD)) || store.folderHidden(WaypointStore.customKey(TRIPS))) {
					throw new AssertionError("Switching the Overworld's waypoints off hid a folder as well");
				}
				if (!camp.visible || !mine.visible || store.shown(camp) || store.shown(mine) || !store.shown(fortress)) {
					throw new AssertionError("With the Overworld's waypoints off there, Camp should show " + store.shown(camp) + " = false, Mine "
						+ store.shown(mine) + " = false, the Nether's Fortress " + store.shown(fortress) + " = true, each still visible itself");
				}
			});

			// The player's own folder: its Overworld row dimmed, its Nether one not.
			for (int step = 0; step < 3; step++) {
				DioramaClientTest.clickWidget(context, context.computeOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), ">")));
				context.waitTicks(3);
			}
			context.getInput().setCursorPos(0, 0);
			context.waitTicks(2);
			// Only a folder of the player's own has Rename: the arrows reached Trips.
			context.computeOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), Component.translatable("diorama.folder.rename").getString()));
			context.takeScreenshot("dimension-waypoints-05-own-folder");
			context.setScreen(() -> null);

			expect(context, camp, mine, "06-off", false);

			// Saved with the world's folders, so it stays off after the game starts again.
			context.runOnClient(mc -> {
				WaypointStore fresh = WaypointStore.open(WaypointStore.get().worldKey());
				if (fresh.showsIn(OVERWORLD, OVERWORLD)) {
					throw new AssertionError("The Overworld's waypoints read back from the folders file as switched on");
				}
			});

			// Shown in the Nether as copies, the Overworld's waypoints go by the Nether's switch, not this one.
			context.runOnClient(mc -> {
				WaypointStore store = WaypointStore.get();
				store.setShownIn(NETHER, OVERWORLD, true);
				try {
					Waypoint copy = store.shownIn(NETHER).stream().filter(w -> w.source() == camp).findFirst()
						.orElseThrow(() -> new AssertionError("No copy of Camp in the Nether with the Overworld shown there"));
					if (!store.shown(copy)) {
						throw new AssertionError("Camp's copy in the Nether is hidden by the Overworld's own switch");
					}
				} finally {
					store.setShownIn(NETHER, OVERWORLD, false);
				}
			});

			// Clicked on again.
			openList(context);
			DioramaClientTest.clickWidget(context, showHere(context, false));
			context.waitTicks(5);
			showHere(context, true);
			context.setScreen(() -> null);
			context.runOnClient(mc -> {
				if (!WaypointStore.open(WaypointStore.get().worldKey()).showsIn(OVERWORLD, OVERWORLD)) {
					throw new AssertionError("The Overworld's waypoints read back from the folders file as still switched off");
				}
			});
			expect(context, camp, mine, "07-shown-again", true);
		} finally {
			context.setScreen(() -> null);
			context.runOnClient(mc -> {
				Settings s = Settings.get();
				s.waypointsInWorld = inWorld;
				s.waypointsOnMap = onMap;
				s.waypointBeams = beams;
				s.waypointDistance = distance;
				s.save();
				WaypointStore store = WaypointStore.get();
				store.setShownIn(OVERWORLD, OVERWORLD, true);
				store.all().stream().toList().forEach(store::remove);
				store.deleteFolder(TRIPS);
			});
			context.waitTicks(5);
		}
	}

	private static void openList(ClientGameTestContext context) {
		context.setScreen(() -> {
			WaypointListScreen list = new WaypointListScreen(null);
			list.showDimension(OVERWORLD);
			return list;
		});
		context.waitTicks(5);
		context.getInput().setCursorPos(0, 0);
		context.waitTicks(2);
	}

	/** The folder bar's Show here button, which must read on or off. */
	private static Button showHere(ClientGameTestContext context, boolean on) {
		String label = CommonComponents.optionStatus(Component.translatable("diorama.folder.show_here"), on).getString();
		return context.computeOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), label));
	}

	/** Both pins in the world, on the minimap and on the full map, or none of them anywhere. */
	private static void expect(ClientGameTestContext context, Waypoint camp, Waypoint mine, String shot, boolean shown) {
		context.setScreen(() -> null);
		context.waitTicks(5);
		// The cursor moved for the screens turns the camera once they close: facing north again, level.
		context.runOnClient(mc -> {
			mc.player.setYRot(180);
			mc.player.setXRot(0);
			mc.player.yRotO = 180;
			mc.player.xRotO = 0;
		});
		context.waitTicks(3);
		BufferedImage picture = WaypointVisibilityTest.read(context.takeScreenshot("dimension-waypoints-" + shot));
		List<String> wrong = new ArrayList<>();
		for (Waypoint waypoint : List.of(camp, mine)) {
			int colour = waypoint.color & 0xFFFFFF;
			boolean ahead = context.computeOnClient(mc -> dev.diorama.waypoint.WorldProjection.project(waypoint.x + 0.5, waypoint.y + 1.0, waypoint.z + 0.5,
				mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight()) != null);
			if (!ahead) {
				throw new AssertionError(waypoint.name + " isn't in front of the camera, so the world check can't see it (" + shot + ")");
			}
			if (WaypointVisibilityTest.has(WaypointVisibilityTest.world(picture), colour) != shown) {
				wrong.add(waypoint.name + (shown ? " not in the world" : " in the world"));
			}
			if (WaypointVisibilityTest.has(WaypointVisibilityTest.minimap(picture), colour) != shown) {
				wrong.add(waypoint.name + (shown ? " not on the minimap" : " on the minimap"));
			}
		}
		context.setScreen(MapScreen::new);
		// Over the hint bar at the bottom, so no hover box covers the map.
		context.getInput().setCursorPos(1500, 880);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(Projection.u(camp.x + 24.5, camp.z + 2.5),
			Projection.v(camp.x + 24.5, camp.y, camp.z + 2.5), 2, TileKey.SURFACE));
		DioramaClientTest.settle(context, 20);
		BufferedImage onMap = WaypointVisibilityTest.read(context.takeScreenshot("dimension-waypoints-" + shot + "-map"));
		for (Waypoint waypoint : List.of(camp, mine)) {
			boolean pinned = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).pins().stream().anyMatch(p -> p.waypoint() == waypoint));
			if (pinned != shown || WaypointVisibilityTest.has(onMap, waypoint.color & 0xFFFFFF) != shown) {
				wrong.add(waypoint.name + (shown ? " not on the map" : " on the map"));
			}
		}
		context.setScreen(() -> null);
		if (!wrong.isEmpty()) {
			throw new AssertionError("With the Overworld's waypoints " + (shown ? "on" : "off") + " there: " + wrong + " (" + shot + ")");
		}
	}
}
