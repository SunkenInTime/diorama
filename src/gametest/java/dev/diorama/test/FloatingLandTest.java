package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.Facing;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.MinimapHud;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.data.TileStore;
import dev.diorama.render.GroundOpening;
import dev.diorama.render.MapLevel;
import dev.diorama.render.UnderMap;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Land floating far above the player, drawn over them on the minimap (section
 * {@code floating-land}). The map is drawn at an angle, so an island a hundred blocks up lands on
 * ground some eighty blocks north of it. A player standing there on a red floor has a lime island
 * all over the minimap: with See under islands off the minimap shows lime by the arrow, on
 * it shows the red floor, and that ground is saved with the map. Standing on the island itself it's
 * lime again, as the island is then what the player is on. A tower as tall, standing on the ground
 * in the same place, stays on the minimap: it's in front of the player, where they can see it.
 */
final class FloatingLandTest {
	private FloatingLandTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		int x0 = 5200;
		int z0 = 5200;
		double zoom = context.computeOnClient(mc -> Settings.get().minimapPixelsPerBlock);
		boolean radar = context.computeOnClient(mc -> Settings.get().radarOnMinimap);
		Settings.Shape shape = context.computeOnClient(mc -> Settings.get().minimapShape);
		Settings.DayNight dayNight = context.computeOnClient(mc -> Settings.get().dayNight);
		// The island is built south of the player, which is where a map facing north needs it.
		Facing facing = Projection.facing();
		FacingTest.turnTo(context, Facing.NORTH);
		context.runOnClient(mc -> {
			Settings s = Settings.get();
			s.minimapPixelsPerBlock = 2;
			// A mob's icon by the arrow would be read as the ground.
			s.radarOnMinimap = false;
			s.groundUnderFloating = false;
			// The colours are read off the screen, and a slow machine gets here after dark.
			s.dayNight = Settings.DayNight.DAY;
		});
		// As far as many servers send chunks: the island's own are in reach, the land beyond it isn't.
		int distance = context.computeOnClient(mc -> mc.options.renderDistance().get());
		context.runOnClient(mc -> mc.options.renderDistance().set(8));
		world.getServer().runCommand("tp @a " + x0 + " 250 " + z0);
		context.waitFor(mc -> mc.player.blockPosition().getX() == x0, 200);
		// The island goes up to ten chunks south, further than the world is made by the time the player lands.
		world.getServer().runCommand("forceload add " + (x0 - 32) + " " + (z0 - 48) + " " + (x0 + 32) + " " + (z0 + 176));
		for (int i = 0; i < 1200 && !world.getServer().computeOnServer(server -> server.overworld().hasChunk(x0 >> 4, z0 + 176 >> 4) && server.overworld().hasChunk(x0 >> 4, z0 >> 4)); i++) {
			context.waitTick();
		}
		context.waitTicks(80);
		int g = world.getServer().computeOnServer(server -> server.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x0, z0));
		// A red floor with nothing over it or south of it that could be drawn over the player.
		world.getServer().runCommand("fill " + (x0 - 12) + " " + g + " " + (z0 - 12) + " " + (x0 + 12) + " " + (g + 20) + " " + (z0 + 12) + " air");
		world.getServer().runCommand("fill " + (x0 - 12) + " " + g + " " + (z0 + 13) + " " + (x0 + 12) + " " + (g + 30) + " " + (z0 + 40) + " air");
		world.getServer().runCommand("fill " + (x0 - 12) + " " + (g - 1) + " " + (z0 - 12) + " " + (x0 + 12) + " " + (g - 1) + " " + (z0 + 12) + " red_concrete");
		int ground = world.getServer().computeOnServer(server -> {
			int top = g;
			for (int x = x0 - 24; x <= x0 + 24; x += 4) {
				for (int z = z0 + 40; z <= z0 + 160; z += 4) {
					top = Math.max(top, server.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING, x, z));
				}
			}
			return top;
		});
		// A lime island with open air under all of it, placed so its top is drawn over the player.
		int bottom = Math.max(ground + 30, g + 70);
		int top = bottom + 5;
		int zc = z0 + (int) Math.round((top + 1 - g) * Projection.cos() / Projection.sin());
		world.getServer().runCommand("tp @a " + x0 + ".5 " + g + " " + z0 + ".5 180 30");
		context.waitFor(mc -> mc.player.onGround() && mc.player.blockPosition().getY() == g, 400);
		world.getServer().runCommand("fill " + (x0 - 20) + " " + bottom + " " + (zc - 20) + " " + (x0 + 20) + " " + top + " " + (zc + 20) + " lime_concrete");
		// A pillar up to it, as players build to reach one: too little to make it land that stands on the ground.
		world.getServer().runCommand("fill " + x0 + " " + (g - 20) + " " + zc + " " + (x0 + 1) + " " + (bottom - 1) + " " + (zc + 1) + " stone");
		context.waitFor(mc -> !mc.level.getBlockState(new BlockPos(x0, top, zc + 20)).isAir(), 400);
		Diorama.LOGGER.info("floating-land: floor at y {}, island from y {} to {} around z {}, ground under it up to y {}", g - 1, bottom, top, zc, ground);
		DioramaClientTest.settle(context, 100);

		int off = sample(context, "floating-01-off");
		if (!lime(off)) {
			throw new AssertionError("With See under islands off, the minimap should show the island by the arrow, got " + hex(off));
		}

		int[] mapOff = fullMap(context, "floating-01-off-map");
		if (!lime(mapOff[0]) || mapOff[1] != top + 1 || mapOff[2] != top + 1) {
			throw new AssertionError("With See under islands off, the map should show the island by the arrow and pick it at y " + (top + 1) + ", got " + hex(mapOff[0]) + " and y " + mapOff[1]
				+ ", and y " + mapOff[2] + " at the arrow");
		}

		context.runOnClient(mc -> Settings.get().groundUnderFloating = true);
		int over = Integer.MIN_VALUE;
		for (int i = 0; i < 600 && over == Integer.MIN_VALUE; i++) {
			context.waitTick();
			over = landOver(context);
		}
		if (over != bottom) {
			throw new AssertionError("The island's lowest block over the player is at y " + bottom + ", the map says " + (over == Integer.MIN_VALUE ? "nothing floats there" : "y " + over));
		}
		// The ground opens over a third of a second.
		context.waitTicks(30);
		int on = sample(context, "floating-02-on");
		if (!red(on)) {
			throw new AssertionError("With See under islands on, the minimap should show the red floor by the arrow, got " + hex(on));
		}

		context.runOnClient(mc -> Settings.get().minimapShape = Settings.Shape.ROUND);
		context.waitTicks(10);
		int round = sample(context, "floating-02-on-round");
		context.runOnClient(mc -> Settings.get().minimapShape = shape);
		if (!red(round)) {
			throw new AssertionError("On a round minimap too the red floor should show by the arrow, got " + hex(round));
		}
		// The map shows the same ground, and what's picked there is the floor, not the island over it.
		int[] mapOn = fullMap(context, "floating-02-on-map");
		if (!red(mapOn[0]) || mapOn[1] != g) {
			throw new AssertionError("With See under islands on, the map should show the red floor by the arrow and pick it at y " + g + ", got " + hex(mapOn[0]) + " and y " + mapOn[1]);
		}
		// Right at the arrow the island's middle is drawn, where the pillar runs up through it: those blocks are the island's, and go with it.
		if (mapOn[2] != g) {
			throw new AssertionError("The island's blocks over the pillar up to it should go with the island, and the map pick the floor at y " + g + " at the arrow, got y " + mapOn[2]);
		}
		if (System.getenv("DIORAMA_GIF") != null) {
			walk(context, world, x0, g, z0);
		}

		// Saved beside the sky view's tiles, a few seconds after it's made.
		Path saved = context.computeOnClient(mc -> {
			TileStore store = MapSession.get().map().savedMap();
			double u = Projection.u(mc.player.getX(), mc.player.getZ());
			double v = Projection.v(mc.player.getX(), mc.player.getY(), mc.player.getZ());
			return store == null ? null : store.folder().resolve("under").resolve((int) Math.floor(u / Projection.TILE_UNITS) + "_" + (int) Math.floor(v / Projection.TILE_UNITS) + ".omt");
		});
		if (saved == null) {
			throw new AssertionError("The test world's map isn't saved");
		}
		for (int i = 0; i < 400 && !Files.exists(saved); i++) {
			context.waitTick();
		}
		if (!Files.exists(saved)) {
			throw new AssertionError("The ground behind the island wasn't saved to " + saved);
		}
		try {
			Path sky = saved.getParent().getParent().resolve(saved.getFileName());
			Diorama.LOGGER.info("floating-land: the ground behind the island takes {} bytes on disk, beside a sky view tile of {}", Files.size(saved), Files.exists(sky) ? Files.size(sky) : -1);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}

		// On the island the island is the player's own ground, and stays.
		world.getServer().runCommand("tp @a " + x0 + ".5 " + (top + 1) + " " + zc + ".5 180 30");
		context.waitFor(mc -> mc.player.onGround() && mc.player.blockPosition().getY() == top + 1, 400);
		DioramaClientTest.settle(context, 60);
		int standing = sample(context, "floating-03-on-island");
		if (!lime(standing)) {
			throw new AssertionError("Standing on the island, the minimap should show the island by the arrow, got " + hex(standing));
		}

		world.getServer().runCommand("tp @a " + x0 + ".5 " + g + " " + z0 + ".5 180 30");
		context.waitFor(mc -> mc.player.onGround() && mc.player.blockPosition().getY() == g, 400);
		turned(context, world, x0, g, z0);

		// A tower as tall in the island's place, standing on the ground: nothing floats, and the minimap shows the tower.
		world.getServer().runCommand("fill " + (x0 - 20) + " " + bottom + " " + (zc - 20) + " " + (x0 + 20) + " " + top + " " + (zc + 20) + " air");
		for (int y = g - 8; y <= top; y += 30) {
			world.getServer().runCommand("fill " + (x0 - 10) + " " + y + " " + (zc - 10) + " " + (x0 + 10) + " " + Math.min(top, y + 29) + " " + (zc + 10) + " stone");
		}
		context.waitFor(mc -> mc.level.getBlockState(new BlockPos(x0, top, zc + 20)).isAir() && !mc.level.getBlockState(new BlockPos(x0, top, zc + 10)).isAir(), 400);
		DioramaClientTest.settle(context, 100);
		context.waitTicks(60);
		int tower = landOver(context);
		if (tower != Integer.MIN_VALUE) {
			throw new AssertionError("A tower standing on the ground was taken for floating land from y " + tower);
		}
		int stone = sample(context, "floating-04-tower");
		if (red(stone) || lime(stone)) {
			throw new AssertionError("Behind a tower standing on the ground, the minimap should show the tower by the arrow, got " + hex(stone));
		}

		world.getServer().runCommand("forceload remove all");
		FacingTest.turnTo(context, facing);
		context.runOnClient(mc -> mc.options.renderDistance().set(distance));
		context.runOnClient(mc -> {
			Settings s = Settings.get();
			s.minimapPixelsPerBlock = zoom;
			s.radarOnMinimap = radar;
			s.dayNight = dayNight;
		});
	}

	/**
	 * Frames of walking north out from under the island's picture and back in, for a GIF: the
	 * ground closes as the island's edge passes the arrow and opens again on the way back. A frame a
	 * tick and a quarter block a frame, which is walking pace at 20 frames a second; the test
	 * machine takes longer than a tick over each, so the opening is stretched by as much and lasts
	 * its six frames. The floor is 12 blocks to each side, and the island's picture ends about 16
	 * north of the player.
	 */
	private static void walk(ClientGameTestContext context, TestSingleplayerContext world, int x0, int g, int z0) {
		world.getServer().runCommand("fill " + (x0 - 12) + " " + g + " " + (z0 - 40) + " " + (x0 + 12) + " " + (g + 20) + " " + (z0 - 13) + " air");
		world.getServer().runCommand("fill " + (x0 - 12) + " " + (g - 1) + " " + (z0 - 40) + " " + (x0 + 12) + " " + (g - 1) + " " + (z0 - 13) + " orange_concrete");
		DioramaClientTest.settle(context, 60);
		long start = System.nanoTime();
		for (int i = 0; i < 10; i++) {
			context.waitTick();
			context.takeScreenshot("floating-pace-" + i);
		}
		long frameMs = (System.nanoTime() - start) / 10_000_000;
		Diorama.LOGGER.info("floating-land: {} ms a frame", frameMs);
		openMs(Math.max(300, frameMs * 6));
		int frame = 0;
		for (int pass = 0; pass < 2; pass++) {
			for (int i = 0; i <= 120; i++) {
				double z = z0 + 0.5 - (pass == 0 ? i : 120 - i) * 0.25;
				world.getServer().runCommand("tp @a " + x0 + ".5 " + g + " " + z + " " + (pass == 0 ? 180 : 0) + " 30");
				context.waitTick();
				context.takeScreenshot(String.format("floating-walk-%03d", frame++));
			}
		}
		openMs(300);
		world.getServer().runCommand("tp @a " + x0 + ".5 " + g + " " + z0 + ".5 180 30");
		context.waitTicks(40);
	}

	/** How long the minimap takes to open the ground, which has no setter: set here only. */
	private static void openMs(long ms) {
		try {
			java.lang.reflect.Field field = GroundOpening.class.getDeclaredField("openMs");
			field.setAccessible(true);
			field.setLong(null, ms);
		} catch (ReflectiveOperationException e) {
			throw new AssertionError("GroundOpening has no field openMs", e);
		}
	}

	/**
	 * The same with the map turned to face east: the island that lands on the player is then
	 * another way off, and the chunks its land is taken off are read turned.
	 */
	private static void turned(ClientGameTestContext context, TestSingleplayerContext world, int x0, int g, int z0) {
		Facing east = Facing.EAST;
		FacingTest.turnTo(context, east);
		int tx = east.blockX(x0, z0);
		int tz = east.blockZ(x0, z0);
		int farX = east.worldBlockX(tx, tz + 176);
		int farZ = east.worldBlockZ(tx, tz + 176);
		world.getServer().runCommand("forceload add " + box(east, tx - 32, null, tz - 48, tx + 32, null, tz + 176));
		for (int i = 0; i < 1200 && !world.getServer().computeOnServer(server -> server.overworld().hasChunk(farX >> 4, farZ >> 4)); i++) {
			context.waitTick();
		}
		context.waitTicks(80);
		int ground = world.getServer().computeOnServer(server -> {
			int top = g;
			for (int x = tx - 24; x <= tx + 24; x += 4) {
				for (int z = tz + 40; z <= tz + 160; z += 4) {
					top = Math.max(top, server.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING, east.worldBlockX(x, z), east.worldBlockZ(x, z)));
				}
			}
			return top;
		});
		int bottom = Math.max(ground + 30, g + 70);
		int top = bottom + 5;
		int middle = tz + (int) Math.round((top + 1 - g) * Projection.cos() / Projection.sin());
		world.getServer().runCommand("fill " + box(east, tx - 12, g, tz + 13, tx + 12, g + 30, tz + 40) + " air");
		world.getServer().runCommand("fill " + box(east, tx - 20, bottom, middle - 20, tx + 20, top, middle + 20) + " lime_concrete");
		BlockPos edge = new BlockPos(east.worldBlockX(tx, middle + 20), top, east.worldBlockZ(tx, middle + 20));
		context.waitFor(mc -> !mc.level.getBlockState(edge).isAir(), 400);
		DioramaClientTest.settle(context, 100);
		int over = Integer.MIN_VALUE;
		for (int i = 0; i < 600 && over == Integer.MIN_VALUE; i++) {
			context.waitTick();
			over = landOver(context);
		}
		if (over != bottom) {
			throw new AssertionError("With the map facing east, the island's lowest block over the player is at y " + bottom + ", the map says "
				+ (over == Integer.MIN_VALUE ? "nothing floats there" : "y " + over));
		}
		context.waitTicks(30);
		int on = sample(context, "floating-05-facing-east");
		if (!red(on)) {
			throw new AssertionError("With the map facing east, the minimap should show the red floor by the arrow, got " + hex(on));
		}
		world.getServer().runCommand("fill " + box(east, tx - 20, bottom, middle - 20, tx + 20, top, middle + 20) + " air");
		FacingTest.turnTo(context, Facing.NORTH);
	}

	/** A box of the turned map's blocks as a command has it in the world: "x y z x y z", or "x z x z" without heights. */
	private static String box(Facing facing, int tx0, Integer y0, int tz0, int tx1, Integer y1, int tz1) {
		int ax = facing.worldBlockX(tx0, tz0);
		int az = facing.worldBlockZ(tx0, tz0);
		int bx = facing.worldBlockX(tx1, tz1);
		int bz = facing.worldBlockZ(tx1, tz1);
		return Math.min(ax, bx) + (y0 == null ? " " : " " + y0 + " ") + Math.min(az, bz) + " " + Math.max(ax, bx) + (y1 == null ? " " : " " + y1 + " ") + Math.max(az, bz);
	}

	/**
	 * The full map, opened on the player and zoomed in: the screen's colour a little up and left of
	 * the arrow (three and a half blocks west, two and a half map rows up), the y a player would
	 * stand at on what the map picks there, as its right-click menu and tooltip do, and the same
	 * right at the arrow.
	 */
	private static int[] fullMap(ClientGameTestContext context, String name) {
		context.setScreen(MapScreen::new);
		context.waitTicks(5);
		context.runOnClient(mc -> {
			try {
				java.lang.reflect.Field zoom = MapScreen.class.getDeclaredField("zoom");
				zoom.setAccessible(true);
				zoom.setDouble(mc.gui.screen(), 4);
			} catch (ReflectiveOperationException e) {
				throw new AssertionError("MapScreen has no field zoom", e);
			}
		});
		// The ground opens over a third of a second.
		context.waitTicks(40);
		BufferedImage shot;
		try {
			shot = ImageIO.read(context.takeScreenshot(name).toFile());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		int[] at = context.computeOnClient(mc -> {
			double scale = mc.getWindow().getGuiScale();
			return new int[] {(int) ((mc.getWindow().getGuiScaledWidth() / 2.0 - 14) * scale), (int) ((mc.getWindow().getGuiScaledHeight() / 2.0 - 10) * scale)};
		});
		int[] y = new int[2];
		for (int i = 0; i < 2; i++) {
			double west = i == 0 ? 3.5 : 0;
			double up = i == 0 ? 2.5 : 0;
			y[i] = context.computeOnClient(mc -> {
				try {
					java.lang.reflect.Method pick = MapScreen.class.getDeclaredMethod("spotAtMap", double.class, double.class, boolean.class);
					pick.setAccessible(true);
					double u = Projection.u(mc.player.getX(), mc.player.getZ()) - west;
					double v = Projection.v(mc.player.getX(), mc.player.getY(), mc.player.getZ()) - up;
					MapLevel.Spot spot = ((java.util.concurrent.CompletableFuture<MapLevel.Spot>) pick.invoke(mc.gui.screen(), u, v, false)).getNow(null);
					return spot == null || spot.pos() == null ? Integer.MIN_VALUE : spot.pos().getY();
				} catch (ReflectiveOperationException e) {
					throw new AssertionError("MapScreen has no method spotAtMap", e);
				}
			});
		}
		context.setScreen(() -> null);
		context.waitTicks(5);
		return new int[] {shot.getRGB(at[0], at[1]) & 0xFFFFFF, y[0], y[1]};
	}

	/** The y of the lowest block of the floating land drawn over the player, as the minimap asks. */
	private static int landOver(ClientGameTestContext context) {
		return context.computeOnClient(mc -> {
			UnderMap under = MapSession.get().map().under();
			return under == null ? Integer.MIN_VALUE
				: under.landOver(Projection.u(mc.player.getX(), mc.player.getZ()), Projection.v(mc.player.getX(), mc.player.getY(), mc.player.getZ()));
		});
	}

	/** The screen's colour on the minimap a little up and left of the arrow, clear of it: six blocks west, four map rows up. */
	private static int sample(ClientGameTestContext context, String name) {
		BufferedImage shot;
		try {
			shot = ImageIO.read(context.takeScreenshot(name).toFile());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		int[] box = context.computeOnClient(mc -> MinimapHud.shown());
		if (box == null) {
			throw new AssertionError("The minimap isn't on screen");
		}
		double scale = context.computeOnClient(mc -> (double) mc.getWindow().getGuiScale());
		int x = (int) ((box[0] + box[2] / 2.0 - 12) * scale);
		int y = (int) ((box[1] + box[2] / 2.0 - 8) * scale);
		return shot.getRGB(x, y) & 0xFFFFFF;
	}

	private static boolean red(int rgb) {
		return (rgb >> 16) > (rgb >> 8 & 0xFF) + 50 && (rgb >> 16) > (rgb & 0xFF) + 50;
	}

	private static boolean lime(int rgb) {
		return (rgb >> 8 & 0xFF) > (rgb >> 16) + 30 && (rgb >> 8 & 0xFF) > (rgb & 0xFF) + 50;
	}

	private static String hex(int rgb) {
		return String.format("%06X", rgb);
	}
}
