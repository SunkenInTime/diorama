package dev.diorama.data;

import java.util.IdentityHashMap;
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

	/** How far a colour channel can move before it's worth drawing the chunk again: less can't be seen. */
	private static final int CLOSE = 8;

	/**
	 * These colours, for a chunk captured again after {@code before}: a block's from before, while it's
	 * close, since a mod's colours can drift with its seasons and only what changed is drawn again,
	 * which would show as a patch. Null if any has moved further: then the whole chunk is due.
	 */
	@Nullable OwnTints after(OwnTints before) {
		Map<Block, int[]> blocks = new IdentityHashMap<>(this.byBlock);
		Map<BlockState, int[]> states = new IdentityHashMap<>(this.byState);
		return keep(blocks, before.byBlock) && keep(states, before.byState) ? new OwnTints(blocks, states) : null;
	}

	private static <K> boolean keep(Map<K, int[]> now, Map<K, int[]> before) {
		for (Map.Entry<K, int[]> each : now.entrySet()) {
			int[] old = before.get(each.getKey());
			if (old == null) {
				continue;
			}
			for (int i = 0; i < old.length; i++) {
				for (int shift = 0; shift <= 16; shift += 8) {
					if (Math.abs((old[i] >> shift & 0xFF) - (each.getValue()[i] >> shift & 0xFF)) > CLOSE) {
						return false;
					}
				}
			}
			each.setValue(old);
		}
		return true;
	}

	/** The colour at one of the chunk's columns, between those asked, or -1 if the block wasn't here. */
	int at(BlockState state, int x, int z) {
		int @Nullable [] grid = this.byState.get(state);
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
