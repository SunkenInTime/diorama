package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.Settings;
import dev.diorama.render.IconBatch;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;

/**
 * Pens of animals and a crowd of villagers on the radar, standing still, most of their heads over
 * others (#607). A head's frame and face draw together, and the heads of a pen with them, so a pen
 * doesn't cost a few draws a head: the minimap and the map in each radar style take far fewer draws
 * and look exactly as they do drawn apart.
 */
final class RadarCrowdTest {
	private RadarCrowdTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		context.setScreen(() -> null);
		context.waitFor(mc -> mc.player.onGround(), 600);
		BlockPos at = context.computeOnClient(mc -> mc.player.blockPosition());
		int x = at.getX();
		int y = at.getY();
		int z = at.getZ();
		world.getServer().runCommand("fill " + (x - 16) + " " + y + " " + (z - 16) + " " + (x + 16) + " " + (y + 8) + " " + (z + 16) + " air");
		world.getServer().runCommand("fill " + (x - 16) + " " + (y - 1) + " " + (z - 16) + " " + (x + 16) + " " + (y - 1) + " " + (z + 16) + " grass_block");
		// A raised floor by the cow pen, so some heads have height carets over the others.
		world.getServer().runCommand("fill " + (x + 11) + " " + (y + 4) + " " + (z - 10) + " " + (x + 13) + " " + (y + 4) + " " + (z - 6) + " stone");
		String still = "{NoAI:1b,PersistenceRequired:1b,Silent:1b,Tags:[\"crowd\"]}";
		// Not on whole blocks, so the heads overlap by every amount.
		for (int i = 0; i < 120; i++) {
			world.getServer().runCommand("summon cow " + spot(x + 6, i, 5) + " " + y + " " + spot(z - 10, i / 5, 5) + " " + still);
		}
		for (int i = 0; i < 80; i++) {
			// Laying no eggs, which would move on the map between pictures.
			world.getServer().runCommand("summon chicken " + spot(x - 10, i, 4) + " " + y + " " + spot(z + 6, i / 4, 4) + " " + still.replace("}", ",EggLayTime:1000000}"));
		}
		for (int i = 0; i < 30; i++) {
			world.getServer().runCommand("summon villager " + spot(x - 13, i, 6) + " " + y + " " + spot(z - 13, i / 6, 6) + " " + still);
		}
		for (int i = 0; i < 12; i++) {
			world.getServer().runCommand("summon sheep " + spot(x + 11, i, 3) + " " + (y + 5) + " " + spot(z - 10, i / 3, 5) + " " + still);
		}
		context.runOnClient(mc -> mc.player.setXRot(-90));
		context.waitTicks(40);
		// Anything else, such as bees flying by before 1.21, where the world doesn't pause.
		world.getServer().runCommand("kill @e[type=!player,tag=!crowd]");
		DioramaClientTest.settle(context, 20);
		context.runOnClient(mc -> mc.gui.hud.getChat().clearMessages(false));
		Settings.RadarStyle style = context.computeOnClient(mc -> Settings.get().radarStyle);
		Settings.Shape shape = context.computeOnClient(mc -> Settings.get().minimapShape);
		try (WorldPause paused = WorldPause.pause(context)) {
			for (Settings.RadarStyle each : new Settings.RadarStyle[] {Settings.RadarStyle.HEADS, Settings.RadarStyle.FRAMED, Settings.RadarStyle.DOTS}) {
				context.runOnClient(mc -> Settings.get().radarStyle = each);
				same(context, world, "minimap-" + each.name().toLowerCase(java.util.Locale.ROOT));
			}
			context.runOnClient(mc -> {
				Settings.get().radarStyle = Settings.RadarStyle.HEADS;
				Settings.get().minimapShape = Settings.Shape.ROUND;
			});
			same(context, world, "minimap-round");
			context.runOnClient(mc -> Settings.get().minimapShape = shape);
			DioramaClientTest.openMapOnPlayer(context);
			same(context, world, "map");
			context.setScreen(() -> null);
		} finally {
			context.runOnClient(mc -> {
				IconBatch.drawTogether = true;
				Settings.get().radarStyle = style;
				Settings.get().minimapShape = shape;
			});
		}
		world.getServer().runCommand("kill @e[type=!player]");
		context.waitTicks(20);
		// What they dropped too, or it crowds the radar for the tests after.
		world.getServer().runCommand("kill @e[type=item]");
	}

	/** The {@code i}th of a row {@code across} blocks wide from {@code from}, a little off the middle of its block. */
	private static String spot(int from, int i, int across) {
		return String.format(java.util.Locale.ROOT, "%.2f", from + i % across + 0.2 + (i * 37 % 61) / 100.0);
	}

	/**
	 * The radar drawn apart, together and apart again: the same picture, in far fewer draws. What
	 * changes between the two pictures drawn apart, and near it, isn't the radar's: the sky before
	 * 1.21, where the world doesn't pause, or a fish that swam in since the others were cleared.
	 */
	private static void same(ClientGameTestContext context, TestSingleplayerContext world, String name) {
		world.getServer().runCommand("kill @e[type=!player,tag=!crowd]");
		double apart = draws(context, false);
		BufferedImage a = read(context.takeScreenshot("radar-crowd-" + name + "-apart"));
		double together = draws(context, true);
		BufferedImage b = read(context.takeScreenshot("radar-crowd-" + name));
		draws(context, false);
		BufferedImage again = read(context.takeScreenshot("radar-crowd-" + name + "-apart-again"));
		context.runOnClient(mc -> IconBatch.drawTogether = true);
		int width = a.getWidth();
		int height = a.getHeight();
		boolean[] moved = new boolean[width * height];
		int near = 12;
		for (int py = 0; py < height; py++) {
			for (int px = 0; px < width; px++) {
				if (a.getRGB(px, py) != again.getRGB(px, py)) {
					for (int ny = Math.max(0, py - near); ny <= Math.min(height - 1, py + near); ny++) {
						java.util.Arrays.fill(moved, ny * width + Math.max(0, px - near), ny * width + Math.min(width - 1, px + near) + 1, true);
					}
				}
			}
		}
		int differ = 0;
		int minX = Integer.MAX_VALUE;
		int minY = Integer.MAX_VALUE;
		int maxX = -1;
		int maxY = -1;
		for (int py = 0; py < height; py++) {
			for (int px = 0; px < width; px++) {
				if (!moved[py * width + px] && a.getRGB(px, py) != b.getRGB(px, py)) {
					differ++;
					minX = Math.min(minX, px);
					minY = Math.min(minY, py);
					maxX = Math.max(maxX, px);
					maxY = Math.max(maxY, py);
				}
			}
		}
		Diorama.LOGGER.info("radar-crowd {}: {} draws a batch drawn apart, {} together, {} pixels differ", name, apart, together, differ);
		if (differ > 0) {
			throw new AssertionError("Drawing the radar's icons together changed " + differ + " pixels of the " + name
				+ ", between " + minX + "," + minY + " and " + maxX + "," + maxY);
		}
		// Dots are all solid, which draw together either way.
		if (!name.endsWith("dots") && (apart == 0 || together * 4 > apart)) {
			throw new AssertionError("The radar's icons on the " + name + " took " + together + " draws together, against "
				+ apart + " apart: the icon shader didn't draw them together");
		}
	}

	/** Draws a batch, over the frames of 3 ticks, drawn together or apart. */
	private static double draws(ClientGameTestContext context, boolean together) {
		context.runOnClient(mc -> {
			IconBatch.drawTogether = together;
			IconBatch.draws = 0;
			IconBatch.batches = 0;
		});
		context.waitTicks(3);
		return context.computeOnClient(mc -> IconBatch.draws / (double) Math.max(1, IconBatch.batches));
	}

	private static BufferedImage read(Path file) {
		try {
			return ImageIO.read(file.toFile());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
