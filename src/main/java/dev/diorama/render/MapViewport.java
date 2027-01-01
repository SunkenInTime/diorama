package dev.diorama.render;

import dev.diorama.Diorama;
import dev.diorama.MapStyle;
import dev.diorama.Projection;
import dev.diorama.bake.TileBaker;
import dev.diorama.bake.TileKey;
import dev.diorama.render.gpu.FogLayer;
import dev.diorama.render.gpu.MapCanvas;
import dev.diorama.render.gpu.MapTexture;
import dev.diorama.render.gpu.Sampling;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.jspecify.annotations.Nullable;

/**
 * Draws a rectangle of the map: baked tiles, then fog over everything the map has no data for.
 * Each on-screen map (minimap, fullscreen) owns one, because each keeps its own fog mask.
 */
public final class MapViewport {
	private static final int MASK = 256;
	private static final double MASK_MARGIN = 24;
	/** Zooming out past this (GUI pixels per block) switches to overview tiles. */
	public static final double DETAILED_ZOOM = 0.5;

	private @Nullable MapTexture maskTexture;
	private final int[] maskPixels = new int[MASK * MASK];
	/**
	 * What fog.fsh would otherwise work out from the mask for every pixel, worked out once per mask
	 * texel instead: blue is the known share blurred as the fog's soft edge reads it.
	 */
	private @Nullable MapTexture detailTexture;
	private final int[] detailPixels = new int[MASK * MASK];
	/** Reusable list of post-lit draw callbacks for {@link #drawTiles}. */
	private final List<Runnable> above = new ArrayList<>();
	/** Reusable full-tile UV coordinates to avoid per-tile float[8] allocation. */
	private static final float[] FULL_UVS = {0, 0, 0, 1, 1, 1, 1, 0};
	/** What the mask texture was last built from; it only needs building again when this changes. */
	private @Nullable MaskInputs maskInputs;
	/** The map the mask was built from. Weak, so a minimap left over after leaving a world doesn't keep its map. */
	private WeakReference<MapLevel> maskLevel = new WeakReference<>(null);

	private record MaskInputs(long coverageVersion, long memoryVersion, int layer, int lod, int memoryLod, double originU, double originV, double texel, boolean rounded, int scaleSteps, int fraction, boolean fast, int nearU, int nearV) {
		/**
		 * Whether a mask built from these lies over the screen as one built from {@code other} does:
		 * same place, scale and fog. Only what the map knows differs, which may show a frame late.
		 */
		boolean sameGeometry(MaskInputs other) {
			return this.layer == other.layer && this.originU == other.originU && this.originV == other.originV && this.texel == other.texel
				&& this.rounded == other.rounded && this.scaleSteps == other.scaleSteps && this.fraction == other.fraction && this.fast == other.fast;
		}

		boolean matches(long coverageVersion, long memoryVersion, int layer, int lod, int memoryLod, double originU, double originV, double texel, boolean rounded, int scaleSteps, int fraction, boolean fast, int nearU, int nearV) {
			return this.coverageVersion == coverageVersion && this.memoryVersion == memoryVersion
				&& this.layer == layer && this.lod == lod && this.memoryLod == memoryLod
				&& this.originU == originU && this.originV == originV && this.texel == texel
				&& this.rounded == rounded && this.scaleSteps == scaleSteps && this.fraction == fraction
				&& this.fast == fast && this.nearU == nearU && this.nearV == nearV;
		}
	}

	/**
	 * Finishes fog masks off the render thread. After the tiles are read into the mask, the rest of
	 * a build (rounding off, the soft edge, the reach marks) took 3 to 5 milliseconds of the frame
	 * on a fast CPU, several times a second while flying over new land. When only what the map
	 * knows changed, the view is where it was and a mask a frame late shows the same: so this
	 * thread does that part, and the render thread uploads it once it's done.
	 */
	private static final ExecutorService MASK_WORKER = Executors.newSingleThreadExecutor(task -> {
		Thread thread = new Thread(task, "diorama-fog-mask");
		thread.setDaemon(true);
		// Under the game's threads, over the bakers': the fog waits on it.
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		return thread;
	});
	/**
	 * The mask being finished on {@link #MASK_WORKER}, or null. Until it's done, everything a build
	 * works in (the mask's pixels and what they're made with) is the worker's, and the render
	 * thread leaves it alone.
	 */
	private @Nullable CompletableFuture<Void> finishing;
	/** The worker's build threw: built again in full on the render thread. */
	private volatile boolean finishFailed;
	private static boolean finishFailureLogged;

	/**
	 * Where and how big a map is drawn, and what part of the map it shows. A {@code round} view
	 * shows only the circle filling it (the round minimap); a {@code follows} view is on the player,
	 * so what's around its middle has to stay up to date (the minimap again).
	 *
	 * <p>A view with a {@code turn} shows the map turned that many radians clockwise about its
	 * middle (the minimap that turns with the player). What lies on the ground is placed as if there
	 * were none, with {@link #screenX(double)} and {@link #screenY(double)}, and drawn through
	 * {@link #canvas}, which turns it; what stays upright, like an icon, is placed with
	 * {@link #screenX(double, double)} and {@link #screenY(double, double)}.
	 */
	public record View(int x, int y, int width, int height, double centerU, double centerV, double zoom, int layer, boolean round, boolean follows, float turn) {
		public View(int x, int y, int width, int height, double centerU, double centerV, double zoom, int layer) {
			this(x, y, width, height, centerU, centerV, zoom, layer, false, false, 0);
		}

		public View(int x, int y, int width, int height, double centerU, double centerV, double zoom, int layer, boolean round, boolean follows) {
			this(x, y, width, height, centerU, centerV, zoom, layer, round, follows, 0);
		}

		public double minU() {
			return this.centerU - this.width / 2.0 / this.zoom;
		}

		public double minV() {
			return this.centerV - this.height / 2.0 / this.zoom;
		}

		public float screenX(double u) {
			return (float) (this.x + this.width / 2.0 + (u - this.centerU) * this.zoom);
		}

		public float screenY(double v) {
			return (float) (this.y + this.height / 2.0 + (v - this.centerV) * this.zoom);
		}

		/** Where a point of the map is on screen, turned with the view. */
		public float screenX(double u, double v) {
			if (this.turn == 0) {
				return this.screenX(u);
			}
			return (float) (this.x + this.width / 2.0 + ((u - this.centerU) * Math.cos(this.turn) - (v - this.centerV) * Math.sin(this.turn)) * this.zoom);
		}

		public float screenY(double u, double v) {
			if (this.turn == 0) {
				return this.screenY(v);
			}
			return (float) (this.y + this.height / 2.0 + ((u - this.centerU) * Math.sin(this.turn) + (v - this.centerV) * Math.cos(this.turn)) * this.zoom);
		}

		/**
		 * The part of the map that has to be drawn to fill this view however it's turned: for a
		 * square one, the square that holds it at every angle, about the same middle. A round view
		 * shows the same circle at every angle, and a view that doesn't turn is its own.
		 */
		public View ground() {
			if (this.turn == 0 || this.round) {
				return this;
			}
			int reach = (int) Math.ceil(Math.hypot(this.width, this.height) / 2);
			int padX = reach - this.width / 2;
			int padY = reach - this.height / 2;
			return new View(this.x - padX, this.y - padY, this.width + 2 * padX, this.height + 2 * padY, this.centerU, this.centerV, this.zoom, this.layer, false, this.follows, this.turn);
		}

		/** A canvas that draws what's placed on this view's ground turned as the view is. */
		public MapCanvas canvas(GuiGraphicsExtractor graphics) {
			MapCanvas canvas = MapCanvas.of(graphics);
			return this.turn == 0 ? canvas : new TurnedCanvas(canvas, this.x + this.width / 2.0F, this.y + this.height / 2.0F, this.turn);
		}
	}

	/** Screen pixels per tile pixel from which the tiles are drawn crisp; see {@link #sampling}. */
	private static final double CRISP_FROM = 1.5;

	/** Below this zoom (GUI pixels per block) overlay lines and dots would blur into noise. */
	private static final double OVERLAY_ZOOM = 1.0;

	/**
	 * How many tiles each way from the middle a {@link View#follows following} view draws detailed
	 * tiles over its overviews. Overviews are made from saved tiles, seconds behind, so the ground
	 * under a moving player would still be fog. This is as far as the game usually has chunks.
	 */
	private static final int NEAR_TILES = 2;
	private static final int NEAR_TILE_COUNT = (2 * NEAR_TILES + 1) * (2 * NEAR_TILES + 1);

	/**
	 * The most whole steps the fog's noise grows by as the view zooms out: enough for the full map's
	 * furthest zoom at GUI scale 8, so the noise never repeats in a visible grid.
	 */
	private static final int MAX_FOG_STEPS = 11;

	/**
	 * From this many map units a mask texel, the fog keeps off everything mapped; see
	 * {@link #keepOffMapped}. The fog's soft edge, two texels, is then a thousand blocks or more.
	 * Only the full map gets here, zoomed out past where it stopped up to 0.9.0 (0.04 GUI pixels a
	 * block), so the fog looks as it did at every zoom the map had then.
	 */
	private static final double COARSE_TEXEL = 512;
	/** How many mask texels the mapped ground grows by under a coarse mask: as far as the soft edge reaches in. */
	private static final int COARSE_GROW = 2;
	/** Where in a coarse mask texel the map is read: four spots, so ground a texel's middle misses still counts. */
	private static final double[] COARSE_SPOTS = {0.25, 0.25, 0.75, 0.25, 0.25, 0.75, 0.75, 0.75};
	private static final double[] MIDDLE = {0.5, 0.5};

	/** The most the fog shader's opacity code can say: it has five spare bits. */
	private static final int OPACITY_CODES = 31;

	/** How opaque the map draws, 0 to 1. */
	private float opacity = 1;
	/** How far into the night to draw the sky view whatever the time, or -1 to follow {@link NightLook}. */
	private float night = -1;

	/** Draws the sky view this far into the night (0..1) whatever the time, or as {@link NightLook} has it for -1. */
	public void night(float night) {
		this.night = night;
	}

	/**
	 * Sets how opaque this map is drawn: the tiles and the fog, and not the backdrop behind them, so
	 * the game shows through. The fullscreen map leaves it at 1; the minimap takes it from the settings.
	 */
	public void opacity(float opacity) {
		this.opacity = Math.max(0, Math.min(1, opacity));
	}

	public void draw(GuiGraphicsExtractor graphics, MapLevel level, View view) {
		this.draw(graphics, level, view, 0, false, false, null);
	}

	/**
	 * Same, with these {@link dev.diorama.bake.Overlays} bits drawn over the tiles, land claims if
	 * {@code claims}, a server plugin's overlays if {@code serverOverlays}, and {@code lit} drawn
	 * over the tiles but under those and the fog.
	 */
	public void draw(GuiGraphicsExtractor graphics, MapLevel level, View frame, int overlays, boolean claims, boolean serverOverlays, @Nullable Runnable lit) {
		graphics.enableScissor(frame.x(), frame.y(), frame.x() + frame.width(), frame.y() + frame.height());
		// A turned square view shows ground from outside its own square.
		View view = frame.ground();
		boolean cave = view.layer() != TileKey.SURFACE;
		// Behind the tiles, a colour from the fog that covers where there's no data, so the ragged
		// edge of known ground blends into it: the fog, smoke under a roof, or the dark of caves.
		int background = cave ? 0xFF0C0E12 : level.roofless() ? 0xFF29211F : 0xFF8C99AB;
		float night = this.night < 0 || cave || level.roofless() ? NightLook.forView(level, view.layer()) : this.night;
		if (night > 0) {
			background = NightLook.darken(background, night);
		}
		// A see-through map has no backdrop: drawn under tiles that are themselves see-through, it
		// would show through them and tint the game behind.
		if (this.opacity < 1) {
			// Nothing to draw.
		} else if (view.round()) {
			MapCanvas.of(graphics).solid(Circle.in(frame).disc(), background);
		} else {
			graphics.fill(frame.x(), frame.y(), frame.x() + frame.width(), frame.y() + frame.height(), background);
		}

		int alpha = Math.round(this.opacity * 255);
		MapMemory memory = cave ? null : level.memory();
		if (memory != null) {
			memory.draw(view.canvas(graphics), view, NightLook.dim(night, alpha), lodFor(level, view), tileSampling(sampling(view)));
		}
		this.drawTiles(graphics, level, view, frame, view.zoom() >= OVERLAY_ZOOM ? overlays : 0, claims, serverOverlays, lit, night);
		this.drawFog(graphics, level, view, frame, night);
		graphics.disableScissor();
	}

	/**
	 * The overview level to draw: the coarsest one that still has at least one texture pixel per
	 * screen pixel, or one finer where that many tiles fit in memory, as a tile looks sharper shrunk
	 * further. Overviews only exist for the saved surface map, and are only used below
	 * {@link #DETAILED_ZOOM}: above it the live tiles' own mipmaps look the same and never lag
	 * behind recent changes. Stepping one finer, the full map can reach the live tiles a little below
	 * it too.
	 *
	 * <p>A wide view just above {@link #DETAILED_ZOOM} is the exception: a big screen at a small GUI
	 * scale shows more detailed tiles there than stay in memory, so the map dropped tiles it was
	 * drawing and baked them again for as long as the view stayed. It draws the first overview level
	 * until the detailed tiles fit, while that level still has a texture pixel per screen pixel and
	 * below {@link #OVERLAY_ZOOM}, as only detailed tiles carry the overlays.
	 */
	public static int lodFor(MapLevel level, View view) {
		if (view.layer() != TileKey.SURFACE || !level.hasOverviews()) {
			return 0;
		}
		double screenPixelsPerUnit = view.zoom() * Minecraft.getInstance().getWindow().getGuiScale();
		if (view.zoom() >= DETAILED_ZOOM) {
			boolean wide = !view.follows() && view.zoom() < OVERLAY_ZOOM && mostTilesFor(view, 0) > MapLevel.KEPT_TILES;
			return wide && Projection.PIXELS_PER_UNIT / 2.0 >= screenPixelsPerUnit ? 1 : 0;
		}
		int lod = 0;
		while (lod < TileKey.MAX_LOD && Projection.PIXELS_PER_UNIT / (double) (2 << lod) >= screenPixelsPerUnit) {
			lod++;
		}
		// A following view stays on overviews: detailed tiles all over a minimap would bake again as
		// the player moves, and the middle, which needs them, gets them from drawNear.
		boolean finer = lod > 1 || lod == 1 && !view.follows();
		return finer && mostTilesFor(view, lod - 1) <= MapLevel.KEPT_TILES - NEAR_TILE_COUNT ? lod - 1 : lod;
	}

	/**
	 * The most tiles of an overview level a view of this size asks for, wherever it pans: those it
	 * shows, up to one more each way than it spans, and a tile all round, as {@link #drawTiles} asks.
	 */
	private static double mostTilesFor(View view, int lod) {
		double units = (double) Projection.TILE_UNITS * (1 << lod);
		return (Math.ceil(view.width() / view.zoom() / units) + 3) * (Math.ceil(view.height() / view.zoom() / units) + 3);
	}

	/**
	 * How this view samples the tiles and anything drawn on their pixel grid. Shown larger than
	 * their pixels, they stay crisp so blocks keep their edges; magnified by too little for that,
	 * crisp pixels would come out uneven, one screen pixel wide here and two there, so they blend.
	 * Measured in screen pixels, as a GUI pixel is several on a high-density display; a whole GUI
	 * pixel per tile pixel or more is always crisp.
	 */
	public static Sampling sampling(View view) {
		double screenPixelsPerPixel = view.zoom() * Minecraft.getInstance().getWindow().getGuiScale() / Projection.PIXELS_PER_UNIT;
		// Turned, the tiles' pixels lie at an angle to the screen's, and crisp ones would crawl as the view turns.
		return view.turn() == 0 && (view.zoom() >= Projection.PIXELS_PER_UNIT || screenPixelsPerPixel >= CRISP_FROM) ? Sampling.TILE_CRISP : Sampling.TILE_SMOOTH;
	}

	/** How a tile's own pixels are sampled; what's drawn over them has no mip levels for the tile shader. */
	static Sampling tileSampling(Sampling sampling) {
		return sampling == Sampling.TILE_SMOOTH ? Sampling.TILE_AREA : sampling;
	}

	/** Whether every tile this view shows has baked at least once. Asks for the ones that haven't. */
	public static boolean ready(MapLevel level, View view) {
		boolean ready = true;
		for (TileKey key : tilesIn(level, view)) {
			ready &= level.want(key, distance(key, view)) != null;
		}
		return ready;
	}

	/** Whether any tile this view shows is baked and has something on it. Asks for nothing. */
	public static boolean showsAnything(MapLevel level, View view) {
		for (TileKey key : tilesIn(level, view)) {
			MapTile tile = level.peek(key);
			if (tile != null && !tile.isEmpty()) {
				return true;
			}
		}
		return false;
	}

	private static List<TileKey> tilesIn(MapLevel level, View view) {
		int lod = lodFor(level, view);
		double units = (double) Projection.TILE_UNITS * (1 << lod);
		double u0 = view.minU();
		double v0 = view.minV();
		int tu1 = (int) Math.floor((u0 + view.width() / view.zoom()) / units);
		int tv1 = (int) Math.floor((v0 + view.height() / view.zoom()) / units);
		List<TileKey> keys = new ArrayList<>();
		for (int tu = (int) Math.floor(u0 / units); tu <= tu1; tu++) {
			for (int tv = (int) Math.floor(v0 / units); tv <= tv1; tv++) {
				keys.add(new TileKey(view.layer(), tu, tv, lod));
			}
		}
		return keys;
	}

	private static double distance(TileKey key, View view) {
		double units = (double) Projection.TILE_UNITS * (1 << key.lod());
		double du = (key.tileU() + 0.5) * units - view.centerU();
		double dv = (key.tileV() + 0.5) * units - view.centerV();
		return Math.sqrt(du * du + dv * dv);
	}

	private void drawTiles(GuiGraphicsExtractor graphics, MapLevel level, View view, View frame, int overlays, boolean claims, boolean serverOverlays, @Nullable Runnable lit, float night) {
		int lod = lodFor(level, view);
		double units = (double) Projection.TILE_UNITS * (1 << lod);
		double u0 = view.minU();
		double v0 = view.minV();
		double u1 = u0 + view.width() / view.zoom();
		double v1 = v0 + view.height() / view.zoom();
		int tu0 = (int) Math.floor(u0 / units);
		int tv0 = (int) Math.floor(v0 / units);
		int tu1 = (int) Math.floor(u1 / units);
		int tv1 = (int) Math.floor(v1 / units);
		Sampling sampling = sampling(view);
		Sampling tiles = tileSampling(sampling);
		MapCanvas canvas = view.canvas(graphics);
		float size = (float) (units * view.zoom());
		Circle circle = view.round() ? Circle.in(view) : null;
		// White, as see-through as the map is: the tiles are multiplied by it.
		int tint = Math.round(this.opacity * 255) << 24 | 0xFFFFFF;
		// Claims and overlays go over anything lit, so a light doesn't hide them.
		List<Runnable> above = this.above;
		above.clear();
		for (int tu = tu0 - 1; tu <= tu1 + 1; tu++) {
			for (int tv = tv0 - 1; tv <= tv1 + 1; tv++) {
				TileKey key = new TileKey(view.layer(), tu, tv, lod);
				double du = (tu + 0.5) * units - view.centerU();
				double dv = (tv + 0.5) * units - view.centerV();
				boolean visible = tu >= tu0 && tu <= tu1 && tv >= tv0 && tv <= tv1;
				float sx = view.screenX(tu * units);
				float sy = view.screenY(tv * units);
				if (view != frame) {
					// A turned square shows only part of the ground drawn for it, a different part at
					// each angle. Asking for all of it, an enlarged minimap wanted more tiles than stay
					// in memory, and baked the ones it lost again for as long as it showed. So only
					// the tiles the frame can show as it's turned now, and those a tile out from it.
					float out = outside(frame, sx + size / 2, sy + size / 2) - size * 0.7072F;
					if (out > size) {
						continue;
					}
					visible &= out <= 0;
				}
				// Tiles just outside the view bake too, so panning finds them ready.
				MapTile tile = level.want(key, Math.sqrt(du * du + dv * dv) + (visible ? 0 : MapLevel.OUTSIDE_VIEW));
				if (visible && (tile == null || tile.texture() == null)) {
					// Not loaded yet, as after zooming to another level: show what's loaded of the same ground.
					drawStandIn(level, key, canvas, tiles, circle, sx, sy, size, tint, night);
					continue;
				}
				if (!visible || tile == null || tile.texture() == null) {
					continue;
				}
				MapTexture overlay = overlays == 0 || lod > 0 ? null : tile.overlay(overlays);
				MapTexture claimed = claims ? level.claims(key, tile) : null;
				MapTexture served = serverOverlays ? level.serverOverlays(key, tile) : null;
				if (circle != null) {
					Circle.Quads inside = circle.clip(sx, sy, sx + size, sy + size, 0, 0, 1, 1);
					if (inside != null) {
						drawTile(canvas, tile, tiles, inside.corners(), inside.uvs(), tint, night);
						if (claimed != null) {
							above.add(() -> canvas.quad(claimed, sampling, inside.corners(), inside.uvs(), tint));
						}
						if (served != null) {
							above.add(() -> canvas.quad(served, sampling, inside.corners(), inside.uvs(), tint));
						}
						if (overlay != null) {
							above.add(() -> canvas.quad(overlay, sampling, inside.corners(), inside.uvs(), tint));
						}
					}
					continue;
				}
				drawTile(canvas, tile, tiles, sx, sy, size, 0, 0, 1, 1, tint, night);
				if (claimed != null) {
					above.add(() -> canvas.rect(claimed, sampling, sx, sy, sx + size, sy + size, 0, 0, 1, 1, tint));
				}
				if (served != null) {
					above.add(() -> canvas.rect(served, sampling, sx, sy, sx + size, sy + size, 0, 0, 1, 1, tint));
				}
				if (overlay != null) {
					above.add(() -> canvas.rect(overlay, sampling, sx, sy, sx + size, sy + size, 0, 0, 1, 1, tint));
				}
			}
		}
		if (this.drawsNear(view, lod)) {
			drawNear(level, view, canvas, tiles, circle, tint, night);
		}
		this.drawOpening(level, view, canvas, tiles, circle, tint, night);
		if (lit != null) {
			lit.run();
		}
		if (!above.isEmpty()) {
			for (int i = 0; i < above.size(); i++) {
				above.get(i).run();
			}
			above.clear();
		}
	}

	private double openU;
	private double openV;
	private double openRadius;
	private int openFromY;

	/**
	 * Has the sky view drawn with the ground behind floating land ({@link UnderMap}) in place of
	 * that land, within {@code radius} map units of map point {@code (u, v)}: 0 for nowhere, which is
	 * how a map starts, infinite for everywhere. Only land that starts at {@code fromY} or higher
	 * goes, so what the player stands on stays. The edge runs along whole blocks, as the map's
	 * pixels do.
	 */
	public void opening(double u, double v, double radius, int fromY) {
		this.openU = u;
		this.openV = v;
		this.openRadius = radius;
		this.openFromY = fromY;
	}

	/** The furthest from its middle an opening reaches, in map units: a view zoomed far out keeps the land beyond. */
	public static final double OPENING_REACH = 192;

	/** Draws {@link #opening} over the tiles. */
	private void drawOpening(MapLevel level, View view, MapCanvas canvas, Sampling sampling, @Nullable Circle circle, int tint, float night) {
		UnderMap under = this.openRadius > 0 && view.layer() == TileKey.SURFACE ? level.under() : null;
		if (under == null) {
			return;
		}
		int units = Projection.TILE_UNITS;
		double radius = this.openRadius;
		boolean everywhere = Double.isInfinite(radius);
		double u0 = view.minU();
		double v0 = view.minV();
		double u1 = u0 + view.width() / view.zoom();
		double v1 = v0 + view.height() / view.zoom();
		double reach = Math.min(radius, OPENING_REACH);
		u0 = Math.max(u0, this.openU - reach);
		v0 = Math.max(v0, this.openV - reach);
		u1 = Math.min(u1, this.openU + reach);
		v1 = Math.min(v1, this.openV + reach);
		if (u0 >= u1 || v0 >= v1) {
			return;
		}
		int tu0 = (int) Math.floor(u0 / units);
		int tv0 = (int) Math.floor(v0 / units);
		int tu1 = (int) Math.floor(u1 / units);
		int tv1 = (int) Math.floor(v1 / units);
		float zoom = (float) view.zoom();
		float size = units * zoom;
		for (int tu = tu0; tu <= tu1; tu++) {
			for (int tv = tv0; tv <= tv1; tv++) {
				UnderMap.Picture picture = under.want(tu, tv);
				if (picture == null) {
					continue;
				}
				float sx = view.screenX((double) tu * units);
				float sy = view.screenY((double) tv * units);
				boolean all = picture.lowest() >= this.openFromY;
				if (everywhere && all) {
					// As far as the opening reaches and no further, so what's picked there is what's drawn.
					float left = (float) Math.max(0, u0 - (double) tu * units);
					float top = (float) Math.max(0, v0 - (double) tv * units);
					float right = (float) Math.min(units, u1 - (double) tu * units);
					float bottom = (float) Math.min(units, v1 - (double) tv * units);
					drawRect(canvas, picture.tile(), sampling, circle, sx + left * zoom, sy + top * zoom, sx + right * zoom, sy + bottom * zoom,
						left / units, top / units, right / units, bottom / units, tint, night);
					continue;
				}
				int row0 = Math.max(0, (int) Math.floor(v0 - (double) tv * units));
				int row1 = Math.min(units - 1, (int) Math.floor(v1 - (double) tv * units));
				int first = Math.max(0, (int) Math.floor(u0 - (double) tu * units));
				int last = Math.min(units - 1, (int) Math.floor(u1 - (double) tu * units));
				for (int row = row0; row <= row1; row++) {
					int c0 = first;
					int c1 = last;
					if (!everywhere) {
						// A block is inside when its middle is.
						double dv = (double) tv * units + row + 0.5 - this.openV;
						double half = radius * radius - dv * dv;
						if (half <= 0) {
							continue;
						}
						half = Math.sqrt(half);
						c0 = Math.max(c0, (int) Math.ceil(this.openU - half - 0.5 - (double) tu * units));
						c1 = Math.min(c1, (int) Math.floor(this.openU + half - 0.5 - (double) tu * units));
					}
					for (int c = c0; c <= c1; c++) {
						if (!all && !picture.shows(c, row, this.openFromY)) {
							continue;
						}
						int end = c;
						while (end < c1 && (all || picture.shows(end + 1, row, this.openFromY))) {
							end++;
						}
						drawRect(canvas, picture.tile(), sampling, circle, sx + c * zoom, sy + row * zoom, sx + (end + 1) * zoom, sy + (row + 1) * zoom,
							c / (float) units, row / (float) units, (end + 1) / (float) units, (row + 1) / (float) units, tint, night);
						c = end;
					}
				}
			}
		}
	}

	/** Draws the part of a tile's texture from (u0, v0) to (u1, v1) in a rectangle, inside the circle if the view is round. */
	private static void drawRect(MapCanvas canvas, MapTile tile, Sampling sampling, @Nullable Circle circle, float x0, float y0, float x1, float y1, float u0, float v0, float u1, float v1, int tint, float night) {
		if (circle != null) {
			Circle.Quads inside = circle.clip(x0, y0, x1, y1, u0, v0, u1, v1);
			if (inside != null) {
				drawTile(canvas, tile, sampling, inside.corners(), inside.uvs(), tint, night);
			}
			return;
		}
		drawTile(canvas, tile, sampling, new float[] {x0, y0, x0, y1, x1, y1, x1, y0}, new float[] {u0, v0, u0, v1, u1, v1, u1, v0}, tint, night);
	}

	/**
	 * How far outside a turned frame a point of its ground is once turned with it, in GUI pixels:
	 * the further of the two ways out, and negative inside.
	 */
	private static float outside(View frame, float x, float y) {
		float dx = x - (frame.x() + frame.width() / 2.0F);
		float dy = y - (frame.y() + frame.height() / 2.0F);
		float sin = (float) Math.sin(frame.turn());
		float cos = (float) Math.cos(frame.turn());
		return Math.max(Math.abs(dx * cos - dy * sin) - frame.width() / 2.0F, Math.abs(dx * sin + dy * cos) - frame.height() / 2.0F);
	}

	/**
	 * Draws a tile that hasn't loaded from one that has: the coarser tile over the same ground,
	 * magnified, else the finer tiles under it, shrunk, from up to {@link #FINER_STAND_INS} levels
	 * down. Blurry or rough, but the ground doesn't vanish while the right tile loads, which on a big
	 * map takes a while. Draws nothing if none is in memory.
	 */
	private static void drawStandIn(MapLevel level, TileKey key, MapCanvas canvas, Sampling sampling, @Nullable Circle circle, float sx, float sy, float size, int tint, float night) {
		TileKey above = key;
		for (int up = 1; key.lod() + up <= TileKey.MAX_LOD; up++) {
			above = above.parent();
			MapTile tile = level.standIn(above);
			if (tile != null && tile.texture() != null) {
				int span = 1 << up;
				float u0 = Math.floorMod(key.tileU(), span) / (float) span;
				float v0 = Math.floorMod(key.tileV(), span) / (float) span;
				drawPart(canvas, tile, sampling, circle, sx, sy, size, u0, v0, u0 + 1F / span, v0 + 1F / span, tint, night);
				return;
			}
		}
		drawFiner(level, key, canvas, sampling, circle, sx, sy, size, tint, night, FINER_STAND_INS);
	}

	/**
	 * How many levels finer a stand-in can come from. One notch of the wheel zooms 1.25 times and a
	 * level is twice the zoom, so a quick scroll crosses two levels before the one between has loaded,
	 * and the tiles last drawn are then two levels finer.
	 */
	private static final int FINER_STAND_INS = 2;

	/** Draws the four tiles one level finer than {@code key}, and in place of any not in memory, theirs. */
	private static void drawFiner(MapLevel level, TileKey key, MapCanvas canvas, Sampling sampling, @Nullable Circle circle, float sx, float sy, float size, int tint, float night, int levels) {
		if (key.lod() == 0 || levels == 0) {
			return;
		}
		float half = size / 2;
		for (int dv = 0; dv < 2; dv++) {
			for (int du = 0; du < 2; du++) {
				TileKey child = new TileKey(key.layer(), key.tileU() * 2 + du, key.tileV() * 2 + dv, key.lod() - 1);
				MapTile tile = level.standIn(child);
				if (tile != null && tile.texture() != null) {
					drawPart(canvas, tile, sampling, circle, sx + du * half, sy + dv * half, half, 0, 0, 1, 1, tint, night);
				} else if (tile == null) {
					drawFiner(level, child, canvas, sampling, circle, sx + du * half, sy + dv * half, half, tint, night, levels - 1);
				}
			}
		}
	}

	/** Draws the part of a tile's texture from (u0, v0) to (u1, v1) in a square, inside the circle if the view is round. */
	private static void drawPart(MapCanvas canvas, MapTile tile, Sampling sampling, @Nullable Circle circle, float sx, float sy, float size, float u0, float v0, float u1, float v1, int tint, float night) {
		if (circle != null) {
			Circle.Quads inside = circle.clip(sx, sy, sx + size, sy + size, u0, v0, u1, v1);
			if (inside != null) {
				drawTile(canvas, tile, sampling, inside.corners(), inside.uvs(), tint, night);
			}
			return;
		}
		drawTile(canvas, tile, sampling, sx, sy, size, u0, v0, u1, v1, tint, night);
	}

	/** A square of a tile's texture from (u0, v0) to (u1, v1); see the other {@link #drawTile}. */
	private static void drawTile(MapCanvas canvas, MapTile tile, Sampling sampling, float sx, float sy, float size, float u0, float v0, float u1, float v1, int tint, float night) {
		float[] uvs = u0 == 0 && v0 == 0 && u1 == 1 && v1 == 1 ? FULL_UVS : new float[] {u0, v0, u0, v1, u1, v1, u1, v0};
		drawTile(
			canvas, tile, sampling,
			new float[] {sx, sy, sx, sy + size, sx + size, sy + size, sx + size, sy},
			uvs,
			tint, night
		);
	}

	/**
	 * A tile's texture over these quads, as {@link MapCanvas#quad} draws it, {@code night} into the
	 * night ({@link NightLook}): by day as it is, at night dimmed, with its block light if it has any.
	 */
	private static void drawTile(MapCanvas canvas, MapTile tile, Sampling sampling, float[] corners, float[] uvs, int tint, float night) {
		if (night <= 0) {
			canvas.quad(tile.texture(), sampling, corners, uvs, tint);
			return;
		}
		int alpha = tint >>> 24;
		MapTexture light = tile.light();
		if (light == null) {
			canvas.quad(tile.texture(), sampling, corners, uvs, NightLook.dim(night, alpha));
			return;
		}
		canvas.nightTile(tile.texture(), sampling, light, corners, uvs, NightLook.params(night, sampling == Sampling.TILE_CRISP, alpha));
	}

	/**
	 * Whether detailed tiles go over this view's overviews. Not on a see-through map: the ground
	 * would show through twice, as a brighter square, so it waits for the overviews instead.
	 */
	private boolean drawsNear(View view, int lod) {
		return lod > 0 && view.follows() && this.opacity >= 1;
	}

	private static void drawNear(MapLevel level, View view, MapCanvas canvas, Sampling sampling, @Nullable Circle circle, int tint, float night) {
		int units = Projection.TILE_UNITS;
		float size = (float) (units * view.zoom());
		int nearU = (int) Math.floor(view.centerU() / units);
		int nearV = (int) Math.floor(view.centerV() / units);
		for (int tu = nearU - NEAR_TILES; tu <= nearU + NEAR_TILES; tu++) {
			for (int tv = nearV - NEAR_TILES; tv <= nearV + NEAR_TILES; tv++) {
				TileKey key = new TileKey(view.layer(), tu, tv, 0);
				float sx = view.screenX((double) tu * units);
				float sy = view.screenY((double) tv * units);
				boolean visible = sx < view.x() + view.width() && sx + size > view.x() && sy < view.y() + view.height() && sy + size > view.y();
				// As in drawTiles: those just outside the view bake too, after everything in it.
				MapTile tile = level.want(key, distance(key, view) + (visible ? 0 : 100_000));
				if (!visible || tile == null || tile.texture() == null) {
					continue;
				}
				drawPart(canvas, tile, sampling, circle, sx, sy, size, 0, 0, 1, 1, tint, night);
			}
		}
	}

	/** For tests ({@code fog-mask}): told about every fog mask build, on the render thread. */
	public interface MaskWatch {
		/** A build starts: the mask is read from the map again. */
		void started();

		/**
		 * The known share of each mask texel, read from the tiles, before the rest of the build works
		 * on it. The other arguments are everything that reading depends on besides the map.
		 */
		void sampled(MapLevel level, int layer, int lod, double originU, double originV, double texel, boolean coarse, boolean drawsNear, int nearU, int nearV, int[] known);

		/**
		 * The share of each mask texel the map remembers from before its tilt or facing changed, 0 to
		 * 1, read at overview level {@code lod} for a mask from {@code (originU, originV)} with texels
		 * {@code texel} wide. Only for a surface mask over a map that remembers one.
		 */
		void remembered(MapMemory memory, int lod, double originU, double originV, double texel, float[] remembered);

		/** The build's part on the render thread is done. */
		void finished();
	}

	private static volatile @Nullable MaskWatch maskWatch;

	/** Every viewport's mask builds look tiles up through this; they all run on the render thread. */
	private static final MaskTiles MASK_TILES = new MaskTiles();
	/** Where {@link #buildMask} keeps the finer tiles under the last point it read, emptied after each build. */
	private final @Nullable MapTile[] finer = new MapTile[FINER_STAND_INS];
	private final int[] lastFinerTu = new int[FINER_STAND_INS];
	private final int[] lastFinerTv = new int[FINER_STAND_INS];

	public static void watchMasksForTests(@Nullable MaskWatch watch) {
		maskWatch = watch;
	}

	private static volatile boolean fogHiddenForTests;

	/** For tests that check the tiles under the fog (TileFilterTest): the map drawn without it. */
	public static void hideFogForTests(boolean hide) {
		fogHiddenForTests = hide;
	}

	private void drawFog(GuiGraphicsExtractor graphics, MapLevel level, View view, View frame, float night) {
		double viewW = view.width() / view.zoom();
		double viewH = view.height() / view.zoom();
		// Zoomed out past the detailed zoom, the fog's noise grows with the view so it keeps its
		// size on screen instead of repeating every few pixels. The scale is 2^(steps + fraction);
		// the shader blends the noise of two whole steps by the fraction.
		double scaleLog = Math.min(MAX_FOG_STEPS + 0.99, Math.log(Math.max(1, DETAILED_ZOOM / view.zoom())) / Math.log(2));
		int steps = (int) Math.floor(scaleLog);
		int fraction = (int) Math.floor((scaleLog - steps) * 16);
		// The noise offset is in eighths of the coarser noise's period, so the origin snaps to that.
		double snap = 64.0 * (1 << (steps + 1));
		double need = Math.max(viewW, viewH) + MASK_MARGIN * 2 + snap;
		int scaleCode = 0;
		double texel = 2;
		while (MASK * texel < need) {
			texel *= 2;
			scaleCode++;
		}
		double originU = Math.floor((view.minU() - MASK_MARGIN) / snap) * snap;
		double originV = Math.floor((view.minV() - MASK_MARGIN) / snap) * snap;
		boolean fast = TileBaker.fast();
		this.buildMask(level, view, originU, originV, texel, steps, fraction, fast);
		if (fogHiddenForTests) {
			return;
		}

		double span = MASK * texel;
		float mu0 = (float) ((view.minU() - originU) / span);
		float mv0 = (float) ((view.minV() - originV) / span);
		float mu1 = (float) ((view.minU() + viewW - originU) / span);
		float mv1 = (float) ((view.minV() + viewH - originV) / span);
		if (this.viewportClear(mu0, mv0, mu1, mv1)) {
			return;
		}
		int noiseU = Math.floorMod((long) (originU / snap), 8);
		int noiseV = Math.floorMod((long) (originV / snap), 8);
		boolean cave = view.layer() != TileKey.SURFACE;
		// The blue byte has three bits for the steps; the eight above them are a bit of the alpha byte.
		int fogCode = (cave ? 128 : 0) | (steps & 7) << 4 | fraction;
		// The mask scale code takes the alpha byte's high nibble; in the low nibble, 8 is eight more
		// fog scale steps, 4 asks for fast fog, and 1 for smoke instead of fog over the sky view
		// under a roof.
		int quality = (steps >= 8 ? 8 : 0) | (fast ? 4 : 0) | (level.roofless() ? 1 : 0);
		// The low five bits of the noise offset's red byte hold how see-through the fog is, 0 for
		// not at all, so a caller that sets nothing there gets the fog it always did.
		int veil = Math.round((1 - this.opacity) * OPACITY_CODES);
		// The green byte's low five bits: how far into the night, in 31sts, which dims the fog too.
		int dark = Math.round(night * 31);
		int params = (scaleCode * 16 | quality) << 24 | (noiseU * 32 | veil) << 16 | (noiseV * 32 | dark) << 8 | fogCode;

		MapCanvas canvas = view.canvas(graphics);
		// The surface fog on Fast draws at full resolution, as it did before 0.8.0: its two layers'
		// dither, drawn at half and scaled up, came out twice as coarse.
		boolean fullSize = fast && !cave && !level.roofless();
		if (!fullSize && this.drawFogLayer(MapCanvas.of(graphics), canvas, view, originU, originV, span, params)) {
			return;
		}
		if (view.round()) {
			Circle.Quads disc = Circle.in(view).clip(view.x(), view.y(), view.x() + view.width(), view.y() + view.height(), mu0, mv0, mu1, mv1);
			if (disc != null) {
				canvas.fog(this.maskTexture, FogTextures.noise(), this.detailTexture, disc.corners(), disc.uvs(), frame.x(), frame.y(), frame.width(), frame.height(), params);
			}
			return;
		}
		canvas.fog(
			this.maskTexture, FogTextures.noise(), this.detailTexture,
			new float[] {view.x(), view.y(), view.x(), view.y() + view.height(), view.x() + view.width(), view.y() + view.height(), view.x() + view.width(), view.y()},
			new float[] {mu0, mv0, mu0, mv1, mu1, mv1, mu1, mv0},
			frame.x(), frame.y(), frame.width(), frame.height(),
			params
		);
	}

	/** O(1) check whether every mask texel readable in the visible viewport is clear with no remembered map. */
	private boolean viewportClear(float mu0, float mv0, float mu1, float mv1) {
		if (this.uploadedAllClear) {
			return true;
		}
		if (!this.hasUploadedMask) {
			return false;
		}
		int row = MASK + 1;
		int c0 = Math.max(0, Math.min(MASK - 1, (int) Math.floor(mu0 * MASK) - 1));
		int r0 = Math.max(0, Math.min(MASK - 1, (int) Math.floor(mv0 * MASK) - 1));
		int c1 = Math.max(c0 + 1, Math.min(MASK, (int) Math.ceil(mu1 * MASK) + 2));
		int r1 = Math.max(r0 + 1, Math.min(MASK, (int) Math.ceil(mv1 * MASK) + 2));
		int[] notClear = this.uploadedNotClear;
		return notClear[r1 * row + c1] - notClear[r0 * row + c1] - notClear[r1 * row + c0] + notClear[r0 * row + c0] == 0;
	}

	/** Margin in layer texels rendered around the view so walking and small pans reuse {@link FogLayer}. */
	private static final int FOG_LAYER_PAD = 32;

	/**
	 * The fog at half the screen's resolution, scaled up: drawn into {@link FogLayer} when anything it
	 * shows changes (the mask, the view moving past the padded margin, the parameters) or two game
	 * ticks go by (10 Hz drift), and otherwise shown again as it is. False if the layer couldn't be
	 * drawn.
	 *
	 * <p>The layer's texels sit on a grid fixed to the map, whole texels from map 0, and the layer is
	 * shown shifted by where the view starts within a texel. So a pan draws the same fog at the same
	 * points of the map, and what's on screen moves with the map rather than being worked out afresh
	 * at new points, which made the fog's thin edges change shape as the map moved.
	 */
	private boolean drawFogLayer(MapCanvas straight, MapCanvas canvas, View view, double originU, double originV, double span, int params) {
		double scale = Minecraft.getInstance().getWindow().getGuiScale() / 2.0;
		// The view in layer texels, and a texel in map units.
		double texelsW = view.width() * scale;
		double texelsH = view.height() * scale;
		double texel = 1 / (view.zoom() * scale);
		var world = Minecraft.getInstance().level;
		// Fog drifts ~0.05 noise texels per tick; updating at 10 Hz stays smooth while halving idle redraws.
		long tick = world == null ? 0 : world.getGameTime() >> 1;
		double shiftU;
		double shiftV;
		boolean reuse = this.layerValid && this.fogLayer != null && this.fogLayer.texture() != null
			&& this.layerSerial == this.fogSerial && this.layerParams == params
			&& this.layerTick == tick && this.layerTexel == texel;
		if (reuse) {
			shiftU = (view.minU() - this.layerStartU) / texel;
			shiftV = (view.minV() - this.layerStartV) / texel;
			reuse = shiftU >= 1.0 && shiftV >= 1.0 && shiftU + texelsW <= this.layerWidth - 1.0 && shiftV + texelsH <= this.layerHeight - 1.0;
		} else {
			shiftU = 0;
			shiftV = 0;
		}
		if (!reuse) {
			if (this.fogLayer == null) {
				this.fogLayer = new FogLayer();
			}
			int pad = FOG_LAYER_PAD;
			int maxDim = (int) Math.ceil(Math.max(texelsW, texelsH)) + 2;
			if (maxDim + 2 * pad > FogLayer.MAX_SIZE) {
				pad = Math.max(1, (FogLayer.MAX_SIZE - maxDim) / 2);
			}
			// From the grid line pad texels before the view's start, clamped to the mask's span so we
			// don't bake out-of-mask texels into the padding, always keeping at least a 1-texel margin.
			double needStartU = (Math.floor(view.minU() / texel) - 1) * texel;
			double needStartV = (Math.floor(view.minV() / texel) - 1) * texel;
			double minStartU = Math.ceil(originU / texel) * texel;
			double minStartV = Math.ceil(originV / texel) * texel;
			double startU = Math.min(needStartU, Math.max(minStartU, (Math.floor(view.minU() / texel) - pad) * texel));
			double startV = Math.min(needStartV, Math.max(minStartV, (Math.floor(view.minV() / texel) - pad) * texel));
			shiftU = (view.minU() - startU) / texel;
			shiftV = (view.minV() - startV) / texel;
			int minW = (int) Math.ceil(shiftU + texelsW) + 1;
			int minH = (int) Math.ceil(shiftV + texelsH) + 1;
			int maxW = (int) Math.floor((originU + span - startU) / texel);
			int maxH = (int) Math.floor((originV + span - startV) / texel);
			int width = Math.max(minW, Math.min(FogLayer.MAX_SIZE, Math.min(minW + pad - 1, maxW)));
			int height = Math.max(minH, Math.min(FogLayer.MAX_SIZE, Math.min(minH + pad - 1, maxH)));
			float u0 = (float) ((startU - originU) / span);
			float v0 = (float) ((startV - originV) / span);
			float u1 = (float) ((startU + width * texel - originU) / span);
			float v1 = (float) ((startV + height * texel - originV) / span);
			if (!this.fogLayer.render(straight, this.maskTexture, FogTextures.noise(), this.detailTexture, width, height, u0, v0, u1, v1, params | LAYER_CODE << 24)) {
				this.layerValid = false;
				return false;
			}
			this.layerValid = true;
			this.layerSerial = this.fogSerial;
			this.layerParams = params;
			this.layerTick = tick;
			this.layerStartU = startU;
			this.layerStartV = startV;
			this.layerTexel = texel;
			this.layerWidth = width;
			this.layerHeight = height;
		}
		MapTexture layer = this.fogLayer.texture();
		float size = this.fogLayer.size();
		float su0 = (float) (shiftU / size);
		float sv0 = (float) (shiftV / size);
		float su1 = (float) ((shiftU + texelsW) / size);
		float sv1 = (float) ((shiftV + texelsH) / size);
		float x1 = view.x() + view.width();
		float y1 = view.y() + view.height();
		if (view.round()) {
			Circle.Quads disc = Circle.in(view).clip(view.x(), view.y(), x1, y1, su0, sv0, su1, sv1);
			if (disc != null) {
				canvas.quad(layer, Sampling.CLAMP_LINEAR, disc.corners(), disc.uvs(), 0xFFFFFFFF);
			}
		} else {
			canvas.rect(layer, Sampling.CLAMP_LINEAR, view.x(), view.y(), x1, y1, su0, sv0, su1, sv1, 0xFFFFFFFF);
		}
		return true;
	}

	/** In the fog parameters' alpha byte: draw into the layer (fog.fsh writes, rather than discards, where there is none). */
	private static final int LAYER_CODE = 2;

	private @Nullable FogLayer fogLayer;
	private boolean layerValid;
	private long layerSerial;
	private int layerParams;
	private long layerTick;
	private double layerStartU;
	private double layerStartV;
	private double layerTexel;
	private int layerWidth;
	private int layerHeight;
	/** Goes up whenever the mask or detail textures change. */
	private long fogSerial;

	private void buildMask(MapLevel level, View view, double originU, double originV, double texel, int scaleSteps, int fraction, boolean fast) {
		if (this.maskTexture == null) {
			this.maskTexture = MapTexture.create("diorama fog mask", MASK, 1);
			this.detailTexture = MapTexture.create("diorama fog details", MASK, 1);
		}
		int lod = lodFor(level, view);
		// Caves keep the sharp mask: rounding would erode narrow explored tunnels away.
		// Once a texel spans a chunk there are no chunk steps left to smooth, and rounding would
		// only eat small explored areas that are a few texels across.
		boolean rounded = MapStyle.get().roundedFog() && view.layer() == TileKey.SURFACE && texel < 16;
		MapMemory memory = view.layer() == TileKey.SURFACE ? level.memory() : null;
		boolean drawsNear = this.drawsNear(view, lod);
		int nearU = drawsNear ? (int) Math.floor(view.centerU() / Projection.TILE_UNITS) : Integer.MIN_VALUE;
		int nearV = drawsNear ? (int) Math.floor(view.centerV() / Projection.TILE_UNITS) : Integer.MIN_VALUE;
		// The memory's level can change with the zoom while the real tiles' doesn't.
		int memoryLod = memory == null ? -1 : memory.lod(view, lod);
		long coverageVersion = level.coverageVersion();
		long memoryVersion = memory == null ? 0 : memory.version();
		boolean sameLevel = this.maskLevel.get() == level;
		this.takeFinished();
		if (sameLevel && this.maskInputs != null && this.maskInputs.matches(coverageVersion, memoryVersion, view.layer(), lod, memoryLod, originU, originV, texel, rounded, scaleSteps, fraction, fast, nearU, nearV)) {
			return;
		}
		MaskInputs inputs = new MaskInputs(coverageVersion, memoryVersion, view.layer(), lod, memoryLod, originU, originV, texel, rounded, scaleSteps, fraction, fast, nearU, nearV);
		boolean later = sameLevel && this.maskInputs != null && inputs.sameGeometry(this.maskInputs);
		if (this.finishing != null) {
			if (later) {
				// The next starts once this one is in.
				return;
			}
			// The view moved: what's being finished wouldn't line up, and its arrays are this build's.
			this.finishing.join();
			this.finishing = null;
		}
		MaskWatch watch = maskWatch;
		if (watch != null) {
			watch.started();
		}
		this.maskInputs = inputs;
		if (!sameLevel) {
			this.maskLevel = new WeakReference<>(level);
		}
		int layer = view.layer();
		MaskTiles tiles = MASK_TILES;
		tiles.start(level);
		double units = (double) Projection.TILE_UNITS * (1 << lod);
		double cellUnits = units / Projection.COVERAGE_CELLS;
		int lastTu = Integer.MIN_VALUE;
		int lastTv = Integer.MIN_VALUE;
		MapTile tile = null;
		MapTile above = null;
		int aboveTu = 0;
		int aboveTv = 0;
		int aboveLod = 0;
		// The finer tiles under the last point read, one level down and the next, as drawTiles stands them in.
		MapTile[] finer = this.finer;
		int[] lastFinerTu = this.lastFinerTu;
		int[] lastFinerTv = this.lastFinerTv;
		Arrays.fill(lastFinerTu, Integer.MIN_VALUE);
		Arrays.fill(lastFinerTv, Integer.MIN_VALUE);
		int lastNearTu = Integer.MIN_VALUE;
		int lastNearTv = Integer.MIN_VALUE;
		MapTile nearTile = null;
		// Zoomed far out a texel is hundreds of blocks: anything mapped in it makes it known, so the
		// fog doesn't close over a trail or a small map that fills only part of it.
		boolean coarse = view.layer() == TileKey.SURFACE && texel >= COARSE_TEXEL;
		double[] spots = coarse ? COARSE_SPOTS : MIDDLE;
		// Let go of the level and tiles even if reading them throws: the table is static.
		try {
			for (int j = 0; j < MASK; j++) {
				for (int i = 0; i < MASK; i++) {
					float most = 0;
					for (int spot = 0; spot < spots.length && most < 1; spot += 2) {
						double u = originU + (i + spots[spot]) * texel;
						double v = originV + (j + spots[spot + 1]) * texel;
						int tv = (int) Math.floor(v / units);
						int cellY = Math.min(Projection.COVERAGE_CELLS - 1, (int) ((v - tv * units) / cellUnits));
						int tu = (int) Math.floor(u / units);
						if (tu != lastTu || tv != lastTv) {
							tile = tiles.get(layer, tu, tv, lod);
							lastTu = tu;
							lastTv = tv;
							above = null;
							if (tile == null || !tile.hasCoverage()) {
								// As drawTiles stands a coarser tile in for one that hasn't loaded: it knows as much.
								int upTu = tu;
								int upTv = tv;
								for (int l = lod + 1; l <= TileKey.MAX_LOD && above == null; l++) {
									// As TileKey.parent() goes up a level.
									upTu = Math.floorDiv(upTu, 2);
									upTv = Math.floorDiv(upTv, 2);
									MapTile candidate = tiles.get(layer, upTu, upTv, l);
									if (candidate != null && candidate.hasCoverage()) {
										above = candidate;
										aboveTu = upTu;
										aboveTv = upTv;
										aboveLod = l;
									}
								}
							}
						}
						float known = 0;
						if (tile != null && tile.hasCoverage()) {
							int cellX = Math.min(Projection.COVERAGE_CELLS - 1, (int) ((u - tu * units) / cellUnits));
							known = tile.coverage(cellX, cellY);
						} else if (above != null) {
							// As TileKey.units() works it out.
							double aboveSpan = (double) Projection.TILE_UNITS * (1 << aboveLod);
							double aboveCell = aboveSpan / Projection.COVERAGE_CELLS;
							int cellX = Math.max(0, Math.min(Projection.COVERAGE_CELLS - 1, (int) ((u - aboveTu * aboveSpan) / aboveCell)));
							int aboveY = Math.max(0, Math.min(Projection.COVERAGE_CELLS - 1, (int) ((v - aboveTv * aboveSpan) / aboveCell)));
							known = above.coverage(cellX, aboveY);
						} else {
							// Or a finer tile under this spot, as drawTiles shrinks it in: the next level down
							// if it's in memory, else the one below that.
							for (int down = 1; down <= FINER_STAND_INS && lod - down >= 0; down++) {
								double span = units / (1 << down);
								int finerTu = (int) Math.floor(u / span);
								int finerTv = (int) Math.floor(v / span);
								if (finerTu != lastFinerTu[down - 1] || finerTv != lastFinerTv[down - 1]) {
									finer[down - 1] = tiles.get(layer, finerTu, finerTv, lod - down);
									lastFinerTu[down - 1] = finerTu;
									lastFinerTv[down - 1] = finerTv;
								}
								MapTile under = finer[down - 1];
								if (under != null) {
									if (under.hasCoverage()) {
										double finerCell = span / Projection.COVERAGE_CELLS;
										int cellX = Math.max(0, Math.min(Projection.COVERAGE_CELLS - 1, (int) ((u - finerTu * span) / finerCell)));
										int finerY = Math.max(0, Math.min(Projection.COVERAGE_CELLS - 1, (int) ((v - finerTv * span) / finerCell)));
										known = under.coverage(cellX, finerY);
									}
									break;
								}
							}
						}
						// Ground the overviews don't have yet can be on a detailed tile drawn over them.
						if (drawsNear && known < 1) {
							int nearTu = (int) Math.floor(u / Projection.TILE_UNITS);
							int nearTv = (int) Math.floor(v / Projection.TILE_UNITS);
							if (Math.abs(nearTu - nearU) <= NEAR_TILES && Math.abs(nearTv - nearV) <= NEAR_TILES) {
								if (nearTu != lastNearTu || nearTv != lastNearTv) {
									nearTile = tiles.get(layer, nearTu, nearTv, 0);
									lastNearTu = nearTu;
									lastNearTv = nearTv;
								}
								if (nearTile != null && nearTile.hasCoverage()) {
									double cell = (double) Projection.TILE_UNITS / Projection.COVERAGE_CELLS;
									int nearX = Math.min(Projection.COVERAGE_CELLS - 1, (int) ((u - nearTu * (double) Projection.TILE_UNITS) / cell));
									int nearY = Math.min(Projection.COVERAGE_CELLS - 1, (int) ((v - nearTv * (double) Projection.TILE_UNITS) / cell));
									known = Math.max(known, nearTile.coverage(nearX, nearY));
								}
							}
						}
						most = Math.max(most, known);
					}
					if (coarse && most > 0) {
						most = 1;
					}
					this.maskPixels[j * MASK + i] = 0xFF000000 | Math.round(most * 255);
				}
			}
		} finally {
			tiles.end();
			Arrays.fill(finer, null);
		}
		if (watch != null) {
			watch.sampled(level, layer, lod, originU, originV, texel, coarse, drawsNear, nearU, nearV, this.maskPixels);
		}
		boolean surface = layer == TileKey.SURFACE;
		boolean hasMemory = false;
		if (surface && memory != null) {
			// The whole mask, not just the view: the fog reads past the view's edge, and lies low
			// over the remembered map there too.
			memory.ask(memoryLod, originU, originV, originU + MASK * texel, originV + MASK * texel);
			for (int j = 0; j < MASK; j++) {
				double v = originV + (j + 0.5) * texel;
				for (int i = 0; i < MASK; i++) {
					float known = memory.known(memoryLod, originU + (i + 0.5) * texel, v);
					// A remembered tile not read yet is taken as all known: read a moment later, it
					// rarely has much less, while taking it for unexplored stands the fog up to full
					// height until it lands.
					float value = Float.isNaN(known) ? 1 : known;
					this.remembered[j * MASK + i] = value;
					if (value > 0) {
						hasMemory = true;
					}
				}
			}
			if (watch != null) {
				watch.remembered(memory, memoryLod, originU, originV, texel, this.remembered);
			}
		}
		boolean buildMemory = hasMemory;
		this.finish(() -> this.finishBuild(inputs, rounded, surface, buildMemory), later);
		if (watch != null) {
			watch.finished();
		}
	}

	/** Built on the mask worker (or sync); swapped into {@link #uploadedAllClear} / {@link #uploadedNotClear} on upload. */
	private boolean builtAllClear;
	private boolean uploadedAllClear;
	private boolean hasUploadedMask;
	private int[] buildNotClear = new int[(MASK + 1) * (MASK + 1)];
	private int[] uploadedNotClear = new int[(MASK + 1) * (MASK + 1)];
	private final int[] reachBuf = new int[4];

	/**
	 * The rest of a mask's build, from the known share read into the mask's pixels (and the
	 * remembered map into {@link #remembered}) to everything the textures take. Doesn't touch the
	 * map or the textures, so it can run on {@link #MASK_WORKER}.
	 */
	private void finishBuild(MaskInputs inputs, boolean rounded, boolean surface, boolean hasMemory) {
		double texel = inputs.texel();
		boolean fast = inputs.fast();
		boolean applyMemory = surface && hasMemory;
		boolean allKnown = true;
		boolean allUnknown = true;
		int[] pixels = this.maskPixels;
		for (int k = 0; k < MASK * MASK; k++) {
			int known = pixels[k] & 0xFF;
			if (known != 0xFF) {
				allKnown = false;
			}
			if (known != 0) {
				allUnknown = false;
			}
			if (!allKnown && !allUnknown) {
				break;
			}
		}
		if (allKnown) {
			// Every texel is 255: roundOff, keepOffMapped, writeSoft and markReach are all exact
			// constants. With no remembered map, the entire mask is clear and needs no GPU upload.
			if (!applyMemory) {
				this.builtAllClear = true;
				return;
			}
			Arrays.fill(this.detailPixels, 0xFF0000);
			int row = MASK + 1;
			int[] notClear = this.buildNotClear;
			boolean anyNotClear = false;
			for (int j = 0; j < MASK; j++) {
				int lineNotClear = 0;
				for (int i = 0; i < MASK; i++) {
					int k = j * MASK + i;
					int alpha = 255 - Math.round(this.remembered[k] * 255);
					pixels[k] = 0x0000FFFF | (alpha << 24);
					if (alpha != 255) {
						lineNotClear++;
						anyNotClear = true;
					}
					notClear[(j + 1) * row + i + 1] = notClear[j * row + i + 1] + lineNotClear;
				}
			}
			this.builtAllClear = !anyNotClear;
			return;
		}
		if (allUnknown) {
			// Every texel is 0: roundOff, keepOffMapped, writeSoft and markReach are all exact constants.
			Arrays.fill(this.detailPixels, 0);
			if (applyMemory) {
				for (int k = 0; k < MASK * MASK; k++) {
					int alpha = 255 - Math.round(this.remembered[k] * 255);
					pixels[k] = 0x00FF0000 | (alpha << 24);
				}
			} else {
				Arrays.fill(pixels, 0xFFFF0000);
			}
			int row = MASK + 1;
			int[] notClear = this.buildNotClear;
			for (int j = 0; j < MASK; j++) {
				int r = (j + 1) * row;
				int mult = j + 1;
				for (int i = 0; i < MASK; i++) {
					notClear[r + i + 1] = mult * (i + 1);
				}
			}
			this.builtAllClear = false;
			return;
		}
		if (rounded) {
			this.roundOff(Math.max(1, (int) Math.round(10 / texel)));
		}
		if (surface && texel >= COARSE_TEXEL) {
			this.keepOffMapped(COARSE_GROW);
		}
		this.computePrefixSums();
		this.writeSoft(texel, !surface, fast);
		// The fog at full height (alpha 255), but over a remembered map, whose share alpha is 255
		// less, so the fog lies low there. Reuses the prefix sums computed above.
		this.markReach(fogReach(texel, !surface, fast, inputs.scaleSteps(), this.reachBuf), applyMemory);
	}

	/**
	 * Runs {@code work}, a build's part that doesn't touch the textures, then uploads
	 * what it made: on the worker if {@code later}, the upload then on a later frame (see
	 * {@link #takeFinished}), else here and now.
	 */
	private void finish(Runnable work, boolean later) {
		if (!later) {
			work.run();
			this.uploadMask();
			return;
		}
		this.finishFailed = false;
		this.finishing = CompletableFuture.runAsync(() -> {
			try {
				work.run();
			} catch (Throwable t) {
				this.finishFailed = true;
				if (!finishFailureLogged) {
					finishFailureLogged = true;
					Diorama.LOGGER.error("Building the fog mask failed", t);
				}
			}
		}, MASK_WORKER);
	}

	/** Uploads the mask the worker finished, if it has. Render thread. */
	private void takeFinished() {
		if (this.finishing == null || !this.finishing.isDone()) {
			return;
		}
		this.finishing = null;
		if (this.finishFailed) {
			// Half made: the next frame builds it all again, here.
			this.maskInputs = null;
			return;
		}
		this.uploadMask();
	}

	/** The mask's pixels and the detail texture to the graphics card. Render thread. */
	private void uploadMask() {
		this.uploadedAllClear = this.builtAllClear;
		this.hasUploadedMask = true;
		if (this.uploadedAllClear) {
			// Entire mask is clear with no remembered map: drawFog skips rendering fog completely.
			this.layerValid = false;
			this.fogSerial++;
			return;
		}
		int[] tmp = this.uploadedNotClear;
		this.uploadedNotClear = this.buildNotClear;
		this.buildNotClear = tmp;
		if (this.maskTexture != null) {
			this.maskTexture.write(0, 0, 0, MASK, this.maskPixels);
		}
		if (this.detailTexture != null) {
			this.detailTexture.write(0, 0, 0, MASK, this.detailPixels);
		}
		this.fogSerial++;
	}

	/** How much of a remembered map is under each mask texel, 0 to 1. */
	private final float[] remembered = new float[MASK * MASK];

	/**
	 * How far, in mask texels, the fog shader can read from a pixel: {west, east, north, south}.
	 * Mirrors fog.fsh: the blur taps (the wide surface blur, 1.9x on the diagonals, never under a
	 * texel), the height layers sitting up to fogHeight * COS_PITCH further south, and the sun probe
	 * 9 west and 3.6 north times the noise scale. On top of that one texel for linear filtering,
	 * and half a texel for where in its own texel the pixel sits.
	 */
	private static int[] fogReach(double texel, boolean cave, boolean fast, int scaleSteps, int[] out) {
		double fogHeight = cave ? 4 : 10;
		double blurUnits = cave ? 2.5 : 7;
		if (blurUnits >= 5 && !fast) {
			blurUnits *= 2.4;
		}
		double blur = 1.9 * Math.max(blurUnits / texel, 1);
		double layerShift = fogHeight * 0.643 / texel;
		// The noise scale is below 2^(steps + 1).
		double sun = fast ? 0 : 9.0 * (1 << (scaleSteps + 1)) / texel;
		double slack = 1.5;
		out[0] = (int) Math.ceil(Math.max(blur, sun) + slack);
		out[1] = (int) Math.ceil(blur + slack);
		out[2] = (int) Math.ceil(Math.max(blur, sun * 0.4) + slack);
		out[3] = (int) Math.ceil(blur + layerShift + slack);
		return out;
	}

	/**
	 * Computes {@link #knownShare}, {@link #notFullCounts} and {@link #notEmptyCounts} once per
	 * mask build; shared by {@link #writeSoft} and {@link #markReach}.
	 */
	private void computePrefixSums() {
		int row = MASK + 1;
		int[] pixels = this.maskPixels;
		float[] knownShare = this.knownShare;
		int[] notFull = this.notFullCounts;
		int[] notEmpty = this.notEmptyCounts;
		for (int j = 0; j < MASK; j++) {
			int lineNotFull = 0;
			int lineNotEmpty = 0;
			int base = j * MASK;
			int dstRow = (j + 1) * row + 1;
			int prevRow = j * row + 1;
			for (int i = 0; i < MASK; i++) {
				int known = pixels[base + i] & 0xFF;
				knownShare[base + i] = known * (1.0F / 255.0F);
				lineNotFull += known == 0xFF ? 0 : 1;
				lineNotEmpty += known == 0 ? 0 : 1;
				notFull[dstRow + i] = notFull[prevRow + i] + lineNotFull;
				notEmpty[dstRow + i] = notEmpty[prevRow + i] + lineNotEmpty;
			}
		}
	}

	/**
	 * Sets the green channel where every texel within reach is fully known, and the blue channel
	 * where every one is fully unknown. The shader skips its mask reads there, because it knows
	 * what they would return: over clear ground there is no fog thickness anywhere it looks, so it
	 * skips the noise too; deep in the fog only the noise is left to read. Texels past the mask's
	 * edge read as the edge texel, so the reach just stops at the edge. Also applies remembered-map
	 * alpha and builds the {@link #buildNotClear} prefix sum for O(1) clear-viewport skipping.
	 */
	private void markReach(int[] reach, boolean hasMemory) {
		int row = MASK + 1;
		int[] notKnown = this.notFullCounts;
		int[] notUnknown = this.notEmptyCounts;
		int[] pixels = this.maskPixels;
		int[] notClear = this.buildNotClear;
		float[] remembered = this.remembered;
		int rWest = reach[0];
		int rEast = reach[1];
		int rNorth = reach[2];
		int rSouth = reach[3];
		boolean anyNotClear = false;
		for (int j = 0; j < MASK; j++) {
			int top = Math.max(0, j - rNorth);
			int bottom = Math.min(MASK - 1, j + rSouth) + 1;
			int topRow = top * row;
			int bottomRow = bottom * row;
			int base = j * MASK;
			int dstRow = (j + 1) * row + 1;
			int prevRow = j * row + 1;
			int lineNotClear = 0;
			for (int i = 0; i < MASK; i++) {
				int left = Math.max(0, i - rWest);
				int right = Math.min(MASK - 1, i + rEast) + 1;
				int a = bottomRow + right;
				int b = topRow + right;
				int c = bottomRow + left;
				int d = topRow + left;
				int k = base + i;
				int pixel = pixels[k];
				boolean isClear = notKnown[a] - notKnown[b] - notKnown[c] + notKnown[d] == 0;
				if (isClear) {
					pixel |= 0xFF00;
				} else if (notUnknown[a] - notUnknown[b] - notUnknown[c] + notUnknown[d] == 0) {
					pixel |= 0xFF0000;
				}
				int alpha = 255;
				if (hasMemory) {
					alpha = 255 - Math.round(remembered[k] * 255);
					pixel = (pixel & 0xFFFFFF) | (alpha << 24);
				}
				pixels[k] = pixel;
				if (!isClear || alpha != 255) {
					lineNotClear++;
					anyNotClear = true;
				}
				notClear[dstRow + i] = notClear[prevRow + i] + lineNotClear;
			}
		}
		this.builtAllClear = !anyNotClear;
	}

	private final float[] blurA = new float[MASK * MASK];
	private final float[] blurB = new float[MASK * MASK];

	private final float[] blurColSums = new float[MASK];

	/**
	 * Rounds the known area off so the fog edge follows a smooth line instead of chunk steps.
	 * Blurs the mask, keeps only what stays solidly known, and takes the smaller of that and the
	 * original, so the fog only ever grows over the edge and never uncovers ground with no data.
	 */
	private void roundOff(int radius) {
		int[] pixels = this.maskPixels;
		float[] a = this.blurA;
		float[] b = this.blurB;
		for (int i = 0; i < pixels.length; i++) {
			a[i] = (pixels[i] & 0xFF) * (1.0F / 255.0F);
		}
		boxBlurHorizontal(a, b, radius);
		this.boxBlurVertical(b, a, radius);
		boxBlurHorizontal(a, b, radius);
		this.boxBlurVertical(b, a, radius);
		for (int i = 0; i < pixels.length; i++) {
			float t = Math.max(0, Math.min(1, (a[i] - 0.5F) / 0.35F));
			float rounded = t * t * (3 - 2 * t);
			int known = Math.min(pixels[i] & 0xFF, Math.round(rounded * 255));
			pixels[i] = 0xFF000000 | known;
		}
	}

	/** One line of the mask as {@link #keepOffMapped} grows it. */
	private final int[] grownLine = new int[MASK];

	/**
	 * Grows the known area by {@code radius} texels each way. The fog's soft edge is never narrower
	 * than a mask texel, and reaches about two into the known side: nothing close up, but zoomed far
	 * out those two texels are hundreds of blocks, the mapped ground's whole rim, or all of a small
	 * map. Grown first, the soft edge lies outside what's mapped, over ground the map has nothing
	 * for either way.
	 */
	private void keepOffMapped(int radius) {
		int[] known = this.grownLine;
		for (int pass = 0; pass < 2; pass++) {
			boolean horizontal = pass == 0;
			for (int line = 0; line < MASK; line++) {
				for (int k = 0; k < MASK; k++) {
					int most = 0;
					for (int d = Math.max(0, k - radius); d <= Math.min(MASK - 1, k + radius); d++) {
						most = Math.max(most, this.maskPixels[index(line, d, horizontal)] & 0xFF);
					}
					known[k] = most;
				}
				for (int k = 0; k < MASK; k++) {
					int at = index(line, k, horizontal);
					this.maskPixels[at] = this.maskPixels[at] & 0xFFFFFF00 | known[k];
				}
			}
		}
	}

	private static void boxBlurHorizontal(float[] from, float[] to, int radius) {
		float scale = 1.0F / (2 * radius + 1);
		int midEnd = MASK - 1 - radius;
		for (int line = 0; line < MASK; line++) {
			int base = line * MASK;
			float first = from[base];
			float last = from[base + MASK - 1];
			float sum = first * (radius + 1);
			for (int k = 1; k <= radius; k++) {
				sum += from[base + Math.min(MASK - 1, k)];
			}
			int k = 0;
			int leftEnd = Math.min(radius, MASK);
			for (; k < leftEnd; k++) {
				to[base + k] = sum * scale;
				int add = Math.min(MASK - 1, k + radius + 1);
				sum += from[base + add] - first;
			}
			for (; k < midEnd; k++) {
				to[base + k] = sum * scale;
				sum += from[base + k + radius + 1] - from[base + k - radius];
			}
			for (; k < MASK; k++) {
				to[base + k] = sum * scale;
				int add = Math.min(MASK - 1, k + radius + 1);
				int drop = Math.max(0, k - radius);
				sum += (add == MASK - 1 ? last : from[base + add]) - from[base + drop];
			}
		}
	}

	/** Row-major vertical box blur: sequential stride-1 access across columns avoids 1 KiB cache-line thrashing. */
	private void boxBlurVertical(float[] from, float[] to, int radius) {
		float scale = 1.0F / (2 * radius + 1);
		float[] sums = this.blurColSums;
		float firstWeight = radius + 1;
		for (int x = 0; x < MASK; x++) {
			sums[x] = from[x] * firstWeight;
		}
		for (int k = 1; k <= radius; k++) {
			int row = Math.min(MASK - 1, k) * MASK;
			for (int x = 0; x < MASK; x++) {
				sums[x] += from[row + x];
			}
		}
		for (int y = 0; y < MASK; y++) {
			int dst = y * MASK;
			int addRow = Math.min(MASK - 1, y + radius + 1) * MASK;
			int dropRow = Math.max(0, y - radius) * MASK;
			for (int x = 0; x < MASK; x++) {
				float s = sums[x];
				to[dst + x] = s * scale;
				sums[x] = s + from[addRow + x] - from[dropRow + x];
			}
		}
	}

	private final float[] knownShare = new float[MASK * MASK];
	private final int[] notFullCounts = new int[(MASK + 1) * (MASK + 1)];
	private final int[] notEmptyCounts = new int[(MASK + 1) * (MASK + 1)];

	/**
	 * The known share as fog.fsh's knownSoft reads it, at each texel's middle, written directly
	 * into the detail texture's blue channel: one blur of nine taps (the middle, four at the
	 * radius, four on the diagonals at 1.9 times it, each read filtered between texels and clamped
	 * at the mask's edge) or, for the wide surface fog, half of that and half of the same at 2.4
	 * times the radius. Filtered between texels the shader then reads the same as it would have
	 * worked out, to well under a step of the mask's bytes. Texels whose whole blur reach is all
	 * known or all unknown are just that.
	 */
	private void writeSoft(double texel, boolean cave, boolean fast) {
		double units = cave ? 2.5 : 7;
		boolean wide = units >= 5 && !fast;
		double near = Math.max(units / texel, 1);
		double far = Math.max(units * 2.4 / texel, 1);
		int reach = (int) Math.ceil(1.9 * (wide ? far : near)) + 2;
		int row = MASK + 1;
		int[] notFull = this.notFullCounts;
		int[] notEmpty = this.notEmptyCounts;
		int[] detail = this.detailPixels;
		float[] known = this.knownShare;
		// Precompute integer steps and fractional weights for the constant blur radii once per build
		// instead of calling Math.floor() 18 times per edge texel.
		int nRi = (int) Math.floor(near);
		float nRt = (float) (near - nRi);
		int nDi = (int) Math.floor(near * 1.9);
		float nDt = (float) (near * 1.9 - nDi);
		int fRi = wide ? (int) Math.floor(far) : 0;
		float fRt = wide ? (float) (far - fRi) : 0;
		int fDi = wide ? (int) Math.floor(far * 1.9) : 0;
		float fDt = wide ? (float) (far * 1.9 - fDi) : 0;
		for (int j = 0; j < MASK; j++) {
			int t = Math.max(0, j - reach);
			int b = Math.min(MASK - 1, j + reach) + 1;
			int tRow = t * row;
			int bRow = b * row;
			int base = j * MASK;
			for (int i = 0; i < MASK; i++) {
				int l = Math.max(0, i - reach);
				int r = Math.min(MASK - 1, i + reach) + 1;
				int bR = bRow + r;
				int tR = tRow + r;
				int bL = bRow + l;
				int tL = tRow + l;
				int softByte;
				if (notFull[bR] - notFull[tR] - notFull[bL] + notFull[tL] == 0) {
					softByte = 255;
				} else if (notEmpty[bR] - notEmpty[tR] - notEmpty[bL] + notEmpty[tL] == 0) {
					softByte = 0;
				} else {
					float soft = blurAtFast(known, i, j, nRi, nRt, nDi, nDt);
					if (wide) {
						soft = 0.5F * soft + 0.5F * blurAtFast(known, i, j, fRi, fRt, fDi, fDt);
					}
					softByte = Math.round(soft * 255);
				}
				detail[base + i] = softByte << 16;
			}
		}
	}

	/**
	 * Exact equivalent of 9-tap bilinear blur at texel centre {@code (i + 0.5, j + 0.5)} using
	 * precomputed integer steps {@code ri}/{@code di} and fractional weights {@code rt}/{@code dt}.
	 */
	private static float blurAtFast(float[] known, int i, int j, int ri, float rt, int di, float dt) {
		int row = j * MASK;
		float center = known[row + i];
		// +r horizontal (i + ri + rt, j)
		int xp0 = clampMask(i + ri);
		int xp1 = clampMask(i + ri + 1);
		float hPlus = known[row + xp0] + (known[row + xp1] - known[row + xp0]) * rt;
		// -r horizontal (i - ri - rt, j) = floor(i - ri - rt)
		int xm0 = clampMask(rt == 0 ? i - ri : i - ri - 1);
		int xm1 = clampMask(rt == 0 ? i - ri + 1 : i - ri);
		float rtm = rt == 0 ? 0 : 1.0F - rt;
		float hMinus = known[row + xm0] + (known[row + xm1] - known[row + xm0]) * rtm;
		// +r vertical (i, j + ri + rt)
		int yp0 = clampMask(j + ri) * MASK;
		int yp1 = clampMask(j + ri + 1) * MASK;
		float vPlus = known[yp0 + i] + (known[yp1 + i] - known[yp0 + i]) * rt;
		// -r vertical (i, j - ri - rt)
		int ym0 = clampMask(rt == 0 ? j - ri : j - ri - 1) * MASK;
		int ym1 = clampMask(rt == 0 ? j - ri + 1 : j - ri) * MASK;
		float vMinus = known[ym0 + i] + (known[ym1 + i] - known[ym0 + i]) * rtm;
		// 4 diagonals at (±d, ±d)
		int dxp0 = clampMask(i + di);
		int dxp1 = clampMask(i + di + 1);
		int dxm0 = clampMask(dt == 0 ? i - di : i - di - 1);
		int dxm1 = clampMask(dt == 0 ? i - di + 1 : i - di);
		int dyp0 = clampMask(j + di) * MASK;
		int dyp1 = clampMask(j + di + 1) * MASK;
		int dym0 = clampMask(dt == 0 ? j - di : j - di - 1) * MASK;
		int dym1 = clampMask(dt == 0 ? j - di + 1 : j - di) * MASK;
		float dtm = dt == 0 ? 0 : 1.0F - dt;
		float dPP = bilerp(known, dxp0, dxp1, dyp0, dyp1, dt, dt);
		float dMP = bilerp(known, dxm0, dxm1, dyp0, dyp1, dtm, dt);
		float dPM = bilerp(known, dxp0, dxp1, dym0, dym1, dt, dtm);
		float dMM = bilerp(known, dxm0, dxm1, dym0, dym1, dtm, dtm);
		return center * 0.2F + (hPlus + hMinus + vPlus + vMinus) * 0.1F + (dPP + dMP + dPM + dMM) * 0.1F;
	}

	private static float bilerp(float[] known, int i0, int i1, int row0, int row1, float tx, float ty) {
		float top = known[row0 + i0] + (known[row0 + i1] - known[row0 + i0]) * tx;
		float bot = known[row1 + i0] + (known[row1 + i1] - known[row1 + i0]) * tx;
		return top + (bot - top) * ty;
	}

	private static int clampMask(int v) {
		return v < 0 ? 0 : v >= MASK ? MASK - 1 : v;
	}

	private static int index(int line, int k, boolean horizontal) {
		return horizontal ? line * MASK + k : k * MASK + line;
	}

	public void close() {
		if (this.finishing != null) {
			// Its arrays are the next build's.
			this.finishing.join();
			this.finishing = null;
		}
		if (this.maskTexture != null) {
			this.maskTexture.close();
			this.maskTexture = null;
		}
		if (this.detailTexture != null) {
			this.detailTexture.close();
			this.detailTexture = null;
		}
		if (this.fogLayer != null) {
			this.fogLayer.close();
			this.fogLayer = null;
		}
		this.layerValid = false;
		this.uploadedAllClear = false;
		this.hasUploadedMask = false;
		this.maskInputs = null;
		// The full map or an export preview may have grown the tile table to thousands of keys.
		MASK_TILES.shrink();
	}
}
