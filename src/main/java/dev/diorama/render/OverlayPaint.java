package dev.diorama.render;

import dev.diorama.Facing;
import dev.diorama.Projection;
import dev.diorama.bake.TileChunks;
import dev.diorama.bake.TileKey;
import dev.diorama.bake.TileSpots;
import dev.diorama.serverapi.ServerOverlays;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Paints a server plugin's overlays ({@link ServerOverlays}) over a tile, on the ground they cover,
 * as {@link ClaimPaint} paints claims: every pixel showing a covered block takes the top overlay's
 * fill, and pixels along its edge its outline. Overlays are blocks, not chunks, so this goes by the
 * block each pixel shows. A detailed tile knows it from its saved spots ({@link TileSpots}). An
 * overview tile only knows each pixel's chunk ({@link TileChunks}): there the block is taken where
 * the pixel's row would meet the ground at sea level, kept inside that chunk, so an edge running
 * east to west can be a few blocks off on high ground when zoomed far out.
 */
final class OverlayPaint {
	private static final int SIZE = Projection.TILE_PIXELS;
	private static final int REFERENCE_Y = 64;
	/** Pixels with no known ground. */
	private static final int UNKNOWN = Integer.MIN_VALUE;

	private OverlayPaint() {
	}

	/** Where a tile's pixels meet the ground: its saved spots on a detailed tile, its chunks on an overview tile. */
	record Ground(TileKey key, int @Nullable [] spots, byte @Nullable [] chunks) {
		boolean isEmpty() {
			return this.spots == null && this.chunks == null;
		}

		/** The turned-space z of the block pixel {@code (px, py)} shows, or {@link #UNKNOWN}. {@code px} is kept inside the tile. */
		int z(int px, int py) {
			px = Math.max(0, Math.min(SIZE - 1, px));
			if (this.spots != null) {
				int z = TileSpots.z(this.key, this.spots, px / (SIZE / TileSpots.COLUMNS), py);
				return z == Integer.MIN_VALUE ? UNKNOWN : z;
			}
			if (this.chunks == null) {
				return UNKNOWN;
			}
			byte value = this.chunks[py * SIZE + px];
			if (value == TileChunks.NONE) {
				return UNKNOWN;
			}
			int chunkZ = TileChunks.chunkZ(this.key, py, value);
			double v = this.key.minV() + (py + 0.5) * this.key.units() / SIZE;
			int z = (int) Math.floor(Projection.zAt(v, REFERENCE_Y));
			return Math.max(chunkZ << 4, Math.min((chunkZ << 4) + 15, z));
		}
	}

	/**
	 * ABGR pixels for the tile's overlays, or null when none of its ground is covered. {@code north}
	 * and {@code south} are the tiles above and below, so an edge along the tile's top or bottom shows.
	 */
	static int @Nullable [] paint(Ground tile, Ground north, Ground south, ServerOverlays.Snapshot snapshot, int minY, int maxY) {
		TileKey key = tile.key();
		Facing facing = Projection.facing();
		// The blocks the tile can show, as for claims: its columns, and its rows' ground from the
		// bottom of the world to the top.
		int tx0 = (int) Math.floor(key.minU()) - 1;
		int tx1 = (int) Math.ceil(key.minU() + key.units()) + 1;
		int tz0 = (int) Math.floor(Projection.zAt(key.minV(), minY)) - 1;
		int tz1 = (int) Math.ceil(Projection.zAt(key.minV() + key.units(), maxY)) + 1;
		int x0 = Math.min(facing.worldBlockX(tx0, tz0), facing.worldBlockX(tx1, tz1));
		int x1 = Math.max(facing.worldBlockX(tx0, tz0), facing.worldBlockX(tx1, tz1));
		int z0 = Math.min(facing.worldBlockZ(tx0, tz0), facing.worldBlockZ(tx1, tz1));
		int z1 = Math.max(facing.worldBlockZ(tx0, tz0), facing.worldBlockZ(tx1, tz1));
		List<ServerOverlays.Overlay> near = snapshot.in(x0, z0, x1, z1);
		if (near.isEmpty()) {
			return null;
		}
		ServerOverlays.Overlay[] overlays = near.toArray(new ServerOverlays.Overlay[0]);
		// Edges about half a block wide on detailed tiles, two pixels on overview tiles.
		int edge = 2;
		int width = SIZE + 2 * edge;
		// Each pixel's top overlay as an index into overlays plus one, 0 for none, -1 for unknown
		// ground; with a margin of edge pixels on every side, from the tiles beside it.
		int[] ids = new int[width * width];
		double unitsPerPixel = key.units() / SIZE;
		boolean any = false;
		Lookup lookup = new Lookup(overlays, facing, tx0, tz0, tx1, tz1);
		for (int row = 0; row < width; row++) {
			int py = row - edge;
			Ground ground = py < 0 ? north : py >= SIZE ? south : tile;
			int gy = py < 0 ? py + SIZE : py >= SIZE ? py - SIZE : py;
			for (int column = 0; column < width; column++) {
				int px = column - edge;
				int z = ground.isEmpty() ? UNKNOWN : ground.z(px, gy);
				if (z == UNKNOWN) {
					ids[row * width + column] = -1;
					continue;
				}
				int x = (int) Math.floor(key.minU() + (px + 0.5) * unitsPerPixel);
				int id = lookup.at(x, z);
				ids[row * width + column] = id;
				any |= id > 0 && px >= 0 && px < SIZE && py >= 0 && py < SIZE;
			}
		}
		if (!any) {
			return null;
		}
		int[] fill = new int[overlays.length + 1];
		int[] line = new int[overlays.length + 1];
		for (int i = 0; i < overlays.length; i++) {
			fill[i + 1] = abgr(overlays[i].fill());
			line[i + 1] = (overlays[i].outline() >>> 24) == 0 ? fill[i + 1] : abgr(overlays[i].outline());
		}
		int[] pixels = new int[SIZE * SIZE];
		for (int py = 0; py < SIZE; py++) {
			for (int px = 0; px < SIZE; px++) {
				int id = ids[(py + edge) * width + px + edge];
				if (id <= 0) {
					continue;
				}
				pixels[py * SIZE + px] = onEdge(ids, width, px + edge, py + edge, id, edge) ? line[id] : fill[id];
			}
		}
		return pixels;
	}

	/** Whether a pixel of overlay {@code id} is within {@code edge} pixels of another overlay's, or of uncovered ground. Unknown ground counts as the same. */
	private static boolean onEdge(int[] ids, int width, int column, int row, int id, int edge) {
		for (int d = 1; d <= edge; d++) {
			if (differs(ids[row * width + column - d], id) || differs(ids[row * width + column + d], id)
				|| differs(ids[(row - d) * width + column], id) || differs(ids[(row + d) * width + column], id)) {
				return true;
			}
		}
		return false;
	}

	private static boolean differs(int other, int id) {
		return other != -1 && other != id;
	}

	private static int abgr(int argb) {
		return (argb & 0xFF00FF00) | (argb & 0xFF) << 16 | (argb >> 16 & 0xFF);
	}

	/**
	 * The top overlay at a block. Each block the tile shows is worked out once: a detailed tile
	 * has several pixels on each, and a polygon's test walks its every edge. Past
	 * {@link #MOST_REMEMBERED} blocks (far out, where each pixel shows many) the last block alone
	 * is remembered.
	 */
	private static final class Lookup {
		private static final int MOST_REMEMBERED = 1 << 20;
		private static final int NOT_YET = -1;
		private final ServerOverlays.Overlay[] overlays;
		private final Facing facing;
		private final int x0;
		private final int z0;
		private final int columns;
		private final int rows;
		private final int @Nullable [] known;
		private int lastX = Integer.MIN_VALUE;
		private int lastZ = Integer.MIN_VALUE;
		private int last;

		Lookup(ServerOverlays.Overlay[] overlays, Facing facing, int x0, int z0, int x1, int z1) {
			this.overlays = overlays;
			this.facing = facing;
			this.x0 = x0;
			this.z0 = z0;
			this.columns = x1 - x0 + 1;
			this.rows = z1 - z0 + 1;
			if ((long) this.columns * this.rows <= MOST_REMEMBERED) {
				this.known = new int[this.columns * this.rows];
				java.util.Arrays.fill(this.known, NOT_YET);
			} else {
				this.known = null;
			}
		}

		/** For a block in turned space: the index of the top overlay covering it plus one, or 0. */
		int at(int x, int z) {
			if (x == this.lastX && z == this.lastZ) {
				return this.last;
			}
			this.lastX = x;
			this.lastZ = z;
			int column = x - this.x0;
			int row = z - this.z0;
			int[] known = this.known;
			boolean inside = known != null && column >= 0 && column < this.columns && row >= 0 && row < this.rows;
			if (inside && known[row * this.columns + column] != NOT_YET) {
				this.last = known[row * this.columns + column];
				return this.last;
			}
			int worldX = this.facing.worldBlockX(x, z);
			int worldZ = this.facing.worldBlockZ(x, z);
			this.last = 0;
			for (int i = this.overlays.length - 1; i >= 0; i--) {
				if (this.overlays[i].covers(worldX, worldZ)) {
					this.last = i + 1;
					break;
				}
			}
			if (inside) {
				known[row * this.columns + column] = this.last;
			}
			return this.last;
		}
	}
}
