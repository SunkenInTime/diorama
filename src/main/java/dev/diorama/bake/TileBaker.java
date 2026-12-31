package dev.diorama.bake;

import dev.diorama.MapStyle;
import dev.diorama.Projection;
import dev.diorama.data.ChunkSnapshot;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import net.minecraft.world.level.block.Block;
import org.jspecify.annotations.Nullable;

/**
 * Ray traces one map tile through the block data.
 *
 * <p>Every texture pixel fires four rays along the camera direction. Each ray walks the blocks in
 * its column (the camera faces due north, so a ray never changes x) until it hits something solid.
 * That hit is then lit: in the surface view by the sun, with a second ray toward it for shadows;
 * in a cave slice by the game's own block and sky light. Under a roof (the Nether) it is lit from
 * above as if the rock over the first open space were lifted off, and fades into the biome's fog
 * the lower it lies. Corner ambient occlusion and partial colour from plants, glass and water come on top.
 *
 * <p>Whole tiles of the sky view in the default style are traced by {@link ColumnBaker} instead, which
 * is quicker and has to draw the same: a change to how a surface looks here needs making there too.
 */
public final class TileBaker {
	/** Rotated-grid sample offsets inside a pixel. */
	static final double[][] SAMPLES = {{0.375, 0.125}, {0.875, 0.375}, {0.125, 0.625}, {0.625, 0.875}};
	/** One sample in the middle of the pixel: a quarter of the work, with jaggier block edges. */
	static final double[][] FAST_SAMPLES = {{0.5, 0.5}};
	private static volatile boolean fast;
	/** Under a roof: light filling shadows, direct light from above, and the block light glow. */
	public static final float LID_AMBIENT = 0.26F;
	public static final float LID_KEY = 0.52F;
	public static final float[] LID_KEY_TINT = {1.1F, 1.0F, 0.88F};
	public static final float[] LID_FILL_TINT = {1.0F, 0.86F, 0.84F};
	public static final float LID_GLOW = 0.7F;
	/**
	 * The Nether's fog starts this far below the roof, so high ground keeps its own colour, the
	 * way ground near you does in the game, and the same height looks the same in every view.
	 */
	public static final int HAZE_START = 30;
	/** How far below where it starts the fog has covered about two thirds of a surface. */
	public static final double HAZE_DEPTH = 55;
	public static final float HAZE_MAX = 0.72F;
	/** The fog is lit a little brighter than its colour in the game, which is what the far distance fades to. */
	public static final float HAZE_LIGHT = 1.6F;
	/** The brightest a biome's fog colour may be before {@link #HAZE_LIGHT}, in linear luminance. */
	public static final float HAZE_MAX_LUMINANCE = 0.025F;

	// The sun is in the west, slightly south, so shadows fall to the east; how high is per style.
	public static final double SUN_AZIMUTH_X = -0.878;
	public static final double SUN_AZIMUTH_Z = 0.479;
	/** Small per-sample nudges of the sun direction, which soften shadow edges. */
	public static final double[][] SUN_JITTER = {{0.03, 0.0, -0.02}, {-0.02, 0.0, 0.03}, {0.02, 0.0, 0.02}, {-0.03, 0.0, -0.03}};


	/**
	 * Directions for sky occlusion: two rings round the sky and one straight up, weighted by how
	 * much light each part of the sky sends onto flat ground.
	 */
	public static final double[][] SKY_RAYS;
	public static final double[] SKY_WEIGHTS;
	private static final double SKY_TOTAL_WEIGHT;
	/** How far sky occlusion looks for something overhead, in blocks. */
	public static final int SKY_REACH = 12;
	/** Precomputed exact integer DDA voxel offsets for the 12 angled sky rays (evaluated at integer corners != 0). */
	private static final int[][] SKY_OFF_X = new int[12][];
	private static final int[][] SKY_OFF_Y = new int[12][];
	private static final int[][] SKY_OFF_Z = new int[12][];
	private static final int[] SKY_MIN_X = new int[12];
	private static final int[] SKY_MAX_X = new int[12];
	private static final int[] SKY_MIN_Z = new int[12];
	private static final int[] SKY_MAX_Z = new int[12];

	static {
		int ring = 6;
		SKY_RAYS = new double[ring * 2 + 1][];
		SKY_WEIGHTS = new double[ring * 2 + 1];
		double[] elevations = {Math.toRadians(25), Math.toRadians(55)};
		double totalWeight = 0;
		for (int r = 0; r < 2; r++) {
			for (int i = 0; i < ring; i++) {
				double azimuth = (i + r * 0.5) * 2 * Math.PI / ring;
				double e = elevations[r];
				SKY_RAYS[r * ring + i] = new double[] {Math.cos(e) * Math.cos(azimuth), Math.sin(e), Math.cos(e) * Math.sin(azimuth)};
				SKY_WEIGHTS[r * ring + i] = Math.sin(e);
				totalWeight += Math.sin(e);
			}
		}
		SKY_RAYS[ring * 2] = new double[] {0, 1, 0};
		SKY_WEIGHTS[ring * 2] = 1.5;
		totalWeight += 1.5;
		SKY_TOTAL_WEIGHT = totalWeight;

		for (int i = 0; i < 12; i++) {
			double[] d = SKY_RAYS[i];
			double dx = d[0], dy = d[1], dz = d[2];
			int base = 1024;
			double ox = base + dx * 1e-3, oy = base + dy * 1e-3, oz = base + dz * 1e-3;
			int cx = (int) Math.floor(ox), cy = (int) Math.floor(oy), cz = (int) Math.floor(oz);
			int stepX = dx > 0 ? 1 : -1;
			int stepZ = dz > 0 ? 1 : -1;
			double tDeltaX = dx == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx);
			double tDeltaY = Math.abs(1.0 / dy);
			double tDeltaZ = dz == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);
			double tMaxX = dx == 0 ? Double.MAX_VALUE : (dx > 0 ? cx + 1 - ox : ox - cx) * tDeltaX;
			double tMaxY = (cy + 1 - oy) * tDeltaY;
			double tMaxZ = dz == 0 ? Double.MAX_VALUE : (dz > 0 ? cz + 1 - oz : oz - cz) * tDeltaZ;
			int[] rx = new int[SKY_REACH * 3 + 2];
			int[] ry = new int[SKY_REACH * 3 + 2];
			int[] rz = new int[SKY_REACH * 3 + 2];
			int n = 0;
			rx[n] = cx - base; ry[n] = cy - base; rz[n] = cz - base;
			int minX = rx[0], maxX = rx[0], minZ = rz[0], maxZ = rz[0];
			n++;
			for (int s = 0; s < SKY_REACH * 3; s++) {
				if (Math.min(tMaxX, Math.min(tMaxY, tMaxZ)) > SKY_REACH) {
					break;
				}
				if (tMaxX < tMaxY && tMaxX < tMaxZ) {
					cx += stepX; tMaxX += tDeltaX;
				} else if (tMaxY < tMaxZ) {
					cy++; tMaxY += tDeltaY;
				} else {
					cz += stepZ; tMaxZ += tDeltaZ;
				}
				int oxRel = cx - base, oyRel = cy - base, ozRel = cz - base;
				rx[n] = oxRel; ry[n] = oyRel; rz[n] = ozRel;
				if (oxRel < minX) minX = oxRel;
				if (oxRel > maxX) maxX = oxRel;
				if (ozRel < minZ) minZ = ozRel;
				if (ozRel > maxZ) maxZ = ozRel;
				n++;
			}
			SKY_OFF_X[i] = java.util.Arrays.copyOf(rx, n);
			SKY_OFF_Y[i] = java.util.Arrays.copyOf(ry, n);
			SKY_OFF_Z[i] = java.util.Arrays.copyOf(rz, n);
			SKY_MIN_X[i] = minX;
			SKY_MAX_X[i] = maxX;
			SKY_MIN_Z[i] = minZ;
			SKY_MAX_Z[i] = maxZ;
		}
	}
	private static final float[] AO_LEVELS = {0.6F, 0.74F, 0.87F, 1.0F};
	/** Faces that aren't up read darker, the way Minecraft shades its own block sides. */
	static final float SIDE = 0.82F;
	/** Outlines on the floor under water fade with the water in front: a third left after this many blocks of it. */
	private static final float OUTLINE_WATER_FADE = 6;
	/** How much nearer a neighbouring pixel has to be, in blocks, before an outline is drawn. */
	private static final float OUTLINE_DEPTH = 1.5F;
	private static final float CAVE_OUTLINE_DEPTH = 3;
	/**
	 * In the sky view, how strong the outline of a small drop is, and the camera depths between which
	 * it grows to full strength. A hillside's steps line up under one another, and at full strength
	 * their outlines, on top of the steps' own shadows, ran together into long black lines.
	 */
	private static final float SMALL_OUTLINE = 0.55F;
	private static final float SMALL_OUTLINE_DEPTH = 5;
	private static final float FULL_OUTLINE_DEPTH = 10;
	/** How far below the cut a cave slice looks. */
	public static final int CAVE_DEPTH = 48;
	/** Rock a cave slice sees through below the cut, down to about the player's floor: caves deeper in the rock aren't theirs to see. */
	static final int CAVE_ROCK = 10;
	/** A cave slice darkens with depth below the player's level, as water does: a third as bright this many blocks further down. */
	static final float CAVE_FADE = 12;
	/** Blocks below the cut that keep full brightness: about the player's own floor. */
	static final int CAVE_FADE_START = 6;
	/** A wall fades with the rock above it, a third as bright this many blocks down: a step stays lit, a pit's deep wall goes dark. */
	static final float CAVE_WALL_FADE = 4;
	private static final int CAVE_WALL_REACH = 16;
	private static final float[] WALL_FADE_LUT = new float[17];
	private static final float[] LID_GLOW_LUT = new float[16];

	static {
		for (int d = 0; d <= 16; d++) {
			WALL_FADE_LUT[d] = (float) Math.exp(-d / CAVE_WALL_FADE);
		}
		for (int bl = 0; bl < 16; bl++) {
			LID_GLOW_LUT[bl] = (float) Math.pow(bl / 15.0F, 1.5) * LID_GLOW;
		}
	}
	private static final int SHADOW_STEPS = 96;
	/** Longest shadow, in blocks along the sun direction. Bounds how far an edit can reach. */
	public static final double SHADOW_DISTANCE = 40;
	/**
	 * How far east, north and down from a block its shadow can land, for the lowest and highest
	 * sun a style can have.
	 */
	public static final int SHADOW_REACH_X = (int) Math.ceil(SHADOW_DISTANCE * Math.cos(Math.toRadians(dev.diorama.MapStyle.MIN_SUN_ELEVATION)) * -SUN_AZIMUTH_X) + 1;
	public static final int SHADOW_REACH_Z = (int) Math.ceil(SHADOW_DISTANCE * Math.cos(Math.toRadians(dev.diorama.MapStyle.MIN_SUN_ELEVATION)) * SUN_AZIMUTH_Z) + 1;
	public static final int SHADOW_REACH_Y = (int) Math.ceil(SHADOW_DISTANCE * Math.sin(Math.toRadians(dev.diorama.MapStyle.MAX_SUN_ELEVATION))) + 1;

	static final float[] SRGB_TO_LINEAR = new float[256];
	private static final int[] LINEAR_TO_SRGB = new int[4096];

	static {
		for (int i = 0; i < 256; i++) {
			double v = i / 255.0;
			SRGB_TO_LINEAR[i] = (float) (v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4));
		}
		for (int i = 0; i < 4096; i++) {
			double v = i / 4095.0;
			double s = v <= 0.0031308 ? v * 12.92 : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
			LINEAR_TO_SRGB[i] = (int) Math.round(Math.max(0, Math.min(1, s)) * 255);
		}
	}

	final TileKey key;
	final Looks looks;
	final VoxelReader reader;
	final boolean cave;
	/** The sky view of a dimension with a roof: it starts under the roof and skips rock. */
	final boolean roofless;
	/** Starts inside rock, which it skips, and isn't lit by the sun: caves, and under a roof. */
	final boolean lit;
	final int startY;
	/** A cave slice's own cut, which {@link #caveCut} raises over walkable ground; its fade and depth go by it. */
	final int base;
	/** Where a cave slice is cut column by column, or null where it's cut flat at {@link #startY}. */
	final @Nullable CaveCut caveCut;
	/** In a cave slice, how far down rays still in the rock go before they stop on the cut face. */
	final int rockLimit;
	/**
	 * A cave slice drawn in the depth look ({@link ChunkSource#depthCaves}): ground below the
	 * player's level fades to slate, only rock near the cut is seen through, and the cut rises over
	 * steps. Off, a cave slice sees through rock all the way down, as Xaero's cave mode does.
	 */
	final boolean depthLook;
	final int limitY;
	/** One above the tallest block a camera ray of this tile can meet; camera rays start here. */
	final int topY;
	/** The same for shadow and sky rays, which reach further north. */
	final int rayTop;
	/** Builds above an ordinary world's top, for rays that start up there; null when no ray does. */
	private final @Nullable TallChunks tall;
	/** How tall chunks the map has no data for are taken to be; null in cave slices and under a roof, where no ray goes through one. */
	private final @Nullable MissingChunks missing;
	/** Cave slice that may only show blocks the player has seen. */
	final boolean fogOfWar;
	/** What to record for the overlays, or null to record nothing. */
	private final @Nullable Overlays overlays;
	private final it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap slimeChunks = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
	private int slimeLastCx = Integer.MIN_VALUE;
	private int slimeLastCz = Integer.MIN_VALUE;
	private boolean slimeLast;
	private int spawnCacheX = Integer.MIN_VALUE;
	private int spawnCacheY;
	private int spawnCacheZ;
	private int spawnCacheId;
	private int spawnCacheBits;
	private final ChunkSource source;
	final MapStyle style;
	final Lighting lighting;
	/** Three long, or four in a surface pass, where crafts also want the sun's share (see {@link Lighting#surface}). */
	private float[] light = new float[3];
	private final float[] unlit = new float[3];
	// The camera angle when this bake started; a change mid-bake makes the result stale anyway.
	final double sin;
	final double cos;
	final double invSin;
	final double invCos;
	// Direction toward the sun for this style.
	final double sunX;
	final double sunY;
	final double sunZ;
	/**
	 * In a dimension with a roof, the sky view and cave slices alike: light falls in from above as
	 * if the rock over the first open space were lifted off, and the biome's fog thickens the lower
	 * the ground lies.
	 */
	final boolean lifted;
	/** Per column, the lowest y of the lifted rock; see {@link #lid}. */
	private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap lidAt = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
	private final int lidX0;
	private final int lidZ0;
	private final int lidW;
	private final int lidH;
	private int @Nullable [] lidGrid;
	private boolean lidGridInit;
	/** The fog colour per biome cell (quart), in sRGB. */
	private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap fogAt = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
	/** Sky visibility at block corners, 0..1, worked out once per bake (open-addressed table). */
	private long[] skyKeys;
	private float[] skyVals;
	private int skyMask;
	private int skySize;
	private int skyGrowAt;

	// Result of the last trace, in linear light.
	private float outR;
	private float outG;
	private float outB;
	/** Camera depth of the last hit relative to {@link #depthOrigin}; larger is farther. */
	private float outDepth;
	/** Blocks of water the last trace looked through to what it hit; 0 when it met none. */
	private float outWater;
	/**
	 * In the sky view, the block light (0..15) in front of the face the last trace hit, or the
	 * block's own if it's a lamp, which lights the map at night. Water over it adds none, as on the
	 * GPU, which has no room to keep the water's.
	 */
	private int outBlockLight;
	// The block the last trace stopped on, when it was solid, for the overlays.
	private boolean hitSolid;
	private boolean hitTop;
	private int hitId;
	private int hitX;
	private int hitY;
	private int hitZ;
	/**
	 * The z of the ground the last trace landed on: the water's top where there's water over it, as
	 * a player would stand; {@link Integer#MIN_VALUE} where it landed nowhere.
	 */
	private int groundZ = Integer.MIN_VALUE;
	/** Each pixel's {@link #groundZ}, for {@link #reference(TileKey, ChunkSource, Looks, int[])}; null when not asked for. */
	private int @Nullable [] groundOut;
	/** Where across the block the ray landed, 0..1: east-west, and north-south on a top face. */
	private double hitFx;
	private double hitFz;
	/**
	 * Camera depth of this tile's top-left ray start. Depths are kept relative to it so they stay
	 * small enough for float precision anywhere in the world.
	 */
	final double depthOrigin;

	/** Four samples per pixel even when the Quality setting asks for one: see {@link #reference}. */
	private boolean fourSamples;

	/**
	 * The saved tile's {@link TileSpots}, in the sky view only: where a ray meets a chunk the map
	 * has no data for above where its saved ray stood, the cell was open then and counts as open.
	 */
	private int @Nullable [] savedSpots;

	/** Finds where rays land without lighting them, for {@link #surface}. */
	private boolean surfaceOnly;
	// Where the last surface-only trace landed, NaN for nowhere, and whether on a top face.
	private float surfaceY;
	private boolean surfaceTop;
	/** What lit the last surface a cave trace landed on; see {@link TileSurface#caveLight}. */
	private int surfaceLight;
	private int surfaceShaded;
	/** In a surface pass, only where the ray lands is wanted, not how it's lit. */
	private boolean surfaceDepthOnly;

	// Per-face shading cache: in column-major order ~40-50 consecutive samples hit the same face.
	private int faceCacheX = Integer.MIN_VALUE;
	private int faceCacheY;
	private int faceCacheZ;
	private int faceCacheId;
	private boolean faceCacheTop;
	private float faceAlbedoR;
	private float faceAlbedoG;
	private float faceAlbedoB;
	private float faceAo00;
	private float faceAo10;
	private float faceAo01;
	private float faceAo11;
	private boolean faceSkyLoaded;
	private float faceSky00;
	private float faceSky10;
	private float faceSky01;
	private float faceSky11;
	private static final int FACE_SHADOW_MIXED = 0;
	private static final int FACE_SHADOW_ALL_LIT = 1;
	private static final int FACE_SHADOW_ALL_SHADOWED = 2;

	/** Multiplier replicating a 16-bit x-mask across z-rows [r0..r1] inside a 64-bit solidMask word. */
	private static final long[] Z_REPL = new long[16];

	static {
		for (int r0 = 0; r0 < 4; r0++) {
			for (int r1 = r0; r1 < 4; r1++) {
				long m = 0L;
				for (int r = r0; r <= r1; r++) {
					m |= 1L << (r << 4);
				}
				Z_REPL[(r0 << 2) | r1] = m;
			}
		}
	}

	private int faceBlockLight;
	private int faceSkyLight;
	private float faceWallFade;
	private int faceShadowState;
	private int faceShadowMinY;
	private int faceShadowMaxY;
	private boolean faceUniformSurface;
	private float faceUniR;
	private float faceUniG;
	private float faceUniB;
	private int faceUniBlockLight;

	// Per-water-block shading cache.
	private int waterCacheX = Integer.MIN_VALUE;
	private int waterCacheY;
	private int waterCacheZ;
	private int waterCacheId;
	private float waterAlbedoR;
	private float waterAlbedoG;
	private float waterAlbedoB;
	private boolean waterSkyLoaded;
	private float waterSky00;
	private float waterSky10;
	private float waterSky01;
	private float waterSky11;
	private float waterCaveLight;
	private int waterTopShadowState;
	private int waterTopShadowMinY;
	private int waterTopShadowMaxY;

	// Output of evalFaceShadow for MIXED faces: exact [minY, maxY) range where solid blocks exist in the cone.
	private int evalMinHitY;
	private int evalMaxHitY;

	// Per-sample (0..3) last-hit full-cube shadow blocker cache (avoids jitter thrashing).
	private final boolean[] shadowBlkValid = new boolean[4];
	private final int[] shadowBlkX = new int[4];
	private final int[] shadowBlkY = new int[4];
	private final int[] shadowBlkZ = new int[4];
	private final int[] shadowBlkMinCx = new int[4];
	private final int[] shadowBlkMaxCx = new int[4];
	private final int[] shadowBlkMinCz = new int[4];
	private final int[] shadowBlkMaxCz = new int[4];
	private int activeShadowSlot;
	private int @Nullable [] rowStartBuf;

	// Per-quart Nether fog cell cache (4 linear corners).
	private int fogCacheX0 = Integer.MIN_VALUE;
	private int fogCacheQy;
	private int fogCacheZ0;
	private float fogR00, fogG00, fogB00;
	private float fogR10, fogG10, fogB10;
	private float fogR01, fogG01, fogB01;
	private float fogR11, fogG11, fogB11;

	// Reusable 4-lane horizontal accumulators for bakePixels.
	private final float[] laneR = new float[4];
	private final float[] laneG = new float[4];
	private final float[] laneB = new float[4];
	private final float[] laneD = new float[4];
	private final float[] laneWd = new float[4];
	private final float[] laneUr = new float[4];
	private final float[] laneUg = new float[4];
	private final float[] laneUb = new float[4];
	private final int[] laneLightSum = new int[4];
	private final int[] laneKnown = new int[4];

	private TileBaker(TileKey key, ChunkSource source, Looks looks, boolean fogOfWar, @Nullable Overlays overlays) {
		this.key = key;
		this.overlays = overlays;
		this.looks = looks;
		this.reader = new VoxelReader(source, looks, true);
		this.cave = key.isCave();
		this.roofless = !this.cave && source.roof() != ChunkSource.NO_ROOF;
		this.lit = this.cave || this.roofless;
		this.source = source;
		this.fogOfWar = this.lit && fogOfWar;
		this.style = MapStyle.get();
		this.lighting = new Lighting(this.style);
		double elevation = Math.toRadians(this.style.sunElevation());
		this.sunX = Math.cos(elevation) * SUN_AZIMUTH_X;
		this.sunY = Math.sin(elevation);
		this.sunZ = Math.cos(elevation) * SUN_AZIMUTH_Z;
		this.sin = Projection.sin();
		this.cos = Projection.cos();
		this.invSin = 1 / this.sin;
		this.invCos = 1 / this.cos;
		this.topY = localTop(key, source, 0);
		this.rayTop = localTop(key, source, SKY_REACH);
		this.lifted = this.lit && source.roof() != ChunkSource.NO_ROOF;
		this.depthLook = this.cave && !this.lifted && source.depthCaves();
		this.base = this.cave ? Math.min(key.layer(), source.maxY()) : Integer.MIN_VALUE;
		this.limitY = this.cave ? Math.max(source.minY(), this.base - CAVE_DEPTH) : source.minY();
		// Rays start over the highest the cut can rise; above a column's own cut they pass as if cut away.
		CaveCut cut = this.depthLook && key.lod() == 0 ? new CaveCut(this.reader, this.base, (int) Math.floor(key.minU()) - 1,
			(int) Math.floor((key.minV() + this.limitY * this.cos) / this.sin) - 2, (int) Math.ceil(key.minU() + key.units()) + 1,
			(int) Math.ceil((key.minV() + key.units() + (this.base + CaveCut.LIFT) * this.cos) / this.sin) + 2) : null;
		this.caveCut = cut != null && cut.raises() ? cut : null;
		this.startY = this.cave ? Math.min(this.base + (this.caveCut != null ? CaveCut.LIFT : 0), source.maxY()) : this.roofless ? Math.min(source.roof(), source.maxY()) : this.topY;
		this.tall = this.lit ? null : TallChunks.around(key, source, this.startY);
		this.missing = this.lit ? null : new MissingChunks(source);
		double originZ = (key.minV() + this.startY * this.cos) / this.sin;
		this.depthOrigin = -(this.sin * this.startY + this.cos * originZ);
		this.rockLimit = this.depthLook ? this.base - CAVE_ROCK : Integer.MIN_VALUE;
		this.lidAt.defaultReturnValue(Integer.MIN_VALUE);
		this.fogAt.defaultReturnValue(-1);
		if (this.lifted) {
			int lx0 = (int) Math.floor(key.minU()) - SHADOW_REACH_X - SKY_REACH - 2;
			int lx1 = (int) Math.ceil(key.minU() + key.units()) + SKY_REACH + 2;
			int lz0 = (int) Math.floor(Projection.zAt(key.minV(), this.limitY)) - SKY_REACH - 4;
			int lz1 = (int) Math.ceil(Projection.zAt(key.minV() + key.units(), this.startY)) + SHADOW_REACH_Z + SKY_REACH + 4;
			int lw = lx1 - lx0 + 1;
			int lh = lz1 - lz0 + 1;
			if (lw > 0 && lh > 0 && (long) lw * lh <= 250_000L) {
				this.lidX0 = lx0;
				this.lidZ0 = lz0;
				this.lidW = lw;
				this.lidH = lh;
			} else {
				this.lidX0 = 0;
				this.lidZ0 = 0;
				this.lidW = 0;
				this.lidH = 0;
			}
		} else {
			this.lidX0 = 0;
			this.lidZ0 = 0;
			this.lidW = 0;
			this.lidH = 0;
		}
	}

	/** Where column (x, z) is cut: blocks at or above it are cut away. */
	int cutAt(int x, int z) {
		return this.caveCut == null ? this.startY : this.caveCut.at(x, z);
	}

	/**
	 * The lowest y of the rock lifted off this column: the solid blocks from the cut down to the
	 * first open space that isn't a {@link VoxelReader#pocket}. Light rays treat it as open.
	 */
	int lid(int x, int z) {
		if (this.lidW > 0) {
			int gx = x - this.lidX0;
			int gz = z - this.lidZ0;
			if (gx >= 0 && gx < this.lidW && gz >= 0 && gz < this.lidH) {
				int[] grid = this.lidGrid;
				if (!this.lidGridInit) {
					this.lidGridInit = true;
					this.lidGrid = grid = new int[this.lidW * this.lidH];
					java.util.Arrays.fill(grid, Integer.MIN_VALUE);
				}
				int idx = gz * this.lidW + gx;
				int lid = grid[idx];
				if (lid == Integer.MIN_VALUE) {
					lid = this.reader.lid(x, z, this.cutAt(x, z), this.limitY);
					grid[idx] = lid;
				}
				return lid;
			}
		}
		long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
		int lid = this.lidAt.get(key);
		if (lid == Integer.MIN_VALUE) {
			lid = this.reader.lid(x, z, this.cutAt(x, z), this.limitY);
			this.lidAt.put(key, lid);
		}
		return lid;
	}

	/**
	 * Whether a ray in block {@code (x, y, z)} of a chunk the map has no data for goes on through
	 * it; see {@link MissingChunks} and {@link TallChunks}.
	 */
	boolean passesMissing(int x, int y, int z) {
		return this.tall != null && y >= this.tall.missingTop
			|| this.missing != null && this.missing.passes(x, y, z) && !TileSpots.landedWhenSaved(this.key, this.savedSpots, x, y, z);
	}

	/** The height from which up {@link #passesMissing} is true all along column {@code x} of a missing chunk; above any where it takes asking block by block. */
	int openOverMissing(int x, int chunkZ) {
		return this.missing == null || this.savedSpots != null ? Integer.MAX_VALUE : this.missing.top(x, chunkZ);
	}

	float hazeR;
	float hazeG;
	float hazeB;

	/** Sets {@code haze*} to the Nether's fog colour at a point, linear, blended between biome cells so borders don't step. */
	private void hazeColor(double x, double y, double z) {
		this.fogBlend(x, y, z);
		// The soul sand valley's and basalt deltas' fogs are several times brighter than the
		// rest and wash those biomes out pale; each fog keeps its hue but no more than this light.
		float scale = HAZE_LIGHT * Math.min(1, HAZE_MAX_LUMINANCE / Math.max(1e-6F, luminance(this.hazeR, this.hazeG, this.hazeB)));
		this.hazeR *= scale;
		this.hazeG *= scale;
		this.hazeB *= scale;
	}

	/**
	 * Sets {@code haze*} to the biome fog colours around a point, blended, before {@link #hazeColor}
	 * limits their light: the GPU baker blends these from a face's corners and limits each pixel.
	 */
	void fogBlend(double x, double y, double z) {
		double qx = x / 4 - 0.5;
		double qz = z / 4 - 0.5;
		int x0 = (int) Math.floor(qx);
		int z0 = (int) Math.floor(qz);
		int qy = (int) Math.floor(y) >> 2;
		if (x0 != this.fogCacheX0 || qy != this.fogCacheQy || z0 != this.fogCacheZ0) {
			this.fogCacheX0 = x0;
			this.fogCacheQy = qy;
			this.fogCacheZ0 = z0;
			int c00 = this.fogCell(x0, qy, z0);
			int c10 = this.fogCell(x0 + 1, qy, z0);
			int c01 = this.fogCell(x0, qy, z0 + 1);
			int c11 = this.fogCell(x0 + 1, qy, z0 + 1);
			this.fogR00 = SRGB_TO_LINEAR[(c00 >> 16) & 0xFF];
			this.fogG00 = SRGB_TO_LINEAR[(c00 >> 8) & 0xFF];
			this.fogB00 = SRGB_TO_LINEAR[c00 & 0xFF];
			this.fogR10 = SRGB_TO_LINEAR[(c10 >> 16) & 0xFF];
			this.fogG10 = SRGB_TO_LINEAR[(c10 >> 8) & 0xFF];
			this.fogB10 = SRGB_TO_LINEAR[c10 & 0xFF];
			this.fogR01 = SRGB_TO_LINEAR[(c01 >> 16) & 0xFF];
			this.fogG01 = SRGB_TO_LINEAR[(c01 >> 8) & 0xFF];
			this.fogB01 = SRGB_TO_LINEAR[c01 & 0xFF];
			this.fogR11 = SRGB_TO_LINEAR[(c11 >> 16) & 0xFF];
			this.fogG11 = SRGB_TO_LINEAR[(c11 >> 8) & 0xFF];
			this.fogB11 = SRGB_TO_LINEAR[c11 & 0xFF];
		}
		double fx = qx - x0;
		double fz = qz - z0;
		double w00 = (1 - fx) * (1 - fz);
		double w10 = fx * (1 - fz);
		double w01 = (1 - fx) * fz;
		double w11 = fx * fz;
		this.hazeR = (float) (w00 * this.fogR00) + (float) (w10 * this.fogR10) + (float) (w01 * this.fogR01) + (float) (w11 * this.fogR11);
		this.hazeG = (float) (w00 * this.fogG00) + (float) (w10 * this.fogG10) + (float) (w01 * this.fogG01) + (float) (w11 * this.fogG11);
		this.hazeB = (float) (w00 * this.fogB00) + (float) (w10 * this.fogB10) + (float) (w01 * this.fogB01) + (float) (w11 * this.fogB11);
	}

	private int fogCell(int qx, int qy, int qz) {
		long key = ((long) (qx & 0x3FFFFFF) << 38) | ((long) (qz & 0x3FFFFFF) << 12) | ((qy + 2048) & 0xFFF);
		int color = this.fogAt.get(key);
		if (color < 0) {
			ChunkSnapshot snapshot = this.reader.snapshot(qx << 2, qz << 2);
			color = snapshot == null ? NETHER_WASTES_FOG : fogColor(snapshot.noiseBiome(qx, qy, qz));
			this.fogAt.put(key, color);
		}
		return color;
	}

	// The Nether biomes' fog colours in the game.
	private static final int NETHER_WASTES_FOG = 0x330808;

	private static int fogColor(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> biome) {
		if (biome.is(net.minecraft.world.level.biome.Biomes.CRIMSON_FOREST)) {
			return 0x330303;
		}
		if (biome.is(net.minecraft.world.level.biome.Biomes.WARPED_FOREST)) {
			return 0x1A051A;
		}
		if (biome.is(net.minecraft.world.level.biome.Biomes.SOUL_SAND_VALLEY)) {
			return 0x1B4745;
		}
		if (biome.is(net.minecraft.world.level.biome.Biomes.BASALT_DELTAS)) {
			return 0x685F70;
		}
		return NETHER_WASTES_FOG;
	}

	/** Whether whole tiles may be drawn by {@link ColumnBaker}. Only for checking that they come out the same either way. */
	public static boolean QUICK = true;

	/** A baker that only answers colour and occlusion questions, for {@link GpuMesher}. */
	static TileBaker forMeshing(TileKey key, ChunkSource source, Looks looks, boolean fogOfWar, int @Nullable [] savedSpots) {
		TileBaker baker = new TileBaker(key, source, looks, fogOfWar, null);
		baker.useSavedSpots(savedSpots);
		return baker;
	}

	private void useSavedSpots(int @Nullable [] spots) {
		this.savedSpots = this.lit || this.key.lod() != 0 ? null : spots;
	}

	/** Whether rays start over builds above an ordinary world's top, at heights of their own. */
	boolean tallBuilds() {
		return this.tall != null;
	}

	/** Whether every saved ray crossing block {@code (x, y, z)} passed through it; see {@link TileSpots#passedWhenSaved}. */
	boolean passedWhenSaved(int x, int y, int z) {
		return TileSpots.passedWhenSaved(this.key, this.savedSpots, x, y, z);
	}

	/**
	 * What each pixel of tile pixels (x0, y0) to (x0 + width, y0 + height) shows: where its camera
	 * ray lands and which way the face there points. On a surface tile, how much of the light there
	 * is the sun's: one ray per pixel, no lighting, for crafts. On a cave slice, the pixel as baked
	 * with its light taken out and what lit it, for lights. Water counts as ground at its surface.
	 * With {@code fogOfWar}, ground not seen yet has none, as the tile shows none. Any thread.
	 */
	public static TileSurface surface(TileKey key, int revision, ChunkSource source, Looks looks, boolean fogOfWar, int x0, int y0, int width, int height) {
		TileBaker baker = new TileBaker(key, source, looks, fogOfWar, null);
		int count = width * height;
		TileSurface surface = new TileSurface(revision, x0, y0, width, height, new float[count], new float[count], new boolean[count], new byte[count], new int[count], new int[count], new float[count]);
		java.util.Arrays.fill(surface.y(), Float.NaN);
		java.util.Arrays.fill(surface.near(), Float.NaN);
		// Not under a roof, where the light is lifted off the rock above.
		if (baker.startY <= baker.limitY || baker.lifted) {
			return surface;
		}
		if (!baker.cave) {
			baker.surfaceOnly = true;
			baker.light = new float[4];
			double unit = 1.0 / Projection.PIXELS_PER_UNIT;
			for (int py = 0; py < height; py++) {
				for (int px = 0; px < width; px++) {
					baker.surfaceY = Float.NaN;
					if (baker.trace(key.minU() + (x0 + px + 0.5) * unit, key.minV() + (y0 + py + 0.5) * unit, 0) && !Float.isNaN(baker.surfaceY)) {
						int i = py * width + px;
						surface.y()[i] = baker.surfaceY;
						surface.top()[i] = baker.surfaceTop;
						surface.sun()[i] = (byte) Math.round(Math.max(0, Math.min(1, baker.light[3])) * 255);
						surface.albedo()[i] = baker.surfaceShaded;
					}
					int i = py * width + px;
					float near = Float.NaN;
					baker.surfaceDepthOnly = true;
					for (int s = 0; s < SAMPLES.length; s++) {
						baker.surfaceY = Float.NaN;
						double v = key.minV() + (y0 + py + SAMPLES[s][1]) * unit;
						if (baker.trace(key.minU() + (x0 + px + SAMPLES[s][0]) * unit, v, s) && !Float.isNaN(baker.surfaceY)) {
							double z = (v + baker.surfaceY * baker.cos) / baker.sin;
							float depth = (float) -(baker.sin * baker.surfaceY + baker.cos * z);
							near = Float.isNaN(near) ? depth : Math.min(near, depth);
						}
					}
					baker.surfaceDepthOnly = false;
					surface.near()[i] = near;
				}
			}
			return surface;
		}
		int[] pixels = new int[count];
		float[] linear = new float[count * 4];
		baker.bakePixels(x0, y0, width, height, pixels, null, linear, null);
		double unitsPerPixel = 1.0 / Projection.PIXELS_PER_UNIT;
		baker.surfaceOnly = true;
		for (int py = 0; py < height; py++) {
			for (int px = 0; px < width; px++) {
				int i = py * width + px;
				baker.surfaceY = Float.NaN;
				baker.surfaceLight = 0;
				if (pixels[i] == 0) {
					continue;
				}
				// The middle of the pixel first; at an edge it can miss what the pixel's samples hit.
				double u = key.minU() + (x0 + px + 0.5) * unitsPerPixel;
				double v = key.minV() + (y0 + py + 0.5) * unitsPerPixel;
				boolean hit = baker.trace(u, v, 0) && !Float.isNaN(baker.surfaceY);
				for (int s = 0; s < SAMPLES.length && !hit; s++) {
					baker.surfaceY = Float.NaN;
					baker.surfaceLight = 0;
					hit = baker.trace(key.minU() + (x0 + px + SAMPLES[s][0]) * unitsPerPixel, key.minV() + (y0 + py + SAMPLES[s][1]) * unitsPerPixel, s) && !Float.isNaN(baker.surfaceY);
				}
				if (!hit) {
					continue;
				}
				surface.y()[i] = baker.surfaceY;
				surface.near()[i] = (float) -(baker.sin * baker.surfaceY + baker.cos * (v + baker.surfaceY * baker.cos) / baker.sin);
				surface.top()[i] = baker.surfaceTop;
				surface.light()[i] = baker.surfaceLight;
				surface.outline()[i] = linear[i * 4 + 3];
				// A light relights what the pixel shows, water and all: the baked pixel with the
				// light that lit it taken out.
				surface.albedo()[i] = pixels[i] & 0xFF000000 | srgb(linear[i * 4], linear[i * 4 + 1], linear[i * 4 + 2]);
			}
		}
		return surface;
	}

	/** Records a surface-only trace landing on a block, lit as a traced one would be. */
	private void landed(int id, int x, int by, int bz, double fx, double hitY, double hitZ, boolean top, boolean partial) {
		this.surfaceY = (float) hitY;
		if (this.surfaceDepthOnly) {
			return;
		}
		// Crafts' shadows cross a small block at its base, so a fence doesn't break their edge up by its rows of pixels.
		if (partial && !this.cave && this.smallFootprint(id)) {
			this.surfaceY = by;
		}
		this.shade(id, x, by, bz, fx, hitY, hitZ, top, partial, 0);
		this.surfaceShaded = this.cave ? 0 : this.withoutSun();
		this.surfaceTop = top;
	}

	/** Whether a shaped block leaves most of its cell open from above, as a fence does and a slab or stairs don't. */
	private boolean smallFootprint(int id) {
		float[] boxes = this.looks.shapes[this.looks.shape[id]];
		float area = 0;
		for (int i = 0; i < boxes.length; i += 6) {
			area += (boxes[i + 3] - boxes[i]) * (boxes[i + 5] - boxes[i + 2]);
		}
		return area < 0.5F;
	}

	/** A baker only for {@link #sunBlocked}. */
	public static TileBaker forSunChecks(ChunkSource source, Looks looks, int pu0, int pv0, int pu1, int pv1) {
		// Rays go as high as the tallest blocks around the tile with the most reach over these pixels.
		int size = Projection.TILE_PIXELS;
		TileKey tallest = null;
		int top = Integer.MIN_VALUE;
		for (int tv = Math.floorDiv(pv0, size); tv <= Math.floorDiv(pv1 - 1, size); tv++) {
			for (int tu = Math.floorDiv(pu0, size); tu <= Math.floorDiv(pu1 - 1, size); tu++) {
				TileKey key = new TileKey(TileKey.SURFACE, tu, tv, 0);
				int reach = localTop(key, source, SKY_REACH);
				if (reach > top) {
					top = reach;
					tallest = key;
				}
			}
		}
		return new TileBaker(tallest, source, looks, false, null);
	}

	/** Whether the world's blocks stand between world point (x, y, z) and the sun, as on the tiles. */
	public boolean sunBlocked(double x, double y, double z) {
		return this.inShadow(x + this.sunX * 0.06, y + this.sunY * 0.06, z + this.sunZ * 0.06, this.sunX, this.sunY, this.sunZ);
	}

	/** The last surface hit as an ABGR pixel without the sun's light: what a shadow falling on it leaves. */
	private int withoutSun() {
		float[] tint = this.style.sunTint();
		float direct = this.light[3] * luminance(this.light[0], this.light[1], this.light[2]) / Math.max(1e-6F, luminance(tint[0], tint[1], tint[2]));
		return abgr(this.albedoR * Math.max(0, this.light[0] - direct * tint[0]), this.albedoG * Math.max(0, this.light[1] - direct * tint[1]),
			this.albedoB * Math.max(0, this.light[2] - direct * tint[2]), 255);
	}

	/** Records a surface-only trace landing on water at height {@code y}. */
	private void landedOnWater(int waterId, int x, int by, int bz, double fx, double y, double z) {
		if (this.surfaceDepthOnly) {
			this.surfaceY = (float) y;
			return;
		}
		this.albedo(waterId, x, bz, true);
		this.surfaceShaded = 0;
		if (this.cave) {
			this.surfaceLight = this.waterLight(x, by, bz, y);
		} else {
			boolean shadowed = this.inShadow(x + fx, y + 1e-4, z, this.sunX, this.sunY, this.sunZ);
			this.lighting.surface(1, shadowed, 1, 1, 0, 1, y, this.light);
		}
		this.surfaceY = (float) y;
		this.surfaceTop = true;
	}

	/**
	 * What lights water block (x, by, bz), seen at height {@code y}, in a cave slice: the light
	 * above it, as {@link #mixWater} lights it; see {@link TileSurface#caveLight}.
	 */
	private int waterLight(int x, int by, int bz, double y) {
		float fade = this.depthLook ? this.caveFade(y) : 1 - Math.min(0.5F, (float) (this.startY - y) / 60.0F);
		return TileSurface.caveLight(this.reader.blockLight(x, by + 1, bz), this.reader.skyLight(x, by + 1, bz), 1, fade, 0) | TileSurface.WATER;
	}

	/** How much a cave slice dims something at height {@code y}: deeper below the player's level reads darker. */
	private float caveFade(double y) {
		return (float) Math.exp(Math.min(0, y - this.base + CAVE_FADE_START) / CAVE_FADE);
	}

	/** The solid blocks over block (x, y, z) below the cut, up to {@link #CAVE_WALL_REACH}: how far down its wall it is. */
	int wallDepth(int x, int y, int z) {
		int d = 0;
		while (d < CAVE_WALL_REACH && y + 1 + d < this.cutAt(x, z) && this.reader.solid(x, y + 1 + d, z) > 0) {
			d++;
		}
		return d;
	}

	private static int srgb(float r, float g, float b) {
		return LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (r * 4095)))] << 16
			| LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (g * 4095)))] << 8
			| LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (b * 4095)))];
	}

	/**
	 * The height below which a missing chunk south of a sky-view ray aborts that ray for {@code key},
	 * matching {@link TileBaker} and {@link TallChunks}.
	 */
	public static int missingTop(TileKey key, ChunkSource source) {
		int top = Math.min(source.maxY(), source.topY());
		if (top <= source.minY()) {
			return source.minY();
		}
		return localTop(key, source, 0, Math.min(top, TallChunks.ORDINARY_TOP));
	}

	/**
	 * One above the tallest block any ray or shadow ray of this tile can touch. Starting rays here
	 * instead of at the tallest block in the whole dimension skips a lot of empty sky.
	 */
	static int localTop(TileKey key, ChunkSource source, int moreNorth) {
		return localTop(key, source, moreNorth, Math.min(source.maxY(), source.topY()));
	}

	/** The same, for only what stands below {@code ceiling}, which it never goes above. */
	static int localTop(TileKey key, ChunkSource source, int moreNorth, int ceiling) {
		double minU = key.minU();
		double minV = key.minV();
		int x0 = Math.floorDiv((int) Math.floor(minU) - 1, 16);
		int x1 = Math.floorDiv((int) Math.ceil(minU + Projection.TILE_UNITS) + SHADOW_REACH_X + 1, 16);
		int z0 = Math.floorDiv((int) Math.floor(Projection.zAt(minV, source.minY())) - 1 - moreNorth, 16);
		int z1 = Math.floorDiv((int) Math.ceil(Projection.zAt(minV + Projection.TILE_UNITS, ceiling)) + SHADOW_REACH_Z + 1, 16);
		int top = Integer.MIN_VALUE;
		for (int cx = x0 - 2; cx <= x1; cx++) {
			for (int cz = z0; cz <= z1 + 1; cz++) {
				top = Math.max(top, source.topBelow(cx, cz, ceiling));
			}
		}
		return top == Integer.MIN_VALUE ? ceiling : Math.min(ceiling, top);
	}

	/** Whether bakes take one sample per pixel instead of four. Set from the Quality setting. */
	public static boolean fast() {
		return fast;
	}

	public static void setFast(boolean value) {
		fast = value;
	}

	/**
	 * Bakes the whole tile, or only the {@link TileImage#BLOCK}-pixel blocks set in {@code blocks}.
	 * {@code fogOfWar} is the cave mode when the bake was scheduled, so it matches its generation.
	 */
	public static TileImage bake(TileKey key, ChunkSource source, Looks looks, @Nullable BitSet blocks, boolean fogOfWar) {
		return bake(key, source, looks, blocks, fogOfWar, null);
	}

	/**
	 * Same, merging in {@code saved}, the tile as last saved to disk: wherever this bake has no
	 * data for a pixel, the saved pixel stays. That shows places whose chunks aren't loaded, and
	 * keeps a bake at the edge of loaded chunks from erasing what was saved.
	 */
	public static TileImage bake(TileKey key, ChunkSource source, Looks looks, @Nullable BitSet blocks, boolean fogOfWar, int @Nullable [] saved) {
		return bake(key, source, looks, blocks, fogOfWar, saved, null, null, null);
	}

	/** Same, also recording the {@link Overlays} bits of every pixel when {@code overlays} isn't null. */
	public static TileImage bake(
		TileKey key, ChunkSource source, Looks looks, @Nullable BitSet blocks, boolean fogOfWar, int @Nullable [] saved, @Nullable Overlays overlays
	) {
		return bake(key, source, looks, blocks, fogOfWar, saved, null, null, overlays);
	}

	/**
	 * Same, also recording the {@link Overlays} bits of every pixel when {@code overlays} isn't null.
	 * {@code savedLight} is the saved tile's {@link BlockLight}, kept with the saved pixels it goes with,
	 * and {@code savedSpots} its {@link TileSpots}: rays reaching chunks the map has no data for pass
	 * through them above where the saved rays stood (see {@link TileSpots#passedWhenSaved}).
	 */
	public static TileImage bake(
		TileKey key, ChunkSource source, Looks looks, @Nullable BitSet blocks, boolean fogOfWar, int @Nullable [] saved, byte @Nullable [] savedLight,
		int @Nullable [] savedSpots,
		@Nullable Overlays overlays
	) {
		return bake(key, source, looks, blocks, fogOfWar, saved, savedLight, savedSpots, overlays, null);
	}

	/**
	 * The {@link TileImage#BLOCK}-pixel blocks set in {@code blocks} of a sky view tile, for the
	 * ground behind floating land ({@link TileKey#UNDER}): drawn through a {@link LiftedSource} and
	 * merged with nothing saved. {@code ground} gets the z of the ground each of those pixels shows,
	 * as {@link #reference(TileKey, ChunkSource, Looks, int[])} gives it for a whole tile.
	 */
	public static TileImage bakeLifted(TileKey key, ChunkSource source, Looks looks, BitSet blocks, int[] ground) {
		java.util.Arrays.fill(ground, Integer.MIN_VALUE);
		return bake(key, source, looks, blocks, false, null, null, null, null, ground);
	}

	private static TileImage bake(
		TileKey key, ChunkSource source, Looks looks, @Nullable BitSet blocks, boolean fogOfWar, int @Nullable [] saved, byte @Nullable [] savedLight,
		int @Nullable [] savedSpots,
		@Nullable Overlays overlays, int @Nullable [] ground
	) {
		TileBaker baker = new TileBaker(key, source, looks, fogOfWar, overlays);
		baker.groundOut = ground;
		baker.useSavedSpots(savedSpots);
		int size = Projection.TILE_PIXELS;
		if (blocks == null) {
			int[] pixels = new int[size * size];
			byte[] info = overlays == null ? null : new byte[size * size];
			byte[] pixelLight = baker.lit ? null : new byte[size * size];
			baker.bakePixels(0, 0, size, size, pixels, info, null, pixelLight);
			byte[] blockLight = pixelLight == null ? null : BlockLight.shrink(pixelLight, pixels, saved, savedLight, 0, 0, size);
			merge(pixels, saved, 0, 0, size);
			return TileImage.full(key, Mipmaps.build(pixels, size), coverage(pixels, size, size), info).withBlockLight(blockLight);
		}
		int perRow = size / TileImage.BLOCK;
		List<TileImage.Patch> patches = new ArrayList<>();
		for (int i = blocks.nextSetBit(0); i >= 0; i = blocks.nextSetBit(i + 1)) {
			int bx = i % perRow;
			int by = i / perRow;
			int[] pixels = new int[TileImage.BLOCK * TileImage.BLOCK];
			byte[] info = overlays == null ? null : new byte[TileImage.BLOCK * TileImage.BLOCK];
			byte[] pixelLight = baker.lit ? null : new byte[TileImage.BLOCK * TileImage.BLOCK];
			baker.bakePixels(bx * TileImage.BLOCK, by * TileImage.BLOCK, TileImage.BLOCK, TileImage.BLOCK, pixels, info, null, pixelLight);
			byte[] blockLight = pixelLight == null ? null
				: BlockLight.shrink(pixelLight, pixels, saved, savedLight, bx * TileImage.BLOCK, by * TileImage.BLOCK, TileImage.BLOCK);
			merge(pixels, saved, bx * TileImage.BLOCK, by * TileImage.BLOCK, TileImage.BLOCK);
			patches.add(new TileImage.Patch(bx, by, Mipmaps.build(pixels, TileImage.BLOCK), coverage(pixels, TileImage.BLOCK, TileImage.BLOCK), info, blockLight));
		}
		if (VoxelReader.DEBUG && !baker.reader.missing.isEmpty()) {
			StringBuilder sb = new StringBuilder();
			for (long m : baker.reader.missing) {
				int cx = (int) (m >> 32);
				int cz = (int) m;
				sb.append(' ').append(cx).append(',').append(cz).append(source.chunk(cx, cz) == null ? "(still missing)" : "(present now)");
			}
			dev.diorama.Diorama.LOGGER.info("Partial bake of {} ({} blocks) hit unknown chunks:{}", key, blocks.cardinality(), sb);
		}
		return TileImage.partial(key, patches);
	}

	/**
	 * The whole tile traced the way the GPU bakes it, four samples per pixel whatever the Quality
	 * setting, and not merged with anything saved: what a GPU bake of it should look like.
	 * {@code info} gets the overlay bits when {@code overlays} asks for them.
	 */
	public static int[] reference(TileKey key, ChunkSource source, Looks looks, boolean fogOfWar, @Nullable Overlays overlays, byte @Nullable [] info) {
		TileBaker baker = new TileBaker(key, source, looks, fogOfWar, overlays);
		baker.fourSamples = true;
		int size = Projection.TILE_PIXELS;
		int[] pixels = new int[size * size];
		baker.bakePixels(0, 0, size, size, pixels, info, null, null);
		return pixels;
	}

	/**
	 * A sky view tile as {@link #reference(TileKey, ChunkSource, Looks, boolean, Overlays, byte[])}
	 * traces it, without fog of war or overlays, and in {@code ground} the z (turned space) of the
	 * ground each pixel shows, {@link Integer#MIN_VALUE} where it shows none: which chunk the pixel
	 * is of, for a map that keeps no blocks to work it out later, as the web map's land claims.
	 */
	public static int[] reference(TileKey key, ChunkSource source, Looks looks, int[] ground) {
		TileBaker baker = new TileBaker(key, source, looks, false, null);
		baker.fourSamples = true;
		java.util.Arrays.fill(ground, Integer.MIN_VALUE);
		baker.groundOut = ground;
		int size = Projection.TILE_PIXELS;
		int[] pixels = new int[size * size];
		baker.bakePixels(0, 0, size, size, pixels, null, null, null);
		return pixels;
	}

	/** A tile drawn on the GPU, merged with what was saved the same way a traced bake is. */
	public static TileImage gpuImage(
		TileKey key, int[] pixels, int @Nullable [] saved, byte @Nullable [] info, byte @Nullable [] pixelLight, byte @Nullable [] savedLight
	) {
		int size = Projection.TILE_PIXELS;
		byte[] blockLight = pixelLight == null ? null : BlockLight.shrink(pixelLight, pixels, saved, savedLight, 0, 0, size);
		merge(pixels, saved, 0, 0, size);
		return TileImage.full(key, Mipmaps.build(pixels, size), coverage(pixels, size, size), info).withBlockLight(blockLight);
	}

	/** A full tile image from level-0 pixels: mips and fog coverage. */
	public static TileImage image(TileKey key, int[] pixels) {
		int size = Projection.TILE_PIXELS;
		return TileImage.full(key, Mipmaps.build(pixels, size), coverage(pixels, size, size));
	}

	/** Keeps the saved pixel wherever the fresh one is less known; square areas only. */
	private static void merge(int[] pixels, int @Nullable [] saved, int px0, int py0, int edge) {
		if (saved == null) {
			return;
		}
		int size = Projection.TILE_PIXELS;
		for (int y = 0; y < edge; y++) {
			for (int x = 0; x < edge; x++) {
				int i = y * edge + x;
				int old = saved[(py0 + y) * size + px0 + x];
				if ((old >>> 24) > (pixels[i] >>> 24)) {
					pixels[i] = old;
				}
			}
		}
	}

	/**
	 * Traces pixels into {@code out}, and when {@code linear} isn't null, four floats per pixel
	 * into it: the pixel's colour in linear light with each sample's own cave light taken out
	 * (all but a side's darkening), then how strongly an outline darkens it, 0 for none.
	 */
	private void bakePixels(int px0, int py0, int width, int height, int[] out, byte @Nullable [] info, float @Nullable [] linear, byte @Nullable [] blockLight) {
		if (this.startY <= this.limitY) {
			return;
		}
		// Outlines compare each pixel with its neighbours, so bake a one-pixel border around the area.
		int border = this.style.outline() > 0 ? 1 : 0;
		float edge = outlineDepth(this.depthLook);
		int w = width + 2 * border;
		int h = height + 2 * border;
		int[] pixels = border == 0 ? out : new int[w * h];
		float[] depth = border == 0 ? null : new float[w * h];
		float[] water = border == 0 ? null : new float[w * h];
		double minU = this.key.minU();
		double minV = this.key.minV();
		double unitsPerPixel = 1.0 / Projection.PIXELS_PER_UNIT;
		double[][] samples = fast && !this.fourSamples ? FAST_SAMPLES : SAMPLES;
		// The one place that chooses between the two ways to draw: the quicker where it can, to the same pixels.
		ColumnBaker quick = QUICK && width == Projection.TILE_PIXELS && height == width && info == null && linear == null ? ColumnBaker.of(this, samples == SAMPLES) : null;
		if (quick != null) {
			quick.trace(pixels, depth, water, blockLight, this.groundOut);
			this.outline(pixels, depth, water, width, height, edge, out, null);
			return;
		}
		int sampleCount = samples.length;
		int minUInt = (int) Math.floor(minU);
		int gxStart = px0 - border;
		int bxMin = Math.floorDiv(gxStart, Projection.PIXELS_PER_UNIT);
		int bxMax = Math.floorDiv(gxStart + w - 1, Projection.PIXELS_PER_UNIT);
		float[] laneR = this.laneR;
		float[] laneG = this.laneG;
		float[] laneB = this.laneB;
		float[] laneD = this.laneD;
		float[] laneWd = this.laneWd;
		float[] laneUr = this.laneUr;
		float[] laneUg = this.laneUg;
		float[] laneUb = this.laneUb;
		int[] laneLightSum = this.laneLightSum;
		int[] laneKnown = this.laneKnown;

		int[] rowStartY = null;
		boolean useRowStart = !this.lit && this.tall == null;
		if (useRowStart) {
			if (this.rowStartBuf == null || this.rowStartBuf.length < h) {
				this.rowStartBuf = new int[h];
			}
			rowStartY = this.rowStartBuf;
		}
		double vBase = minV + (py0 - border) * unitsPerPixel;
		int czMin = useRowStart ? ((int) Math.floor(Projection.zAt(vBase, this.limitY)) - 1) >> 4 : 0;
		int czMax = useRowStart ? ((int) Math.ceil(Projection.zAt(vBase + h * unitsPerPixel, this.startY)) + 1) >> 4 : -1;

		// Column-major traversal (block column outer, pixel row inner) maximizes L1/L2 locality and
		// face-shading cache hits, while sharing 1 primary 2D DDA across all 4 horizontal pixels in
		// the same block column whenever no partial block shape is met.
		for (int bx = bxMin; bx <= bxMax; bx++) {
			int xStart = Math.max(0, bx * Projection.PIXELS_PER_UNIT - gxStart);
			int xEnd = Math.min(w, (bx + 1) * Projection.PIXELS_PER_UNIT - gxStart);
			int lanes = xEnd - xStart;
			int worldX = minUInt + bx;
			int gx0 = gxStart + xStart;
			if (useRowStart) {
				this.computeColumnRowStarts(worldX, vBase, h, czMin, czMax, rowStartY);
			}
			for (int y = 0; y < h; y++) {
				for (int l = 0; l < lanes; l++) {
					laneR[l] = 0;
					laneG[l] = 0;
					laneB[l] = 0;
					laneD[l] = 0;
					laneWd[l] = 0;
					laneUr[l] = 0;
					laneUg[l] = 0;
					laneUb[l] = 0;
					laneLightSum[l] = 0;
					laneKnown[l] = 0;
				}
				int gy = py0 + y - border;
				int rayTopY = useRowStart ? rowStartY[y] : this.startY;
				for (int s = 0; s < sampleCount; s++) {
					double v = minV + (gy + samples[s][1]) * unitsPerPixel;
					this.traceLanes(worldX, rayTopY, minU, gx0, lanes, samples[s][0], v, s, xStart, y, border, width, height, px0, py0, info, linear);
				}
				int rowBase = y * w + xStart;
				int iy = y - border;
				boolean rowIn = iy >= 0 && iy < height;
				for (int l = 0; l < lanes; l++) {
					int known = laneKnown[l];
					if (known > 0) {
						float invKnown = 1.0F / known;
						pixels[rowBase + l] = this.abgr(laneR[l] / known, laneG[l] / known, laneB[l] / known, known * 255 / sampleCount);
						if (rowIn) {
							int ix = xStart + l - border;
							if (ix >= 0 && ix < width) {
								if (blockLight != null) {
									blockLight[iy * width + ix] = (byte) BlockLight.encode(laneLightSum[l], known);
								}
								if (linear != null) {
									int i = (iy * width + ix) * 4;
									linear[i] = laneUr[l] * invKnown;
									linear[i + 1] = laneUg[l] * invKnown;
									linear[i + 2] = laneUb[l] * invKnown;
								}
							}
						}
					}
					if (depth != null) {
						depth[rowBase + l] = known > 0 ? laneD[l] / known : Float.NaN;
						water[rowBase + l] = known > 0 ? laneWd[l] / known : 0;
					}
				}
			}
		}
		if (border > 0) {
			this.outline(pixels, depth, water, width, height, edge, out, linear);
		}
	}

	/**
	 * Copies pixels traced with a border of one into {@code out}, darkening those just behind the
	 * edge of something nearer; {@code linear} gets how strongly, unless it's null.
	 */
	private void outline(int[] pixels, float[] depth, float[] water, int width, int height, float edge, int[] out, float @Nullable [] linear) {
		int w = width + 2;
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				int i = (y + 1) * w + x + 1;
				int pixel = pixels[i];
				float here = depth[i];
				float strength = pixel == 0 ? 0 : Math.max(
					Math.max(this.outlineStrength(depth[i - 1], here, edge), this.outlineStrength(depth[i + 1], here, edge)),
					Math.max(this.outlineStrength(depth[i - w], here, edge), this.outlineStrength(depth[i + w], here, edge)));
				if (strength > 0) {
					// The seafloor's outlines show through shallow water and fade out deeper down.
					float wi = water[i];
					float outline = wi == 0 ? 1.0F : (float) Math.exp(-wi / OUTLINE_WATER_FADE);
					outline *= strength;
					pixel = darken(pixel, 1 - this.style.outline() * outline);
					if (linear != null) {
						linear[(y * width + x) * 4 + 3] = outline;
					}
				}
				out[y * width + x] = pixel;
			}
		}
	}

	/**
	 * Computes an exact conservative starting height {@code rowStartY[y] <= startY} for each pixel
	 * row of block column {@code worldX} from the chunks' {@code stripOpenFrom} tops, skipping
	 * empty sky chunks before the primary DDA even begins.
	 */
	private void computeColumnRowStarts(int worldX, double vBase, int h, int czMin, int czMax, int[] rowStartY) {
		int limit = this.limitY;
		int maxStart = this.startY;
		java.util.Arrays.fill(rowStartY, 0, h, limit);
		double sin = this.sin;
		double cos = this.cos;
		double invCos = this.invCos;
		int chunkX = worldX >> 4;
		int lx = worldX & 15;
		VoxelReader reader = this.reader;
		for (int cz = czMax; cz >= czMin; cz--) {
			VoxelReader.Decoded ch = reader.rayChunk(chunkX, cz);
			int cTop = ch == null ? maxStart : Math.min(maxStart, reader.stripOpenFrom(ch)[lx]);
			if (cTop <= limit) {
				continue;
			}
			int z0 = cz << 4;
			int z1 = z0 + 16;
			double vLo = z0 * sin - cTop * cos;
			double vHi = z1 * sin - limit * cos;
			int r0 = Math.max(0, (int) Math.floor((vLo - vBase) * Projection.PIXELS_PER_UNIT) - 1);
			int r1 = Math.min(h - 1, (int) Math.ceil((vHi - vBase) * Projection.PIXELS_PER_UNIT));
			double z1Sin = z1 * sin;
			for (int r = r0; r <= r1; r++) {
				int cur = rowStartY[r];
				if (cur >= cTop) {
					continue;
				}
				double vr = vBase + r * (1.0 / Projection.PIXELS_PER_UNIT);
				int yIn = (int) Math.ceil((z1Sin - vr) * invCos) + 1;
				int need = Math.min(cTop, yIn);
				if (need > cur) {
					rowStartY[r] = need;
				}
			}
		}
	}

	/** Accumulates the result of one lane trace into {@code lane*[l]} and records s==0 outputs. */
	private void recordLane(
		int l, int s, int x, int y, int border, int width, int height, int px0, int py0, byte @Nullable [] info, float @Nullable [] linear
	) {
		if (linear != null) {
			float[] lit = this.unlit;
			float fog = 0;
			if (this.surfaceLight == -1) {
				lit[0] = 1;
				lit[1] = 1;
				lit[2] = 1;
			} else {
				TileSurface.caveLightOf(this.surfaceLight, this.surfaceLight & 15, lit);
				fog = TileSurface.fog(this.surfaceLight);
			}
			this.laneUr[l] += (this.outR - Lighting.CAVE_FOG[0] * fog) / Math.max(1e-3F, lit[0]);
			this.laneUg[l] += (this.outG - Lighting.CAVE_FOG[1] * fog) / Math.max(1e-3F, lit[1]);
			this.laneUb[l] += (this.outB - Lighting.CAVE_FOG[2] * fog) / Math.max(1e-3F, lit[2]);
		}
		if (s == 0) {
			if (this.groundOut != null) {
				int ix = x - border;
				int iy = y - border;
				if (ix >= 0 && iy >= 0 && ix < width && iy < height) {
					this.groundOut[(py0 + iy) * Projection.TILE_PIXELS + px0 + ix] = this.groundZ;
				}
			}
			if (info != null && this.hitSolid) {
				int ix = x - border;
				int iy = y - border;
				if (ix >= 0 && iy >= 0 && ix < width && iy < height) {
					info[iy * width + ix] = (byte) this.overlayBits();
				}
			}
		}
		this.laneR[l] += this.outR;
		this.laneG[l] += this.outG;
		this.laneB[l] += this.outB;
		this.laneD[l] += this.outDepth;
		this.laneWd[l] += this.outWater;
		this.laneLightSum[l] += this.outBlockLight;
		this.laneKnown[l]++;
	}

	/**
	 * Traces 1..4 horizontal pixels sharing the same block column {@code x} and map row {@code v}
	 * with a single primary 2D DDA, only forking per lane when a block with {@code shape != 0} is met.
	 */
	private void traceLanes(
		int x, int rayTopY, double minU, int gx0, int lanes, double sampleX, double v, int sample,
		int xStart, int y, int border, int width, int height, int px0, int py0, byte @Nullable [] info, float @Nullable [] linear
	) {
		final double sin = this.sin;
		final double cos = this.cos;
		final int top = this.tall == null ? rayTopY : this.tall.rayStart(x, v, sin, cos);
		final double y0 = top;
		final double z0 = (v + y0 * cos) / sin;

		int by = top - 1;
		int bz = (int) Math.floor(z0);
		double tMaxY = (y0 - by) * this.invSin;
		double tMaxZ = (z0 - bz) * this.invCos;
		final double tDeltaY = this.invSin;
		final double tDeltaZ = this.invCos;
		double t = 0;
		boolean enteredTop = true;

		boolean skippingRock = this.lit;
		float overR = 0;
		float overG = 0;
		float overB = 0;
		float through = 1;
		int waterId = -1;
		double waterT = 0;
		int waterBy = 0;
		int waterBz = 0;
		final double unitsPerPixel = 1.0 / Projection.PIXELS_PER_UNIT;
		final VoxelReader reader = this.reader;
		final byte[] kinds = this.looks.kind;
		final int[] shapeTable = this.looks.shape;
		final boolean hasCaveCut = this.caveCut != null;
		final int chunkX = x >> 4;
		final int lx = x & 15;
		final int worldMinY = reader.minY();
		final int worldMaxY = this.source.maxY();

		int chunkZ = Integer.MIN_VALUE;
		VoxelReader.Decoded chunk = null;
		int stripTop = Integer.MAX_VALUE;
		int secY = Integer.MIN_VALUE;
		int[] secIds = null;
		int secSingle = -1;

		while (by >= this.limitY && !(skippingRock && by < this.rockLimit)) {
			boolean cutAway = hasCaveCut && by >= this.caveCut.at(x, bz);
			skippingRock |= cutAway;
			if (skippingRock) {
				int solid = cutAway ? 1 : reader.solid(x, by, bz);
				if (solid == VoxelReader.UNKNOWN) {
					return;
				}
				if (solid > 0 || this.lifted && by + 1 < this.startY && reader.pocket(x, by, bz)) {
					if (tMaxY < tMaxZ) {
						by--;
						t = tMaxY;
						tMaxY += tDeltaY;
						enteredTop = true;
					} else {
						bz--;
						t = tMaxZ;
						tMaxZ += tDeltaZ;
						enteredTop = false;
					}
					continue;
				}
				skippingRock = false;
			}

			int id;
			if (by < worldMinY || by >= worldMaxY) {
				if (!hasCaveCut && by >= worldMaxY) {
					int targetY = Math.max(worldMaxY, this.limitY) - 1;
					int remY = by - targetY;
					double tExitY = tMaxY + (remY - 1) * tDeltaY;
					int kz = 0;
					if (tMaxZ <= tExitY) {
						kz = (int) ((tExitY - tMaxZ) / tDeltaZ) + 1;
						while (kz > 0 && tMaxZ + (kz - 1) * tDeltaZ > tExitY) kz--;
						while (tMaxZ + kz * tDeltaZ <= tExitY) kz++;
					}
					by = targetY;
					t = tExitY;
					tMaxY += remY * tDeltaY;
					bz -= kz;
					tMaxZ += kz * tDeltaZ;
					enteredTop = true;
					continue;
				}
				id = VoxelReader.AIR_ID;
			} else {
				int ncz = bz >> 4;
				if (ncz != chunkZ) {
					chunkZ = ncz;
					chunk = reader.rayChunk(chunkX, chunkZ);
					stripTop = Integer.MAX_VALUE;
					secY = Integer.MIN_VALUE;
				}
				if (chunk == null) {
					if (!this.passesMissing(x, by, bz) && !TileSpots.passedWhenSaved(this.key, this.savedSpots, x, by, bz)) {
						return;
					}
					id = VoxelReader.AIR_ID;
				} else {
					if (!hasCaveCut) {
						if (stripTop == Integer.MAX_VALUE) {
							stripTop = reader.stripOpenFrom(chunk)[lx];
						}
						if (by >= stripTop) {
							int targetY = Math.max(stripTop, this.limitY) - 1;
							int remY = by - targetY;
							int remZ = bz - (chunkZ << 4) + 1;
							double tExitY = tMaxY + (remY - 1) * tDeltaY;
							double tExitZ = tMaxZ + (remZ - 1) * tDeltaZ;
							if (tExitY < tExitZ) {
								int kz = 0;
								if (tMaxZ <= tExitY) {
									kz = (int) ((tExitY - tMaxZ) / tDeltaZ) + 1;
									while (kz > 0 && tMaxZ + (kz - 1) * tDeltaZ > tExitY) kz--;
									while (tMaxZ + kz * tDeltaZ <= tExitY) kz++;
								}
								by = targetY;
								t = tExitY;
								tMaxY += remY * tDeltaY;
								bz -= kz;
								tMaxZ += kz * tDeltaZ;
								enteredTop = true;
							} else {
								int ky = 0;
								if (tMaxY < tExitZ) {
									ky = (int) ((tExitZ - tMaxY) / tDeltaY) + 1;
									while (ky > 0 && tMaxY + (ky - 1) * tDeltaY >= tExitZ) ky--;
									while (tMaxY + ky * tDeltaY < tExitZ) ky++;
								}
								bz -= remZ;
								t = tExitZ;
								tMaxZ += remZ * tDeltaZ;
								by -= ky;
								tMaxY += ky * tDeltaY;
								enteredTop = false;
							}
							continue;
						}
					}
					int nsy = by >> 4;
					if (nsy != secY) {
						secY = nsy;
						secIds = reader.sectionIdsOrSingle(chunk, nsy - chunk.minSectionY);
						secSingle = reader.lastSingleId;
					}
					if (secIds == null) {
						if (!hasCaveCut && kinds[secSingle] == BlockLooks.AIR) {
							int targetY = Math.max(secY << 4, this.limitY) - 1;
							int remY = by - targetY;
							int remZ = bz - (chunkZ << 4) + 1;
							double tExitY = tMaxY + (remY - 1) * tDeltaY;
							double tExitZ = tMaxZ + (remZ - 1) * tDeltaZ;
							if (tExitY < tExitZ) {
								int kz = 0;
								if (tMaxZ <= tExitY) {
									kz = (int) ((tExitY - tMaxZ) / tDeltaZ) + 1;
									while (kz > 0 && tMaxZ + (kz - 1) * tDeltaZ > tExitY) kz--;
									while (tMaxZ + kz * tDeltaZ <= tExitY) kz++;
								}
								by = targetY;
								t = tExitY;
								tMaxY += remY * tDeltaY;
								bz -= kz;
								tMaxZ += kz * tDeltaZ;
								enteredTop = true;
							} else {
								int ky = 0;
								if (tMaxY < tExitZ) {
									ky = (int) ((tExitZ - tMaxY) / tDeltaY) + 1;
									while (ky > 0 && tMaxY + (ky - 1) * tDeltaY >= tExitZ) ky--;
									while (tMaxY + ky * tDeltaY < tExitZ) ky++;
								}
								bz -= remZ;
								t = tExitZ;
								tMaxZ += remZ * tDeltaZ;
								by -= ky;
								tMaxY += ky * tDeltaY;
								enteredTop = false;
							}
							continue;
						}
						id = secSingle;
					} else {
						// Tight section-local scan skipping air (and already-entered water) without leaving the section.
						id = secIds[((by & 15) << 8) | ((bz & 15) << 4) | lx];
						byte scanKind = kinds[id];
						if (!hasCaveCut && (scanKind == BlockLooks.AIR || (waterId >= 0 && scanKind == BlockLooks.WATER))) {
							int secMinY = Math.max(secY << 4, this.limitY);
							int chunkMinZ = chunkZ << 4;
							do {
								if (tMaxY < tMaxZ) {
									by--;
									t = tMaxY;
									tMaxY += tDeltaY;
									enteredTop = true;
									if (by < secMinY) break;
								} else {
									bz--;
									t = tMaxZ;
									tMaxZ += tDeltaZ;
									enteredTop = false;
									if (bz < chunkMinZ) break;
								}
								id = secIds[((by & 15) << 8) | ((bz & 15) << 4) | lx];
								scanKind = kinds[id];
							} while (scanKind == BlockLooks.AIR || (waterId >= 0 && scanKind == BlockLooks.WATER));
							if (by < secMinY || bz < chunkMinZ) {
								continue;
							}
						}
					}
				}
			}

			byte kind = kinds[id];
			int shape = kind == BlockLooks.SOLID || kind == BlockLooks.GLASS ? shapeTable[id] : 0;
			if (shape != 0) {
				// Partial block depends on fx: fork each horizontal lane from the current DDA cell.
				// Waterlogged partial blocks compare shapeT > tIn at the entry face, so trace from
				// startY to preserve exact floating-point accumulation.
				if (this.looks.wetShape[id] >= 0 && waterId < 0) {
					for (int l = 0; l < lanes; l++) {
						double u = minU + (gx0 + l + sampleX) * unitsPerPixel;
						this.surfaceLight = -1;
						this.outWater = 0;
						if (this.trace(u, v, sample)) {
							this.recordLane(l, sample, xStart + l, y, border, width, height, px0, py0, info, linear);
						}
					}
					return;
				}
				for (int l = 0; l < lanes; l++) {
					double u = minU + (gx0 + l + sampleX) * unitsPerPixel;
					double fx = u - x;
					this.surfaceLight = -1;
					this.outWater = 0;
					if (this.finishLaneFrom(x, u, v, fx, y0, z0, by, bz, tMaxY, tMaxZ, t, enteredTop, skippingRock, overR, overG, overB, through, waterId, waterT, waterBy, waterBz, sample)) {
						this.recordLane(l, sample, xStart + l, y, border, width, height, px0, py0, info, linear);
					}
				}
				return;
			}

			switch (kind) {
				case BlockLooks.SOLID, BlockLooks.LAVA -> {
					if ((this.lifted || this.depthLook) && kind == BlockLooks.SOLID && this.reader.ceilingUnderside(x, by, bz, this.lid(x, bz), this.limitY)) {
						break;
					}
					if (this.fogOfWar && !this.source.isSeen(x, by, bz)
						&& !(enteredTop ? this.source.isSeen(x, by + 1, bz) : this.source.isSeen(x, by, bz + 1))) {
						return;
					}
					double hitY = y0 - t * sin;
					double hitZ = z0 - t * cos;
					float depthVal = (float) (-(sin * hitY + cos * hitZ) - this.depthOrigin);
					int gZ = waterId >= 0 ? waterBz : bz;
					boolean solidHit = kind == BlockLooks.SOLID;
					double fz = hitZ - bz;
					if (!this.lit && enteredTop && through == 1 && waterId < 0) {
						if (x != this.faceCacheX || by != this.faceCacheY || bz != this.faceCacheZ || !this.faceCacheTop || id != this.faceCacheId) {
							this.loadFaceCache(id, x, by, bz, true);
						}
						if (this.faceUniformSurface) {
							float ur = this.faceUniR;
							float ug = this.faceUniG;
							float ub = this.faceUniB;
							int bl = this.faceUniBlockLight;
							float[] lR = this.laneR;
							float[] lG = this.laneG;
							float[] lB = this.laneB;
							float[] lD = this.laneD;
							int[] lBl = this.laneLightSum;
							int[] lK = this.laneKnown;
							boolean doGround = sample == 0 && this.groundOut != null;
							boolean doInfo = sample == 0 && info != null && solidHit;
							int iy = y - border;
							boolean rowIn = iy >= 0 && iy < height;
							for (int l = 0; l < lanes; l++) {
								if (rowIn && (doGround || doInfo)) {
									int ix = xStart + l - border;
									if (ix >= 0 && ix < width) {
										if (doGround) {
											this.groundOut[(py0 + iy) * Projection.TILE_PIXELS + px0 + ix] = gZ;
										}
										if (doInfo) {
											this.hitSolid = true;
											this.hitId = id;
											this.hitTop = true;
											this.hitX = x;
											this.hitY = by;
											this.hitZ = bz;
											this.hitFx = (minU + (gx0 + l + sampleX) * unitsPerPixel) - x;
											this.hitFz = fz;
											info[iy * width + ix] = (byte) this.overlayBits();
										}
									}
								}
								lR[l] += ur;
								lG[l] += ug;
								lB[l] += ub;
								lD[l] += depthVal;
								lBl[l] += bl;
								lK[l]++;
							}
							return;
						}
					}
					for (int l = 0; l < lanes; l++) {
						double u = minU + (gx0 + l + sampleX) * unitsPerPixel;
						double fx = u - x;
						this.surfaceLight = -1;
						this.outWater = 0;
						this.outBlockLight = 0;
						this.groundZ = gZ;
						this.hitSolid = solidHit;
						this.hitId = id;
						this.hitTop = enteredTop;
						this.hitX = x;
						this.hitY = by;
						this.hitZ = bz;
						this.hitFx = fx;
						this.hitFz = fz;
						this.outDepth = depthVal;
						this.shade(id, x, by, bz, fx, hitY, hitZ, enteredTop, false, sample);
						if (through < 1) {
							float light = luminance(this.outR, this.outG, this.outB) / Math.max(0.05F, luminance(this.albedoR, this.albedoG, this.albedoB));
							this.outR = this.outR * through + overR * light;
							this.outG = this.outG * through + overG * light;
							this.outB = this.outB * through + overB * light;
						}
						if (waterId >= 0) {
							this.mixWater(waterId, x, waterBy, waterBz, u, y0, z0, waterT, t, sample);
							if (this.cave) {
								this.surfaceLight = this.waterLight(x, waterBy, waterBz, y0 - waterT * sin);
							}
						}
						this.recordLane(l, sample, xStart + l, y, border, width, height, px0, py0, info, linear);
					}
					return;
				}
				case BlockLooks.WATER -> {
					if (waterId < 0) {
						waterId = id;
						waterT = t;
						waterBy = by;
						waterBz = bz;
					}
				}
				case BlockLooks.PLANT, BlockLooks.GLASS -> {
					float w = kind == BlockLooks.PLANT ? 0.4F : 0.25F;
					this.albedo(id, x, bz, true);
					overR += through * w * this.albedoR;
					overG += through * w * this.albedoG;
					overB += through * w * this.albedoB;
					through *= 1 - w;
				}
				default -> {
				}
			}

			if (tMaxY < tMaxZ) {
				by--;
				t = tMaxY;
				tMaxY += tDeltaY;
				enteredTop = true;
			} else {
				bz--;
				t = tMaxZ;
				tMaxZ += tDeltaZ;
				enteredTop = false;
			}
		}

		if (this.fogOfWar && (skippingRock || waterId < 0 || !this.source.isSeen(x, waterBy, waterBz))) {
			return;
		}
		float depthVal = (float) (-(sin * (y0 - t * sin) + cos * (z0 - t * cos)) - this.depthOrigin);
		if (skippingRock) {
			float[] cut = this.depthLook ? Lighting.CAVE_CUT : Lighting.CAVE_CUT_DARK;
			for (int l = 0; l < lanes; l++) {
				this.surfaceLight = -1;
				this.outWater = 0;
				this.outBlockLight = 0;
				this.hitSolid = false;
				this.groundZ = Integer.MIN_VALUE;
				this.outDepth = depthVal;
				this.outR = cut[0];
				this.outG = cut[1];
				this.outB = cut[2];
				this.recordLane(l, sample, xStart + l, y, border, width, height, px0, py0, info, linear);
			}
		} else if (waterId >= 0) {
			for (int l = 0; l < lanes; l++) {
				double u = minU + (gx0 + l + sampleX) * unitsPerPixel;
				this.surfaceLight = -1;
				this.outWater = 0;
				this.outBlockLight = 0;
				this.hitSolid = false;
				this.groundZ = waterBz;
				this.outDepth = depthVal;
				this.outR = 0;
				this.outG = 0;
				this.outB = 0;
				this.mixWater(waterId, x, waterBy, waterBz, u, y0, z0, waterT, waterT + 64, sample);
				if (this.cave) {
					this.surfaceLight = this.waterLight(x, waterBy, waterBz, y0 - waterT * sin);
				}
				this.recordLane(l, sample, xStart + l, y, border, width, height, px0, py0, info, linear);
			}
		} else {
			for (int l = 0; l < lanes; l++) {
				this.surfaceLight = -1;
				this.outWater = 0;
				this.outBlockLight = 0;
				this.hitSolid = false;
				this.groundZ = Integer.MIN_VALUE;
				this.outDepth = depthVal;
				this.outR = 0.01F;
				this.outG = 0.01F;
				this.outB = 0.015F;
				this.recordLane(l, sample, xStart + l, y, border, width, height, px0, py0, info, linear);
			}
		}
	}

	/** Continues one horizontal lane from a partial-shape cell with the shared DDA state. */
	private boolean finishLaneFrom(
		int x, double u, double v, double fx, double y0, double z0, int by, int bz, double tMaxY, double tMaxZ, double t, boolean enteredTop,
		boolean skippingRock, float overR, float overG, float overB, float through, int waterId, double waterT, int waterBy, int waterBz, int sample
	) {
		final double sin = this.sin;
		final double cos = this.cos;
		final double tDeltaY = this.invSin;
		final double tDeltaZ = this.invCos;
		this.hitSolid = false;
		this.groundZ = Integer.MIN_VALUE;
		this.outBlockLight = 0;
		boolean firstCell = true;

		while (by >= this.limitY && !(skippingRock && by < this.rockLimit)) {
			if (!firstCell) {
				boolean cutAway = this.caveCut != null && by >= this.caveCut.at(x, bz);
				skippingRock |= cutAway;
				if (skippingRock) {
					int solid = cutAway ? 1 : this.reader.solid(x, by, bz);
					if (solid == VoxelReader.UNKNOWN) {
						return false;
					}
					if (solid > 0 || this.lifted && by + 1 < this.startY && this.reader.pocket(x, by, bz)) {
						if (tMaxY < tMaxZ) {
							by--;
							t = tMaxY;
							tMaxY += tDeltaY;
							enteredTop = true;
						} else {
							bz--;
							t = tMaxZ;
							tMaxZ += tDeltaZ;
							enteredTop = false;
						}
						continue;
					}
					skippingRock = false;
				}
			}
			firstCell = false;
			int id = this.reader.state(x, by, bz);
			if (id == VoxelReader.UNKNOWN) {
				if (!this.passesMissing(x, by, bz) && !TileSpots.passedWhenSaved(this.key, this.savedSpots, x, by, bz)) {
					return false;
				}
				id = VoxelReader.AIR_ID;
			}
			byte kind = this.looks.kind[id];
			int shape = kind == BlockLooks.SOLID || kind == BlockLooks.GLASS ? this.looks.shape[id] : 0;
			boolean partial = shape != 0;
			if (partial) {
				int wet = this.looks.wetShape[id];
				if (wet >= 0 && waterId < 0) {
					this.surfaceLight = -1;
					this.outWater = 0;
					return this.trace(u, v, sample);
				}
				double tIn = t;
				boolean hit = this.enterShape(this.looks.shapes[shape], fx, y0, z0, by, bz, t, Math.min(tMaxY, tMaxZ), enteredTop);
				if (hit) {
					t = this.shapeT;
					enteredTop = this.shapeTop;
				} else {
					kind = BlockLooks.AIR;
				}
			}

			switch (kind) {
				case BlockLooks.SOLID, BlockLooks.LAVA -> {
					if ((this.lifted || this.depthLook) && kind == BlockLooks.SOLID && this.reader.ceilingUnderside(x, by, bz, this.lid(x, bz), this.limitY)) {
						break;
					}
					if (this.fogOfWar && !this.source.isSeen(x, by, bz)
						&& !(enteredTop ? this.source.isSeen(x, by + 1, bz) : this.source.isSeen(x, by, bz + 1))) {
						return false;
					}
					double hitY = y0 - t * sin;
					double hitZ = z0 - t * cos;
					this.groundZ = waterId >= 0 ? waterBz : bz;
					this.hitSolid = kind == BlockLooks.SOLID;
					this.hitId = id;
					this.hitTop = enteredTop;
					this.hitX = x;
					this.hitY = by;
					this.hitZ = bz;
					this.hitFx = fx;
					this.hitFz = hitZ - bz;
					this.outDepth = (float) (-(sin * hitY + cos * hitZ) - this.depthOrigin);
					this.shade(id, x, by, bz, fx, hitY, hitZ, enteredTop, partial, sample);
					if (through < 1) {
						float light = luminance(this.outR, this.outG, this.outB) / Math.max(0.05F, luminance(this.albedoR, this.albedoG, this.albedoB));
						this.outR = this.outR * through + overR * light;
						this.outG = this.outG * through + overG * light;
						this.outB = this.outB * through + overB * light;
					}
					if (waterId >= 0) {
						this.mixWater(waterId, x, waterBy, waterBz, u, y0, z0, waterT, t, sample);
						if (this.cave) {
							this.surfaceLight = this.waterLight(x, waterBy, waterBz, y0 - waterT * sin);
						}
					}
					return true;
				}
				case BlockLooks.WATER -> {
					if (waterId < 0) {
						waterId = id;
						waterT = t;
						waterBy = by;
						waterBz = bz;
					}
				}
				case BlockLooks.PLANT, BlockLooks.GLASS -> {
					float w = kind == BlockLooks.PLANT ? 0.4F : 0.25F;
					this.albedo(id, x, bz, true);
					overR += through * w * this.albedoR;
					overG += through * w * this.albedoG;
					overB += through * w * this.albedoB;
					through *= 1 - w;
				}
				default -> {
				}
			}

			if (tMaxY < tMaxZ) {
				by--;
				t = tMaxY;
				tMaxY += tDeltaY;
				enteredTop = true;
			} else {
				bz--;
				t = tMaxZ;
				tMaxZ += tDeltaZ;
				enteredTop = false;
			}
		}

		if (this.fogOfWar && (skippingRock || waterId < 0 || !this.source.isSeen(x, waterBy, waterBz))) {
			return false;
		}
		this.outDepth = (float) (-(sin * (y0 - t * sin) + cos * (z0 - t * cos)) - this.depthOrigin);
		if (skippingRock) {
			float[] cut = this.depthLook ? Lighting.CAVE_CUT : Lighting.CAVE_CUT_DARK;
			this.outR = cut[0];
			this.outG = cut[1];
			this.outB = cut[2];
		} else if (waterId >= 0) {
			this.groundZ = waterBz;
			this.outR = 0;
			this.outG = 0;
			this.outB = 0;
			this.mixWater(waterId, x, waterBy, waterBz, u, y0, z0, waterT, waterT + 64, sample);
			if (this.cave) {
				this.surfaceLight = this.waterLight(x, waterBy, waterBz, y0 - waterT * sin);
			}
		} else {
			this.outR = 0.01F;
			this.outG = 0.01F;
			this.outB = 0.015F;
		}
		return true;
	}

	/** The {@link Overlays} bits for the block the last trace stopped on. */
	private int overlayBits() {
		int bits = 0;
		// Lines one pixel wide: a pixel spans a quarter block across, and less of a top face down
		// the screen, since top faces are foreshortened.
		if ((this.hitX & 15) == 0 && this.hitFx < 1.0 / Projection.PIXELS_PER_UNIT) {
			bits |= Overlays.CHUNK_WEST;
		}
		if (this.hitTop && (this.hitZ & 15) == 0 && this.hitFz < 1.0 / (Projection.PIXELS_PER_UNIT * this.sin)) {
			bits |= Overlays.CHUNK_NORTH;
		}
		Long seed = this.overlays.slimeSeed();
		if (seed != null) {
			int cx = this.hitX >> 4;
			int cz = this.hitZ >> 4;
			boolean isSlime;
			if (cx == this.slimeLastCx && cz == this.slimeLastCz) {
				isSlime = this.slimeLast;
			} else {
				long key = ((long) cx << 32) | (cz & 0xFFFFFFFFL);
				byte cached = this.slimeChunks.get(key);
				if (cached == 0) {
					dev.diorama.Facing facing = Projection.facing();
					isSlime = Overlays.slimeChunk(seed, facing.worldBlockX(cx, cz), facing.worldBlockZ(cx, cz));
					this.slimeChunks.put(key, isSlime ? (byte) 2 : (byte) 1);
				} else {
					isSlime = cached == 2;
				}
				this.slimeLastCx = cx;
				this.slimeLastCz = cz;
				this.slimeLast = isSlime;
			}
			if (isSlime) {
				bits |= Overlays.SLIME;
			}
		}
		// A dot in the middle of each top face a monster could spawn on: a block it can stand on,
		// two blocks of room above, and no block light, the rule for most monsters since 1.18.
		// By day the sky light there must be low too; at night any sky light is dark enough.
		if (this.overlays.spawnSpots() && this.hitTop && this.looks.spawnOn[this.hitId]
			&& this.hitFx >= 0.3 && this.hitFx < 0.7 && this.hitFz >= 0.3 && this.hitFz < 0.7) {
			if (this.hitX != this.spawnCacheX || this.hitY != this.spawnCacheY || this.hitZ != this.spawnCacheZ || this.hitId != this.spawnCacheId) {
				this.spawnCacheX = this.hitX;
				this.spawnCacheY = this.hitY;
				this.spawnCacheZ = this.hitZ;
				this.spawnCacheId = this.hitId;
				int sBits = 0;
				int feet = this.reader.state(this.hitX, this.hitY + 1, this.hitZ);
				int head = this.reader.state(this.hitX, this.hitY + 2, this.hitZ);
				if (feet != VoxelReader.UNKNOWN && head != VoxelReader.UNKNOWN && this.looks.spawnIn[feet] && this.looks.spawnIn[head]
					&& this.reader.blockLight(this.hitX, this.hitY + 1, this.hitZ) == 0) {
					int sky = this.reader.skyLight(this.hitX, this.hitY + 1, this.hitZ);
					sBits = sky <= Overlays.DAYLIGHT_SPAWN_LIMIT ? Overlays.SPAWN_ANY_TIME : Overlays.SPAWN_AT_NIGHT;
				}
				this.spawnCacheBits = sBits;
			}
			bits |= this.spawnCacheBits;
		}
		return bits;
	}

	/** True if the neighbour is a much nearer surface, so this pixel sits just behind an edge. */
	static boolean nearer(float neighbour, float here) {
		return nearer(neighbour, here, OUTLINE_DEPTH);
	}

	private static boolean nearer(float neighbour, float here, float edge) {
		return here - neighbour > edge;
	}

	/** How strongly this neighbour outlines a pixel, 0 for not at all; the GPU's composite does the same. */
	private float outlineStrength(float neighbour, float here, float edge) {
		if (!nearer(neighbour, here, edge)) {
			return 0;
		}
		if (this.lit) {
			return 1;
		}
		float drop = here - neighbour;
		return SMALL_OUTLINE + (1 - SMALL_OUTLINE) * Math.min(1, Math.max(0, (drop - SMALL_OUTLINE_DEPTH) / (FULL_OUTLINE_DEPTH - SMALL_OUTLINE_DEPTH)));
	}

	/** How much nearer a neighbour has to be for an outline: further in the depth look's cave slices, so rough rock doesn't ring every bump. */
	public static float outlineDepth(boolean depthLook) {
		return depthLook ? CAVE_OUTLINE_DEPTH : OUTLINE_DEPTH;
	}

	static int darken(int abgr, float keep) {
		int r = Math.round((abgr & 0xFF) * keep);
		int g = Math.round(((abgr >> 8) & 0xFF) * keep);
		int b = Math.round(((abgr >> 16) & 0xFF) * keep);
		return (abgr & 0xFF000000) | (b << 16) | (g << 8) | r;
	}

	/** Traces one ray. Returns false when it ran into a chunk the map has no data for. */
	private boolean trace(double u, double v, int sample) {
		final double sin = this.sin;
		final double cos = this.cos;
		final int x = (int) Math.floor(u);
		final double fx = u - x;
		final int top = this.tall == null ? this.startY : this.tall.rayStart(x, v, sin, cos);
		final double y0 = top;
		final double z0 = (v + y0 * cos) / sin;

		int by = top - 1;
		int bz = (int) Math.floor(z0);
		double tMaxY = (y0 - by) / sin;
		double tMaxZ = (z0 - bz) / cos;
		final double tDeltaY = 1.0 / sin;
		final double tDeltaZ = 1.0 / cos;
		double t = 0;
		boolean enteredTop = true;

		boolean skippingRock = this.lit;
		this.hitSolid = false;
		this.groundZ = Integer.MIN_VALUE;
		this.outBlockLight = 0;
		// Colour picked up from plants and glass on the way down, applied to the surface below.
		float overR = 0;
		float overG = 0;
		float overB = 0;
		float through = 1;
		// Water the ray passed through.
		int waterId = -1;
		double waterT = 0;
		int waterBy = 0;
		int waterBz = 0;

		while (by >= this.limitY && !(skippingRock && by < this.rockLimit)) {
			// Above this column's cut: rock, as above a flat cut, so a ray that crosses into it from
			// raised ground starts over in the rock there.
			boolean cutAway = this.caveCut != null && by >= this.caveCut.at(x, bz);
			skippingRock |= cutAway;
			if (skippingRock) {
				int solid = cutAway ? 1 : this.reader.solid(x, by, bz);
				if (solid == VoxelReader.UNKNOWN) {
					return false;
				}
				if (solid > 0 || this.lifted && by + 1 < this.startY && this.reader.pocket(x, by, bz)) {
					// Still inside the rock above the first open space below the cut.
					if (tMaxY < tMaxZ) {
						by--;
						t = tMaxY;
						tMaxY += tDeltaY;
						enteredTop = true;
					} else {
						bz--;
						t = tMaxZ;
						tMaxZ += tDeltaZ;
						enteredTop = false;
					}
					continue;
				}
				skippingRock = false;
			}
			int id = this.reader.state(x, by, bz);
			if (id == VoxelReader.UNKNOWN) {
				if (!this.passesMissing(x, by, bz) && !TileSpots.passedWhenSaved(this.key, this.savedSpots, x, by, bz)) {
					return false;
				}
				id = VoxelReader.AIR_ID;
			}
			byte kind = this.looks.kind[id];
			// Only solid blocks (and the see-through ones among them) have shapes.
			int shape = kind == BlockLooks.SOLID || kind == BlockLooks.GLASS ? this.looks.shape[id] : 0;
			boolean partial = shape != 0;
			if (partial) {
				double tIn = t;
				boolean hit = this.enterShape(this.looks.shapes[shape], fx, y0, z0, by, bz, t, Math.min(tMaxY, tMaxZ), enteredTop);
				int wet = this.looks.wetShape[id];
				// Waterlogged: the ray is in water from where it came into the cell, unless it met
				// the block right there, as on a fence top level with the water.
				if (wet >= 0 && waterId < 0 && (!hit || this.shapeT > tIn)) {
					waterId = wet;
					waterT = tIn;
					waterBy = by;
					waterBz = bz;
				}
				if (hit) {
					t = this.shapeT;
					enteredTop = this.shapeTop;
				} else {
					// The ray passes beside the block's boxes, on into the next cell.
					kind = BlockLooks.AIR;
				}
			}

			switch (kind) {
				case BlockLooks.SOLID, BlockLooks.LAVA -> {
					if ((this.lifted || this.depthLook) && kind == BlockLooks.SOLID && this.reader.ceilingUnderside(x, by, bz, this.lid(x, bz), this.limitY)) {
						// A ray that left the rock near a step in a stepped ceiling would clip the
						// step below it and draw a piece of ceiling floating over the floor.
						break;
					}
					if (this.fogOfWar && !this.source.isSeen(x, by, bz)
						&& !(enteredTop ? this.source.isSeen(x, by + 1, bz) : this.source.isSeen(x, by, bz + 1))) {
						return false;
					}
					if (this.surfaceOnly) {
						// Water over the block is the ground there.
						if (waterId >= 0) {
							this.landedOnWater(waterId, x, waterBy, waterBz, fx, y0 - waterT * sin, z0 - waterT * cos);
						} else {
							this.landed(id, x, by, bz, fx, y0 - t * sin, z0 - t * cos, enteredTop, partial);
						}
						return true;
					}
					double hitY = y0 - t * sin;
					double hitZ = z0 - t * cos;
					this.groundZ = waterId >= 0 ? waterBz : bz;
					this.hitSolid = kind == BlockLooks.SOLID;
					this.hitId = id;
					this.hitTop = enteredTop;
					this.hitX = x;
					this.hitY = by;
					this.hitZ = bz;
					this.hitFx = fx;
					this.hitFz = hitZ - bz;
					this.outDepth = (float) (-(sin * hitY + cos * hitZ) - this.depthOrigin);
					this.shade(id, x, by, bz, fx, hitY, hitZ, enteredTop, partial, sample);
					if (through < 1) {
						// The overlay tints the albedo; approximate by mixing it in after lighting.
						float light = luminance(this.outR, this.outG, this.outB) / Math.max(0.05F, luminance(this.albedoR, this.albedoG, this.albedoB));
						this.outR = this.outR * through + overR * light;
						this.outG = this.outG * through + overG * light;
						this.outB = this.outB * through + overB * light;
					}
					if (waterId >= 0) {
						this.mixWater(waterId, x, waterBy, waterBz, u, y0, z0, waterT, t, sample);
						if (this.cave) {
							// Lit as water, as a surface trace records it.
							this.surfaceLight = this.waterLight(x, waterBy, waterBz, y0 - waterT * sin);
						}
					}
					return true;
				}
				case BlockLooks.WATER -> {
					if (waterId < 0) {
						waterId = id;
						waterT = t;
						waterBy = by;
						waterBz = bz;
					}
				}
				case BlockLooks.PLANT, BlockLooks.GLASS -> {
					if (this.surfaceOnly) {
						break;
					}
					float w = kind == BlockLooks.PLANT ? 0.4F : 0.25F;
					this.albedo(id, x, bz, true);
					overR += through * w * this.albedoR;
					overG += through * w * this.albedoG;
					overB += through * w * this.albedoB;
					through *= 1 - w;
				}
				default -> {
				}
			}

			if (tMaxY < tMaxZ) {
				by--;
				t = tMaxY;
				tMaxY += tDeltaY;
				enteredTop = true;
			} else {
				bz--;
				t = tMaxZ;
				tMaxZ += tDeltaZ;
				enteredTop = false;
			}
		}

		if (this.fogOfWar && (skippingRock || waterId < 0 || !this.source.isSeen(x, waterBy, waterBz))) {
			return false;
		}
		if (this.surfaceOnly) {
			if (waterId >= 0) {
				this.landedOnWater(waterId, x, waterBy, waterBz, fx, y0 - waterT * sin, z0 - waterT * cos);
			}
			return true;
		}
		this.outDepth = (float) (-(sin * (y0 - t * sin) + cos * (z0 - t * cos)) - this.depthOrigin);
		if (skippingRock) {
			// Solid rock all the way down the slice: draw the cut face.
			float[] cut = this.depthLook ? Lighting.CAVE_CUT : Lighting.CAVE_CUT_DARK;
			this.outR = cut[0];
			this.outG = cut[1];
			this.outB = cut[2];
		} else if (waterId >= 0) {
			this.groundZ = waterBz;
			this.outR = 0;
			this.outG = 0;
			this.outB = 0;
			this.mixWater(waterId, x, waterBy, waterBz, u, y0, z0, waterT, waterT + 64, sample);
			if (this.cave) {
				this.surfaceLight = this.waterLight(x, waterBy, waterBz, y0 - waterT * sin);
			}
		} else {
			this.outR = 0.01F;
			this.outG = 0.01F;
			this.outB = 0.015F;
		}
		return true;
	}

	float albedoR;
	float albedoG;
	float albedoB;

	/** Sets {@code albedo*} to the block's linear colour for its top or front face at this column. */
	void albedo(int id, int x, int z, boolean top) {
		Looks l = this.looks;
		int base = top ? l.top[id] : l.side[id];
		int tinted = top ? l.topTinted[id] : l.sideTinted[id];
		float w = top ? l.topTintWeight[id] : l.sideTintWeight[id];
		int tint = this.tint(id, x, z);
		float bw = 1 - w;
		this.albedoR = SRGB_TO_LINEAR[(base >> 16) & 0xFF] * bw + SRGB_TO_LINEAR[(tinted >> 16) & 0xFF] * SRGB_TO_LINEAR[(tint >> 16) & 0xFF] * w;
		this.albedoG = SRGB_TO_LINEAR[(base >> 8) & 0xFF] * bw + SRGB_TO_LINEAR[(tinted >> 8) & 0xFF] * SRGB_TO_LINEAR[(tint >> 8) & 0xFF] * w;
		this.albedoB = SRGB_TO_LINEAR[base & 0xFF] * bw + SRGB_TO_LINEAR[tinted & 0xFF] * SRGB_TO_LINEAR[tint & 0xFF] * w;
	}

	private int tint(int id, int x, int z) {
		byte kind = this.looks.tint[id];
		if (kind == BlockLooks.TINT_NONE) {
			int constant = this.looks.constantTint[id];
			return constant < 0 ? 0xFFFFFF : constant;
		}
		ChunkSnapshot snapshot = this.reader.snapshot(x, z);
		if (kind == BlockLooks.TINT_OWN) {
			int own = snapshot == null ? -1 : snapshot.ownTint(Block.stateById(id), x & 15, z & 15);
			int constant = own >= 0 ? own : this.looks.constantTint[id];
			return constant < 0 ? 0xFFFFFF : constant;
		}
		if (snapshot == null) {
			return 0xFFFFFF;
		}
		int i = ((z & 15) << 4) | (x & 15);
		ChunkSnapshot.Tints tints = BiomeTints.of(snapshot);
		return switch (kind) {
			case BlockLooks.TINT_GRASS -> tints.grass()[i];
			case BlockLooks.TINT_FOLIAGE -> tints.foliage()[i];
			case BlockLooks.TINT_DRY_FOLIAGE -> tints.dryFoliage()[i];
			case BlockLooks.TINT_WATER -> tints.water()[i];
			default -> 0xFFFFFF;
		};
	}

	private void loadFaceCache(int id, int x, int by, int bz, boolean top) {
		this.faceCacheX = x;
		this.faceCacheY = by;
		this.faceCacheZ = bz;
		this.faceCacheId = id;
		this.faceCacheTop = top;
		this.albedo(id, x, bz, top);
		float variation = this.style.blockVariation();
		if (variation > 0) {
			// A fixed per-block nudge in brightness, so a field of one block isn't a flat sheet.
			float nudge = 1 + variation * blockNoise(x, by, bz);
			this.albedoR *= nudge;
			this.albedoG *= nudge;
			this.albedoB *= nudge;
		}
		if (this.looks.kind[id] == BlockLooks.LAVA) {
			// In the Nether's fog a lava sea reads as one glow rather than a field of speckles.
			float crust = 1 + (this.lifted ? 0.1F : 0.3F) * blockNoise(x, by, bz);
			this.albedoR *= crust;
			this.albedoG *= crust * crust;
			this.albedoB *= crust;
		}
		this.faceAlbedoR = this.albedoR;
		this.faceAlbedoG = this.albedoG;
		this.faceAlbedoB = this.albedoB;
		int frontY = top ? by + 1 : by;
		int frontZ = top ? bz : bz + 1;
		if (top) {
			boolean n = this.occludes(x, frontY, bz - 1);
			boolean s = this.occludes(x, frontY, bz + 1);
			boolean w = this.occludes(x - 1, frontY, bz);
			boolean e = this.occludes(x + 1, frontY, bz);
			this.faceAo00 = corner(w, n, this.occludes(x - 1, frontY, bz - 1));
			this.faceAo10 = corner(e, n, this.occludes(x + 1, frontY, bz - 1));
			this.faceAo01 = corner(w, s, this.occludes(x - 1, frontY, bz + 1));
			this.faceAo11 = corner(e, s, this.occludes(x + 1, frontY, bz + 1));
		} else {
			boolean up = this.occludes(x, by + 1, frontZ);
			boolean down = this.occludes(x, by - 1, frontZ);
			boolean w = this.occludes(x - 1, by, frontZ);
			boolean e = this.occludes(x + 1, by, frontZ);
			this.faceAo00 = corner(w, up, this.occludes(x - 1, by + 1, frontZ));
			this.faceAo10 = corner(e, up, this.occludes(x + 1, by + 1, frontZ));
			this.faceAo01 = corner(w, down, this.occludes(x - 1, by - 1, frontZ));
			this.faceAo11 = corner(e, down, this.occludes(x + 1, by - 1, frontZ));
		}
		this.faceBlockLight = this.reader.blockLight(x, frontY, frontZ);
		if (this.lit && !this.lifted) {
			this.faceSkyLight = this.reader.skyLight(x, frontY, frontZ);
			this.faceWallFade = this.depthLook && !top ? WALL_FADE_LUT[this.wallDepth(x, by, bz)] : 1;
		}
		this.faceSkyLoaded = false;
		if (this.lifted || (!this.lit && this.style.skyOcclusion() > 0)) {
			if (top) {
				this.faceSky00 = this.skyAt(x, frontY, bz);
				this.faceSky10 = this.skyAt(x + 1, frontY, bz);
				this.faceSky01 = this.skyAt(x, frontY, bz + 1);
				this.faceSky11 = this.skyAt(x + 1, frontY, bz + 1);
			} else {
				this.faceSky00 = this.skyAt(x, by + 1, frontZ);
				this.faceSky10 = this.skyAt(x + 1, by + 1, frontZ);
				this.faceSky01 = this.skyAt(x, by, frontZ);
				this.faceSky11 = this.skyAt(x + 1, by, frontZ);
			}
			this.faceSkyLoaded = true;
		}
		if (!this.lit && !this.lifted) {
			this.faceShadowState = this.evalFaceShadow(
				x, x + 1.0,
				top ? by + 1 + 1e-4 : by,
				top ? by + 1 + 1e-4 : by + 1.0,
				top ? bz : bz + 1 + 1e-4,
				top ? bz + 1.0 : bz + 1 + 1e-4,
				top
			);
			this.faceShadowMinY = this.evalMinHitY;
			this.faceShadowMaxY = this.evalMaxHitY;
			boolean uniform = !this.surfaceOnly && top && this.faceShadowState != FACE_SHADOW_MIXED
				&& this.faceAo00 == this.faceAo10 && this.faceAo00 == this.faceAo01 && this.faceAo00 == this.faceAo11
				&& (!this.faceSkyLoaded || (this.faceSky00 == this.faceSky10 && this.faceSky00 == this.faceSky01 && this.faceSky00 == this.faceSky11));
			this.faceUniformSurface = uniform;
			if (uniform) {
				this.lighting.surface(1.0, this.faceShadowState == FACE_SHADOW_ALL_SHADOWED, this.faceAo00,
					this.faceSkyLoaded ? this.faceSky00 : 1.0F, this.looks.emission[id] / 15.0F, 1.0F, by + 1, this.light);
				this.faceUniR = this.faceAlbedoR * this.light[0];
				this.faceUniG = this.faceAlbedoG * this.light[1];
				this.faceUniB = this.faceAlbedoB * this.light[2];
				this.faceUniBlockLight = Math.max(this.faceBlockLight, this.looks.emission[id]);
			}
		} else {
			this.faceShadowState = FACE_SHADOW_MIXED;
			this.faceUniformSurface = false;
		}
	}

	private void shade(int id, int x, int by, int bz, double fx, double hitY, double hitZ, boolean top, boolean partial, int sample) {
		if (x != this.faceCacheX || by != this.faceCacheY || bz != this.faceCacheZ || top != this.faceCacheTop || id != this.faceCacheId) {
			this.loadFaceCache(id, x, by, bz, top);
		} else {
			this.albedoR = this.faceAlbedoR;
			this.albedoG = this.faceAlbedoG;
			this.albedoB = this.faceAlbedoB;
		}

		double fy = top ? hitZ - bz : 1 - (hitY - by);
		float ao = bilinear(this.faceAo00, this.faceAo10, this.faceAo01, this.faceAo11, fx, fy);
		float emission = this.looks.emission[id] / 15.0F;

		// Shade in corners and creases dims the sunlight too as far as the style asks, and the sky
		// light by at least as much as always.
		float aoSun = Math.max(0, 1 - this.style.cornerOcclusion() * (1 - ao));
		float aoSky = Math.min(ao, aoSun);
		float lr;
		float lg;
		float lb;
		if (this.lifted) {
			// Lit like the surface with the lid off: direct light from above casts shadows under
			// ledges and down the faces of pillars, and spots that see little of the open space
			// above get less of the fill. Block light glows on top.
			double[] j = SUN_JITTER[sample];
			double sx = this.sunX + j[0];
			double sy = this.sunY + j[1];
			double sz = this.sunZ + j[2];
			double lambert = top ? 1 : Math.max(0, sz) / sy;
			float direct = 0;
			if (lambert > 0) {
				double ox = x + fx;
				double oy = top ? by + 1 + 1e-4 : hitY;
				double oz = top ? hitZ : bz + 1 + 1e-4;
				direct = this.inShadow(ox, oy, oz, sx, sy, sz, sample) ? 0 : (float) (LID_KEY * lambert) * aoSun;
			}
			float sky = bilinear(this.faceSky00, this.faceSky10, this.faceSky01, this.faceSky11, fx, fy);
			float ambient = LID_AMBIENT * aoSky * (1 - this.style.skyOcclusion() * (1 - (0.15F + 0.85F * sky)));
			float warm = LID_GLOW_LUT[this.faceBlockLight & 15];
			lr = ambient * LID_FILL_TINT[0] + direct * LID_KEY_TINT[0] + warm * 0.9F * ao;
			lg = ambient * LID_FILL_TINT[1] + direct * LID_KEY_TINT[1] + warm * 0.75F * ao;
			lb = ambient * LID_FILL_TINT[2] + direct * LID_KEY_TINT[2] + warm * 0.5F * ao;
		} else if (this.lit) {
			// A cave slice (under a roof the light is lifted, above). Deeper below the cut reads darker.
			int blockLight = this.faceBlockLight;
			int skyLight = this.faceSkyLight;
			float fade = !this.depthLook ? 1 - Math.min(0.5F, (float) (this.startY - hitY) / 60.0F)
				: this.caveFade(hitY) * (top ? 1 : this.faceWallFade);
			// In the depth look, lower ground fades toward slate rather than black.
			float slate = this.depthLook ? 1 - fade : 0;
			Lighting.cave(blockLight, skyLight, ao, fade, emission, top ? 1 : SIDE, this.light);
			this.outR = this.albedoR * this.light[0] + Lighting.CAVE_FOG[0] * slate;
			this.outG = this.albedoG * this.light[1] + Lighting.CAVE_FOG[1] * slate;
			this.outB = this.albedoB * this.light[2] + Lighting.CAVE_FOG[2] * slate;
			// Kept for moving lights: what lit this surface besides a held torch.
			this.surfaceLight = TileSurface.caveLight(blockLight, skyLight, ao, fade, this.looks.emission[id]) | (this.depthLook ? TileSurface.SLATE : 0);
			return;
		} else {
			double[] j = SUN_JITTER[sample];
			double sx = this.sunX + j[0];
			double sy = this.sunY + j[1];
			double sz = this.sunZ + j[2];
			// Relative to a top face, so tops stay as bright whatever the sun's height.
			double lambert = top ? 1 : Math.max(0, sz) / sy;
			// A partial block's face can sit inside its cell; the shadow ray starts on the face.
			boolean shadowed;
			if (lambert <= 0) {
				shadowed = false;
			} else if (!partial && this.faceShadowState != FACE_SHADOW_MIXED) {
				shadowed = this.faceShadowState == FACE_SHADOW_ALL_SHADOWED;
			} else {
				int minYBound = partial ? Integer.MIN_VALUE : this.faceShadowMinY;
				int maxYBound = partial ? this.rayTop : this.faceShadowMaxY;
				shadowed = this.inShadow(
					x + fx, top ? (partial ? hitY : by + 1) + 1e-4 : hitY, top ? hitZ : (partial ? hitZ : bz + 1) + 1e-4, sx, sy, sz, sample, minYBound, maxYBound
				);
			}
			float sky = this.faceSkyLoaded ? bilinear(this.faceSky00, this.faceSky10, this.faceSky01, this.faceSky11, fx, fy) : 1;
			this.lighting.surface(lambert, shadowed, ao, sky, emission, top ? 1 : SIDE, hitY, this.light);
			// A lamp glows at night by its own light, whatever falls on its face.
			this.outBlockLight = Math.max(this.faceBlockLight, this.looks.emission[id]);
			this.outR = this.albedoR * this.light[0];
			this.outG = this.albedoG * this.light[1];
			this.outB = this.albedoB * this.light[2];
			return;
		}
		if (emission > 0) {
			// In the fog, small lights like shroomlights and glowstone glow softer, so they don't
			// speckle the view; lava keeps its full glow.
			float e = this.lifted && this.looks.kind[id] != BlockLooks.LAVA ? 0.3F + emission * 0.45F : 0.35F + emission * 0.85F;
			lr = Math.max(lr, e);
			lg = Math.max(lg, e);
			lb = Math.max(lb, e);
		}
		if (!top) {
			lr *= SIDE;
			lg *= SIDE;
			lb *= SIDE;
		}
		this.outR = this.albedoR * lr;
		this.outG = this.albedoG * lg;
		this.outB = this.albedoB * lb;
		if (this.lifted) {
			// The lower the ground, the more of the biome's fog lies in front: ledges high under the
			// roof stand out over the floor and the lava sea far below.
			double below = this.source.roof() - HAZE_START - hitY;
			float f = below <= 0 ? 0 : (float) Math.min(HAZE_MAX, 1 - Math.exp(-below / HAZE_DEPTH));
			this.hazeColor(x + fx, hitY, hitZ);
			this.outR += (this.hazeR - this.outR) * f;
			this.outG += (this.hazeG - this.outG) * f;
			this.outB += (this.hazeB - this.outB) * f;
		}
	}

	private void mixWater(int waterId, int x, int by, int bz, double u, double y0, double z0, double tEntry, double tHit, int sample) {
		if (x != this.waterCacheX || by != this.waterCacheY || bz != this.waterCacheZ || waterId != this.waterCacheId) {
			this.waterCacheX = x;
			this.waterCacheY = by;
			this.waterCacheZ = bz;
			this.waterCacheId = waterId;
			this.albedo(waterId, x, bz, true);
			this.waterAlbedoR = this.albedoR;
			this.waterAlbedoG = this.albedoG;
			this.waterAlbedoB = this.albedoB;
			if (this.lit) {
				this.waterCaveLight = Lighting.caveWater(this.reader.blockLight(x, by + 1, bz), this.reader.skyLight(x, by + 1, bz));
			} else if (this.style.skyOcclusion() > 0) {
				int wy = by + 1;
				this.waterSky00 = this.skyAt(x, wy, bz);
				this.waterSky10 = this.skyAt(x + 1, wy, bz);
				this.waterSky01 = this.skyAt(x, wy, bz + 1);
				this.waterSky11 = this.skyAt(x + 1, wy, bz + 1);
				this.waterSkyLoaded = true;
			} else {
				this.waterSkyLoaded = false;
			}
			this.waterTopShadowState = !this.lit && !this.lifted
				? this.evalFaceShadow(x, x + 1.0, by + 1 + 1e-4, by + 1 + 1e-4, bz, bz + 1.0, true)
				: FACE_SHADOW_MIXED;
			this.waterTopShadowMinY = this.evalMinHitY;
			this.waterTopShadowMaxY = this.evalMaxHitY;
		}
		float wr = this.waterAlbedoR;
		float wg = this.waterAlbedoG;
		float wb = this.waterAlbedoB;
		float light;
		if (this.lit) {
			light = this.waterCaveLight * (this.depthLook ? this.caveFade(y0 - tEntry * this.sin) : 1);
		} else {
			double sy = this.sunY + SUN_JITTER[sample][1];
			double ox = u;
			double oy = y0 - tEntry * this.sin + 1e-4;
			double oz = z0 - tEntry * this.cos;
			boolean shadow;
			if (oy >= by + 1) {
				if (this.waterTopShadowState != FACE_SHADOW_MIXED) {
					shadow = this.waterTopShadowState == FACE_SHADOW_ALL_SHADOWED;
				} else {
					shadow = this.inShadow(ox, oy, oz, this.sunX, sy, this.sunZ, sample, this.waterTopShadowMinY, this.waterTopShadowMaxY);
				}
			} else {
				shadow = this.inShadow(ox, oy, oz, this.sunX, sy, this.sunZ, sample);
			}
			// Lit like the ground around it: the style's light, sky occlusion and height shade.
			float ambient = this.style.ambient();
			float occlusion = this.style.skyOcclusion();
			if (this.waterSkyLoaded) {
				float sky = bilinear(this.waterSky00, this.waterSky10, this.waterSky01, this.waterSky11, u - x, oz - bz);
				ambient *= 1 - occlusion * (1 - (0.15F + 0.85F * sky));
			}
			light = ambient + (shadow ? 0 : this.style.sunStrength());
			float heightShade = this.style.heightShade();
			if (heightShade != 0) {
				light *= 1 + heightShade * (float) Math.max(-1, Math.min(1, (by + 1 - 64) / 64.0));
			}
		}
		double depth = Math.max(0, tHit - tEntry);
		this.outWater = (float) depth;
		if (this.style.clearWater()) {
			// Light through water loses the colours the water doesn't have: red goes first, so
			// shallows over sand turn turquoise. The floor is gone a few blocks down, and the
			// water keeps darkening with depth, so shelves and trenches still read.
			float peak = Math.max(1e-4F, Math.max(wr, Math.max(wg, wb)));
			float tr = (float) Math.exp(-depth * (0.45 * (1 - wr / peak) + 0.16));
			float tg = (float) Math.exp(-depth * (0.45 * (1 - wg / peak) + 0.16));
			float tb = (float) Math.exp(-depth * (0.45 * (1 - wb / peak) + 0.16));
			float deep = light * (float) (0.3 + 0.7 * Math.exp(-depth / 18));
			// A little richer than the water's own colour, to sit beside grass.
			float l = luminance(wr, wg, wb);
			float deepR = Math.max(0, l + (wr - l) * 1.2F) * deep;
			float deepG = Math.max(0, l + (wg - l) * 1.2F) * deep;
			float deepB = Math.max(0, l + (wb - l) * 1.2F) * deep;
			this.outR = this.outR * tr + deepR * (1 - tr);
			this.outG = this.outG * tg + deepG * (1 - tg);
			this.outB = this.outB * tb + deepB * (1 - tb);
			return;
		}
		float a = (float) Math.max(0.5, Math.min(0.94, 1 - Math.exp(-0.2 * depth)));
		this.outR = this.outR * (1 - a) + wr * light * a;
		this.outG = this.outG * (1 - a) + wg * light * a;
		this.outB = this.outB * (1 - a) + wb * light * a;
	}

	/**
	 * Exact 3-state bitmask-slab test over the jittered sun cone leaving a face box:
	 * returns {@link #FACE_SHADOW_ALL_LIT} if no solid voxel anywhere in the cone can block any ray,
	 * {@link #FACE_SHADOW_ALL_SHADOWED} if a full-cube slab completely covers the cone cross-section
	 * (with no missing chunks before it), or {@link #FACE_SHADOW_MIXED} otherwise.
	 */
	private int evalFaceShadow(double minOx, double maxOx, double minOy, double maxOy, double minOz, double maxOz, boolean allowAllShadowed) {
		final double sxMin = this.sunX - 0.03;
		final double sxMax = this.sunX + 0.03;
		final double sy = this.sunY;
		final double invSy = 1.0 / sy;
		final double szMin = this.sunZ - 0.03;
		final double szMax = this.sunZ + 0.03;
		final int top = this.rayTop;
		final int minY = this.reader.minY();
		final int maxY = this.source.maxY();
		final int wyStart = (int) Math.floor(minOy);
		if (wyStart >= top || wyStart >= maxY) {
			return FACE_SHADOW_ALL_LIT;
		}
		final int wyEnd = Math.min(top - 1, Math.min(maxY - 1, (int) Math.floor(maxOy + sy * SHADOW_DISTANCE) + 1));
		final VoxelReader reader = this.reader;
		int firstHitY = Integer.MAX_VALUE;
		int lastHitY = Integer.MIN_VALUE;
		boolean sawMissing = false;
		boolean missingBeforeFirst = false;

		for (int wy = Math.max(minY, wyStart); wy <= wyEnd; wy++) {
			double t0 = Math.max(0.0, (wy - maxOy) * invSy);
			double t1 = Math.min(SHADOW_DISTANCE + 1.5, (wy + 1 - minOy) * invSy);
			int xLo = (int) Math.floor(minOx + sxMin * t1 - 1e-5);
			int xHi = (int) Math.floor(maxOx + sxMax * t0 + 1e-5);
			int zLo = (int) Math.floor(minOz + szMin * t0 - 1e-5);
			int zHi = (int) Math.floor(maxOz + szMax * t1 + 1e-5);
			int cx0 = xLo >> 4;
			int cx1 = xHi >> 4;
			int cz0 = zLo >> 4;
			int cz1 = zHi >> 4;
			int ly = wy & 15;
			int lyBase = ly << 2;
			boolean layerHit = false;
			for (int cx = cx0; cx <= cx1; cx++) {
				int lx0 = Math.max(0, xLo - (cx << 4));
				int lx1 = Math.min(15, xHi - (cx << 4));
				long xBits = ((1L << (lx1 - lx0 + 1)) - 1L) << lx0;
				for (int cz = cz0; cz <= cz1; cz++) {
					VoxelReader.Decoded ch = reader.rayChunk(cx, cz);
					if (ch == null) {
						sawMissing = true;
						if (firstHitY == Integer.MAX_VALUE) {
							missingBeforeFirst = true;
						}
						continue;
					}
					if (reader.chunkSolidTop(ch) <= wy) {
						continue;
					}
					int sIdx = (wy >> 4) - ch.minSectionY;
					if (sIdx < 0 || sIdx >= ch.sectionCount) {
						continue;
					}
					long[] mask = reader.solidMask(ch, sIdx);
					if (ly > reader.sectionMaxLy(ch, sIdx)) {
						continue;
					}
					if (mask == VoxelReader.ALL_SOLID) {
						layerHit = true;
						continue;
					}
					int lz0 = Math.max(0, zLo - (cz << 4));
					int lz1 = Math.min(15, zHi - (cz << 4));
					int qz0 = lz0 >> 2;
					int qz1 = lz1 >> 2;
					for (int qz = qz0; qz <= qz1; qz++) {
						long w = mask[lyBase | qz];
						if (w == 0L) {
							continue;
						}
						int r0 = Math.max(0, lz0 - (qz << 2));
						int r1 = Math.min(3, lz1 - (qz << 2));
						if ((w & (xBits * Z_REPL[(r0 << 2) | r1])) != 0L) {
							layerHit = true;
						}
					}
				}
			}

			if (layerHit) {
				if (firstHitY == Integer.MAX_VALUE) {
					firstHitY = wy;
				}
				lastHitY = wy;
				if (allowAllShadowed && !sawMissing) {
					double tMid = (wy + 0.5 - minOy) * invSy;
					if (tMid > 1e-4 && tMid < SHADOW_DISTANCE - 1.0) {
						int mxLo = (int) Math.floor(minOx + sxMin * tMid - 1e-5);
						int mxHi = (int) Math.floor(maxOx + sxMax * tMid + 1e-5);
						int mzLo = (int) Math.floor(minOz + szMin * tMid - 1e-5);
						int mzHi = (int) Math.floor(maxOz + szMax * tMid + 1e-5);
						int mcx0 = mxLo >> 4;
						int mcx1 = mxHi >> 4;
						int mcz0 = mzLo >> 4;
						int mcz1 = mzHi >> 4;
						boolean allFull = true;
						for (int cx = mcx0; cx <= mcx1 && allFull; cx++) {
							int lx0 = Math.max(0, mxLo - (cx << 4));
							int lx1 = Math.min(15, mxHi - (cx << 4));
							long xBits = ((1L << (lx1 - lx0 + 1)) - 1L) << lx0;
							for (int cz = mcz0; cz <= mcz1 && allFull; cz++) {
								VoxelReader.Decoded ch = reader.rayChunk(cx, cz);
								if (ch == null || reader.chunkSolidTop(ch) <= wy) {
									allFull = false;
									break;
								}
								int sIdx = (wy >> 4) - ch.minSectionY;
								if (sIdx < 0 || sIdx >= ch.sectionCount) {
									allFull = false;
									break;
								}
								long[] mask = reader.solidMask(ch, sIdx);
								if (ly > reader.sectionMaxLy(ch, sIdx)) {
									allFull = false;
									break;
								}
								long[] partial = reader.partialMask(ch, sIdx);
								if (mask == VoxelReader.ALL_SOLID && partial == VoxelReader.NOTHING_SOLID) {
									continue;
								}
								int lz0 = Math.max(0, mzLo - (cz << 4));
								int lz1 = Math.min(15, mzHi - (cz << 4));
								int qz0 = lz0 >> 2;
								int qz1 = lz1 >> 2;
								for (int qz = qz0; qz <= qz1; qz++) {
									int r0 = Math.max(0, lz0 - (qz << 2));
									int r1 = Math.min(3, lz1 - (qz << 2));
									long rectMask = xBits * Z_REPL[(r0 << 2) | r1];
									long full = partial == VoxelReader.NOTHING_SOLID ? mask[lyBase | qz] : (mask[lyBase | qz] & ~partial[lyBase | qz]);
									if ((full & rectMask) != rectMask) {
										allFull = false;
										break;
									}
								}
							}
						}
						if (allFull) {
							int bCx0 = Math.min(mcx0, ((int) Math.floor(minOx)) >> 4);
							int bCx1 = Math.max(mcx1, ((int) Math.floor(maxOx)) >> 4);
							int bCz0 = Math.min(mcz0, ((int) Math.floor(minOz)) >> 4);
							int bCz1 = Math.max(mcz1, ((int) Math.floor(maxOz)) >> 4);
							for (int cx = bCx0; cx <= bCx1 && allFull; cx++) {
								for (int cz = bCz0; cz <= bCz1; cz++) {
									if (reader.rayChunk(cx, cz) == null) {
										allFull = false;
										break;
									}
								}
							}
							if (allFull) {
								return FACE_SHADOW_ALL_SHADOWED;
							}
						}
					}
				}
			}
		}
		if (firstHitY == Integer.MAX_VALUE) {
			return FACE_SHADOW_ALL_LIT;
		}
		this.evalMinHitY = missingBeforeFirst ? Integer.MIN_VALUE : firstHitY;
		this.evalMaxHitY = lastHitY + 1;
		return FACE_SHADOW_MIXED;
	}

	/** Records a full-cube shadow blocker if every chunk between origin and blocker is known present. */
	private void cacheShadowBlocker(int oxChunk, int ozChunk, int bx, int by, int bz) {
		int minCx = Math.min(oxChunk, bx >> 4);
		int maxCx = Math.max(oxChunk, bx >> 4);
		int minCz = Math.min(ozChunk, bz >> 4);
		int maxCz = Math.max(ozChunk, bz >> 4);
		VoxelReader reader = this.reader;
		for (int cx = minCx; cx <= maxCx; cx++) {
			for (int cz = minCz; cz <= maxCz; cz++) {
				if (!reader.tryPeek(cx, cz) || reader.peekedChunk == null) {
					return;
				}
			}
		}
		int slot = this.activeShadowSlot;
		this.shadowBlkValid[slot] = true;
		this.shadowBlkX[slot] = bx;
		this.shadowBlkY[slot] = by;
		this.shadowBlkZ[slot] = bz;
		this.shadowBlkMinCx[slot] = minCx;
		this.shadowBlkMaxCx[slot] = maxCx;
		this.shadowBlkMinCz[slot] = minCz;
		this.shadowBlkMaxCz[slot] = maxCz;
	}

	/** Walks from a point toward the sun; true if a solid block is in the way. */
	private boolean inShadow(double ox, double oy, double oz, double dx, double dy, double dz) {
		return this.inShadow(ox, oy, oz, dx, dy, dz, 0, Integer.MIN_VALUE, this.rayTop);
	}

	private boolean inShadow(double ox, double oy, double oz, double dx, double dy, double dz, int slot) {
		return this.inShadow(ox, oy, oz, dx, dy, dz, slot, Integer.MIN_VALUE, this.rayTop);
	}

	private boolean inShadow(double ox, double oy, double oz, double dx, double dy, double dz, int slot, int minHitY, int maxHitY) {
		this.activeShadowSlot = slot;
		if (this.shadowBlkValid[slot]) {
			int ocx = ((int) Math.floor(ox)) >> 4;
			int ocz = ((int) Math.floor(oz)) >> 4;
			if (ocx >= this.shadowBlkMinCx[slot] && ocx <= this.shadowBlkMaxCx[slot]
				&& ocz >= this.shadowBlkMinCz[slot] && ocz <= this.shadowBlkMaxCz[slot]) {
				// Sun rays always have dx < 0, dy > 0, dz > 0.
				double ix = 1.0 / dx;
				double iy = 1.0 / dy;
				double iz = 1.0 / dz;
				double tx0 = (this.shadowBlkX[slot] + 1 - ox) * ix;
				double tx1 = (this.shadowBlkX[slot] - ox) * ix;
				double ty0 = (this.shadowBlkY[slot] - oy) * iy;
				double ty1 = (this.shadowBlkY[slot] + 1 - oy) * iy;
				double tz0 = (this.shadowBlkZ[slot] - oz) * iz;
				double tz1 = (this.shadowBlkZ[slot] + 1 - oz) * iz;
				double tNear = Math.max(tx0, Math.max(ty0, tz0));
				double tFar = Math.min(tx1, Math.min(ty1, tz1));
				if (tNear > 1e-6 && tNear + 1e-6 < tFar && tNear < SHADOW_DISTANCE - 1e-3) {
					return true;
				}
			}
		}
		return this.blocked(ox, oy, oz, dx, dy, dz, SHADOW_DISTANCE, SHADOW_STEPS, true, minHitY, maxHitY);
	}

	/** Share of the sky seen from a block corner, 0..1, from a few short rays upward. */
	float skyAt(int x, int y, int z) {
		// Key is always non-zero (bit 63 set) so 0 marks empty slots in skyKeys.
		long key = (1L << 63) | (((long) (x & 0x1FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF));
		long[] keys = this.skyKeys;
		if (keys == null) {
			int cap = 2048;
			this.skyKeys = keys = new long[cap];
			this.skyVals = new float[cap];
			this.skyMask = cap - 1;
			this.skyGrowAt = (cap * 2) / 3;
		}
		int mask = this.skyMask;
		int slot = skySlot(key, mask);
		while (true) {
			long k = keys[slot];
			if (k == key) {
				return this.skyVals[slot];
			}
			if (k == 0L) {
				break;
			}
			slot = (slot + 1) & mask;
		}

		float sky;
		if (!this.lifted && this.skyAllOpen(x, y, z)) {
			sky = 1.0F;
		} else {
			double open = 0;
			int angled = SKY_RAYS.length - 1;
			boolean fastSky = x != 0 && z != 0;
			for (int i = 0; i < angled; i++) {
				if (fastSky) {
					if (!this.skyRayBlocked(i, x, y, z)) {
						open += SKY_WEIGHTS[i];
					}
				} else {
					double[] d = SKY_RAYS[i];
					if (!this.blocked(x + d[0] * 1e-3, y + d[1] * 1e-3, z + d[2] * 1e-3, d[0], d[1], d[2], SKY_REACH, SKY_REACH * 3, false)) {
						open += SKY_WEIGHTS[i];
					}
				}
			}
			// Ray 12 goes straight up {0, 1, 0} in column (x, z) for SKY_REACH blocks.
			if (!this.verticalBlocked(x, y, z, SKY_REACH)) {
				open += SKY_WEIGHTS[angled];
			}
			sky = (float) (open / SKY_TOTAL_WEIGHT);
		}

		if (this.skySize >= this.skyGrowAt) {
			this.growSkyCache();
			keys = this.skyKeys;
			mask = this.skyMask;
			slot = skySlot(key, mask);
			while (keys[slot] != 0L) {
				slot = (slot + 1) & mask;
			}
		}
		keys[slot] = key;
		this.skyVals[slot] = sky;
		this.skySize++;
		return sky;
	}

	/**
	 * Where a corner's key starts in a table of {@code mask + 1} slots: the top bits of its product
	 * with the golden ratio, which every bit of the key moves. The low bits of a product only move
	 * with the low bits of the key, which are y and a little of x, so corners that differ in z all
	 * started in the same few slots and each lookup walked past the rest.
	 */
	private static int skySlot(long key, int mask) {
		return (int) (key * 0x9E3779B97F4A7C15L >>> 40) & mask;
	}

	private void growSkyCache() {
		long[] oldKeys = this.skyKeys;
		float[] oldVals = this.skyVals;
		int newCap = oldKeys.length << 1;
		long[] newKeys = new long[newCap];
		float[] newVals = new float[newCap];
		int newMask = newCap - 1;
		for (int i = 0; i < oldKeys.length; i++) {
			long k = oldKeys[i];
			if (k != 0L) {
				int s = skySlot(k, newMask);
				while (newKeys[s] != 0L) {
					s = (s + 1) & newMask;
				}
				newKeys[s] = k;
				newVals[s] = oldVals[i];
			}
		}
		this.skyKeys = newKeys;
		this.skyVals = newVals;
		this.skyMask = newMask;
		this.skyGrowAt = (newCap * 2) / 3;
	}

	/**
	 * Zero-floating-point exact sky ray check using precomputed integer voxel offsets for ray {@code i}.
	 */
	private boolean skyRayBlocked(int ray, int x, int y, int z) {
		final VoxelReader reader = this.reader;
		final boolean lifted = this.lifted;
		final int[] rx = SKY_OFF_X[ray];
		final int[] ry = SKY_OFF_Y[ray];
		final int[] rz = SKY_OFF_Z[ray];
		final int len = rx.length;
		final int top = lifted ? Math.min(this.rayTop, this.startY) : this.rayTop;
		final int minY = reader.minY();
		final int maxY = this.source.maxY();

		// Start cell (k = 0).
		int wx = x + rx[0];
		int wy = y + ry[0];
		int wz = z + rz[0];
		int chunkX = wx >> 4;
		int chunkZ = wz >> 4;
		VoxelReader.Decoded chunk = null;
		boolean chunkLoaded = false;
		int chunkTop = Integer.MAX_VALUE;
		int secY = Integer.MIN_VALUE;
		long[] mask = null;
		int secMaxLy = -1;
		if (wy < this.rayTop && wy >= minY && wy < maxY && (!lifted || wy < this.lid(wx, wz))) {
			chunk = reader.rayChunk(chunkX, chunkZ);
			chunkLoaded = true;
			if (chunk != null) {
				chunkTop = reader.chunkSolidTop(chunk);
				if (wy < chunkTop) {
					secY = wy >> 4;
					int sIdx = secY - chunk.minSectionY;
					if (sIdx >= 0 && sIdx < chunk.sectionCount) {
						mask = reader.solidMask(chunk, sIdx);
						secMaxLy = reader.sectionMaxLy(chunk, sIdx);
						int ly = wy & 15;
						if (ly <= secMaxLy) {
							int wi = (ly << 2) | ((wz & 15) >> 2);
							int bit = ((wz & 3) << 4) | (wx & 15);
							if (((mask[wi] >>> bit) & 1L) != 0L) {
								return true;
							}
						}
					}
				}
			}
		}

		for (int k = 1; k < len; k++) {
			wy = y + ry[k];
			if (wy >= top) {
				return false;
			}
			if (wy < minY) {
				continue;
			}
			if (wy >= maxY) {
				return false;
			}
			wx = x + rx[k];
			wz = z + rz[k];
			int ncx = wx >> 4;
			int ncz = wz >> 4;
			if (!chunkLoaded || ncx != chunkX || ncz != chunkZ) {
				chunkX = ncx;
				chunkZ = ncz;
				chunk = reader.rayChunk(chunkX, chunkZ);
				chunkLoaded = true;
				if (chunk == null) {
					return false;
				}
				chunkTop = reader.chunkSolidTop(chunk);
				secY = Integer.MIN_VALUE;
			} else if (chunk == null) {
				return false;
			}
			if (wy >= chunkTop) {
				continue;
			}
			int nsy = wy >> 4;
			if (nsy != secY) {
				secY = nsy;
				int sIdx = secY - chunk.minSectionY;
				if (sIdx < 0 || sIdx >= chunk.sectionCount) {
					secMaxLy = -1;
					continue;
				}
				mask = reader.solidMask(chunk, sIdx);
				secMaxLy = reader.sectionMaxLy(chunk, sIdx);
			}
			int ly = wy & 15;
			if (ly > secMaxLy) {
				continue;
			}
			int wi = (ly << 2) | ((wz & 15) >> 2);
			int bit = ((wz & 3) << 4) | (wx & 15);
			if (((mask[wi] >>> bit) & 1L) != 0L) {
				if (!lifted || wy < this.lid(wx, wz)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Exact fast check: whether every already-loaded chunk/4x4 supercolumn within {@link #SKY_REACH}
	 * of {@code (x, z)} has all solid blocks strictly below {@code y}. Only inspects already-cached
	 * chunks so it never loads any chunk that rays wouldn't touch.
	 */
	private boolean skyAllOpen(int x, int y, int z) {
		int x0 = x - 11;
		int x1 = x + 11;
		int z0 = z - 11;
		int z1 = z + 11;
		int cx0 = x0 >> 4;
		int cx1 = x1 >> 4;
		int cz0 = z0 >> 4;
		int cz1 = z1 >> 4;
		VoxelReader reader = this.reader;
		for (int cx = cx0; cx <= cx1; cx++) {
			int bx0 = Math.max(0, x0 - (cx << 4)) >> 2;
			int bx1 = Math.min(15, x1 - (cx << 4)) >> 2;
			for (int cz = cz0; cz <= cz1; cz++) {
				if (!reader.tryPeek(cx, cz)) {
					return false;
				}
				VoxelReader.Decoded ch = reader.peekedChunk;
				if (ch == null) {
					continue;
				}
				if (reader.chunkSolidTop(ch) <= y) {
					continue;
				}
				int[] quads = reader.quadSolidTop(ch);
				int bz0 = Math.max(0, z0 - (cz << 4)) >> 2;
				int bz1 = Math.min(15, z1 - (cz << 4)) >> 2;
				for (int qz = bz0; qz <= bz1; qz++) {
					int row = qz << 2;
					for (int qx = bx0; qx <= bx1; qx++) {
						if (quads[row | qx] > y) {
							return false;
						}
					}
				}
			}
		}
		return true;
	}

	/** Exact replacement for sky ray 12 ({0, 1, 0}): checks column (x, z) from y up to y + reach. */
	private boolean verticalBlocked(int x, int y, int z, int reach) {
		VoxelReader reader = this.reader;
		int minY = reader.minY();
		int maxY = this.source.maxY();
		boolean lifted = this.lifted;
		int lid = lifted ? this.lid(x, z) : Integer.MAX_VALUE;
		// Start cell y.
		if (y < this.rayTop && y >= minY && y < maxY && (!lifted || y < lid)) {
			VoxelReader.Decoded ch = reader.rayChunk(x >> 4, z >> 4);
			if (ch != null) {
				if (!lifted && y >= reader.colSolidTop(ch)[((z & 15) << 4) | (x & 15)]) {
					return false;
				}
				int sIdx = (y >> 4) - ch.minSectionY;
				if (sIdx >= 0 && sIdx < ch.sectionCount) {
					long[] m = reader.solidMask(ch, sIdx);
					int bit = ((z & 3) << 4) | (x & 15);
					if (((m[((y & 15) << 2) | ((z & 15) >> 2)] >>> bit) & 1L) != 0L) {
						return true;
					}
				}
			}
		}
		int top = lifted ? Math.min(this.rayTop, Math.min(this.startY, lid)) : this.rayTop;
		int yEnd = Math.min(y + reach, top - 1);
		if (yEnd < y + 1 || yEnd < minY) {
			return false;
		}
		VoxelReader.Decoded ch = reader.rayChunk(x >> 4, z >> 4);
		if (ch == null) {
			return false;
		}
		if (!lifted) {
			int colTop = reader.colSolidTop(ch)[((z & 15) << 4) | (x & 15)];
			if (colTop <= y + 1) {
				return false;
			}
			yEnd = Math.min(yEnd, colTop - 1);
		}
		int lz = z & 15;
		int lx = x & 15;
		int zWord = lz >> 2;
		int bit = ((lz & 3) << 4) | lx;
		int cy = Math.max(y + 1, minY);
		int secY = Integer.MIN_VALUE;
		long[] mask = null;
		int secMaxLy = -1;
		while (cy <= yEnd) {
			int nsy = cy >> 4;
			if (nsy != secY) {
				secY = nsy;
				int sIdx = secY - ch.minSectionY;
				if (sIdx < 0 || sIdx >= ch.sectionCount) {
					cy = (secY + 1) << 4;
					continue;
				}
				mask = reader.solidMask(ch, sIdx);
				secMaxLy = reader.sectionMaxLy(ch, sIdx);
				if (secMaxLy < (cy & 15)) {
					cy = (secY + 1) << 4;
					continue;
				}
				if (mask == VoxelReader.ALL_SOLID) {
					return true;
				}
			}
			int ly = cy & 15;
			if (ly > secMaxLy) {
				cy = (secY + 1) << 4;
				continue;
			}
			if (((mask[(ly << 2) | zWord] >>> bit) & 1L) != 0L) {
				return true;
			}
			cy++;
		}
		return false;
	}

	/**
	 * Walks from a point along a direction for up to {@code distance} blocks; true if a solid block
	 * is in the way. Without {@code shapes}, a block smaller than a cube blocks the way like a cube.
	 */
	private boolean blocked(double ox, double oy, double oz, double dx, double dy, double dz, double distance, int steps, boolean shapes) {
		return this.blocked(ox, oy, oz, dx, dy, dz, distance, steps, shapes, Integer.MIN_VALUE, this.rayTop);
	}

	private boolean blocked(
		double ox, double oy, double oz, double dx, double dy, double dz, double distance, int steps, boolean shapes, int minHitY, int maxHitY
	) {
		double ix = 1 / dx;
		double iy = 1 / dy;
		double iz = 1 / dz;
		int cx = (int) Math.floor(ox);
		int cy = (int) Math.floor(oy);
		int cz = (int) Math.floor(oz);
		final VoxelReader reader = this.reader;
		final boolean lifted = this.lifted;
		final int top = Math.min(maxHitY, lifted ? Math.min(this.rayTop, this.startY) : this.rayTop);
		final int minY = reader.minY();
		final int maxY = this.source.maxY();

		// Starting cell (cx, cy, cz): skip when minHitY proves start cell is strictly below first solid block.
		int chunkX = cx >> 4;
		int chunkZ = cz >> 4;
		VoxelReader.Decoded chunk = null;
		boolean chunkLoaded = false;
		int chunkTop = Integer.MAX_VALUE;
		if (cy >= minHitY && cy < this.rayTop && cy >= minY && cy < maxY && !(lifted && cy >= this.lid(cx, cz))) {
			chunk = reader.rayChunk(chunkX, chunkZ);
			chunkLoaded = true;
			if (chunk != null) {
				int sIdx = (cy >> 4) - chunk.minSectionY;
				if (sIdx >= 0 && sIdx < chunk.sectionCount) {
					long[] m = reader.solidMask(chunk, sIdx);
					int ly = cy & 15, lz = cz & 15, lx = cx & 15;
					int wi = (ly << 2) | (lz >> 2);
					int bit = ((lz & 3) << 4) | lx;
					if (((m[wi] >>> bit) & 1L) != 0L) {
						if (!shapes || ((reader.partialMask(chunk, sIdx)[wi] >>> bit) & 1L) == 0L
							|| this.meetsShape(cx, cy, cz, ox, oy, oz, dx, dy, dz, ix, iy, iz)) {
							return true;
						}
					}
				}
			}
		}

		if (dy <= 0) {
			return this.blockedSlow(ox, oy, oz, dx, dy, dz, ix, iy, iz, cx, cy, cz, distance, steps, shapes, top);
		}

		final int stepX = dx > 0 ? 1 : -1;
		final int stepZ = dz > 0 ? 1 : -1;
		final double tDeltaX = dx == 0 ? Double.MAX_VALUE : Math.abs(ix);
		final double tDeltaY = Math.abs(iy);
		final double tDeltaZ = dz == 0 ? Double.MAX_VALUE : Math.abs(iz);
		double tMaxX = dx == 0 ? Double.MAX_VALUE : (dx > 0 ? cx + 1 - ox : ox - cx) * tDeltaX;
		double tMaxY = (cy + 1 - oy) * tDeltaY;
		double tMaxZ = dz == 0 ? Double.MAX_VALUE : (dz > 0 ? cz + 1 - oz : oz - cz) * tDeltaZ;

		int stepCount = 0;
		if (minHitY > cy) {
			// Exact O(1) jump straight to the first layer with any solid block in the sun cone!
			int remY = minHitY - cy;
			double tExitY = tMaxY + (remY - 1) * tDeltaY;
			if (tExitY > distance) {
				return false;
			}
			int kx = 0;
			if (dx != 0 && tMaxX < tExitY) {
				kx = (int) ((tExitY - tMaxX) / tDeltaX) + 1;
				while (kx > 0 && tMaxX + (kx - 1) * tDeltaX >= tExitY) kx--;
				while (tMaxX + kx * tDeltaX < tExitY) kx++;
			}
			int kz = 0;
			if (dz != 0 && tMaxZ <= tExitY) {
				kz = (int) ((tExitY - tMaxZ) / tDeltaZ) + 1;
				while (kz > 0 && tMaxZ + (kz - 1) * tDeltaZ > tExitY) kz--;
				while (tMaxZ + kz * tDeltaZ <= tExitY) kz++;
			}
			stepCount = kx + remY + kz;
			if (stepCount > steps) {
				return false;
			}
			cx += kx * stepX; tMaxX += kx * tDeltaX;
			cy = minHitY; tMaxY += remY * tDeltaY;
			cz += kz * stepZ; tMaxZ += kz * tDeltaZ;
		} else {
			stepCount = 1;
			if (stepCount > steps) {
				return false;
			}
			if (tMaxX < tMaxY && tMaxX < tMaxZ) {
				if (tMaxX > distance) return false;
				cx += stepX;
				tMaxX += tDeltaX;
			} else if (tMaxY < tMaxZ) {
				if (tMaxY > distance) return false;
				cy++;
				tMaxY += tDeltaY;
			} else {
				if (tMaxZ > distance) return false;
				cz += stepZ;
				tMaxZ += tDeltaZ;
			}
		}
		if (cy >= top) {
			return false;
		}

		int secY = Integer.MIN_VALUE;
		long[] mask = null;
		long[] partial = null;
		int secMaxLy = -1;

		while (true) {
			if (cy < minY) {
				// Below the world: reader.solid returns 0 without consulting chunks.
				int remY = minY - cy;
				double tExitY = tMaxY + (remY - 1) * tDeltaY;
				if (tExitY > distance) return false;
				int ky = remY;
				int kx = 0;
				if (dx != 0 && tMaxX < tExitY) {
					kx = (int) ((tExitY - tMaxX) / tDeltaX) + 1;
					while (kx > 0 && tMaxX + (kx - 1) * tDeltaX >= tExitY) kx--;
					while (tMaxX + kx * tDeltaX < tExitY) kx++;
				}
				int kz = 0;
				if (dz != 0 && tMaxZ <= tExitY) {
					kz = (int) ((tExitY - tMaxZ) / tDeltaZ) + 1;
					while (kz > 0 && tMaxZ + (kz - 1) * tDeltaZ > tExitY) kz--;
					while (tMaxZ + kz * tDeltaZ <= tExitY) kz++;
				}
				stepCount += kx + ky + kz;
				if (stepCount > steps) return false;
				cx += kx * stepX; tMaxX += kx * tDeltaX;
				cy += ky; tMaxY += ky * tDeltaY;
				cz += kz * stepZ; tMaxZ += kz * tDeltaZ;
				if (cy >= top) return false;
				continue;
			}
			if (cy >= maxY) {
				return false;
			}

			int ncx = cx >> 4;
			int ncz = cz >> 4;
			if (!chunkLoaded || ncx != chunkX || ncz != chunkZ) {
				chunkX = ncx;
				chunkZ = ncz;
				chunk = reader.rayChunk(chunkX, chunkZ);
				chunkLoaded = true;
				if (chunk == null) {
					return false;
				}
				chunkTop = reader.chunkSolidTop(chunk);
				secY = Integer.MIN_VALUE;
			} else if (chunk == null) {
				return false;
			} else if (chunkTop == Integer.MAX_VALUE) {
				chunkTop = reader.chunkSolidTop(chunk);
			}

			// Above every solid block in this chunk: jump straight out of chunk in X/Z in O(1).
			if (cy >= chunkTop) {
				if (dx == 0 && dz == 0) {
					return false;
				}
				int remX = dx == 0 ? Integer.MAX_VALUE : (stepX > 0 ? ((chunkX << 4) + 16 - cx) : (cx - (chunkX << 4) + 1));
				int remZ = dz == 0 ? Integer.MAX_VALUE : (stepZ > 0 ? ((chunkZ << 4) + 16 - cz) : (cz - (chunkZ << 4) + 1));
				double tExitX = dx == 0 ? Double.MAX_VALUE : tMaxX + (remX - 1) * tDeltaX;
				double tExitZ = dz == 0 ? Double.MAX_VALUE : tMaxZ + (remZ - 1) * tDeltaZ;
				if (tExitX < tExitZ) {
					if (tExitX > distance) return false;
					int kx = remX;
					int ky = 0;
					if (tMaxY <= tExitX) {
						ky = (int) ((tExitX - tMaxY) / tDeltaY) + 1;
						while (ky > 0 && tMaxY + (ky - 1) * tDeltaY > tExitX) ky--;
						while (tMaxY + ky * tDeltaY <= tExitX) ky++;
					}
					int kz = 0;
					if (dz != 0 && tMaxZ <= tExitX) {
						kz = (int) ((tExitX - tMaxZ) / tDeltaZ) + 1;
						while (kz > 0 && tMaxZ + (kz - 1) * tDeltaZ > tExitX) kz--;
						while (tMaxZ + kz * tDeltaZ <= tExitX) kz++;
					}
					stepCount += kx + ky + kz;
					if (stepCount > steps) return false;
					cx += kx * stepX; tMaxX += kx * tDeltaX;
					cy += ky; tMaxY += ky * tDeltaY;
					cz += kz * stepZ; tMaxZ += kz * tDeltaZ;
				} else {
					if (tExitZ > distance) return false;
					int kz = remZ;
					int kx = 0;
					if (dx != 0 && tMaxX < tExitZ) {
						kx = (int) ((tExitZ - tMaxX) / tDeltaX) + 1;
						while (kx > 0 && tMaxX + (kx - 1) * tDeltaX >= tExitZ) kx--;
						while (tMaxX + kx * tDeltaX < tExitZ) kx++;
					}
					int ky = 0;
					if (tMaxY < tExitZ) {
						ky = (int) ((tExitZ - tMaxY) / tDeltaY) + 1;
						while (ky > 0 && tMaxY + (ky - 1) * tDeltaY >= tExitZ) ky--;
						while (tMaxY + ky * tDeltaY < tExitZ) ky++;
					}
					stepCount += kx + ky + kz;
					if (stepCount > steps) return false;
					cx += kx * stepX; tMaxX += kx * tDeltaX;
					cy += ky; tMaxY += ky * tDeltaY;
					cz += kz * stepZ; tMaxZ += kz * tDeltaZ;
				}
				if (cy >= top) return false;
				continue;
			}

			int nsy = cy >> 4;
			if (nsy != secY) {
				secY = nsy;
				int sIdx = secY - chunk.minSectionY;
				if (sIdx < 0) {
					mask = VoxelReader.NOTHING_SOLID;
					partial = VoxelReader.NOTHING_SOLID;
					secMaxLy = -1;
				} else if (sIdx >= chunk.sectionCount) {
					return false;
				} else {
					mask = reader.solidMask(chunk, sIdx);
					partial = reader.partialMask(chunk, sIdx);
					secMaxLy = reader.sectionMaxLy(chunk, sIdx);
				}
			}

			// Empty section or above highest solid layer in section: jump straight out of section in O(1).
			if ((cy & 15) > secMaxLy) {
				int remX = dx == 0 ? Integer.MAX_VALUE : (stepX > 0 ? ((chunkX << 4) + 16 - cx) : (cx - (chunkX << 4) + 1));
				int remY = ((secY << 4) + 16) - cy;
				int remZ = dz == 0 ? Integer.MAX_VALUE : (stepZ > 0 ? ((chunkZ << 4) + 16 - cz) : (cz - (chunkZ << 4) + 1));
				double tExitX = dx == 0 ? Double.MAX_VALUE : tMaxX + (remX - 1) * tDeltaX;
				double tExitY = tMaxY + (remY - 1) * tDeltaY;
				double tExitZ = dz == 0 ? Double.MAX_VALUE : tMaxZ + (remZ - 1) * tDeltaZ;
				if (tExitX < tExitY && tExitX < tExitZ) {
					if (tExitX > distance) return false;
					int kx = remX;
					int ky = 0;
					if (tMaxY <= tExitX) {
						ky = (int) ((tExitX - tMaxY) / tDeltaY) + 1;
						while (ky > 0 && tMaxY + (ky - 1) * tDeltaY > tExitX) ky--;
						while (tMaxY + ky * tDeltaY <= tExitX) ky++;
					}
					int kz = 0;
					if (dz != 0 && tMaxZ <= tExitX) {
						kz = (int) ((tExitX - tMaxZ) / tDeltaZ) + 1;
						while (kz > 0 && tMaxZ + (kz - 1) * tDeltaZ > tExitX) kz--;
						while (tMaxZ + kz * tDeltaZ <= tExitX) kz++;
					}
					stepCount += kx + ky + kz;
					if (stepCount > steps) return false;
					cx += kx * stepX; tMaxX += kx * tDeltaX;
					cy += ky; tMaxY += ky * tDeltaY;
					cz += kz * stepZ; tMaxZ += kz * tDeltaZ;
				} else if (tExitY < tExitZ) {
					if (tExitY > distance) return false;
					int ky = remY;
					int kx = 0;
					if (dx != 0 && tMaxX < tExitY) {
						kx = (int) ((tExitY - tMaxX) / tDeltaX) + 1;
						while (kx > 0 && tMaxX + (kx - 1) * tDeltaX >= tExitY) kx--;
						while (tMaxX + kx * tDeltaX < tExitY) kx++;
					}
					int kz = 0;
					if (dz != 0 && tMaxZ <= tExitY) {
						kz = (int) ((tExitY - tMaxZ) / tDeltaZ) + 1;
						while (kz > 0 && tMaxZ + (kz - 1) * tDeltaZ > tExitY) kz--;
						while (tMaxZ + kz * tDeltaZ <= tExitY) kz++;
					}
					stepCount += kx + ky + kz;
					if (stepCount > steps) return false;
					cx += kx * stepX; tMaxX += kx * tDeltaX;
					cy += ky; tMaxY += ky * tDeltaY;
					cz += kz * stepZ; tMaxZ += kz * tDeltaZ;
				} else {
					if (tExitZ > distance) return false;
					int kz = remZ;
					int kx = 0;
					if (dx != 0 && tMaxX < tExitZ) {
						kx = (int) ((tExitZ - tMaxX) / tDeltaX) + 1;
						while (kx > 0 && tMaxX + (kx - 1) * tDeltaX >= tExitZ) kx--;
						while (tMaxX + kx * tDeltaX < tExitZ) kx++;
					}
					int ky = 0;
					if (tMaxY < tExitZ) {
						ky = (int) ((tExitZ - tMaxY) / tDeltaY) + 1;
						while (ky > 0 && tMaxY + (ky - 1) * tDeltaY >= tExitZ) ky--;
						while (tMaxY + ky * tDeltaY < tExitZ) ky++;
					}
					stepCount += kx + ky + kz;
					if (stepCount > steps) return false;
					cx += kx * stepX; tMaxX += kx * tDeltaX;
					cy += ky; tMaxY += ky * tDeltaY;
					cz += kz * stepZ; tMaxZ += kz * tDeltaZ;
				}
				if (cy >= top) return false;
				continue;
			}

			if (mask == VoxelReader.ALL_SOLID && !lifted && (!shapes || partial == VoxelReader.NOTHING_SOLID)) {
				if (shapes) {
					this.cacheShadowBlocker(((int) Math.floor(ox)) >> 4, ((int) Math.floor(oz)) >> 4, cx, cy, cz);
				}
				return true;
			}

			// Tight section-local bitmask DDA loop.
			int lx = cx & 15;
			int ly = cy & 15;
			int lz = cz & 15;
			final int baseX = chunkX << 4;
			final int baseY = secY << 4;
			final int baseZ = chunkZ << 4;
			final boolean hasPartial = shapes && partial != VoxelReader.NOTHING_SOLID;
			while (true) {
				int wi = (ly << 2) | (lz >> 2);
				int bit = ((lz & 3) << 4) | lx;
				if (((mask[wi] >>> bit) & 1L) != 0L) {
					int wx = baseX + lx;
					int wy = baseY + ly;
					int wz = baseZ + lz;
					if (!lifted || wy < this.lid(wx, wz)) {
						boolean isFull = !hasPartial || ((partial[wi] >>> bit) & 1L) == 0L;
						if (isFull || this.meetsShape(wx, wy, wz, ox, oy, oz, dx, dy, dz, ix, iy, iz)) {
							if (shapes && isFull) {
								this.cacheShadowBlocker(((int) Math.floor(ox)) >> 4, ((int) Math.floor(oz)) >> 4, wx, wy, wz);
							}
							return true;
						}
					}
				}
				if (++stepCount > steps) {
					return false;
				}
				if (tMaxX < tMaxY && tMaxX < tMaxZ) {
					if (tMaxX > distance) return false;
					lx += stepX;
					tMaxX += tDeltaX;
					if ((lx & ~15) != 0) {
						cx = baseX + lx;
						cy = baseY + ly;
						cz = baseZ + lz;
						break;
					}
				} else if (tMaxY < tMaxZ) {
					if (tMaxY > distance) return false;
					ly++;
					tMaxY += tDeltaY;
					int wy = baseY + ly;
					if (wy >= top) return false;
					if (ly > secMaxLy || wy >= chunkTop) {
						cx = baseX + lx;
						cy = wy;
						cz = baseZ + lz;
						break;
					}
				} else {
					if (tMaxZ > distance) return false;
					lz += stepZ;
					tMaxZ += tDeltaZ;
					if ((lz & ~15) != 0) {
						cx = baseX + lx;
						cy = baseY + ly;
						cz = baseZ + lz;
						break;
					}
				}
			}
		}
	}

	/** General fallback when dy <= 0 (not used by sun or sky rays). */
	private boolean blockedSlow(
		double ox, double oy, double oz, double dx, double dy, double dz, double ix, double iy, double iz,
		int cx, int cy, int cz, double distance, int steps, boolean shapes, int top
	) {
		int stepX = dx > 0 ? 1 : -1;
		int stepY = dy > 0 ? 1 : -1;
		int stepZ = dz > 0 ? 1 : -1;
		double tDeltaX = dx == 0 ? Double.MAX_VALUE : Math.abs(ix);
		double tDeltaY = dy == 0 ? Double.MAX_VALUE : Math.abs(iy);
		double tDeltaZ = dz == 0 ? Double.MAX_VALUE : Math.abs(iz);
		double tMaxX = dx == 0 ? Double.MAX_VALUE : (dx > 0 ? cx + 1 - ox : ox - cx) * tDeltaX;
		double tMaxY = dy == 0 ? Double.MAX_VALUE : (dy > 0 ? cy + 1 - oy : oy - cy) * tDeltaY;
		double tMaxZ = dz == 0 ? Double.MAX_VALUE : (dz > 0 ? cz + 1 - oz : oz - cz) * tDeltaZ;
		for (int i = 0; i < steps; i++) {
			if (Math.min(tMaxX, Math.min(tMaxY, tMaxZ)) > distance) {
				return false;
			}
			if (tMaxX < tMaxY && tMaxX < tMaxZ) {
				cx += stepX;
				tMaxX += tDeltaX;
			} else if (tMaxY < tMaxZ) {
				cy += stepY;
				tMaxY += tDeltaY;
			} else {
				cz += stepZ;
				tMaxZ += tDeltaZ;
			}
			if (cy >= top) {
				return false;
			}
			int solid = this.reader.solid(cx, cy, cz);
			if (solid == VoxelReader.UNKNOWN) {
				return false;
			}
			if (this.lifted && solid > 0 && cy >= this.lid(cx, cz)) {
				continue;
			}
			if (solid == 1 || solid == 2 && (!shapes || this.meetsShape(cx, cy, cz, ox, oy, oz, dx, dy, dz, ix, iy, iz))) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether a ray from (ox, oy, oz) along (dx, dy, dz) meets the solid block in this cell: always
	 * for a full cube, and for a smaller block only if it crosses one of its boxes.
	 */
	boolean meetsShape(int cx, int cy, int cz, double ox, double oy, double oz, double dx, double dy, double dz, double ix, double iy, double iz) {
		int id = this.reader.state(cx, cy, cz);
		int shape = id < 0 ? 0 : this.looks.shape[id];
		if (shape == 0) {
			return true;
		}
		float[] boxes = this.looks.shapes[shape];
		double px = ox - cx;
		double py = oy - cy;
		double pz = oz - cz;
		for (int i = 0; i < boxes.length; i += 6) {
			double near = 0;
			double far = Double.MAX_VALUE;
			for (int axis = 0; axis < 3 && near <= far; axis++) {
				double p = axis == 0 ? px : axis == 1 ? py : pz;
				double d = axis == 0 ? dx : axis == 1 ? dy : dz;
				double inv = axis == 0 ? ix : axis == 1 ? iy : iz;
				double min = boxes[i + axis];
				double max = boxes[i + 3 + axis];
				if (d == 0) {
					if (p < min || p > max) {
						far = -1;
					}
				} else {
					double t0 = (min - p) * inv;
					double t1 = (max - p) * inv;
					near = Math.max(near, Math.min(t0, t1));
					far = Math.min(far, Math.max(t0, t1));
				}
			}
			if (near <= far) {
				return true;
			}
		}
		return false;
	}

	// Where the last enterShape call met the boxes: the ray distance, and whether through a top face.
	double shapeT;
	boolean shapeTop;

	/**
	 * Whether a camera ray crossing cell ({@code by}, {@code bz}) between {@code tIn} and
	 * {@code tOut} meets one of a block's boxes, and where first. The ray runs {@code fx} across the
	 * cell, heading down and north; {@code inTop} says whether it came into the cell from above.
	 */
	boolean enterShape(float[] boxes, double fx, double y0, double z0, int by, int bz, double tIn, double tOut, boolean inTop) {
		double best = Double.MAX_VALUE;
		for (int i = 0; i < boxes.length; i += 6) {
			if (fx < boxes[i] || fx >= boxes[i + 3]) {
				continue;
			}
			double tTop = (y0 - by - boxes[i + 4]) / this.sin;
			double tSouth = (z0 - bz - boxes[i + 5]) / this.cos;
			double enter = Math.max(tIn, Math.max(tTop, tSouth));
			double exit = Math.min(tOut, Math.min((y0 - by - boxes[i + 1]) / this.sin, (z0 - bz - boxes[i + 2]) / this.cos));
			if (enter < exit && enter < best) {
				best = enter;
				// A box flush with the cell's side is met where the ray came into the cell.
				this.shapeTop = enter == tIn ? inTop : tTop >= tSouth;
			}
		}
		this.shapeT = best;
		return best != Double.MAX_VALUE;
	}

	boolean occludes(int x, int y, int z) {
		return this.reader.solid(x, y, z) > 0;
	}

	static float corner(boolean side1, boolean side2, boolean diagonal) {
		if (side1 && side2) {
			return AO_LEVELS[0];
		}
		return AO_LEVELS[3 - (side1 ? 1 : 0) - (side2 ? 1 : 0) - (diagonal ? 1 : 0)];
	}

	/** {@code a b} on the first row, {@code c d} on the second. */
	static float bilinear(float a, float b, float c, float d, double fx, double fy) {
		float top = (float) (a + (b - a) * fx);
		float bottom = (float) (c + (d - c) * fx);
		return (float) (top + (bottom - top) * fy);
	}

	private static float luminance(float r, float g, float b) {
		return 0.2126F * r + 0.7152F * g + 0.0722F * b;
	}

	/** -1..1, fixed per block position. */
	static float blockNoise(int x, int y, int z) {
		int h = x * 73_856_093 ^ y * 19_349_663 ^ z * 83_492_791;
		h ^= h >>> 13;
		h *= 0x5bd1e995;
		h ^= h >>> 15;
		return ((h & 0xFFFF) / 32767.5F) - 1;
	}

	private int abgr(float r, float g, float b, int alpha) {
		return abgr(this.style, r, g, b, alpha);
	}

	/** Linear light graded by the style, as an sRGB ABGR pixel. */
	static int abgr(MapStyle style, float r, float g, float b, int alpha) {
		float saturation = style.saturation();
		float exposure = style.exposure();
		float l = luminance(r, g, b);
		r = (l + (r - l) * saturation) * exposure;
		g = (l + (g - l) * saturation) * exposure;
		b = (l + (b - l) * saturation) * exposure;
		int ri = LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (r * 4095)))];
		int gi = LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (g * 4095)))];
		int bi = LINEAR_TO_SRGB[Math.min(4095, Math.max(0, (int) (b * 4095)))];
		return (alpha << 24) | (bi << 16) | (gi << 8) | ri;
	}

	private static byte[] coverage(int[] pixels, int width, int height) {
		int cellPixels = Projection.TILE_PIXELS / Projection.COVERAGE_CELLS;
		int cellsX = width / cellPixels;
		int cellsY = height / cellPixels;
		byte[] out = new byte[cellsX * cellsY];
		for (int cy = 0; cy < cellsY; cy++) {
			for (int cx = 0; cx < cellsX; cx++) {
				int sum = 0;
				for (int y = 0; y < cellPixels; y++) {
					int row = (cy * cellPixels + y) * width + cx * cellPixels;
					for (int x = 0; x < cellPixels; x++) {
						sum += pixels[row + x] >>> 24;
					}
				}
				out[cy * cellsX + cx] = (byte) (sum / (cellPixels * cellPixels));
			}
		}
		return out;
	}
}
