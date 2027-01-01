package dev.diorama.render;

import dev.diorama.Diorama;
import dev.diorama.Projection;
import dev.diorama.bake.BlockLight;
import dev.diorama.bake.BlockLooks;
import dev.diorama.bake.ChunkSource;
import dev.diorama.bake.FloatingLand;
import dev.diorama.bake.LiftedSource;
import dev.diorama.bake.PinnedSource;
import dev.diorama.bake.TileBaker;
import dev.diorama.bake.TileImage;
import dev.diorama.bake.TileKey;
import dev.diorama.bake.TileSpots;
import dev.diorama.data.TileStore;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.BitSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.jspecify.annotations.Nullable;

/**
 * The ground behind floating land, for one dimension's sky view.
 *
 * <p>The map is drawn at an angle, so an island high in the air is drawn over ground far to the
 * north of it. A player standing on that ground has the island's picture all over their minimap and
 * nothing of where they are. For every sky view tile a map asks about, this keeps a second picture:
 * what the tile would show without the floating land ({@link FloatingLand}), in the pixels that land
 * covers and nowhere else. The minimap draws it over the tile while the land is drawn over the
 * player ({@link MapViewport#opening}).
 *
 * <p>The pictures are made on the bake threads when the tile is first asked about and again when
 * blocks under it change, so drawing one costs what drawing a tile costs. They're saved with the
 * map ({@link TileKey#UNDER}), and a saved one stays wherever a bake can't see the land any more:
 * an island is often further away than the chunks the server sends.
 *
 * <p>Render thread, but for the bakes.
 */
public final class UnderMap {
	/** How far above the player's feet floating land has to start to be taken off the map over them, in blocks. */
	public static final int ABOVE = FloatingLand.GAP;
	/** A changed tile waits this long for more changes before its picture is made again... */
	private static final long QUIET_MS = 500;
	/** ...but never longer than this. */
	private static final long MAX_WAIT_MS = 2000;
	/** Pictures made at once: they share the bake threads with the tiles. */
	private static final int MOST_BAKES = 1;
	/** A picture whose bake keeps failing is tried this many times more. */
	private static final int MOST_FAILURES = 3;
	/** A tile nothing has asked about for this many updates is forgotten. */
	private static final int KEPT_UPDATES = 1200;
	private static final int SIZE = Projection.TILE_PIXELS;
	private static final int PER_ROW = SIZE / TileImage.BLOCK;

	private final MapLevel level;
	/** By sky view tile ({@link #place}): a map asks every frame, and a key made for each would be garbage. */
	private final Long2ObjectOpenHashMap<Entry> entries = new Long2ObjectOpenHashMap<>();
	private final ConcurrentLinkedQueue<Baked> finished = new ConcurrentLinkedQueue<>();
	private int baking;
	/** Goes up when every picture stops being right; a bake started under another is dropped. */
	private int epoch;
	private long updates;
	private int changes;

	/**
	 * A number that moves whenever the ground behind floating land may look different: blocks
	 * changed, a chunk arrived, or every picture was dropped. For what keeps its own copy of where
	 * the land floats.
	 */
	public int changes() {
		return this.changes;
	}

	private static final class Entry {
		final TileKey sky;
		final MapTile tile = new MapTile();

		Entry(TileKey sky) {
			this.sky = sky;
		}

		/** The picture; null while there's none. */
		@Nullable Shown shown;
		/** The picture as a map draws it; null while there's none. */
		@Nullable Picture picture;
		/** {@link FloatingLand.Cast#floating} as the picture was last made for; null before the first. Never written to. */
		long @Nullable [] floating;
		boolean baked;
		/** A bake has landed, so the saved picture has been read: one that failed leaves it for the next to read. */
		boolean read;
		boolean baking;
		/** Land that may float once more chunks are known is drawn on the tile. */
		boolean undecided;
		/** The {@link TileImage#BLOCK}-pixel blocks to make again, or all of it. */
		final BitSet dirty = new BitSet();
		boolean dirtyAll = true;
		/** What floats has to be looked at again; only the blocks where that changed are then made again. */
		boolean recast;
		long dirtyFirst;
		long dirtyLast;
		long asked;
		/** Bakes that failed in a row. */
		int failures;
	}

	/**
	 * A picture: its pixels, see-through wherever no floating land is drawn, {@link FloatingLand.Cast#under}
	 * for them, and the ground's {@link BlockLight} where the tracer keeps it. None is ever written to.
	 */
	private record Shown(int[] pixels, int[] under, byte @Nullable [] light) {
	}

	/** A bake's answer. {@code same}: the picture came out as it was, so there's nothing to draw or save again. */
	private record Baked(
		TileKey sky, int epoch, @Nullable Shown shown, long @Nullable [] floating, boolean undecided, @Nullable TileImage image, @Nullable TileStore store, boolean same, boolean failed
	) {
	}

	/**
	 * A tile's picture on the GPU, see-through wherever no floating land is drawn, with the y of the
	 * lowest block of that land for every {@link TileSpots} sample ({@link FloatingLand#OVER}, 0 for
	 * none) and the lowest of those.
	 */
	public record Picture(MapTile tile, int[] under, int lowest) {
		/** Whether block column {@code column} and block row {@code row} of the tile show ground behind land that starts at {@code fromY} or higher. */
		public boolean shows(int column, int row, int fromY) {
			int value = this.under[(row * Projection.PIXELS_PER_UNIT + Projection.PIXELS_PER_UNIT / 2) * TileSpots.COLUMNS + column];
			return (value & FloatingLand.OVER) != 0 && (short) value >= fromY;
		}
	}

	UnderMap(MapLevel level) {
		this.level = level;
	}

	private static long place(int tileU, int tileV) {
		return ((long) tileU << 32) | (tileV & 0xFFFFFFFFL);
	}

	private Entry ask(int tileU, int tileV) {
		long place = place(tileU, tileV);
		Entry entry = this.entries.get(place);
		if (entry == null) {
			entry = new Entry(new TileKey(TileKey.SURFACE, tileU, tileV));
			this.entries.put(place, entry);
		}
		entry.asked = this.updates;
		return entry;
	}

	/**
	 * The picture for the level-0 sky view tile at {@code (tileU, tileV)}, to draw over it, or null
	 * where the tile shows no floating land or the picture isn't made yet. Asking has it made and kept.
	 */
	public @Nullable Picture want(int tileU, int tileV) {
		Entry entry = this.ask(tileU, tileV);
		return entry.picture != null && entry.tile.texture() != null ? entry.picture : null;
	}

	/** Asks for the pictures of every tile within {@code reach} of map point {@code (u, v)}, so they're made before a map draws them. */
	public void wantAround(double u, double v, double reach) {
		double units = Projection.TILE_UNITS;
		for (int tu = (int) Math.floor((u - reach) / units); tu <= (int) Math.floor((u + reach) / units); tu++) {
			for (int tv = (int) Math.floor((v - reach) / units); tv <= (int) Math.floor((v + reach) / units); tv++) {
				this.ask(tu, tv);
			}
		}
	}

	/**
	 * The y of the lowest block of the floating land drawn over map point {@code (u, v)}, or
	 * {@link Integer#MIN_VALUE} where none is, or none that a picture shows the ground behind. Asks
	 * for nothing: see {@link #wantAround}.
	 */
	public int landOver(double u, double v) {
		Entry entry = this.entries.get(place((int) Math.floor(u / Projection.TILE_UNITS), (int) Math.floor(v / Projection.TILE_UNITS)));
		if (entry == null || entry.shown == null) {
			return Integer.MIN_VALUE;
		}
		int column = (int) Math.floor(u) - Math.floorDiv((int) Math.floor(u), Projection.TILE_UNITS) * Projection.TILE_UNITS;
		double tileV = Math.floor(v / Projection.TILE_UNITS) * Projection.TILE_UNITS;
		int row = Math.max(0, Math.min(TileSpots.ROWS - 1, (int) Math.floor((v - tileV) * Projection.PIXELS_PER_UNIT)));
		int value = entry.shown.under[row * TileSpots.COLUMNS + column];
		return (value & FloatingLand.OVER) == 0 ? Integer.MIN_VALUE : (short) value;
	}

	/**
	 * How far from map point {@code (u, v)} the floating land that starts at {@code fromY} or higher
	 * is drawn, looking no further than {@code most}: the distance to the furthest of it, 0 if there
	 * is none. Looks at a row in four and every column, which is every block.
	 */
	public double reach(double u, double v, double most, int fromY) {
		double furthest = 0;
		int u0 = (int) Math.floor(u - most);
		int u1 = (int) Math.floor(u + most);
		int step = Projection.PIXELS_PER_UNIT;
		long row0 = (long) Math.floor((v - most) * step);
		long row1 = (long) Math.floor((v + most) * step);
		for (int tileU = Math.floorDiv(u0, Projection.TILE_UNITS); tileU <= Math.floorDiv(u1, Projection.TILE_UNITS); tileU++) {
			for (int tileV = (int) Math.floorDiv(row0, (long) SIZE); tileV <= (int) Math.floorDiv(row1, (long) SIZE); tileV++) {
				Entry entry = this.entries.get(place(tileU, tileV));
				if (entry == null || entry.shown == null) {
					continue;
				}
				int[] under = entry.shown.under;
				int c0 = Math.max(0, u0 - tileU * Projection.TILE_UNITS);
				int c1 = Math.min(TileSpots.COLUMNS - 1, u1 - tileU * Projection.TILE_UNITS);
				int r0 = (int) Math.max(0, row0 - (long) tileV * SIZE);
				int r1 = (int) Math.min(TileSpots.ROWS - 1, row1 - (long) tileV * SIZE);
				for (int row = r0; row <= r1; row += step) {
					double dv = tileV * (double) Projection.TILE_UNITS + (row + 0.5) / step - v;
					for (int column = c0; column <= c1; column++) {
						int value = under[row * TileSpots.COLUMNS + column];
						if ((value & FloatingLand.OVER) == 0 || (short) value < fromY) {
							continue;
						}
						double du = tileU * (double) Projection.TILE_UNITS + column + 0.5 - u;
						double distance = Math.sqrt(du * du + dv * dv);
						if (distance > furthest && distance <= most) {
							furthest = distance;
						}
					}
				}
			}
		}
		return furthest;
	}

	/** Blocks changed under map area (u0, v0) to (u1, v1) of the sky view: the pictures there are made again. */
	void dirty(double u0, double v0, double u1, double v1, long now) {
		this.changes++;
		if (this.entries.isEmpty()) {
			return;
		}
		double units = Projection.TILE_UNITS;
		double blockUnits = (double) TileImage.BLOCK / Projection.PIXELS_PER_UNIT;
		for (int tu = (int) Math.floor(u0 / units); tu <= (int) Math.floor(u1 / units); tu++) {
			for (int tv = (int) Math.floor(v0 / units); tv <= (int) Math.floor(v1 / units); tv++) {
				Entry entry = this.entries.get(place(tu, tv));
				if (entry == null) {
					continue;
				}
				int bx0 = Math.max(0, (int) Math.floor((u0 - tu * units) / blockUnits));
				int bx1 = Math.min(PER_ROW - 1, (int) Math.floor((u1 - tu * units) / blockUnits));
				int by0 = Math.max(0, (int) Math.floor((v0 - tv * units) / blockUnits));
				int by1 = Math.min(PER_ROW - 1, (int) Math.floor((v1 - tv * units) / blockUnits));
				if (!entry.dirtyAll && !entry.recast && entry.dirty.isEmpty()) {
					entry.dirtyFirst = now;
				}
				entry.dirtyLast = now;
				for (int by = by0; by <= by1; by++) {
					entry.dirty.set(by * PER_ROW + bx0, by * PER_ROW + bx1 + 1);
				}
			}
		}
	}

	/**
	 * A chunk the map had no data for arrived: land that waited on it to know whether it floats can
	 * be looked at again. So can a tile whose bake is running, which may have found the chunk missing.
	 */
	void chunkArrived(long now) {
		this.changes++;
		for (Entry entry : this.entries.values()) {
			if (entry.undecided || entry.baking) {
				if (!entry.dirtyAll && !entry.recast && entry.dirty.isEmpty()) {
					entry.dirtyFirst = now;
				}
				entry.recast = true;
				entry.dirtyLast = now;
			}
		}
	}

	/** Every picture is wrong: the colours, the camera or the folder they're saved in changed. */
	void clear() {
		this.changes++;
		this.epoch++;
		for (Entry entry : this.entries.values()) {
			entry.tile.close();
		}
		this.entries.clear();
		this.baking = 0;
	}

	/** Takes the pictures that are done and starts on those that are due. */
	void update(BlockLooks looks, long now) {
		this.updates++;
		Baked baked;
		while ((baked = this.finished.poll()) != null) {
			this.take(baked);
		}
		ObjectIterator<Long2ObjectMap.Entry<Entry>> it = this.entries.long2ObjectEntrySet().fastIterator();
		while (it.hasNext()) {
			Entry entry = it.next().getValue();
			if (this.updates - entry.asked > KEPT_UPDATES && !entry.baking) {
				entry.tile.close();
				it.remove();
				continue;
			}
			boolean due = entry.dirtyAll && !entry.baked
				|| (entry.dirtyAll || entry.recast || !entry.dirty.isEmpty()) && (now - entry.dirtyLast > QUIET_MS || now - entry.dirtyFirst > MAX_WAIT_MS);
			// Only for tiles a map asked about just now: the others wait until one does again.
			if (!due || entry.baking || this.baking >= MOST_BAKES || this.updates - entry.asked > 1) {
				continue;
			}
			BitSet blocks = entry.dirtyAll ? null : (BitSet) entry.dirty.clone();
			boolean first = !entry.read;
			entry.dirtyAll = false;
			entry.recast = false;
			entry.dirty.clear();
			entry.baking = true;
			this.baking++;
			TileKey sky = entry.sky;
			int epoch = this.epoch;
			Shown shown = entry.shown;
			long[] floating = entry.floating;
			TileStore store = this.level.underStore();
			MapLevel.BAKERS.execute(() -> {
				Baked result;
				try {
					result = this.bake(sky, epoch, looks, shown, floating, first, blocks, store);
				} catch (Throwable t) {
					if (!(t instanceof BlockLooks.StatesRenumbered)) {
						Diorama.LOGGER.error("Failed to draw the ground behind floating land on tile {}", sky, t);
					}
					result = new Baked(sky, epoch, null, null, false, null, null, false, true);
				}
				this.finished.add(result);
			});
		}
	}

	private void take(Baked baked) {
		if (baked.epoch != this.epoch) {
			return;
		}
		this.baking--;
		Entry entry = this.entries.get(place(baked.sky.tileU(), baked.sky.tileV()));
		if (entry == null) {
			return;
		}
		entry.baking = false;
		entry.baked = true;
		if (baked.failed) {
			// A few more tries, as block states being numbered again stop a bake for a moment; one that
			// fails for good would fail every time.
			if (++entry.failures <= MOST_FAILURES) {
				entry.dirtyAll = true;
				entry.dirtyFirst = entry.dirtyLast = System.currentTimeMillis();
			}
			return;
		}
		entry.failures = 0;
		entry.read = true;
		entry.undecided = baked.undecided;
		entry.floating = baked.floating;
		if (baked.same) {
			return;
		}
		entry.shown = baked.shown;
		entry.picture = null;
		if (baked.shown != null) {
			int lowest = Integer.MAX_VALUE;
			for (int value : baked.shown.under) {
				if ((value & FloatingLand.OVER) != 0) {
					lowest = Math.min(lowest, (short) value);
				}
			}
			entry.picture = new Picture(entry.tile, baked.shown.under, lowest);
		}
		if (baked.image != null) {
			entry.tile.upload(baked.image);
			if (baked.store != null && baked.store == this.level.underStore()) {
				baked.store.baked(baked.image);
			}
		} else {
			entry.tile.close();
		}
	}

	/** Makes a tile's picture, all of it or the blocks in {@code dirty}, from the one before. A bake thread. */
	private Baked bake(TileKey sky, int epoch, BlockLooks looks, @Nullable Shown before, long @Nullable [] floatingBefore, boolean first, @Nullable BitSet dirty, @Nullable TileStore store) {
		TileKey key = new TileKey(TileKey.UNDER, sky.tileU(), sky.tileV());
		boolean saved = false;
		if (first && store != null) {
			TileStore.Saved last = store.readSaved(key);
			if (last != null && last.spots() != null) {
				before = new Shown(last.pixels(), last.spots(), last.blockLight());
				saved = true;
			}
		}
		long start = System.nanoTime();
		ChunkSource source = new PinnedSource(this.level);
		FloatingLand floating = new FloatingLand(source, looks);
		FloatingLand.Cast cast = floating.cast(sky);
		long found = System.nanoTime();
		if (!cast.anyFloating && before == null) {
			return new Baked(sky, epoch, null, cast.floating, cast.anyUndecided, null, store, false, false);
		}
		int[] pixels = new int[SIZE * SIZE];
		int[] under = new int[TileSpots.COLUMNS * TileSpots.ROWS];
		byte[] light = before == null || before.light == null ? null : before.light.clone();
		BitSet trace = new BitSet(PER_ROW * PER_ROW);
		for (int block = 0; block < PER_ROW * PER_ROW; block++) {
			int x0 = block % PER_ROW * TileImage.BLOCK;
			int y0 = block / PER_ROW * TileImage.BLOCK;
			// Left as it was: nothing changed under the block, and the same land floats over it.
			if (dirty != null && !dirty.get(block) && floatingBefore != null && same(cast.floating, floatingBefore, x0, y0)) {
				if (before != null) {
					copy(before.pixels, before.under, pixels, under, x0, y0);
				}
			} else if (any(cast.floating, x0, y0) || before != null && any(before.pixels, x0, y0)) {
				trace.set(block);
			}
		}
		if (!trace.isEmpty()) {
			TileImage traced = TileBaker.bake(sky, new LiftedSource(source, floating), looks, trace, false);
			double minV = sky.minV();
			int minU = (int) Math.floor(sky.minU());
			for (TileImage.Patch patch : traced.patches()) {
				int[] fresh = patch.mips()[0];
				int x0 = patch.blockX() * TileImage.BLOCK;
				int y0 = patch.blockY() * TileImage.BLOCK;
				// The light cells with ground drawn afresh: only those take the bake's light.
				long lit = 0;
				for (int y = 0; y < TileImage.BLOCK; y++) {
					int row = y0 + y;
					for (int x = 0; x < TileImage.BLOCK; x++) {
						int i = row * SIZE + x0 + x;
						int pixel = fresh[y * TileImage.BLOCK + x];
						int old = before == null ? 0 : before.pixels[i];
						if (pixel >>> 24 != 0xFF) {
							// Not all of it known: a chunk its rays need isn't there.
							pixel = old;
						} else if (FloatingLand.Cast.get(cast.floating, i)) {
							lit |= 1L << y / BlockLight.SCALE * (TileImage.BLOCK / BlockLight.SCALE) + x / BlockLight.SCALE;
						} else {
							// Nothing floats here now. A picture from before stays while the land it was
							// made for may only be out of sight, in a chunk the map has no data for.
							boolean gone = old != 0 && !FloatingLand.Cast.get(cast.undecided, i)
								&& knownWhere(source, minU + (x0 + x) / Projection.PIXELS_PER_UNIT, minV + (row + 0.5) / Projection.PIXELS_PER_UNIT,
									before.under[row * TileSpots.COLUMNS + (x0 + x) / Projection.PIXELS_PER_UNIT]);
							pixel = old == 0 || gone ? 0 : old;
						}
						pixels[i] = pixel;
					}
				}
				for (int row = y0; row < y0 + TileImage.BLOCK; row++) {
					for (int column = x0 / Projection.PIXELS_PER_UNIT; column < (x0 + TileImage.BLOCK) / Projection.PIXELS_PER_UNIT; column++) {
						int sample = row * TileSpots.COLUMNS + column;
						boolean shown = false;
						for (int x = 0; x < Projection.PIXELS_PER_UNIT; x++) {
							shown |= pixels[row * SIZE + column * Projection.PIXELS_PER_UNIT + x] != 0;
						}
						under[sample] = !shown ? 0 : cast.under[sample] != 0 ? cast.under[sample] : before == null ? 0 : before.under[sample];
					}
				}
				// The ground's own lamps, for the night: as the tracer shrank them for the block. Ground
				// kept from before keeps its light: a bake that couldn't see past the land lit the land.
				byte[] patchLight = patch.blockLight();
				if (patchLight != null && lit != 0) {
					if (light == null) {
						light = new byte[BlockLight.EDGE * BlockLight.EDGE];
					}
					int edge = TileImage.BLOCK / BlockLight.SCALE;
					for (int cell = 0; cell < edge * edge; cell++) {
						if ((lit >>> cell & 1) != 0) {
							light[(patch.blockY() * edge + cell / edge) * BlockLight.EDGE + patch.blockX() * edge + cell % edge] = patchLight[cell];
						}
					}
				}
			}
		}
		boolean shows = false;
		for (int i = 0; i < pixels.length && !shows; i++) {
			shows = pixels[i] != 0;
		}
		if (Diorama.DEBUG) {
			Diorama.LOGGER.info("Ground behind floating land on tile {} {}: {} ms finding the land, {} ms drawing {} of {} blocks", sky.tileU(), sky.tileV(),
				(found - start) / 1_000_000, (System.nanoTime() - found) / 1_000_000, trace.cardinality(), PER_ROW * PER_ROW);
		}
		if (!shows) {
			// An empty one over a saved picture clears it on disk too.
			return new Baked(sky, epoch, null, cast.floating, cast.anyUndecided, before == null ? null : TileBaker.image(key, pixels).withSpots(under), store, false, false);
		}
		if (before != null && java.util.Arrays.equals(pixels, before.pixels) && java.util.Arrays.equals(under, before.under) && java.util.Arrays.equals(light, before.light)) {
			// As it was. One read off the disk still has to go on the GPU, and has nothing to write.
			return new Baked(sky, epoch, before, cast.floating, cast.anyUndecided, saved ? TileBaker.image(key, before.pixels).withBlockLight(before.light) : null, null, !saved, false);
		}
		return new Baked(sky, epoch, new Shown(pixels, under, light), cast.floating, cast.anyUndecided, TileBaker.image(key, pixels).withSpots(under).withBlockLight(light), store, false, false);
	}

	/**
	 * Whether the map has the chunks the floating land a sample was made for stood in: the ones a
	 * ray down map row {@code v} in block column {@code x} crosses at that land's heights, which
	 * {@code under} holds ({@link FloatingLand#OVER}). With those known and nothing floating there
	 * any more, the land is gone, and not just out of sight.
	 */
	private static boolean knownWhere(ChunkSource source, int x, double v, int under) {
		if ((under & FloatingLand.OVER) == 0) {
			return false;
		}
		int bottom = (short) under;
		int top = bottom + FloatingLand.tall(under);
		int last = (int) Math.floor(Projection.zAt(v, top)) + 1 >> 4;
		for (int chunkZ = (int) Math.floor(Projection.zAt(v, bottom)) - 1 >> 4; chunkZ <= last; chunkZ++) {
			// The column to each side too: the land may be a neighbour's, whose extra pixel fell here.
			for (int chunkX = x - 1 >> 4; chunkX <= x + 1 >> 4; chunkX++) {
				if (source.chunk(chunkX, chunkZ) == null) {
					return false;
				}
			}
		}
		return true;
	}

	private static boolean any(long[] bits, int x0, int y0) {
		long mask = 0xFFFFFFFFL << x0;
		for (int y = y0; y < y0 + TileImage.BLOCK; y++) {
			if ((bits[(y * SIZE + x0) >> 6] & mask) != 0) {
				return true;
			}
		}
		return false;
	}

	/** Whether two bit-per-pixel masks agree over a block. */
	private static boolean same(long[] a, long[] b, int x0, int y0) {
		long mask = 0xFFFFFFFFL << x0;
		for (int y = y0; y < y0 + TileImage.BLOCK; y++) {
			int word = (y * SIZE + x0) >> 6;
			if (((a[word] ^ b[word]) & mask) != 0) {
				return false;
			}
		}
		return true;
	}

	private static boolean any(int[] pixels, int x0, int y0) {
		for (int y = y0; y < y0 + TileImage.BLOCK; y++) {
			for (int x = x0; x < x0 + TileImage.BLOCK; x++) {
				if (pixels[y * SIZE + x] != 0) {
					return true;
				}
			}
		}
		return false;
	}

	private static void copy(int[] before, int[] underBefore, int[] pixels, int[] under, int x0, int y0) {
		int columns = TileImage.BLOCK / Projection.PIXELS_PER_UNIT;
		for (int y = y0; y < y0 + TileImage.BLOCK; y++) {
			System.arraycopy(before, y * SIZE + x0, pixels, y * SIZE + x0, TileImage.BLOCK);
			System.arraycopy(underBefore, y * TileSpots.COLUMNS + x0 / Projection.PIXELS_PER_UNIT, under, y * TileSpots.COLUMNS + x0 / Projection.PIXELS_PER_UNIT, columns);
		}
	}
}
