package dev.diorama.api;

import org.jetbrains.annotations.ApiStatus;

/**
 * Where a block's tint comes from on the map, for blocks whose colour in the world follows
 * something of the addon's own rather than the biome: a climate, a season. The game's tint code
 * for such blocks reads the addon's data for the position directly, and asks the world for no
 * biome colour, so on its own Diorama can only give each of those blocks one colour everywhere.
 * See {@link DioramaApi#columnTint}.
 *
 * <p>Diorama asks for every fourth column of a chunk, once, and blends the columns between, as it
 * blends biome colours; it asks again only after {@link TintHandle#refresh}. Unlike the rest of
 * the API, {@link #color} is called from the threads that draw the map, often several at once.
 * Experimental.
 */
@ApiStatus.Experimental
@FunctionalInterface
public interface ColumnTint {
	/**
	 * {@return the tint of the column at this block position, as {@code 0xRRGGBB}} The bits above
	 * those are ignored.
	 *
	 * <p>Called for the dimension the player is in, from map drawing threads, also for chunks the
	 * game has unloaded, which the map redraws from what it kept of them: an addon whose colours
	 * depend on chunk data keeps its own copy of what it needs. Must be cheap, must not block, and
	 * must be safe to call from several threads at once. If it throws, the addon is switched off
	 * as for any other failure, and its blocks get the one colour Diorama would give them without
	 * it.
	 *
	 * @param blockX the column's x in the world
	 * @param blockZ the column's z in the world
	 */
	int color(int blockX, int blockZ);
}
