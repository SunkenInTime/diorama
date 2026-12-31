package dev.diorama.render;

import dev.diorama.Diorama;
import dev.diorama.Projection;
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

	private static final class Entry {
		final TileKey sky;
		final MapTile tile = new MapTile();

		Entry(TileKey sky) {
			this.sky = sky;
		}

		/** The picture, see-through wherever no floating land is drawn; null while there's none. Never written to. */
		int @Nullable [] pixels;
		/** {@link FloatingLand.Cast#under} for the picture's pixels; null while there's none. Never written to. */
		int @Nullable [] under;
		/** The picture as a map draws it; null while there's none. */
		@Nullable Picture picture;
		/** {@link FloatingLand.Cast#floating} as the picture was last made for; null before the first. Never written to. */
		long @Nullable [] floating;
		boolean baked;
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
	}

	/** A bake's answer. {@code same}: the picture came out as it was, so there's nothing to draw or save again. */
	private record Baked(
		TileKey sky, int epoch, int @Nullable [] pixels, int @Nullable [] under, long @Nullable [] floating, boolean undecided, @Nullable TileImage image, @Nullable TileStore store,
		boolean same, boolean failed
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
	 * {@link Integer#MIN_VALUE} where none is, or none that a picture shows the ground behind.
	 */
	public int landOver(double u, double v) {
		Entry entry = this.ask((int) Math.floor(u / Projection.TILE_UNITS), (int) Math.floor(v / Projection.TILE_UNITS));
		if (entry.under == null) {
			return Integer.MIN_VALUE;
		}
		int column = (int) Math.floor(u) - Math.floorDiv((int) Math.floor(u), Projection.TILE_UNITS) * Projection.TILE_UNITS;
		double tileV = Math.floor(v / Projection.TILE_UNITS) * Projection.TILE_UNITS;
		int row = Math.max(0, Math.min(TileSpots.ROWS - 1, (int) Math.floor((v - tileV) * Projection.PIXELS_PER_UNIT)));
		int value = entry.under[row * TileSpots.COLUMNS + column];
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
				if (entry == null || entry.under == null) {
					continue;
				}
				int[] under = entry.under;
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

	/** A chunk the map had no data for arrived: land that waited on it to know whether it floats can be looked at again. */
	void chunkArrived(long now) {
		for (Entry entry : this.entries.values()) {
			if (entry.undecided) {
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
			boolean first = !entry.baked;
			entry.dirtyAll = false;
			entry.recast = false;
			entry.dirty.clear();
			entry.baking = true;
			this.baking++;
			TileKey sky = entry.sky;
			int epoch = this.epoch;
			int[] pixels = entry.pixels;
			int[] under = entry.under;
			long[] floating = entry.floating;
			TileStore store = this.level.underStore();
			MapLevel.BAKERS.execute(() -> {
				Baked result;
				try {
					result = this.bake(sky, epoch, looks, pixels, under, floating, first, blocks, store);
				} catch (Throwable t) {
					if (!(t instanceof BlockLooks.StatesRenumbered)) {
						Diorama.LOGGER.error("Failed to draw the ground behind floating land on tile {}", sky, t);
					}
					result = new Baked(sky, epoch, null, null, null, false, null, null, false, true);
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
		if (baked.failed) {
			// Once more, when something next changes or asks: a bake that failed for good would fail every time.
			entry.baked = true;
			return;
		}
		entry.baked = true;
		entry.undecided = baked.undecided;
		entry.floating = baked.floating;
		if (baked.same) {
			return;
		}
		entry.pixels = baked.pixels;
		entry.under = baked.under;
		entry.picture = null;
		if (baked.under != null) {
			int lowest = Integer.MAX_VALUE;
			for (int value : baked.under) {
				if ((value & FloatingLand.OVER) != 0) {
					lowest = Math.min(lowest, (short) value);
				}
			}
			entry.picture = new Picture(entry.tile, baked.under, lowest);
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
	private Baked bake(
		TileKey sky, int epoch, BlockLooks looks, int @Nullable [] before, int @Nullable [] underBefore, long @Nullable [] floatingBefore, boolean first, @Nullable BitSet dirty,
		@Nullable TileStore store
	) {
		TileKey key = new TileKey(TileKey.UNDER, sky.tileU(), sky.tileV());
		boolean saved = false;
		if (first && store != null) {
			TileStore.Saved last = store.readSaved(key);
			if (last != null && last.spots() != null) {
				before = last.pixels();
				underBefore = last.spots();
				saved = true;
			}
		}
		long start = System.nanoTime();
		ChunkSource source = new PinnedSource(this.level);
		FloatingLand floating = new FloatingLand(source, looks);
		FloatingLand.Cast cast = floating.cast(sky);
		long found = System.nanoTime();
		boolean had = before != null && underBefore != null;
		if (!cast.anyFloating && !had) {
			return new Baked(sky, epoch, null, null, cast.floating, cast.anyUndecided, null, store, false, false);
		}
		int[] pixels = new int[SIZE * SIZE];
		int[] under = new int[TileSpots.COLUMNS * TileSpots.ROWS];
		BitSet trace = new BitSet(PER_ROW * PER_ROW);
		for (int block = 0; block < PER_ROW * PER_ROW; block++) {
			int x0 = block % PER_ROW * TileImage.BLOCK;
			int y0 = block / PER_ROW * TileImage.BLOCK;
			// Left as it was: nothing changed under the block, and the same land floats over it.
			if (dirty != null && !dirty.get(block) && floatingBefore != null && same(cast.floating, floatingBefore, x0, y0)) {
				if (had) {
					copy(before, underBefore, pixels, under, x0, y0);
				}
			} else if (any(cast.floating, x0, y0) || had && any(before, x0, y0)) {
				trace.set(block);
			}
		}
		if (!trace.isEmpty()) {
			int[] ground = new int[SIZE * SIZE];
			TileImage traced = TileBaker.bakeLifted(sky, new LiftedSource(source, floating), looks, trace, ground);
			double minV = sky.minV();
			int minU = (int) Math.floor(sky.minU());
			for (TileImage.Patch patch : traced.patches()) {
				int[] fresh = patch.mips()[0];
				int x0 = patch.blockX() * TileImage.BLOCK;
				int y0 = patch.blockY() * TileImage.BLOCK;
				for (int y = 0; y < TileImage.BLOCK; y++) {
					int row = y0 + y;
					for (int x = 0; x < TileImage.BLOCK; x++) {
						int i = row * SIZE + x0 + x;
						int pixel = fresh[y * TileImage.BLOCK + x];
						int old = had ? before[i] : 0;
						if (pixel >>> 24 != 0xFF) {
							// Not all of it known: a chunk its rays need isn't there.
							pixel = old;
						} else if (!FloatingLand.Cast.get(cast.floating, i)) {
							// Nothing floats here now. A picture from before stays where the land it was
							// made for may only be out of sight, in a chunk the map has no data for.
							boolean gone = old != 0 && !FloatingLand.Cast.get(cast.undecided, i)
								&& knownAbove(source, minU + (x0 + x) / Projection.PIXELS_PER_UNIT, ground[i], minV + (row + 0.5) / Projection.PIXELS_PER_UNIT);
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
						under[sample] = !shown ? 0 : cast.under[sample] != 0 ? cast.under[sample] : had ? underBefore[sample] : 0;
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
			return new Baked(sky, epoch, null, null, cast.floating, cast.anyUndecided, had ? TileBaker.image(key, pixels).withSpots(under) : null, store, false, false);
		}
		if (had && java.util.Arrays.equals(pixels, before) && java.util.Arrays.equals(under, underBefore)) {
			// As it was. One read off the disk still has to go on the GPU, and has nothing to write.
			return new Baked(sky, epoch, before, underBefore, cast.floating, cast.anyUndecided, saved ? TileBaker.image(key, before) : null, null, !saved, false);
		}
		return new Baked(sky, epoch, pixels, under, cast.floating, cast.anyUndecided, TileBaker.image(key, pixels).withSpots(under), store, false, false);
	}

	/**
	 * Whether the map has every chunk a ray landing at {@code groundZ} in block column {@code x}
	 * crossed on its way down map row {@code v}, from as high as anything can be built: then no
	 * floating land was in its way.
	 */
	private static boolean knownAbove(ChunkSource source, int x, int groundZ, double v) {
		if (groundZ == Integer.MIN_VALUE) {
			return false;
		}
		int last = (int) Math.floor(Projection.zAt(v, source.maxY())) >> 4;
		for (int chunkZ = groundZ >> 4; chunkZ <= last; chunkZ++) {
			if (source.chunk(x >> 4, chunkZ) == null) {
				return false;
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
