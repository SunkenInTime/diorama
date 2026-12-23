package dev.diorama.bake;

import dev.diorama.MapStyle;
import dev.diorama.Projection;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Draws a whole sky-view tile in the default style, to the same pixels as {@link TileBaker}'s ray
 * by ray tracing in less than half the time. {@link #of} says which bakes it can draw; the tracer
 * does the rest, and everything the two can share (colours, shapes, light, outlines) is the tracer's.
 *
 * <p>What makes it faster:
 * <ul>
 * <li>The camera faces due north, so a ray never leaves its block column, and the four pixels
 * across a block share one walk. Going down the picture, the first ground a column's rays meet only
 * moves south, so finding it is a pointer that never goes back ({@link #stops}); the floor under
 * water is found the same way ({@link #floors}).
 * <li>Rays to the sky and the sun read one bit a block from a box of the world around the tile
 * ({@link #solid}), sixteen blocks to a word, so the sky is looked up for 256 corners at once.
 * <li>A height per column says from where up nothing can shade it ({@link #clear}), which is most
 * ground. Elsewhere, the block that threw the last shadow is tried first.
 * </ul>
 *
 * <p>Chunks and their sections go into the box when a ray first needs them, so a bake reads about
 * the chunks a traced one does. Everything here lasts one bake.
 */
final class ColumnBaker {
	private static final int SIZE = Projection.TILE_PIXELS;
	/** The picture with the pixel of border that outlines compare with. */
	private static final int EDGE = SIZE + 2;
	private static final int PER_BLOCK = Projection.PIXELS_PER_UNIT;
	private static final int SAMPLES = TileBaker.SAMPLES.length;
	/** Chunks across the box: two west of the tile, where its shadows come from, eight in it, one east, and an empty one for reads past that. */
	private static final int ACROSS = 12;
	private static final int WIDTH = ACROSS * 16;
	/** Blocks of the box west of the tile. */
	private static final int WEST = 32;
	/** Most words the box may take: any tile of a world of ordinary height fits, and 8 MB is the most a bake holds for it. */
	private static final int MOST_WORDS = 1 << 22;
	/** Below any height. */
	private static final int NONE = Short.MIN_VALUE;
	private static final double SHADOW_DISTANCE = TileBaker.SHADOW_DISTANCE;

	private static final int SKY_RAYS = TileBaker.SKY_RAYS.length;
	/** What a patch of {@link #sky} takes: a word for each of its 16 rows, for each ray. */
	private static final int PATCH = SKY_RAYS * 16;
	/** The cells each sky ray crosses from a block corner, as x, y, z offsets, and the same for corners at x 0, where a ray due north or south leans over to the west by a rounding error. */
	private static final int[][] SKY_CELLS = new int[SKY_RAYS][];
	private static final int[][] SKY_CELLS_AT_0 = new int[SKY_RAYS][];
	/** The share of the sky seen, by which rays are blocked. */
	private static final float[] SKY_SEEN = new float[1 << SKY_RAYS];
	/**
	 * The columns a shadow on a column can come from in the default style, two entries each: where
	 * they are from it in a table {@link #WIDTH} wide, and 16 times the least a ray has climbed by there.
	 */
	private static final int[] SHADERS;
	/** How far south a shadow can come from. */
	private static final int SHADERS_SOUTH = 19;

	static {
		for (int i = 0; i < SKY_RAYS; i++) {
			SKY_CELLS[i] = skyCells(1024, TileBaker.SKY_RAYS[i]);
			SKY_CELLS_AT_0[i] = skyCells(0, TileBaker.SKY_RAYS[i]);
		}
		for (int blocked = 0; blocked < SKY_SEEN.length; blocked++) {
			double open = 0;
			double total = 0;
			for (int i = 0; i < SKY_RAYS; i++) {
				if ((blocked >> i & 1) == 0) {
					open += TileBaker.SKY_WEIGHTS[i];
				}
				total += TileBaker.SKY_WEIGHTS[i];
			}
			SKY_SEEN[blocked] = (float) (open / total);
		}
		double elevation = Math.toRadians(MapStyle.DEFAULT.sunElevation());
		double sunX = -Math.cos(elevation) * TileBaker.SUN_AZIMUTH_X;
		double sunZ = Math.cos(elevation) * TileBaker.SUN_AZIMUTH_Z;
		// The nudges move the sun by at most this much either way.
		double nudge = 0.03;
		int west = 31;
		int[] shaders = new int[west * SHADERS_SOUTH * 2];
		int n = 0;
		for (int z = 0; z < SHADERS_SOUTH; z++) {
			for (int x = 0; x < west; x++) {
				double enter = Math.max((x - 1) / (sunX + nudge), (z - 1) / (sunZ + nudge));
				double leave = Math.min((x + 1) / (sunX - nudge), (z + 1) / (sunZ - nudge));
				if (enter <= leave && enter <= SHADOW_DISTANCE) {
					shaders[n++] = z * WIDTH - x;
					shaders[n++] = (int) Math.floor(Math.max(0, enter * Math.sin(elevation) * 16 - 0.01));
				}
			}
		}
		SHADERS = Arrays.copyOf(shaders, n);
	}

	/** The cells a ray from the corner at {@code x} crosses, stepped as {@link TileBaker} steps it. */
	private static int[] skyCells(int x, double[] d) {
		int base = 1024;
		double ox = x + d[0] * 1e-3;
		double oy = base + d[1] * 1e-3;
		double oz = base + d[2] * 1e-3;
		int cx = (int) Math.floor(ox);
		int cy = (int) Math.floor(oy);
		int cz = (int) Math.floor(oz);
		double tDeltaX = d[0] == 0 ? Double.MAX_VALUE : Math.abs(1 / d[0]);
		double tDeltaY = 1 / d[1];
		double tDeltaZ = d[2] == 0 ? Double.MAX_VALUE : Math.abs(1 / d[2]);
		double tMaxX = d[0] == 0 ? Double.MAX_VALUE : (d[0] > 0 ? cx + 1 - ox : ox - cx) * tDeltaX;
		double tMaxY = (cy + 1 - oy) * tDeltaY;
		double tMaxZ = d[2] == 0 ? Double.MAX_VALUE : (d[2] > 0 ? cz + 1 - oz : oz - cz) * tDeltaZ;
		int steps = TileBaker.SKY_REACH * 3;
		int[] cells = new int[(steps + 1) * 3];
		int n = 0;
		for (int step = 0; ; step++) {
			cells[n++] = cx - x;
			cells[n++] = cy - base;
			cells[n++] = cz - base;
			if (step == steps || Math.min(tMaxX, Math.min(tMaxY, tMaxZ)) > TileBaker.SKY_REACH) {
				return Arrays.copyOf(cells, n);
			}
			if (tMaxX < tMaxY && tMaxX < tMaxZ) {
				cx += d[0] > 0 ? 1 : -1;
				tMaxX += tDeltaX;
			} else if (tMaxY < tMaxZ) {
				cy++;
				tMaxY += tDeltaY;
			} else {
				cz += d[2] > 0 ? 1 : -1;
				tMaxZ += tDeltaZ;
			}
		}
	}

	/** A block's face: its colour, and the shade and open sky at its corners. Rays land on the same one many times. */
	private static final class Face {
		int by = Integer.MIN_VALUE;
		int bz;
		boolean top;
		float r;
		float g;
		float b;
		float ao00;
		float ao10;
		float ao01;
		float ao11;
		float sky00;
		float sky10;
		float sky01;
		float sky11;
		/** Whether all four corners are alike. */
		boolean flat;
		int blockLight;
	}

	private final TileBaker baker;
	private final VoxelReader reader;
	private final byte[] kinds;
	private final double sin;
	private final double cos;
	private final double invSin;
	private final double invCos;
	private final double sunX;
	private final double sunY;
	private final double sunZ;
	private final double minV;
	private final int minU;
	private final int minY;
	private final int startY;
	/**
	 * One above the highest block there is, where rays to the sky and the sun end. A chunk that came
	 * after the bake asked can be taller: like the tracer's, those rays leave out what stands above,
	 * and only corner shade counts the layer right here.
	 */
	private final int top;

	// The box: its first block, and its size south.
	private final int x0;
	private final int y0;
	private final int z0;
	private final int deep;
	private final int rows;
	/** Whether each block is solid, sixteen along x to a word, by {@code (y * ACROSS + chunk across) * deep + z}. */
	private final short[] solid;
	/** All ones where the map has the chunk, by {@code chunk across * deep + z}; filled in with the chunk. */
	private final short[] here;

	// Per chunk of the box, by row * ACROSS + chunk across.
	private final VoxelReader.@Nullable Decoded[] chunks;
	private final boolean[] looked;
	/** The lowest section (by world y) already in the box. */
	private final int[] filled;
	/** The lowest section from which up everything its shadows and sky read is in the box. */
	private final int[] ready;
	/** Whether the map lacks a chunk among those. */
	private final boolean[] gaps;

	/** Per column of the box: one above its highest solid block. */
	private final int[] stop;
	/** Per column: 16 times the height from which nothing stands between it and the sun. */
	private final int[] clear;
	/** Per column: the height from which nothing that could shade it stands any higher. */
	private final int[] above;

	/** Per chunk and height: one past where its corners' patch of {@link #sky} is, 0 where it isn't made. */
	private final int[] skyAt;
	/** Which sky rays are blocked from each corner, a bit a corner along x: patches of {@link #PATCH}. The first is all open. */
	private short[] sky = new short[1 << 14];
	private int skyLength = PATCH;
	private final int[] blocked = new int[16];
	private final int[] alive = new int[16];

	// Per sample row of the picture: its map row, and where its rays start.
	private final double[] rowV = new double[EDGE * SAMPLES];
	private final double[] rowZ = new double[EDGE * SAMPLES];
	private final int[] rowBlock = new int[EDGE * SAMPLES];

	// The chunks north to south through the block column being drawn, null where the map has none.
	private int columnChunk = -1;
	private final VoxelReader.@Nullable Decoded[] column;
	/** Per chunk of the column and block of it, the height from which up there's only air; null until loaded. */
	private final int[] @Nullable [] open;
	/** The same, from which up there's only air and water. */
	private final int[] @Nullable [] bed;
	private int lx;

	/** The columns whose ground a ray can meet first, from the south, and the map rows past which each one is. */
	private final int[] stops;
	private final double[] stopV;
	/** The same for the ground under water. */
	private final int[] floors;
	private final double[] floorV;

	private final Face face = new Face();
	private final Face water = new Face();
	/** The last whole cube a ray landed on. */
	private int cubeY;
	private int cubeZ;
	private int cubeId;
	/** The whole cube that last threw a shadow. */
	private int darkX;
	private int darkY = Integer.MIN_VALUE / 2;
	private int darkZ;

	// The pixels across the block being drawn, summed over their samples.
	private final float[] sumR = new float[PER_BLOCK];
	private final float[] sumG = new float[PER_BLOCK];
	private final float[] sumB = new float[PER_BLOCK];
	private final float[] sumDepth = new float[PER_BLOCK];
	private final float[] sumWater = new float[PER_BLOCK];
	private final int[] sumLight = new int[PER_BLOCK];
	private final int[] known = new int[PER_BLOCK];
	private final float[] floorR = new float[PER_BLOCK];
	private final float[] floorG = new float[PER_BLOCK];
	private final float[] floorB = new float[PER_BLOCK];
	private final boolean[] dark = new boolean[PER_BLOCK];
	private final float[] light = new float[3];

	/** Whether the pixels being drawn are in the picture: the border around it only needs their depth. */
	private boolean seen;
	private boolean wantLight;
	private int @Nullable [] ground;
	private int groundRow;

	// The ray: its block, how far along it is, when it next crosses into another, and what it met.
	private int sample;
	private double rayZ;
	private int by;
	private int bz;
	private double t;
	private double tMaxY;
	private double tMaxZ;
	private boolean enteredTop;
	private float overR;
	private float overG;
	private float overB;
	private float through;
	private int waterId;
	private double waterT;
	private int waterY;
	private int waterZ;
	private int floorZ;

	/**
	 * For a bake of the whole tile that this can draw, else null: the sky view of a world of
	 * ordinary height without a roof, in the default style, four samples a pixel, without overlays.
	 */
	static @Nullable ColumnBaker of(TileBaker baker, boolean fourSamples) {
		if (baker.lit || baker.tallBuilds() || !fourSamples || baker.key.lod() != 0 || !baker.style.looksLike(MapStyle.DEFAULT)) {
			return null;
		}
		// Without land in reach rays start at the world's top, over the box: a chunk that came since could be hit up there.
		if (baker.rayTop < baker.startY) {
			return null;
		}
		double sin = baker.sin;
		double cos = baker.cos;
		double minV = baker.key.minV();
		int minY = baker.limitY;
		// A chunk past what rays can land on for the sky to the north, and two for shadows from the south.
		int firstRow = ((int) Math.floor((minV - 1 + minY * cos) / sin) - 1 >> 4) - 1;
		int lastRow = ((int) Math.floor((minV + Projection.TILE_UNITS + 1 + baker.startY * cos) / sin) + 1 >> 4) + 2;
		int rows = lastRow - firstRow + 1;
		// A layer of nothing under the world, and the one over its highest block.
		int tall = baker.rayTop - minY + 2;
		return (long) tall * rows * 16 * ACROSS > MOST_WORDS ? null : new ColumnBaker(baker, firstRow, rows, tall);
	}

	private ColumnBaker(TileBaker baker, int firstRow, int rows, int tall) {
		this.baker = baker;
		this.reader = baker.reader;
		this.kinds = baker.looks.kind;
		this.sin = baker.sin;
		this.cos = baker.cos;
		this.invSin = baker.invSin;
		this.invCos = baker.invCos;
		this.sunX = baker.sunX;
		this.sunY = baker.sunY;
		this.sunZ = baker.sunZ;
		this.minU = (int) baker.key.minU();
		this.minV = baker.key.minV();
		this.minY = baker.limitY;
		this.startY = baker.startY;
		this.top = baker.rayTop;
		this.x0 = this.minU - WEST;
		this.y0 = this.minY - 1;
		this.z0 = firstRow << 4;
		this.rows = rows;
		this.deep = rows * 16;
		this.solid = new short[tall * this.deep * ACROSS];
		this.here = new short[this.deep * ACROSS];
		int cells = rows * ACROSS;
		this.chunks = new VoxelReader.Decoded[cells];
		this.looked = new boolean[cells];
		this.filled = new int[cells];
		this.ready = new int[cells];
		Arrays.fill(this.filled, Integer.MAX_VALUE);
		Arrays.fill(this.ready, Integer.MAX_VALUE);
		this.gaps = new boolean[cells];
		this.stop = new int[this.deep * WIDTH];
		Arrays.fill(this.stop, NONE);
		this.clear = new int[this.deep * WIDTH];
		this.above = new int[this.deep * WIDTH];
		this.skyAt = new int[tall * cells];
		this.column = new VoxelReader.Decoded[rows];
		this.open = new int[rows][];
		this.bed = new int[rows][];
		this.stops = new int[this.deep];
		this.stopV = new double[this.deep];
		this.floors = new int[this.deep];
		this.floorV = new double[this.deep];
	}

	/**
	 * Traces the tile and a pixel around it into {@code pixels}, {@code depth} and {@code water},
	 * {@link #EDGE} pixels wide, without outlines, as {@link TileBaker} does; and into
	 * {@code blockLight} and {@code ground}, as wide as the tile, unless they're null.
	 */
	void trace(int[] pixels, float[] depth, float[] water, byte @Nullable [] blockLight, int @Nullable [] ground) {
		for (int y = 0; y < EDGE; y++) {
			for (int s = 0; s < SAMPLES; s++) {
				int i = y * SAMPLES + s;
				double v = this.minV + (y - 1 + TileBaker.SAMPLES[s][1]) / PER_BLOCK;
				this.rowV[i] = v;
				this.rowZ[i] = (v + this.startY * this.cos) / this.sin;
				this.rowBlock[i] = (int) Math.floor(this.rowZ[i]);
			}
		}
		this.wantLight = blockLight != null;
		this.ground = ground;
		for (int block = -1; block <= Projection.TILE_UNITS; block++) {
			boolean inTile = block >= 0 && block < Projection.TILE_UNITS;
			int from = block < 0 ? PER_BLOCK - 1 : 0;
			int to = block == Projection.TILE_UNITS ? 1 : PER_BLOCK;
			this.enterColumn(this.minU + block);
			this.traceColumn(this.minU + block, inTile, from, to, block * PER_BLOCK + 1, pixels, depth, water, blockLight);
		}
	}

	private void traceColumn(
		int x, boolean inTile, int from, int to, int left, int[] pixels, float[] depth, float[] water, byte @Nullable [] blockLight
	) {
		int atStop = 0;
		int atFloor = 0;
		double leastStop = Double.MAX_VALUE;
		double leastFloor = Double.MAX_VALUE;
		// From the last row's start north, until no row's rays get any further before they land.
		for (int z = this.rowBlock[this.rowBlock.length - 1] - this.z0; z >= 0 && (leastStop >= this.rowV[0] || leastFloor >= this.rowV[0]); z--) {
			int i = (z & 15) << 4 | this.lx;
			double edge = (this.z0 + z) * this.sin - 1e-4;
			double v = edge - Math.min(this.open(z >> 4)[i], this.startY) * this.cos;
			if (v < leastStop) {
				leastStop = v;
				this.stops[atStop] = z;
				this.stopV[atStop++] = v;
			}
			v = edge - Math.min(this.bed[z >> 4][i], this.startY) * this.cos;
			if (v < leastFloor) {
				leastFloor = v;
				this.floors[atFloor] = z;
				this.floorV[atFloor++] = v;
			}
		}
		atStop--;
		atFloor--;
		for (int y = 0; y < EDGE; y++) {
			this.seen = inTile && y > 0 && y <= SIZE;
			this.groundRow = (y - 1) * SIZE + left - 1;
			for (int k = 0; k < PER_BLOCK; k++) {
				this.sumR[k] = 0;
				this.sumG[k] = 0;
				this.sumB[k] = 0;
				this.sumDepth[k] = 0;
				this.sumWater[k] = 0;
				this.sumLight[k] = 0;
				this.known[k] = 0;
			}
			for (int s = 0; s < SAMPLES; s++) {
				int row = y * SAMPLES + s;
				double v = this.rowV[row];
				while (atStop > 0 && this.stopV[atStop - 1] < v) {
					atStop--;
				}
				while (atFloor > 0 && this.floorV[atFloor - 1] < v) {
					atFloor--;
				}
				this.sample = s;
				this.rayZ = this.rowZ[row];
				this.by = this.startY - 1;
				this.bz = this.rowBlock[row];
				this.t = 0;
				this.tMaxY = this.invSin;
				this.tMaxZ = (this.rayZ - this.bz) * this.invCos;
				this.enteredTop = true;
				this.overR = 0;
				this.overG = 0;
				this.overB = 0;
				this.through = 1;
				this.waterId = -1;
				this.floorZ = this.floors[atFloor];
				int start = this.bz - this.z0;
				int z = Math.min(this.stops[atStop], start);
				this.north(start - z);
				this.drop(this.open(z >> 4)[(z & 15) << 4 | this.lx]);
				this.walk(x, from, to);
			}
			for (int k = from; k < to; k++) {
				int i = y * EDGE + left + k;
				int n = this.known[k];
				if (n == 0) {
					depth[i] = Float.NaN;
					continue;
				}
				depth[i] = this.sumDepth[k] / n;
				if (this.seen) {
					water[i] = this.sumWater[k] / n;
					pixels[i] = TileBaker.abgr(this.baker.style, this.sumR[k] / n, this.sumG[k] / n, this.sumB[k] / n, n * 255 / SAMPLES);
					if (blockLight != null) {
						blockLight[this.groundRow + k] = (byte) BlockLight.encode(this.sumLight[k], n);
					}
				}
			}
		}
	}

	private void enterColumn(int x) {
		int across = x - this.x0 >> 4;
		if (across != this.columnChunk) {
			this.columnChunk = across;
			Arrays.fill(this.open, null);
		}
		this.lx = x & 15;
		this.face.by = Integer.MIN_VALUE;
		this.water.by = Integer.MIN_VALUE;
		this.cubeY = Integer.MIN_VALUE;
	}

	/** {@link #open} of a chunk of the column, which loads it, with its {@link #column} and {@link #bed}. */
	private int[] open(int row) {
		int[] open = this.open[row];
		if (open == null) {
			VoxelReader.Decoded chunk = this.chunk(this.columnChunk, row);
			this.column[row] = chunk;
			open = chunk == null ? this.openOverMissing(row) : this.reader.openFrom(chunk);
			this.bed[row] = chunk == null ? open : this.bed(chunk, open);
			this.open[row] = open;
		}
		return open;
	}

	/** {@link #open} of a chunk the map doesn't have: no higher than rays start, which is as good as closed. */
	private int[] openOverMissing(int row) {
		int[] open = new int[256];
		for (int i = 0; i < 256; i++) {
			open[i] = i < 16 ? Math.min(this.startY, this.baker.openOverMissing(this.x0 + this.columnChunk * 16 + i, (this.z0 >> 4) + row)) : open[i & 15];
		}
		return open;
	}

	/** The chunk's {@link #bed}: {@code open} itself where no water stands open to the sky. */
	private int[] bed(VoxelReader.Decoded chunk, int[] open) {
		int[] bed = open;
		for (int i = 0; i < 256; i++) {
			int y = open[i] - 1;
			while (y >= this.minY) {
				byte kind = this.kinds[this.id(chunk, y, i)];
				if (kind != Looks.WATER && kind != Looks.AIR) {
					break;
				}
				y--;
			}
			if (y + 1 != open[i]) {
				if (bed == open) {
					bed = open.clone();
				}
				bed[i] = y + 1;
			}
		}
		return bed;
	}

	/** The look of a block of the chunk, by its height and {@code (z << 4) | x} in the chunk. */
	private int id(VoxelReader.Decoded chunk, int y, int i) {
		int[] ids = this.reader.sectionIdsOrSingle(chunk, (y >> 4) - chunk.minSectionY);
		return ids == null ? this.reader.lastSingleId : ids[(y & 15) << 8 | i];
	}

	private VoxelReader.@Nullable Decoded chunk(int across, int row) {
		int cell = row * ACROSS + across;
		if (!this.looked[cell]) {
			this.looked[cell] = true;
			this.chunks[cell] = this.reader.rayChunk((this.x0 >> 4) + across, (this.z0 >> 4) + row);
		}
		return this.chunks[cell];
	}

	/**
	 * Sees to it that all that rays from this chunk to the sky or the sun can meet is in the box,
	 * from the section of height {@code y} up, and {@link #clear} and {@link #above} are worked out.
	 */
	private void need(int across, int row, int y) {
		int cell = row * ACROSS + across;
		int section = y >> 4;
		if (this.ready[cell] <= section) {
			return;
		}
		boolean gap = false;
		// Shadows come from as far as two chunks west and south, the sky's rays from one away.
		for (int r = Math.max(0, row - 1); r <= Math.min(this.rows - 1, row + 2); r++) {
			for (int a = Math.max(0, across - 2); a <= Math.min(ACROSS - 2, across + 1); a++) {
				gap |= !this.fill(a, r, section);
			}
		}
		if (this.ready[cell] == Integer.MAX_VALUE) {
			this.gaps[cell] = gap;
			this.findShade(across, row);
		}
		this.ready[cell] = section;
	}

	/** Puts a chunk's solid blocks in the box from a section up; false where the map lacks the chunk. */
	private boolean fill(int across, int row, int section) {
		int cell = row * ACROSS + across;
		VoxelReader.Decoded chunk = this.chunk(across, row);
		if (chunk == null) {
			return false;
		}
		int filled = this.filled[cell];
		if (filled <= section) {
			return true;
		}
		if (filled == Integer.MAX_VALUE) {
			filled = (this.top >> 4) + 1;
			short[] tops = this.reader.colSolidTop(chunk);
			for (int z = 0; z < 16; z++) {
				this.here[across * this.deep + row * 16 + z] = -1;
				int to = (row * 16 + z) * WIDTH + across * 16;
				for (int x = 0; x < 16; x++) {
					this.stop[to + x] = Math.min(tops[z << 4 | x], this.top);
				}
			}
		}
		for (int s = filled - 1; s >= Math.max(section, this.minY >> 4); s--) {
			int index = s - chunk.minSectionY;
			if (index < 0 || index >= chunk.sectionCount) {
				continue;
			}
			long[] mask = this.reader.solidMask(chunk, index);
			int most = Math.min(this.reader.sectionMaxLy(chunk, index), this.top - (s << 4));
			for (int ly = 0; ly <= most; ly++) {
				int to = (((s << 4) + ly - this.y0) * ACROSS + across) * this.deep + row * 16;
				for (int w = 0; w < 4; w++) {
					long bits = mask[ly << 2 | w];
					this.solid[to + w * 4] = (short) bits;
					this.solid[to + w * 4 + 1] = (short) (bits >>> 16);
					this.solid[to + w * 4 + 2] = (short) (bits >>> 32);
					this.solid[to + w * 4 + 3] = (short) (bits >>> 48);
				}
			}
		}
		this.filled[cell] = section;
		return true;
	}

	/** Works out {@link #clear} and {@link #above} for a chunk's columns. */
	private void findShade(int across, int row) {
		for (int z = row * 16; z < row * 16 + 16; z++) {
			int from = z * WIDTH + across * 16;
			Arrays.fill(this.clear, from, from + 16, NONE);
			Arrays.fill(this.above, from, from + 16, NONE);
			for (int i = 0; i < SHADERS.length; i += 2) {
				this.shade(from, SHADERS[i], SHADERS[i + 1]);
			}
		}
	}

	private void shade(int from, int offset, int climb) {
		int[] stop = this.stop;
		int[] clear = this.clear;
		int[] above = this.above;
		for (int i = from; i < from + 16; i++) {
			int height = stop[i + offset];
			above[i] = Math.max(above[i], height);
			clear[i] = Math.max(clear[i], height * 16 - climb);
		}
	}

	/** Moves the ray to where it crosses into the {@code steps}th block north of its own. */
	private void north(int steps) {
		if (steps == 0) {
			return;
		}
		this.t = this.tMaxZ + (steps - 1) * this.invCos;
		this.tMaxZ = this.t + this.invCos;
		this.bz -= steps;
		this.enteredTop = false;
		if (this.tMaxY < this.t) {
			int down = (int) ((this.t - this.tMaxY) * this.sin) + 1;
			this.by -= down;
			this.tMaxY += down * this.invSin;
		}
	}

	/** Moves the ray down to the first block under {@code height}, unless it leaves this column before; false then. */
	private boolean drop(int height) {
		int down = this.by - height + 1;
		if (down <= 0) {
			return true;
		}
		double at = this.tMaxY + (down - 1) * this.invSin;
		if (at >= this.tMaxZ) {
			return false;
		}
		this.by -= down;
		this.t = at;
		this.tMaxY = at + this.invSin;
		this.enteredTop = true;
		return true;
	}

	/** Follows the ray for the pixels {@code from} to {@code to} across its block until it lands. */
	private void walk(int x, int from, int to) {
		while (this.by >= this.minY) {
			if (this.waterId >= 0) {
				this.sink();
				if (this.by < this.minY) {
					break;
				}
			}
			if (this.by == this.cubeY && this.bz == this.cubeZ) {
				this.land(this.cubeId, x, false, from, to);
				return;
			}
			int z = this.bz - this.z0;
			this.open(z >> 4);
			VoxelReader.Decoded chunk = this.column[z >> 4];
			int id;
			if (chunk != null) {
				id = this.id(chunk, this.by, (z & 15) << 4 | this.lx);
			} else if (this.baker.passesMissing(x, this.by, this.bz) || this.baker.passedWhenSaved(x, this.by, this.bz)) {
				id = VoxelReader.AIR_ID;
			} else {
				return;
			}
			byte kind = this.kinds[id];
			int shape = kind == Looks.SOLID || kind == Looks.GLASS ? this.baker.looks.shape[id] : 0;
			if (shape != 0) {
				if (to - from > 1) {
					this.walkEach(x, from, to);
					return;
				}
				int wet = this.waterId < 0 ? this.baker.looks.wetShape[id] : -1;
				if (wet >= 0) {
					this.addUp();
				}
				double tIn = this.t;
				boolean hit = this.baker.enterShape(this.baker.looks.shapes[shape], across(this.sample, from), this.startY, this.rayZ, this.by, this.bz, tIn,
					Math.min(this.tMaxY, this.tMaxZ), this.enteredTop);
				if (wet >= 0 && (!hit || this.baker.shapeT > tIn)) {
					this.enterWater(wet);
				}
				if (hit) {
					this.t = this.baker.shapeT;
					this.enteredTop = this.baker.shapeTop;
				} else {
					kind = Looks.AIR;
				}
			}
			switch (kind) {
				case Looks.SOLID, Looks.LAVA -> {
					if (shape == 0) {
						this.cubeY = this.by;
						this.cubeZ = this.bz;
						this.cubeId = id;
					}
					this.land(id, x, shape != 0, from, to);
					return;
				}
				case Looks.WATER -> {
					if (this.waterId < 0) {
						this.enterWater(id);
					}
				}
				case Looks.PLANT, Looks.GLASS -> {
					if (this.seen) {
						float w = kind == Looks.PLANT ? 0.4F : 0.25F;
						this.baker.albedo(id, x, this.bz, true);
						this.overR += this.through * w * this.baker.albedoR;
						this.overG += this.through * w * this.baker.albedoG;
						this.overB += this.through * w * this.baker.albedoB;
						this.through *= 1 - w;
					}
				}
				default -> {
				}
			}
			if (this.tMaxY < this.tMaxZ) {
				this.by--;
				this.t = this.tMaxY;
				this.tMaxY += this.invSin;
				this.enteredTop = true;
			} else {
				this.bz--;
				this.t = this.tMaxZ;
				this.tMaxZ += this.invCos;
				this.enteredTop = false;
			}
		}
		this.missGround(x, from, to);
	}

	/** Goes on from a block smaller than a cube for each pixel by itself: whether they meet it depends on where across it they are. */
	private void walkEach(int x, int from, int to) {
		int by = this.by;
		int bz = this.bz;
		double t = this.t;
		double tMaxY = this.tMaxY;
		double tMaxZ = this.tMaxZ;
		boolean enteredTop = this.enteredTop;
		float overR = this.overR;
		float overG = this.overG;
		float overB = this.overB;
		float through = this.through;
		int waterId = this.waterId;
		double waterT = this.waterT;
		int waterY = this.waterY;
		int waterZ = this.waterZ;
		for (int k = from; k < to; k++) {
			this.by = by;
			this.bz = bz;
			this.t = t;
			this.tMaxY = tMaxY;
			this.tMaxZ = tMaxZ;
			this.enteredTop = enteredTop;
			this.overR = overR;
			this.overG = overG;
			this.overB = overB;
			this.through = through;
			this.waterId = waterId;
			this.waterT = waterT;
			this.waterY = waterY;
			this.waterZ = waterZ;
			this.walk(x, k, k + 1);
		}
	}

	/**
	 * Works out where the ray is again, adding up every step from its start as the tracer does. A
	 * waterlogged pane is level with its water, so which of them a ray meets first hangs on the last
	 * bit of that sum.
	 */
	private void addUp() {
		double t = 0;
		double tMaxY = this.invSin;
		for (int y = this.startY - 1; y > this.by; y--) {
			t = tMaxY;
			tMaxY += this.invSin;
		}
		int start = (int) Math.floor(this.rayZ);
		double tMaxZ = (this.rayZ - start) / this.cos;
		for (int z = start; z > this.bz; z--) {
			if (!this.enteredTop) {
				t = tMaxZ;
			}
			tMaxZ += this.invCos;
		}
		this.t = t;
		this.tMaxY = tMaxY;
		this.tMaxZ = tMaxZ;
	}

	private void enterWater(int id) {
		this.waterId = id;
		this.waterT = this.t;
		this.waterY = this.by;
		this.waterZ = this.bz;
	}

	/** Takes a ray in water on to the first block it can meet there. */
	private void sink() {
		int z = this.bz - this.z0;
		if (z > this.floorZ) {
			int by = this.by;
			int bz = this.bz;
			double t = this.t;
			double tMaxY = this.tMaxY;
			double tMaxZ = this.tMaxZ;
			boolean enteredTop = this.enteredTop;
			this.north(z - this.floorZ);
			if (this.by < this.minY) {
				// Out of the bottom of the world before then: where exactly, the steps have to say.
				this.by = by;
				this.bz = bz;
				this.t = t;
				this.tMaxY = tMaxY;
				this.tMaxZ = tMaxZ;
				this.enteredTop = enteredTop;
			}
		}
		while (true) {
			z = this.bz - this.z0;
			this.open(z >> 4);
			if (this.drop(this.bed[z >> 4][(z & 15) << 4 | this.lx])) {
				return;
			}
			this.north(1);
		}
	}

	/** Where across its block a pixel's sample falls, 0 to 1. */
	private static double across(int sample, int k) {
		return (k + TileBaker.SAMPLES[sample][0]) / PER_BLOCK;
	}

	private void add(int k, float r, float g, float b, float depth, float water) {
		this.sumR[k] += r;
		this.sumG[k] += g;
		this.sumB[k] += b;
		this.sumDepth[k] += depth;
		this.sumWater[k] += water;
		this.known[k]++;
	}

	private float depth(double y, double z) {
		return (float) (-(this.sin * y + this.cos * z) - this.baker.depthOrigin);
	}

	private void markGround(int z, int from, int to) {
		if (this.ground != null && this.sample == 0 && this.seen) {
			Arrays.fill(this.ground, this.groundRow + from, this.groundRow + to, z);
		}
	}

	/** The ray went out through the bottom of the world. */
	private void missGround(int x, int from, int to) {
		float depth = this.depth(this.startY - this.t * this.sin, this.rayZ - this.t * this.cos);
		if (this.waterId >= 0 && this.seen) {
			this.markGround(this.waterZ, from, to);
			Arrays.fill(this.floorR, from, to, 0);
			Arrays.fill(this.floorG, from, to, 0);
			Arrays.fill(this.floorB, from, to, 0);
			this.mixWater(x, this.waterT + 64, depth, from, to);
			return;
		}
		for (int k = from; k < to; k++) {
			this.add(k, 0.01F, 0.01F, 0.015F, depth, 0);
		}
	}

	/** Lights the block the ray landed on, as {@link TileBaker#shade} does. */
	private void land(int id, int x, boolean partial, int from, int to) {
		boolean top = this.enteredTop;
		double hitY = this.startY - this.t * this.sin;
		double hitZ = this.rayZ - this.t * this.cos;
		float depth = this.depth(hitY, hitZ);
		if (!this.seen) {
			for (int k = from; k < to; k++) {
				this.add(k, 0, 0, 0, depth, 0);
			}
			return;
		}
		this.markGround(this.waterId >= 0 ? this.waterZ : this.bz, from, to);
		Face f = this.face;
		if (f.by != this.by || f.bz != this.bz || f.top != top) {
			this.look(f, id, x, this.by, this.bz, top);
		}
		int emission = this.baker.looks.emission[id];
		double lambert = top ? 1 : (this.sunZ + TileBaker.SUN_JITTER[this.sample][2]) / this.sunY;
		this.findShadows(x, top ? (partial ? hitY : this.by + 1) + 1e-4 : hitY, top ? hitZ : (partial ? hitZ : this.bz + 1) + 1e-4,
			this.sunX + TileBaker.SUN_JITTER[this.sample][0], this.sunZ + TileBaker.SUN_JITTER[this.sample][2], from, to);
		double fy = top ? hitZ - this.bz : 1 - (hitY - this.by);
		float r = 0;
		float g = 0;
		float b = 0;
		for (int k = from; k < to; k++) {
			// Pixels side by side are mostly lit alike.
			if (k == from || !f.flat || this.dark[k] != this.dark[k - 1]) {
				float ao = f.ao00;
				float sky = f.sky00;
				if (!f.flat) {
					double fx = across(this.sample, k);
					ao = TileBaker.bilinear(f.ao00, f.ao10, f.ao01, f.ao11, fx, fy);
					sky = TileBaker.bilinear(f.sky00, f.sky10, f.sky01, f.sky11, fx, fy);
				}
				this.baker.lighting.surface(lambert, this.dark[k], ao, sky, emission / 15.0F, top ? 1 : TileBaker.SIDE, hitY, this.light);
				r = f.r * this.light[0];
				g = f.g * this.light[1];
				b = f.b * this.light[2];
				if (this.through < 1) {
					float lit = Lighting.luminance(r, g, b) / Math.max(0.05F, Lighting.luminance(f.r, f.g, f.b));
					r = r * this.through + this.overR * lit;
					g = g * this.through + this.overG * lit;
					b = b * this.through + this.overB * lit;
				}
			}
			if (this.waterId >= 0) {
				this.floorR[k] = r;
				this.floorG[k] = g;
				this.floorB[k] = b;
			} else {
				this.add(k, r, g, b, depth, 0);
			}
			this.sumLight[k] += Math.max(f.blockLight, emission);
		}
		if (this.waterId >= 0) {
			this.mixWater(x, this.t, depth, from, to);
		}
	}

	/** Lays the water the ray went through over what it landed on, as {@link TileBaker#mixWater} does. */
	private void mixWater(int x, double tHit, float depth, int from, int to) {
		Face f = this.water;
		if (f.by != this.waterY || f.bz != this.waterZ) {
			this.look(f, this.waterId, x, this.waterY, this.waterZ, true);
		}
		double y = this.startY - this.waterT * this.sin + 1e-4;
		double z = this.rayZ - this.waterT * this.cos;
		this.findShadows(x, y, z, this.sunX, this.sunZ, from, to);
		double deep = Math.max(0, tHit - this.waterT);
		float peak = Math.max(1e-4F, Math.max(f.r, Math.max(f.g, f.b)));
		float tr = (float) Math.exp(-deep * (0.45 * (1 - f.r / peak) + 0.16));
		float tg = (float) Math.exp(-deep * (0.45 * (1 - f.g / peak) + 0.16));
		float tb = (float) Math.exp(-deep * (0.45 * (1 - f.b / peak) + 0.16));
		float dim = (float) (0.3 + 0.7 * Math.exp(-deep / 18));
		float l = Lighting.luminance(f.r, f.g, f.b);
		float ownR = Math.max(0, l + (f.r - l) * 1.2F);
		float ownG = Math.max(0, l + (f.g - l) * 1.2F);
		float ownB = Math.max(0, l + (f.b - l) * 1.2F);
		MapStyle style = this.baker.style;
		float high = 1 + style.heightShade() * (float) Math.max(-1, Math.min(1, (this.waterY + 1 - 64) / 64.0));
		for (int k = from; k < to; k++) {
			float sky = f.flat ? f.sky00 : TileBaker.bilinear(f.sky00, f.sky10, f.sky01, f.sky11, across(this.sample, k), z - this.waterZ);
			float light = style.ambient() * (1 - style.skyOcclusion() * (1 - (0.15F + 0.85F * sky))) + (this.dark[k] ? 0 : style.sunStrength());
			light = light * high * dim;
			this.add(k, this.floorR[k] * tr + ownR * light * (1 - tr), this.floorG[k] * tg + ownG * light * (1 - tg), this.floorB[k] * tb + ownB * light * (1 - tb),
				depth, (float) deep);
		}
	}

	/** Works out a face's colour and its corners. */
	private void look(Face f, int id, int x, int by, int bz, boolean top) {
		f.by = by;
		f.bz = bz;
		f.top = top;
		this.baker.albedo(id, x, bz, top);
		f.r = this.baker.albedoR;
		f.g = this.baker.albedoG;
		f.b = this.baker.albedoB;
		if (this.kinds[id] == Looks.LAVA) {
			float crust = 1 + 0.3F * TileBaker.blockNoise(x, by, bz);
			f.r *= crust;
			f.g *= crust * crust;
			f.b *= crust;
		}
		int frontY = top ? by + 1 : by;
		int frontZ = top ? bz : bz + 1;
		f.blockLight = this.wantLight ? this.reader.blockLight(x, frontY, frontZ) : 0;
		int bx = x - this.x0;
		int y = frontY - this.y0;
		int z = frontZ - this.z0;
		this.need(bx >> 4, z >> 4, by - 1);
		// The rows of three blocks before the face: over it on the map, level with it and under it.
		int up = top ? this.three(y, z - 1, bx) : this.three(y + 1, z, bx);
		int level = this.three(y, z, bx);
		int down = top ? this.three(y, z + 1, bx) : this.three(y - 1, z, bx);
		boolean west = (level & 1) != 0;
		boolean east = (level & 4) != 0;
		boolean north = (up & 2) != 0;
		boolean south = (down & 2) != 0;
		f.ao00 = TileBaker.corner(west, north, (up & 1) != 0);
		f.ao10 = TileBaker.corner(east, north, (up & 4) != 0);
		f.ao01 = TileBaker.corner(west, south, (down & 1) != 0);
		f.ao11 = TileBaker.corner(east, south, (down & 4) != 0);
		int upY = top ? y : y + 1;
		int downZ = top ? z + 1 : z;
		f.sky00 = this.skySeen(bx, upY, z);
		f.sky10 = this.skySeen(bx + 1, upY, z);
		f.sky01 = this.skySeen(bx, y, downZ);
		f.sky11 = this.skySeen(bx + 1, y, downZ);
		f.flat = f.ao00 == f.ao10 && f.ao00 == f.ao01 && f.ao00 == f.ao11 && f.sky00 == f.sky10 && f.sky00 == f.sky01 && f.sky00 == f.sky11;
	}

	/** Whether the blocks at {@code x - 1}, {@code x} and {@code x + 1} are solid, as three bits. In the box. */
	private int three(int y, int z, int x) {
		int at = (y * ACROSS + (x >> 4)) * this.deep + z;
		int lx = x & 15;
		int row = (this.solid[at] & 0xFFFF) << 1;
		if (lx == 0) {
			row |= (this.solid[at - this.deep] & 0xFFFF) >> 15;
		} else if (lx == 15) {
			row |= (this.solid[at + this.deep] & 1) << 17;
		}
		return row >> lx & 7;
	}

	/** The share of the sky seen from a block corner of the box, 0 to 1. */
	private float skySeen(int x, int y, int z) {
		int at = this.skyPatch(x >> 4, y, z >> 4) + (z & 15);
		int lx = x & 15;
		int blocked = 0;
		for (int i = 0; i < SKY_RAYS; i++) {
			blocked |= (this.sky[at + i * 16] >> lx & 1) << i;
		}
		return SKY_SEEN[blocked];
	}

	/** Where in {@link #sky} the corners of a chunk are at height {@code y} of the box, worked out on first use. */
	private int skyPatch(int across, int y, int row) {
		int slot = (y * this.rows + row) * ACROSS + across;
		int at = this.skyAt[slot] - 1;
		if (at >= 0) {
			return at;
		}
		this.need(across, row, this.y0 + y - 1);
		if (this.allOpen(across, this.y0 + y, row)) {
			at = 0;
		} else {
			at = this.skyLength;
			this.skyLength += PATCH;
			if (this.skyLength > this.sky.length) {
				this.sky = Arrays.copyOf(this.sky, this.sky.length * 2);
			}
			for (int i = 0; i < SKY_RAYS; i++) {
				this.skyRays(SKY_CELLS[i], across, y, row, at + i * 16, 0xFFFF);
				if (this.x0 + across * 16 == 0) {
					this.skyRays(SKY_CELLS_AT_0[i], across, y, row, at + i * 16, 1);
				}
			}
		}
		this.skyAt[slot] = at + 1;
		return at;
	}

	/** Whether nothing solid stands as high as {@code y} in the chunk or those around it. */
	private boolean allOpen(int across, int y, int row) {
		for (int r = Math.max(0, row - 1); r <= Math.min(this.rows - 1, row + 1); r++) {
			for (int a = across - 1; a <= Math.min(ACROSS - 2, across + 1); a++) {
				VoxelReader.Decoded chunk = this.chunk(a, r);
				if (chunk != null && this.reader.chunkSolidTop(chunk) > y) {
					return false;
				}
			}
		}
		return true;
	}

	/** Follows one sky ray from each of a chunk's 256 corners, and sets the bits in {@code keep} of the rows at {@code out}. */
	private void skyRays(int[] cells, int across, int y, int row, int out, int keep) {
		int[] blocked = this.blocked;
		Arrays.fill(blocked, 0);
		boolean gap = this.gaps[row * ACROSS + across];
		int[] alive = this.alive;
		Arrays.fill(alive, 0xFFFF);
		for (int c = 0; c < cells.length; c += 3) {
			int cy = y + cells[c + 1];
			if (cy >= this.top - this.y0) {
				break;
			}
			int dx = cells[c];
			int z = across * this.deep + row * 16 + cells[c + 2];
			int at = cy * ACROSS * this.deep + z;
			if (gap) {
				// A ray ends, open, where it enters a chunk the map doesn't have.
				for (int i = 0; i < 16; i++) {
					if (c > 0) {
						alive[i] &= this.shifted(this.here, z + i, dx);
					}
					blocked[i] |= this.shifted(this.solid, at + i, dx) & alive[i];
				}
			} else if (dx > 0) {
				orEast(blocked, this.solid, at, at + this.deep, dx, 16 - dx);
			} else if (dx < 0) {
				orWest(blocked, this.solid, at, at - this.deep, -dx, 16 + dx);
			} else {
				orHere(blocked, this.solid, at);
			}
		}
		for (int i = 0; i < 16; i++) {
			this.sky[out + i] = (short) (this.sky[out + i] & ~keep | blocked[i] & keep);
		}
	}

	private static void orHere(int[] blocked, short[] solid, int at) {
		for (int i = 0; i < 16; i++) {
			blocked[i] |= solid[at + i];
		}
	}

	private static void orEast(int[] blocked, short[] solid, int at, int next, int right, int left) {
		for (int i = 0; i < 16; i++) {
			blocked[i] |= (solid[at + i] & 0xFFFF) >> right | solid[next + i] << left;
		}
	}

	private static void orWest(int[] blocked, short[] solid, int at, int next, int left, int right) {
		for (int i = 0; i < 16; i++) {
			blocked[i] |= solid[at + i] << left | (solid[next + i] & 0xFFFF) >> right;
		}
	}

	/** The word of sixteen blocks starting {@code dx} blocks east of the one at {@code at}. */
	private int shifted(short[] words, int at, int dx) {
		int here = words[at] & 0xFFFF;
		if (dx > 0) {
			here = here >> dx | (words[at + this.deep] & 0xFFFF) << 16 - dx;
		} else if (dx < 0) {
			here = here << -dx | (words[at - this.deep] & 0xFFFF) >> 16 + dx;
		}
		return here & 0xFFFF;
	}

	/** Sets {@link #dark} for the pixels across a block, by whether anything stands between them and the sun. */
	private void findShadows(int x, double y, double z, double dx, double dz, int from, int to) {
		int bx = x - this.x0;
		int cz = (int) Math.floor(z);
		int row = cz - this.z0 >> 4;
		this.need(bx >> 4, row, (int) Math.floor(y) - 1);
		Arrays.fill(this.dark, from, to, false);
		if (y * 16 >= this.clear[(cz - this.z0) * WIDTH + bx]) {
			return;
		}
		boolean gap = this.gaps[row * ACROSS + (bx >> 4)];
		int k = from;
		if (!gap) {
			// The block that threw the last shadow, for as many pixels as it shades.
			double enter = Math.max(0, Math.max((this.darkY - y) / this.sunY, (this.darkZ - z) / dz));
			double leave = Math.min(SHADOW_DISTANCE - 0.01, Math.min((this.darkY + 1 - y) / this.sunY, (this.darkZ + 1 - z) / dz));
			if (enter < leave) {
				while (k < to) {
					double away = x + across(this.sample, k) - this.darkX;
					if (Math.min(leave, away / -dx) - Math.max(enter, (away - 1) / -dx) < 1e-5) {
						break;
					}
					this.dark[k++] = true;
				}
			}
			if (k == to || this.allLit(bx, y, z, dx, dz, across(this.sample, k), across(this.sample, to - 1))) {
				return;
			}
		}
		for (; k < to; k++) {
			this.dark[k] = this.shadowed(x + across(this.sample, k), y, z, dx, dz, gap);
		}
	}

	/** Whether nothing solid is between any point from {@code first} to {@code last} across a block and the sun. Without gaps. */
	private boolean allLit(int bx, double y, double z, double dx, double dz, double first, double last) {
		int cy = (int) Math.floor(y);
		int cz = (int) Math.floor(z);
		int bz = cz - this.z0;
		int left = this.above[bz * WIDTH + bx] - cy;
		if (left <= 0) {
			return true;
		}
		int level = (cy - this.y0) * ACROSS;
		double tDeltaY = 1 / this.sunY;
		double tDeltaZ = 1 / dz;
		double tMaxY = (cy + 1 - y) * tDeltaY;
		double tMaxZ = (cz + 1 - z) * tDeltaZ;
		double east = bx + last + 1e-5;
		double west = bx + first - 1e-5;
		double t = 0;
		short[] solid = this.solid;
		while (true) {
			// The blocks the rays pass on their way through this row: thirty-two of them is more than they can.
			double next = Math.min(tMaxY, tMaxZ);
			int x0 = (int) (west + dx * Math.min(next, SHADOW_DISTANCE));
			int x1 = (int) (east + dx * t);
			int at = (level + (x0 >> 4)) * this.deep + bz;
			int blocks = solid[at] & 0xFFFF | solid[at + this.deep] << 16;
			if ((blocks >>> (x0 & 15) & (2 << x1 - x0) - 1) != 0) {
				return false;
			}
			if (next > SHADOW_DISTANCE) {
				return true;
			}
			t = next;
			if (tMaxY < tMaxZ) {
				if (--left == 0) {
					return true;
				}
				level += ACROSS;
				tMaxY += tDeltaY;
			} else {
				bz++;
				tMaxZ += tDeltaZ;
			}
		}
	}

	/** Walks from a point toward the sun, west and south; true if a solid block is in the way. */
	private boolean shadowed(double ox, double oy, double oz, double dx, double dz, boolean gap) {
		int cx = (int) Math.floor(ox);
		int cy = (int) Math.floor(oy);
		int cz = (int) Math.floor(oz);
		int bx = cx - this.x0;
		int bz = cz - this.z0;
		int limit = this.above[bz * WIDTH + bx];
		if (cy >= limit) {
			return false;
		}
		int level = (cy - this.y0) * ACROSS;
		double tDeltaX = -1 / dx;
		double tDeltaY = 1 / this.sunY;
		double tDeltaZ = 1 / dz;
		double tMaxX = (ox - cx) * tDeltaX;
		double tMaxY = (cy + 1 - oy) * tDeltaY;
		double tMaxZ = (cz + 1 - oz) * tDeltaZ;
		for (int step = 0; ; step++) {
			if (step > 0) {
				if (Math.min(tMaxX, Math.min(tMaxY, tMaxZ)) > SHADOW_DISTANCE) {
					return false;
				}
				if (tMaxX < tMaxY && tMaxX < tMaxZ) {
					bx--;
					tMaxX += tDeltaX;
				} else if (tMaxY < tMaxZ) {
					if (++cy >= limit) {
						return false;
					}
					level += ACROSS;
					tMaxY += tDeltaY;
				} else {
					bz++;
					tMaxZ += tDeltaZ;
				}
				if (gap && this.here[(bx >> 4) * this.deep + bz] == 0) {
					return false;
				}
			}
			if ((this.solid[(level + (bx >> 4)) * this.deep + bz] >> (bx & 15) & 1) != 0) {
				cx = this.x0 + bx;
				cz = this.z0 + bz;
				if (this.reader.solid(cx, cy, cz) == 1) {
					this.darkX = cx;
					this.darkY = cy;
					this.darkZ = cz;
					return true;
				}
				if (this.baker.meetsShape(cx, cy, cz, ox, oy, oz, dx, this.sunY, dz, 1 / dx, 1 / this.sunY, 1 / dz)) {
					return true;
				}
			}
		}
	}
}
