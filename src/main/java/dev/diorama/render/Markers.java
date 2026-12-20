package dev.diorama.render;

import dev.diorama.Projection;
import dev.diorama.render.gpu.MapCanvas;
import dev.diorama.render.gpu.MapTexture;
import dev.diorama.render.gpu.Sampling;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.jspecify.annotations.Nullable;

/** Shapes drawn on top of the map. */
public final class Markers {
	/** Headings the arrow is drawn at, around the full turn: one every 5 degrees. */
	private static final int HEADINGS = 72;
	/** Arrow textures uploaded per frame besides the one on screen. */
	private static final int UPLOADS_PER_FRAME = 4;
	private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "Diorama arrow");
		thread.setDaemon(true);
		return thread;
	});
	private static final Map<Long, MapTexture> ARROWS = new HashMap<>();
	private static final Map<Long, CompletableFuture<int[]>> DRAWING = new HashMap<>();
	/**
	 * The sizes and colours with textures, the one drawn longest ago first. Only the last few are
	 * kept: the minimap's, the map's and its button's, and not one for every step the size slider
	 * was dragged over.
	 */
	private static final LinkedHashMap<Long, Boolean> STYLES = new LinkedHashMap<>(8, 0.75F, true);
	private static final int STYLES_KEPT = 4;
	/** Single-entry hot cache for the last arrow texture so standing/walking allocates zero Long boxes. */
	private static long lastStyle = Long.MIN_VALUE;
	private static int lastHeading = -1;
	private static @Nullable MapTexture lastTexture;

	private Markers() {
	}

	/**
	 * The player arrow at a screen point: the voxel arrow from {@link ArrowArt}, centred on the
	 * player's spot. {@code yawDegrees} is Minecraft's yaw: 0 faces south, 90 faces west, on a map
	 * facing north; see {@link #onMap}.
	 */
	public static float onMap(float yawDegrees) {
		return yawDegrees - 90 * Projection.facing().turns;
	}

	public static void player(GuiGraphicsExtractor graphics, float x, float y, float yawDegrees, float size) {
		int heading = Math.floorMod(Math.round(yawDegrees / (360.0F / HEADINGS)), HEADINGS);
		dev.diorama.Settings settings = dev.diorama.Settings.get();
		int accent = settings.arrowRgb();
		MapTexture texture = arrow(heading, size, accent, settings.arrowColor);
		if (texture == null) {
			// For the first frames, while the voxel arrow for this heading is still being drawn.
			flat(graphics, x, y, yawDegrees, size, accent);
			return;
		}
		float half = ArrowArt.GUI_SIZE / 2.0F;
		MapCanvas.of(graphics).rect(texture, Sampling.CLAMP_LINEAR, x - half, y - half, x + half, y + half, 0, 0, 1, 1, 0xFFFFFFFF);
	}

	/**
	 * The arrow's texture for one heading, or null while it is still being drawn. The first time a
	 * size is needed, every heading is drawn on a worker thread, the current one first, so the render
	 * thread never waits; finished ones are uploaded as they come in.
	 */
	private static @Nullable MapTexture arrow(int heading, float size, int accent, int colour) {
		double sin = Projection.sin();
		double cos = Projection.cos();
		// The colour's index takes three bits above the size; the key times HEADINGS still fits a long.
		long style = ((long) (colour & 7) << 12 | Math.round(size * 4) & 0xFFF) << 40 | Math.round(sin * 10000) << 20 | Math.round(cos * 10000);
		if (style == lastStyle && heading == lastHeading && lastTexture != null && DRAWING.isEmpty()) {
			return lastTexture;
		}
		if (STYLES.put(style, true) == null) {
			forgetOldest();
			for (int i = 0; i < HEADINGS; i++) {
				int h = (heading + i) % HEADINGS;
				double yaw = h * 360.0 / HEADINGS;
				DRAWING.put(style * HEADINGS + h, CompletableFuture.supplyAsync(() -> {
					PinArt.Image image = ArrowArt.voxel(yaw, size, sin, cos, accent);
					return image.abgr(image.width);
				}, WORKER));
			}
		}
		// The heading on screen first, then a few more a frame, so a backlog never lands in one frame.
		long wanted = style * HEADINGS + heading;
		if (!DRAWING.isEmpty()) {
			upload(wanted);
			int budget = UPLOADS_PER_FRAME;
			Iterator<Map.Entry<Long, CompletableFuture<int[]>>> pending = DRAWING.entrySet().iterator();
			while (pending.hasNext() && budget > 0) {
				Map.Entry<Long, CompletableFuture<int[]>> entry = pending.next();
				if (entry.getValue().isDone()) {
					ARROWS.put(entry.getKey(), texture(entry.getValue().join()));
					pending.remove();
					budget--;
				}
			}
		}
		MapTexture found = ARROWS.get(wanted);
		if (found != null) {
			lastStyle = style;
			lastHeading = heading;
			lastTexture = found;
		}
		return found;
	}

	/** Frees the textures of the style drawn longest ago, past the few kept. */
	private static void forgetOldest() {
		Iterator<Long> oldest = STYLES.keySet().iterator();
		while (STYLES.size() > STYLES_KEPT && oldest.hasNext()) {
			long style = oldest.next();
			if (style == lastStyle) {
				lastStyle = Long.MIN_VALUE;
				lastTexture = null;
			}
			oldest.remove();
			DRAWING.keySet().removeIf(key -> key / HEADINGS == style);
			Iterator<Map.Entry<Long, MapTexture>> textures = ARROWS.entrySet().iterator();
			while (textures.hasNext()) {
				Map.Entry<Long, MapTexture> entry = textures.next();
				if (entry.getKey() / HEADINGS == style) {
					entry.getValue().close();
					textures.remove();
				}
			}
		}
	}

	private static void upload(long key) {
		CompletableFuture<int[]> drawing = DRAWING.get(key);
		if (drawing != null && drawing.isDone()) {
			ARROWS.put(key, texture(drawing.join()));
			DRAWING.remove(key);
		}
	}

	private static MapTexture texture(int[] pixels) {
		int edge = ArrowArt.GUI_SIZE * ArrowArt.SCALE;
		MapTexture texture = MapTexture.create("diorama arrow", edge, 1);
		texture.write(0, 0, 0, edge, pixels);
		return texture;
	}

	/** The flat arrow, drawn while the voxel one isn't ready. North-south distances look shorter under the tilted camera. */
	private static void flat(GuiGraphicsExtractor graphics, float x, float y, float yawDegrees, float size, int accent) {
		double yaw = Math.toRadians(yawDegrees);
		double dx = -Math.sin(yaw);
		double dy = Math.cos(yaw) * Projection.sin();
		double len = Math.sqrt(dx * dx + dy * dy);
		dx /= len;
		dy /= len;
		quad(graphics, x, y, dx, dy, size + 1.6F, 0xE0101418);
		quad(graphics, x, y, dx, dy, size, 0xFFFFFFFF);
		quad(graphics, x, y, dx, dy, size * 0.55F, 0xFF000000 | accent);
	}

	private static void quad(GuiGraphicsExtractor graphics, float x, float y, double dx, double dy, float size, int color) {
		double px = -dy;
		double py = dx;
		float tipX = (float) (x + dx * size);
		float tipY = (float) (y + dy * size);
		float leftX = (float) (x - dx * size * 0.75 + px * size * 0.7);
		float leftY = (float) (y - dy * size * 0.75 + py * size * 0.7);
		float rightX = (float) (x - dx * size * 0.75 - px * size * 0.7);
		float rightY = (float) (y - dy * size * 0.75 - py * size * 0.7);
		float notchX = (float) (x - dx * size * 0.35);
		float notchY = (float) (y - dy * size * 0.35);
		// One quad: tip, right wing, notch, left wing (the GUI culls the other winding).
		MapCanvas.of(graphics).solid(new float[] {tipX, tipY, rightX, rightY, notchX, notchY, leftX, leftY}, color);
	}
}
