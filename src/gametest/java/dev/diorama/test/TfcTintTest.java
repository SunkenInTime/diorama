package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.Facing;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.bake.BlockLooks;
import dev.diorama.bake.OwnTintSampler;
import dev.diorama.bake.TileKey;
import dev.diorama.data.ChunkSnapshot;
import java.util.HashSet;
import java.util.Set;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Grass and leaves a mod colours by the place itself (opt-in: {@code tfc-tint}, with TerraFirmaCraft
 * installed), not through a biome colour: the map had one colour for all of it (#550). In the cold
 * north and the warm south of a TerraFirmaCraft world, what a bake reads for each column must be the
 * game's colour there, in a turned view too, and follow the seasons a chunk at a time. The map, and
 * the game looking down at the same land.
 */
final class TfcTintTest {
	/**
	 * The most a colour channel may be off. Colours between those asked are mixed, and the mod's go by
	 * height too: vines down a cliff were 11 off. What this has caught was 26 off and more.
	 */
	private static final int CLOSE = 16;

	private TfcTintTest() {
	}

	static void run(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(settings -> {
			settings.setSeed("1");
			settings.setWorldType(new WorldCreationUiState.WorldTypeEntry(settings.getSettings().worldgenLoadContext().lookupOrThrow(Registries.WORLD_PRESET)
				.listElements().filter(preset -> preset.key().toString().contains("tfc:overworld")).findFirst()
				.orElseThrow(() -> new AssertionError("DIORAMA_TESTS=tfc-tint needs TerraFirmaCraft installed"))));
		}).create()) {
			world.getServer().runCommand("time set noon");
			world.getServer().runCommand("gamemode spectator @a");
			check(context, world, "north", -9000);
			check(context, world, "south", 9000);
			boolean turned = season(context, world, "south", 9000);
			world.getServer().runCommand("tp @a 0 220 -9000 180 90");
			context.waitFor(mc -> mc.player.blockPosition().getZ() == -9000, 400);
			context.waitTicks(400);
			turned |= season(context, world, "north", -9000);
			if (!turned) {
				throw new AssertionError("No season moved a colour near the player far enough to check the map follows it");
			}
		}
	}

	private static void check(ClientGameTestContext context, TestSingleplayerContext world, String name, int z) {
		world.getServer().runCommand("tp @a 0 220 " + z + " 180 90");
		context.waitFor(mc -> mc.player.blockPosition().getZ() == z, 400);
		context.waitTicks(400);
		String result = context.computeOnClient(mc -> {
			int columns = 0;
			int worst = 0;
			String worstAt = "";
			Set<Integer> colours = new HashSet<>();
			BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
			BlockLooks looks = BlockLooks.get();
			for (int x = -80; x < 80; x++) {
				for (int bz = z - 80; bz < z + 80; bz++) {
					ChunkSnapshot chunk = MapSession.get().map().worldChunk(x >> 4, bz >> 4);
					if (chunk == null) {
						continue;
					}
					pos.set(x, chunk.surface(x & 15, bz & 15) - 1, bz);
					BlockState state = mc.level.getBlockState(pos);
					int ours = chunk.ownTint(state, x & 15, bz & 15);
					int game = OwnTintSampler.colour(state, mc.level, pos);
					if (ours < 0) {
						// Right for a block with no tint of its own, which the game gives white: one it colours was missed.
						if (game != 0xFFFFFF && looks.tint[looks.lookId(state)] == BlockLooks.TINT_OWN) {
							throw new AssertionError(String.format("%s: the map has no colour for %s at %s, the game %06X", name, state, pos.toShortString(), game));
						}
						continue;
					}
					columns++;
					colours.add(game);
					if (off(game, ours) > worst) {
						worst = off(game, ours);
						worstAt = String.format("%s at %s: the map has %06X, the game %06X", state, pos.toShortString(), ours, game);
					}
					int turned = chunk.turned(Facing.EAST).ownTint(Facing.EAST.turned(state), Facing.EAST.blockX(x, bz) & 15, Facing.EAST.blockZ(x, bz) & 15);
					if (turned != ours) {
						throw new AssertionError(String.format("%s: the map turned east has %06X at %d, %d, and facing north %06X", name, turned, x, bz, ours));
					}
				}
			}
			if (columns < 1000 || colours.size() < 10) {
				throw new AssertionError(name + ": only " + columns + " columns of tinted land in " + colours.size() + " colours to check");
			}
			if (worst > CLOSE) {
				throw new AssertionError(name + ": a colour channel is " + worst + " off the game's, " + worstAt);
			}
			return columns + " columns in " + colours.size() + " colours, " + worst + " off at most";
		});
		Diorama.LOGGER.info("tfc-tint {}: {}", name, result);
		context.takeScreenshot("tfc-tint-" + name + "-world");
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(0, Projection.v(70, z), 2.0, TileKey.SURFACE));
		DioramaClientTest.settle(context, 80);
		context.takeScreenshot("tfc-tint-" + name + "-map");
		context.setScreen(() -> null);
	}

	/**
	 * Months pass until a chunk's colours have moved from those it was captured with, then one block of
	 * it changes: all of the chunk must have the season's colours, not only the land around the
	 * block. False if none moved in a year.
	 */
	private static boolean season(ClientGameTestContext context, TestSingleplayerContext world, String name, int z) {
		for (int month = 1; month <= 12; month++) {
			world.getServer().runCommand("time add months 1");
			context.waitTicks(40);
			int[] moved = context.computeOnClient(mc -> {
				int[] most = {0, 0, 0};
				for (int cx = -3; cx <= 3; cx++) {
					for (int cz = (z >> 4) - 3; cz <= (z >> 4) + 3; cz++) {
						int off = worst(mc.level, cx, cz);
						if (off > most[0]) {
							most = new int[] {off, cx, cz};
						}
					}
				}
				return most;
			});
			if (moved[0] <= SEASON) {
				continue;
			}
			int x = (moved[1] << 4) + 1;
			int bz = (moved[2] << 4) + 1;
			map(context, "tfc-tint-" + name + "-season-1-before", x, bz);
			int y = context.computeOnClient(mc -> MapSession.get().map().worldChunk(moved[1], moved[2]).surface(1, 1));
			world.getServer().runCommand("setblock " + x + " " + y + " " + bz + " minecraft:gold_block");
			context.waitFor(mc -> worst(mc.level, moved[1], moved[2]) <= SEASON, 400);
			Diorama.LOGGER.info("tfc-tint {}: after {} months chunk {}, {} was {} off, and {} once a block in it changed", name, month, moved[1], moved[2], moved[0],
				context.computeOnClient(mc -> worst(mc.level, moved[1], moved[2])));
			map(context, "tfc-tint-" + name + "-season-2-after", x, bz);
			return true;
		}
		return false;
	}

	/** The most a season may leave a colour off: the 8 the map lets drift, and what mixing adds. */
	private static final int SEASON = 8 + CLOSE;

	/** How far a chunk's colours on the map are from the game's now. */
	private static int worst(ClientLevel level, int chunkX, int chunkZ) {
		ChunkSnapshot chunk = MapSession.get().map().worldChunk(chunkX, chunkZ);
		int worst = 0;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int i = 0; chunk != null && i < 256; i++) {
			pos.set((chunkX << 4) + (i & 15), chunk.surface(i & 15, i >> 4) - 1, (chunkZ << 4) + (i >> 4));
			BlockState state = level.getBlockState(pos);
			int ours = chunk.ownTint(state, i & 15, i >> 4);
			if (ours >= 0) {
				worst = Math.max(worst, off(OwnTintSampler.colour(state, level, pos), ours));
			}
		}
		return worst;
	}

	private static void map(ClientGameTestContext context, String name, int x, int z) {
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(x + 7, Projection.v(75, z + 7), 8.0, TileKey.SURFACE));
		DioramaClientTest.settle(context, 80);
		context.takeScreenshot(name);
		context.setScreen(() -> null);
	}

	private static int off(int a, int b) {
		return Math.max(Math.abs((a >> 16 & 255) - (b >> 16 & 255)), Math.max(Math.abs((a >> 8 & 255) - (b >> 8 & 255)), Math.abs((a & 255) - (b & 255))));
	}
}
