package dev.diorama.bake;

import dev.diorama.Projection;
import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

/**
 * Finds the block a map pixel shows, by walking the same camera ray the baker traces. The map is
 * a top view, so a screen point alone doesn't say how high the ground is; this does.
 *
 * <p>One pick serves the map points of one tile, where rays start at the same height and the
 * chunks read stay decoded from one point to the next.
 */
public final class MapPick {
	/** {@link #pick} found a block to stand on: {@link #y} and {@link #z} say where. */
	public static final int FOUND = 0;
	/** The ray found nothing to stand on, or fog of war hides it. */
	public static final int NOTHING = 1;
	/** The ray ran into a chunk the map has no data for. */
	public static final int UNKNOWN = 2;

	private final ChunkSource source;
	private final BlockLooks looks;
	private final VoxelReader reader;
	private final boolean fogOfWar;
	private final boolean underRoof;
	private final boolean cave;
	private final boolean roofless;
	private final int startY;
	private final int limitY;
	private final int base;
	private final int rockLimit;
	private final boolean raised;
	/** A cave slice in the depth look; see {@link TileBaker#depthLook}. */
	private final boolean depthLook;
	/** Builds above an ordinary world's top, as the baker has them; null when no ray starts up there. */
	private final @Nullable TallChunks tall;
	/** As the baker has it; null where the baker has none, picking from the world's top, and {@link #withoutGuesses}. */
	private @Nullable MissingChunks missing;
	private final TileKey tile;
	/** The saved tile's spots, in the sky view: see {@link #passWhereSaved}. */
	private int @Nullable [] savedSpots;
	/** Where the last {@link #FOUND} pick stands; its x is the picked column. */
	public int y;
	public int z;

	/** A pick for map points in {@code tile}, which must be a level-0 tile. */
	public MapPick(ChunkSource source, BlockLooks looks, TileKey tile, boolean fogOfWar) {
		this(source, looks, tile, fogOfWar, false);
	}

	/**
	 * A pick whose rays start at the top of the world, not at the top of the chunks around the
	 * tile: for a source that loads each chunk when a ray first reaches it, where looking at them
	 * all first would load hundreds. The rays walk more air first and reach the same blocks, unless
	 * something taller than the map had seen when it drew them now stands in front.
	 */
	public static MapPick fromWorldTop(ChunkSource source, BlockLooks looks, TileKey tile, boolean fogOfWar) {
		return new MapPick(source, looks, tile, fogOfWar, true);
	}

	private MapPick(ChunkSource source, BlockLooks looks, TileKey tile, boolean fogOfWar, boolean fromWorldTop) {
		this.source = source;
		this.looks = looks;
		this.tile = tile;
		this.reader = new VoxelReader(source, looks);
		this.fogOfWar = fogOfWar;
		this.underRoof = source.roof() != ChunkSource.NO_ROOF;
		this.cave = tile.isCave();
		this.roofless = !this.cave && this.underRoof;
		// Start where the baker starts for this tile, so whatever the map draws can be picked.
		this.base = this.cave ? Math.min(tile.layer(), source.maxY()) : Integer.MIN_VALUE;
		this.depthLook = this.cave && !this.underRoof && source.depthCaves();
		this.raised = this.depthLook && tile.lod() == 0;
		this.startY = this.cave ? Math.min(this.base + (this.raised ? CaveCut.LIFT : 0), source.maxY())
			: this.roofless ? Math.min(source.roof(), source.maxY()) : fromWorldTop ? source.maxY() : TileBaker.localTop(tile, source, 0);
		this.limitY = this.cave ? Math.max(source.minY(), this.base - TileBaker.CAVE_DEPTH) : source.minY();
		this.rockLimit = this.depthLook ? this.base - TileBaker.CAVE_ROCK : Integer.MIN_VALUE;
		this.tall = this.cave || this.roofless || fromWorldTop ? null : TallChunks.around(tile, source, this.startY);
		this.missing = this.cave || this.roofless || fromWorldTop ? null : new MissingChunks(source);
	}

	/**
	 * Stops at chunks the map has no data for instead of guessing how tall they are
	 * ({@link MissingChunks}), for a pick that asks the saved tile there instead.
	 */
	public MapPick withoutGuesses() {
		this.missing = null;
		return this;
	}

	/**
	 * Lets rays through chunks the map has no data for above where the saved tile's rays stood,
	 * as the baker does (see {@link TileSpots#passedWhenSaved}). Sky view only.
	 */
	public MapPick passWhereSaved(int @Nullable [] spots) {
		this.savedSpots = this.cave || this.roofless || this.tile.lod() != 0 ? null : spots;
		return this;
	}

	/**
	 * The position just above the first solid block or water surface the ray through map point
	 * {@code (u, v)} reaches, or null where the map has no data.
	 */
	public static @Nullable BlockPos standingSpot(ChunkSource source, BlockLooks looks, double u, double v, int layer, boolean fogOfWar) {
		TileKey tile = new TileKey(layer, (int) Math.floor(u / Projection.TILE_UNITS), (int) Math.floor(v / Projection.TILE_UNITS));
		MapPick pick = new MapPick(source, looks, tile, fogOfWar);
		return pick.pick(u, v) == FOUND ? new BlockPos((int) Math.floor(u), pick.y, pick.z) : null;
	}

	/**
	 * Walks the ray through map point {@code (u, v)}, which must lie in this pick's tile, down to
	 * the first solid block or water surface. Returns {@link #FOUND}, {@link #NOTHING} or
	 * {@link #UNKNOWN}.
	 */
	public int pick(double u, double v) {
		double sin = Projection.sin();
		double cos = Projection.cos();
		double tDeltaY = 1 / sin;
		double tDeltaZ = 1 / cos;
		int x = (int) Math.floor(u);
		int top = this.tall == null ? this.startY : this.tall.rayStart(x, v, sin, cos);
		double z0 = (v + top * cos) / sin;
		int by = top - 1;
		int bz = (int) Math.floor(z0);
		double tMaxY = tDeltaY;
		double tMaxZ = (z0 - bz) * tDeltaZ;
		boolean skippingRock = this.cave || this.roofless;
		CaveCut cut = this.raised ? new CaveCut(this.reader, this.base, x, (int) Math.floor((v + this.limitY * cos) / sin) - 2, x, bz + 1) : null;
		VoxelReader reader = this.reader;
		byte[] kinds = this.looks.kind;
		int chunkX = x >> 4;
		int lx = x & 15;
		int worldMinY = reader.minY();
		int worldMaxY = this.source.maxY();
		int chunkZ = Integer.MIN_VALUE;
		VoxelReader.Decoded chunk = null;
		int stripTop = Integer.MAX_VALUE;
		int secY = Integer.MIN_VALUE;
		int[] secIds = null;
		int secSingle = -1;
		while (by >= this.limitY && !(skippingRock && by < this.rockLimit)) {
			if (cut != null && by >= cut.at(x, bz)) {
				// Cut away: rock, as the baker has it.
				skippingRock = true;
				if (tMaxY < tMaxZ) {
					by--;
					tMaxY += tDeltaY;
				} else {
					bz--;
					tMaxZ += tDeltaZ;
				}
				continue;
			}
			int id;
			if (by < worldMinY || by >= worldMaxY) {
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
					if ((this.tall == null || by < this.tall.missingTop) && (this.missing == null || !this.missing.passes(x, by, bz) || TileSpots.landedWhenSaved(this.tile, this.savedSpots, x, by, bz)) && !TileSpots.passedWhenSaved(this.tile, this.savedSpots, x, by, bz)) {
						return UNKNOWN;
					}
					id = VoxelReader.AIR_ID;
				} else {
					if (!skippingRock && cut == null) {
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
								tMaxY += remY * tDeltaY;
								bz -= kz;
								tMaxZ += kz * tDeltaZ;
							} else {
								int ky = 0;
								if (tMaxY < tExitZ) {
									ky = (int) ((tExitZ - tMaxY) / tDeltaY) + 1;
									while (ky > 0 && tMaxY + (ky - 1) * tDeltaY >= tExitZ) ky--;
									while (tMaxY + ky * tDeltaY < tExitZ) ky++;
								}
								bz -= remZ;
								tMaxZ += remZ * tDeltaZ;
								by -= ky;
								tMaxY += ky * tDeltaY;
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
						id = secSingle;
					} else {
						id = secIds[((by & 15) << 8) | ((bz & 15) << 4) | lx];
						if (!skippingRock && cut == null && kinds[id] == BlockLooks.AIR) {
							int secMinY = Math.max(secY << 4, this.limitY);
							int chunkMinZ = chunkZ << 4;
							do {
								if (tMaxY < tMaxZ) {
									by--;
									tMaxY += tDeltaY;
									if (by < secMinY) break;
								} else {
									bz--;
									tMaxZ += tDeltaZ;
									if (bz < chunkMinZ) break;
								}
								id = secIds[((by & 15) << 8) | ((bz & 15) << 4) | lx];
							} while (kinds[id] == BlockLooks.AIR);
							if (by < secMinY || bz < chunkMinZ) {
								continue;
							}
						}
					}
				}
			}
			byte kind = kinds[id];
			if (skippingRock && kind != BlockLooks.SOLID && !(this.underRoof && by + 1 < this.startY && reader.pocket(x, by, bz))) {
				skippingRock = false;
			}
			boolean underside = !skippingRock && (this.underRoof || this.depthLook) && (this.cave || this.roofless) && kind == BlockLooks.SOLID
				&& reader.ceilingUnderside(x, by, bz, reader.lid(x, bz, cut == null ? this.startY : cut.at(x, bz), this.limitY), this.limitY);
			// The baker passes through the underside of a ceiling once the ray has left the rock.
			if (!skippingRock && !underside && (kind == BlockLooks.SOLID || kind == BlockLooks.LAVA || kind == BlockLooks.WATER)) {
				// Fog of war: a cave the player hasn't seen can't be picked, or its floor would leak.
				if ((this.cave || this.roofless) && this.fogOfWar && !this.source.isSeen(x, by, bz) && !this.source.isSeen(x, by + 1, bz)) {
					return NOTHING;
				}
				this.y = by + 1;
				this.z = bz;
				return FOUND;
			}
			if (tMaxY < tMaxZ) {
				by--;
				tMaxY += tDeltaY;
			} else {
				bz--;
				tMaxZ += tDeltaZ;
			}
		}
		return NOTHING;
	}
}
