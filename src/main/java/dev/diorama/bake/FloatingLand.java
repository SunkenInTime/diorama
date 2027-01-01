package dev.diorama.bake;

import dev.diorama.Projection;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Finds land that floats: a sky island, a base built in the air, an airship. The camera looks down
 * at an angle, so land far up is drawn over ground far to the north of it, where a player standing
 * on that ground sees nothing of it; the map then shows that ground instead (see {@code UnderMap}).
 *
 * <p>A column's land is its solid blocks from the top down to the first {@link #GAP} blocks of open
 * air. Columns whose land touches make one piece, and a piece floats when next to none of its
 * edges stands on ground that reaches up to it: a tower, a cliff's overhang, a bridge and the roof
 * of a cavern all stand on something along a good part of their edge, while an island's edge is
 * open all round. A pillar or a staircase up to an island is too little of its edge to count, and
 * so is a pillar under a small platform.
 *
 * <p>Tall things that stand on the ground are left alone on purpose. They hide what's behind them
 * too, but a player there sees them standing in front, as on any map drawn at an angle.
 *
 * <p>One of these answers for one bake, in the space its source is in. What it works out for a
 * column from the column's own blocks is kept with the chunk for later bakes.
 */
public final class FloatingLand {
	/** How much open air has to lie under land for it to be off the ground, in blocks. */
	public static final int GAP = 24;
	/** How far below a column's top its land is followed down in search of that air. */
	private static final int DEPTH = 128;
	/** A piece followed over more columns than this is the ground itself, as the rock over a cave system. */
	private static final int MOST_COLUMNS = 1 << 17;
	/** A piece floats while fewer than one in this many of its edges stand on the ground... */
	private static final int EDGE_SHARE = 20;
	/** ...or fewer than this many do: a pillar two blocks square under a small platform stands on eight. */
	private static final int FEWEST_STANDING = 12;

	private static final byte FLOATING = 1;
	/** Off the ground in its own column, but joined to ground beside it. */
	private static final byte ATTACHED = 2;
	/** Off the ground in its own column, and its piece reaches into chunks the map has no data for. */
	private static final byte UNDECIDED = 3;
	private static final byte PENDING = 4;

	/**
	 * In a {@link Cast}'s {@code under}: land floats over the sample. Its lowest block's y is in the
	 * low 16 bits, and how tall it stands there in the next 8 ({@link #tall}).
	 */
	public static final int OVER = 1 << 30;

	/** In an {@link #OVER} word: only the extra pixel round a neighbouring sample's land falls in this one. */
	private static final int EDGE = 1 << 24;

	/** How many blocks tall the land of an {@link #OVER} word stands, 255 for that or more. */
	public static int tall(int over) {
		return over >> 16 & 0xFF;
	}

	/**
	 * A chunk's columns, indexed {@code (z << 4) | x}: one above the highest solid block
	 * ({@link Short#MIN_VALUE} for none), and the lowest block of the land on top where open air
	 * lies under it ({@link Short#MAX_VALUE} where it stands on the ground).
	 */
	private record Columns(@Nullable Looks looks, short[] top, short[] bottom, boolean any) {
	}

	/** Columns by their chunk's {@link dev.diorama.data.ChunkSnapshot#blocksToken}, for as long as a snapshot has it. */
	private static final Map<Object, Columns> KNOWN = Collections.synchronizedMap(new WeakHashMap<>());
	private static final Columns MISSING = new Columns(null, new short[0], new short[0], false);

	private final ChunkSource source;
	private final Looks looks;
	private final VoxelReader reader;
	private final int minY;
	private final Long2ObjectOpenHashMap<Columns> chunks = new Long2ObjectOpenHashMap<>();
	private final Long2ByteOpenHashMap decided = new Long2ByteOpenHashMap();
	private final Long2ObjectOpenHashMap<short @Nullable []> lifts = new Long2ObjectOpenHashMap<>();
	private final LongArrayList piece = new LongArrayList();

	public FloatingLand(ChunkSource source, Looks looks) {
		this.source = source;
		this.looks = looks;
		// With shapes, as the tracer reads: the two then share what they work out for a chunk.
		this.reader = new VoxelReader(source, looks, true);
		this.minY = source.minY();
	}

	private static long key(int x, int z) {
		return ((long) x << 32) | (z & 0xFFFFFFFFL);
	}

	/** The chunk's columns, or null when the map has no data for it. */
	private @Nullable Columns columns(int chunkX, int chunkZ) {
		long key = key(chunkX, chunkZ);
		Columns columns = this.chunks.get(key);
		if (columns == null) {
			columns = this.read(chunkX, chunkZ);
			this.chunks.put(key, columns);
		}
		return columns == MISSING ? null : columns;
	}

	private Columns read(int chunkX, int chunkZ) {
		short[] top = this.reader.columnTops(chunkX, chunkZ);
		if (top == null) {
			return MISSING;
		}
		Object token = this.reader.blocksTokenOf(chunkX, chunkZ);
		Columns known = KNOWN.get(token);
		if (known != null && known.looks == this.looks) {
			return known;
		}
		short[] bottom = new short[256];
		Arrays.fill(bottom, Short.MAX_VALUE);
		boolean any = false;
		int x0 = chunkX << 4;
		int z0 = chunkZ << 4;
		for (int i = 0; i < 256; i++) {
			if (top[i] == Short.MIN_VALUE) {
				continue;
			}
			int x = x0 + (i & 15);
			int z = z0 + (i >> 4);
			int lowest = top[i] - 1;
			int air = 0;
			int stop = Math.max(this.minY, top[i] - DEPTH);
			for (int y = top[i] - 2; y >= stop; y--) {
				if (this.reader.solid(x, y, z) > 0) {
					lowest = y;
					air = 0;
				} else if (++air >= GAP) {
					bottom[i] = (short) lowest;
					any = true;
					break;
				}
			}
		}
		Columns columns = new Columns(this.looks, top, bottom, any);
		KNOWN.put(token, columns);
		return columns;
	}

	/** Follows the piece of land column {@code (x, z)} is part of, and says how all of it stands. */
	private byte decide(int x, int z) {
		long start = key(x, z);
		byte known = this.decided.get(start);
		if (known != 0) {
			return known;
		}
		LongArrayList piece = this.piece;
		piece.clear();
		piece.add(start);
		this.decided.put(start, PENDING);
		int edges = 0;
		int standing = 0;
		boolean unknown = false;
		byte result = 0;
		follow:
		for (int at = 0; at < piece.size(); at++) {
			long member = piece.getLong(at);
			int mx = (int) (member >> 32);
			int mz = (int) member;
			Columns mine = this.columns(mx >> 4, mz >> 4);
			int mi = ((mz & 15) << 4) | (mx & 15);
			int bottom = mine.bottom[mi];
			int top = mine.top[mi];
			for (int side = 0; side < 4; side++) {
				int nx = mx + (side == 0 ? 1 : side == 1 ? -1 : 0);
				int nz = mz + (side == 2 ? 1 : side == 3 ? -1 : 0);
				Columns beside = this.columns(nx >> 4, nz >> 4);
				if (beside == null) {
					unknown = true;
					continue;
				}
				int ni = ((nz & 15) << 4) | (nx & 15);
				int otherTop = beside.top[ni];
				int otherBottom = beside.bottom[ni];
				if (otherBottom == Short.MAX_VALUE) {
					// Ground: the piece stands on it where it reaches up to the piece's underside.
					edges++;
					if (otherTop >= bottom) {
						standing++;
					}
				} else if (otherBottom <= top && otherTop >= bottom) {
					long other = key(nx, nz);
					byte state = this.decided.get(other);
					if (state == 0) {
						this.decided.put(other, PENDING);
						piece.add(other);
						if (piece.size() > MOST_COLUMNS) {
							result = ATTACHED;
							break follow;
						}
					} else if (state != PENDING) {
						// Part of a piece cut short before, which only the ground is big enough for.
						result = state;
						break follow;
					}
				} else {
					// Other land in the air, higher or lower, with open air between the two.
					edges++;
				}
			}
		}
		if (result == 0) {
			result = unknown ? UNDECIDED : standing >= FEWEST_STANDING && standing * EDGE_SHARE >= edges ? ATTACHED : FLOATING;
		}
		for (int i = 0; i < piece.size(); i++) {
			this.decided.put(piece.getLong(i), result);
		}
		return result;
	}

	/**
	 * How many columns into the ground it stands on a floating piece's own blocks are followed: a
	 * pillar up to an island runs on up through it, and those top blocks are the island's.
	 */
	private static final int CAP_REACH = 2;

	/**
	 * From what height up each column of a chunk is floating land, indexed {@code (z << 4) | x},
	 * {@link Short#MAX_VALUE} where none is; null when nothing in the chunk floats. A column a
	 * floating piece stands on, as a pillar built up to an island, is that piece's from its underside
	 * up, as far as {@link #CAP_REACH} columns in: otherwise the island's blocks over the pillar
	 * would stay behind as a cap on it.
	 */
	public short @Nullable [] lift(int chunkX, int chunkZ) {
		long key = key(chunkX, chunkZ);
		if (this.lifts.containsKey(key)) {
			return this.lifts.get(key);
		}
		short[] lift = null;
		boolean any = false;
		for (int side = 0; side < 9 && !any; side++) {
			Columns beside = this.columns(chunkX + side % 3 - 1, chunkZ + side / 3 - 1);
			any = beside != null && beside.any;
		}
		if (any && this.columns(chunkX, chunkZ) != null) {
			int edge = 16 + 2 * CAP_REACH;
			int x0 = (chunkX << 4) - CAP_REACH;
			int z0 = (chunkZ << 4) - CAP_REACH;
			short[] from = new short[edge * edge];
			// One above the highest solid block of the columns that stand on the ground, the lowest there is for the rest.
			short[] ground = new short[edge * edge];
			Arrays.fill(from, Short.MAX_VALUE);
			Arrays.fill(ground, Short.MIN_VALUE);
			for (int g = 0; g < edge * edge; g++) {
				int x = x0 + g % edge;
				int z = z0 + g / edge;
				Columns columns = this.columns(x >> 4, z >> 4);
				if (columns == null) {
					continue;
				}
				int i = ((z & 15) << 4) | (x & 15);
				if (columns.bottom[i] == Short.MAX_VALUE) {
					ground[g] = columns.top[i];
				} else if (this.decide(x, z) == FLOATING) {
					from[g] = columns.bottom[i];
				}
			}
			for (int ring = 0; ring < CAP_REACH; ring++) {
				short[] next = from.clone();
				for (int gz = 1; gz < edge - 1; gz++) {
					for (int gx = 1; gx < edge - 1; gx++) {
						int g = gz * edge + gx;
						// Ground only, and the lowest underside that reaches it: two pieces can stand on one pillar.
						int low = Math.min(Math.min(from[g - 1], from[g + 1]), Math.min(from[g - edge], from[g + edge]));
						if (low < ground[g] && low < from[g]) {
							next[g] = (short) low;
						}
					}
				}
				from = next;
			}
			for (int i = 0; i < 256; i++) {
				short height = from[((i >> 4) + CAP_REACH) * edge + (i & 15) + CAP_REACH];
				if (height != Short.MAX_VALUE) {
					if (lift == null) {
						lift = new short[256];
						Arrays.fill(lift, Short.MAX_VALUE);
					}
					lift[i] = height;
				}
			}
		}
		this.lifts.put(key, lift);
		return lift;
	}

	/**
	 * Where floating land is drawn on a tile: a bit per pixel, row by row, and a word per
	 * {@link TileSpots} sample, {@link #OVER} with the y of the land's lowest block there (the
	 * lowest of several) or 0. {@code undecided} is the same bit per pixel for land that may float
	 * once the chunks around it are known.
	 */
	public static final class Cast {
		public final long[] floating = new long[Projection.TILE_PIXELS * Projection.TILE_PIXELS / 64];
		public final long[] undecided = new long[Projection.TILE_PIXELS * Projection.TILE_PIXELS / 64];
		public final int[] under = new int[TileSpots.COLUMNS * TileSpots.ROWS];
		public boolean anyFloating;
		public boolean anyUndecided;

		public static boolean get(long[] bits, int pixel) {
			return (bits[pixel >> 6] >>> pixel & 1) != 0;
		}
	}

	/** Everything off the ground that a level-0 tile's pixels can show, drawn as the camera sees it with nothing in front. */
	public Cast cast(TileKey key) {
		Cast cast = new Cast();
		int topY = this.source.topY();
		if (topY == Integer.MIN_VALUE) {
			return cast;
		}
		double sin = Projection.sin();
		double cos = Projection.cos();
		double minV = key.minV();
		double maxV = minV + key.units();
		int minU = (int) Math.floor(key.minU());
		int size = Projection.TILE_PIXELS;
		int perUnit = Projection.PIXELS_PER_UNIT;
		int chunkX0 = minU - 1 >> 4;
		int chunkX1 = minU + Projection.TILE_UNITS >> 4;
		int chunkZ0 = (int) Math.floor(Projection.zAt(minV, this.minY)) - 1 >> 4;
		int chunkZ1 = (int) Math.ceil(Projection.zAt(maxV, topY)) + 1 >> 4;
		for (int chunkZ = chunkZ0; chunkZ <= chunkZ1; chunkZ++) {
			// The lowest and highest land of this row of chunks that the tile's rows can show.
			double lowest = ((chunkZ << 4) * sin - maxV) / cos;
			double highest = (((chunkZ << 4) + 16) * sin - minV) / cos;
			for (int chunkX = chunkX0; chunkX <= chunkX1; chunkX++) {
				dev.diorama.data.ChunkSnapshot snapshot = this.reader.snapshot(chunkX << 4, chunkZ << 4);
				if (snapshot == null || snapshot.maxY == Integer.MIN_VALUE || snapshot.maxY + 1 < lowest || this.minY > highest) {
					continue;
				}
				Columns columns = this.columns(chunkX, chunkZ);
				if (columns == null) {
					continue;
				}
				short[] lift = this.lift(chunkX, chunkZ);
				if (lift == null && !columns.any) {
					continue;
				}
				for (int i = 0; i < 256; i++) {
					// Floating from where the chunk's columns are lifted; else its own land, if that may yet float.
					boolean floats = lift != null && lift[i] != Short.MAX_VALUE;
					int bottom = floats ? lift[i] : columns.bottom[i];
					if (bottom == Short.MAX_VALUE) {
						continue;
					}
					int x = (chunkX << 4) + (i & 15);
					int column = x - minU;
					// A column beside the tile still reaches a pixel into it; see below.
					if (column < -1 || column > Projection.TILE_UNITS) {
						continue;
					}
					int z = (chunkZ << 4) + (i >> 4);
					int row0 = (int) Math.floor((z * sin - columns.top[i] * cos - minV) * perUnit);
					int row1 = (int) Math.ceil(((z + 1) * sin - bottom * cos - minV) * perUnit) - 1;
					if (row1 < -1 || row0 > size) {
						continue;
					}
					byte state = floats ? FLOATING : this.decide(x, z);
					if (state != FLOATING && state != UNDECIDED) {
						continue;
					}
					long[] bits = state == FLOATING ? cast.floating : cast.undecided;
					if (state == FLOATING) {
						cast.anyFloating = true;
					} else {
						cast.anyUndecided = true;
					}
					// A pixel wider all round: the sky view darkens the ground just behind an edge
					// (its outline), and that line would stay behind once the land is gone.
					int first = Math.max(0, column * perUnit - 1);
					int last = Math.min(size - 1, column * perUnit + perUnit);
					int word = OVER | Math.min(255, columns.top[i] - bottom) << 16 | bottom & 0xFFFF;
					for (int row = Math.max(0, row0 - 1); row <= Math.min(size - 1, row1 + 1); row++) {
						for (int pixel = row * size + first; pixel <= row * size + last; pixel++) {
							bits[pixel >> 6] |= 1L << pixel;
						}
						// The samples the extra pixel falls in say whose it is too, where no land of their own does.
						for (int beside = Math.max(0, column - 1); state == FLOATING && beside <= Math.min(Projection.TILE_UNITS - 1, column + 1); beside++) {
							int sample = row * TileSpots.COLUMNS + beside;
							int before = cast.under[sample];
							boolean own = beside == column && row >= row0 && row <= row1;
							// Land of the sample's own goes before a neighbour's edge, and the lowest of its own counts.
							if (before == 0 || own && ((before & EDGE) != 0 || (short) before > bottom)) {
								cast.under[sample] = own ? word : word | EDGE;
							}
						}
					}
				}
			}
		}
		return cast;
	}
}
