package dev.diorama.test;

import dev.diorama.MinimapHud;
import dev.diorama.Settings;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * Advancement and recipe toasts slide in at the top right, where the minimap sits by default, and
 * go over it, as over the rest of the HUD: the toast looks the same with the minimap there or not.
 */
final class ToastTest {
	/** Toasts are 160 wide and 32 high, stacked down from the top right. */
	private static final int TOAST_HEIGHT = 32;

	private ToastTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		Object[] saved = context.computeOnClient(mc -> {
			Settings s = Settings.get();
			return new Object[] {s.minimapCorner, s.minimapOffsetX, s.minimapOffsetY, s.minimapCentered, s.minimapSize, s.minimap};
		});
		int guiScale = context.computeOnClient(mc -> mc.options.guiScale().get());
		double shownFor = context.computeOnClient(mc -> mc.options.notificationDisplayTime().get());
		// Toasts stay ten times longer than the usual 5 s, so a slow machine takes both pictures while they're up.
		context.runOnClient(mc -> mc.options.notificationDisplayTime().set(10.0));
		context.setScreen(() -> null);
		context.getInput().resizeWindow(1280, 720);
		DioramaClientTest.setGuiScale(context, 3);
		try {
			context.runOnClient(mc -> {
				Settings s = Settings.get();
				s.minimap = true;
				s.minimapSize = 96;
				s.minimapCorner = Settings.Corner.TOP_RIGHT;
				s.minimapCentered = false;
				s.minimapOffsetX = MinimapHud.MARGIN;
				s.minimapOffsetY = MinimapHud.MARGIN;
			});
			DioramaClientTest.settle(context, 20);
			world.getServer().runCommand("advancement revoke @a only minecraft:story/mine_stone");
			world.getServer().runCommand("recipe take @a minecraft:diamond_block");
			context.waitTicks(5);
			world.getServer().runCommand("advancement grant @a only minecraft:story/mine_stone");
			world.getServer().runCommand("recipe give @a minecraft:diamond_block");
			// Toasts slide in over about half a second of real time, counted from a frame drawn after they arrive.
			long start = System.currentTimeMillis();
			while (System.currentTimeMillis() - start < 3000) {
				context.waitTick();
			}
			Path over = context.takeScreenshot("toasts-01-over-minimap");
			// Without the minimap in the first picture the two would match whatever the order.
			if (context.computeOnClient(mc -> MinimapHud.shown() == null)) {
				throw new AssertionError("The minimap wasn't drawn under the toasts");
			}
			context.runOnClient(mc -> Settings.get().minimap = false);
			context.waitTicks(2);
			Path alone = context.takeScreenshot("toasts-02-no-minimap");
			int[] box = context.computeOnClient(mc -> new int[] {mc.getWindow().getGuiScaledWidth(), (int) mc.getWindow().getGuiScale()});
			int width = box[0];
			int scale = box[1];
			// Where each toast and the minimap meet: the minimap's left edge to its right, under each toast's row.
			String advancement = differs(over, alone, width - MinimapHud.MARGIN - 96, width - MinimapHud.MARGIN, MinimapHud.MARGIN, TOAST_HEIGHT, scale);
			String recipe = differs(over, alone, width - MinimapHud.MARGIN - 96, width - MinimapHud.MARGIN, TOAST_HEIGHT, 2 * TOAST_HEIGHT, scale);
			if (advancement != null || recipe != null) {
				throw new AssertionError("The minimap shows through the toasts over it: advancement " + advancement + ", recipe " + recipe);
			}
			System.out.println("[diorama-test] toasts: the advancement and recipe toasts drew over the minimap");
		} finally {
			// The toasts would still be up for the next section's pictures.
			context.runOnClient(mc -> {
				mc.options.notificationDisplayTime().set(shownFor);
				//? if >=26.2 {
				mc.gui.toastManager().clear();
				//?} else if >=1.21.2 {
				/*mc.getToastManager().clear();
				*///?} else {
				/*mc.getToasts().clear();
				*///?}
			});
			context.getInput().resizeWindow(1600, 900);
			DioramaClientTest.setGuiScale(context, guiScale);
			context.runOnClient(mc -> {
				Settings s = Settings.get();
				s.minimapCorner = (Settings.Corner) saved[0];
				s.minimapOffsetX = (int) saved[1];
				s.minimapOffsetY = (int) saved[2];
				s.minimapCentered = (boolean) saved[3];
				s.minimapSize = (int) saved[4];
				s.minimap = (boolean) saved[5];
				s.save();
			});
		}
	}

	/** How many of the pixels in this GUI rectangle differ between the two pictures, or null when hardly any do. */
	private static String differs(Path a, Path b, int x0, int x1, int y0, int y1, int scale) {
		BufferedImage p = read(a);
		BufferedImage q = read(b);
		int changed = 0;
		int all = 0;
		for (int y = y0 * scale + 2; y < y1 * scale - 2; y++) {
			for (int x = x0 * scale + 2; x < x1 * scale - 2; x++) {
				all++;
				int u = p.getRGB(x, y);
				int v = q.getRGB(x, y);
				for (int shift = 0; shift <= 16; shift += 8) {
					if (Math.abs((u >> shift & 0xFF) - (v >> shift & 0xFF)) > 16) {
						changed++;
						break;
					}
				}
			}
		}
		return changed * 20 > all ? changed + " of " + all + " pixels changed" : null;
	}

	private static BufferedImage read(Path file) {
		try {
			return ImageIO.read(file.toFile());
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}
}
