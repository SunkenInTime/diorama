package dev.diorama.data;

import java.util.Map;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * One chunk's colours for the blocks whose tint a mod works out from the place itself, not from a
 * biome colour, such as TerraFirmaCraft's grass by its own climate (#550). Asked of the game as the
 * chunk is captured ({@link dev.diorama.bake.OwnTintSampler}), at every fifth column, the chunk's
 * edges among them. Never in the next chunk, which may not have loaded: the mod would answer for
 * land it knows nothing about. Never changed: any thread can read it.
 *
 * @param byBlock {@link #GRID} by {@link #GRID} colours of each block, as 0xRRGGBB, from the
 *     chunk's north-west corner
 * @param byState the same for the states a mod colours unlike the rest of their block
 */
public record OwnTints(Map<Block, int[]> byBlock, Map<BlockState, int[]> byState) {
	/** Colours along each side: columns 0, 5, 10 and 15. */
	public static final int GRID = 4;
	/** Columns from one to the next. */
	public static final int STEP = 5;

	/** The colour at one of the chunk's columns, between those asked, or -1 if the block wasn't here. */
	int at(BlockState state, int x, int z) {
		int[] grid = this.byState.get(state);
		if (grid == null) {
			grid = this.byBlock.get(state.getBlock());
		}
		if (grid == null) {
			return -1;
		}
		int column = Math.min(x / STEP, GRID - 2);
		int row = Math.min(z / STEP, GRID - 2);
		int corner = row * GRID + column;
		int east = x - column * STEP;
		int south = z - row * STEP;
		int colour = 0;
		for (int shift = 0; shift <= 16; shift += 8) {
			int north = (grid[corner] >> shift & 0xFF) * (STEP - east) + (grid[corner + 1] >> shift & 0xFF) * east;
			int below = (grid[corner + GRID] >> shift & 0xFF) * (STEP - east) + (grid[corner + GRID + 1] >> shift & 0xFF) * east;
			colour |= (north * (STEP - south) + below * south + STEP * STEP / 2) / (STEP * STEP) << shift;
		}
		return colour;
	}
}
