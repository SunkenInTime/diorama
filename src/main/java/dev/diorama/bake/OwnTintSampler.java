package dev.diorama.bake;

import dev.diorama.data.OwnTints;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
//? if >=26.1 {
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
//?} else {
/*import net.minecraft.world.level.BlockAndTintGetter;
*///?}
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/**
 * Asks mods' block colours at the places the blocks are. {@link BlockLooks} works a block's tint out
 * once, which does for one that follows the biome ({@link BiomeTints} blends that) or never changes.
 * A mod's tint code can also go by the place itself, reading data of its own for it, which only
 * answers for land that's loaded, on the client thread: so it's asked as a chunk is captured. Client
 * thread only.
 */
public final class OwnTintSampler {
	private static final int WHITE = 0xFFFFFF;
	/** Where the chunk's four corner columns are in a grid. */
	private static final int[] CORNERS = {0, OwnTints.GRID - 1, OwnTints.GRID * (OwnTints.GRID - 1), OwnTints.GRID * OwnTints.GRID - 1};
	private static final int[] UNTINTED = new int[OwnTints.GRID * OwnTints.GRID];

	static {
		Arrays.fill(UNTINTED, WHITE);
	}

	private static final TintProbe PROBE = new TintProbe();
	/** Blocks of mods seen so far, and whether their tint is anything but one of the game's biome colours. */
	private static final Map<Block, Boolean> OWN = new IdentityHashMap<>();

	private OwnTintSampler() {
	}

	/** Whether a block's tint may go by its place: a mod's can, and the game's own go by the biome or have one colour. */
	static boolean asks(BlockState state) {
		return !BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("minecraft");
	}

	/**
	 * The chunk's colours, or null when it has no such block. {@code surface} is the top of each
	 * column, indexed {@code (z << 4) | x}, where the colours are asked.
	 */
	public static @Nullable OwnTints sample(LevelChunk chunk, ClientLevel level, int[] surface) {
		Set<BlockState> states = null;
		for (LevelChunkSection section : chunk.getSections()) {
			if (section == null || section.hasOnlyAir()) {
				continue;
			}
			for (BlockState state : states(section.getStates())) {
				if (own(state)) {
					if (states == null) {
						states = new HashSet<>();
					}
					states.add(state);
				}
			}
		}
		if (states == null) {
			return null;
		}
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		Map<Block, int[]> byBlock = new IdentityHashMap<>();
		Map<BlockState, int[]> byState = new IdentityHashMap<>();
		List<BlockState> white = new ArrayList<>();
		for (BlockState state : states) {
			// The chunk's corners first. Most states have no tint, which the game doesn't tell apart
			// from a white one, or the same as the rest of their block: leaves alone have dozens.
			int[] grid = new int[OwnTints.GRID * OwnTints.GRID];
			int[] block = byBlock.get(state.getBlock());
			boolean untinted = true;
			boolean asBlock = block != null;
			for (int i : CORNERS) {
				grid[i] = colour(state, level, at(pos, chunk, surface, i % OwnTints.GRID, i / OwnTints.GRID));
				untinted &= grid[i] == WHITE;
				asBlock &= block != null && block[i] == grid[i];
			}
			if (untinted) {
				white.add(state);
				continue;
			}
			if (asBlock) {
				continue;
			}
			for (int i = 0; i < grid.length; i++) {
				if (!corner(i)) {
					grid[i] = colour(state, level, at(pos, chunk, surface, i % OwnTints.GRID, i / OwnTints.GRID));
				}
			}
			if (block == null) {
				byBlock.put(state.getBlock(), grid);
			} else {
				byState.put(state, grid);
			}
		}
		for (BlockState state : white) {
			// Unlike the rest of its block, such as TerraFirmaCraft's krummholz under snow.
			if (byBlock.containsKey(state.getBlock())) {
				byState.put(state, UNTINTED);
			}
		}
		return byBlock.isEmpty() ? null : new OwnTints(byBlock, byState);
	}

	/** The states a section may hold: its palette, not its 4,096 blocks. */
	private static Set<BlockState> states(PalettedContainer<BlockState> blocks) {
		Set<BlockState> states = new HashSet<>();
		blocks.maybeHas(state -> {
			states.add(state);
			return false;
		});
		if (states.isEmpty()) {
			// So many states that the section has no palette of its own.
			blocks.getAll(states::add);
		}
		return states;
	}

	private static boolean corner(int i) {
		return (i % OwnTints.GRID == 0 || i % OwnTints.GRID == OwnTints.GRID - 1) && (i < OwnTints.GRID || i >= OwnTints.GRID * (OwnTints.GRID - 1));
	}

	private static BlockPos at(BlockPos.MutableBlockPos pos, LevelChunk chunk, int[] surface, int gridX, int gridZ) {
		int x = gridX * OwnTints.STEP;
		int z = gridZ * OwnTints.STEP;
		return pos.set(chunk.getPos().getMinBlockX() + x, surface[z << 4 | x], chunk.getPos().getMinBlockZ() + z);
	}

	private static boolean own(BlockState state) {
		Boolean known = OWN.get(state.getBlock());
		if (known == null) {
			known = asks(state) && !followsBiome(state);
			OWN.put(state.getBlock(), known);
		}
		return known;
	}

	private static boolean followsBiome(BlockState state) {
		PROBE.reset();
		try {
			ask(state, PROBE, BlockPos.ZERO);
		} catch (RuntimeException | Error e) {
			// It needs more of a world than the probe is: it's asked in the real one.
		}
		return PROBE.kind() != Looks.TINT_NONE;
	}

	/** What a block's tint code answers at a place in the world, as 0xRRGGBB: white for none, or if it fails. */
	public static int colour(BlockState state, ClientLevel level, BlockPos pos) {
		try {
			return ask(state, level, pos) & 0xFFFFFF;
		} catch (RuntimeException | Error e) {
			// A mod's code, which can fail in any way: see BlockLooks.
			return WHITE;
		}
	}

	private static int ask(BlockState state, BlockAndTintGetter world, BlockPos pos) {
		BlockColors colors = Minecraft.getInstance().getBlockColors();
		//? if >=26.1 {
		BlockTintSource source = colors.getTintSource(state, 0);
		return source == null ? WHITE : source.colorInWorld(state, world, pos);
		//?} else {
		/*return colors.getColor(state, world, pos, 0);
		*///?}
	}
}
