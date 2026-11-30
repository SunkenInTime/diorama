package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.bake.TileKey;
import dev.diorama.data.ChunkTags;
import dev.diorama.data.Nbt;
import dev.diorama.render.SavedChunkImport;
import dev.diorama.share.ShareClient;
import dev.diorama.share.ShareSettings;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.jspecify.annotations.Nullable;

/**
 * Walking across new land on a dedicated server with {@code share-land=visited}: chunks ahead of
 * Alice generate at view distance and are saved with {@code InhabitedTime = 0} before she comes
 * within spawning distance. Every chunk in the visited strip around her path must still be saved
 * with {@code InhabitedTime > 0} and shared to another player.
 */
final class SharedWalkTest {
	private static final String WORLD = "world-shared-walk";
	private static final int START_CHUNK_X = 12;
	/** Far enough east of spawn (outside default view distance) that the receiving player never loads it live. */
	private static final int CHECK_START_CHUNK_X = 16;
	private static final int END_CHUNK_X = 30;
	/** Within 128 blocks of z=8: every chunk in [-6, 6] is at most 96.5 blocks from Alice's path. */
	private static final int HALF_WIDTH = 6;
	private static final int Z = 8;

	private SharedWalkTest() {
	}

	static void run(ClientGameTestContext context) {
		String node = System.getenv("DIORAMA_NODE");
		if (node == null) {
			throw new AssertionError("This test needs a real server: run it on boat with --env DIORAMA_REAL_SERVER=1");
		}
		Path worldFolder = Path.of(System.getProperty("user.home"), "real-servers", node, WORLD);
		deleteTree(worldFolder);
		try (RealServer server = RealServer.start(true, "level-name=" + WORLD, "level-seed=shared-walk")) {
			server.command("time set noon");
			server.command("gamerule advance_time false");
			server.command("weather clear");
			server.vanillaPlayerJoins("Alice");
			// Stand at START_CHUNK_X and flush so chunks at view distance ahead of Alice are saved on disk with InhabitedTime = 0.
			server.command("tp Alice " + (START_CHUNK_X * 16 + 8) + " 200 " + Z);
			context.waitTicks(20 * 15);
			server.commandAndWait("save-all flush", "Saved the game", 600);

			List<int[]> preSavedZero = new ArrayList<>();
			for (int cx = CHECK_START_CHUNK_X; cx <= END_CHUNK_X; cx++) {
				for (int cz = -HALF_WIDTH; cz <= HALF_WIDTH; cz++) {
					CompoundTag tag = readChunkTag(server.folder, cx, cz);
					if (tag != null && ChunkTags.finished(tag) && Nbt.longValue(tag, "InhabitedTime") == 0L) {
						preSavedZero.add(new int[] {cx, cz});
					}
				}
			}
			if (preSavedZero.isEmpty()) {
				throw new AssertionError("No finished target chunks were saved with InhabitedTime = 0 before Alice walked east");
			}
			Diorama.LOGGER.info("Precondition: {} finished target chunks already on disk with InhabitedTime = 0 before Alice walked east", preSavedZero.size());

			// Move east one chunk at a time, at walking speed (~5.3 blocks/s).
			for (int cx = START_CHUNK_X + 1; cx <= END_CHUNK_X; cx++) {
				server.command("tp Alice " + (cx * 16 + 8) + " 200 " + Z);
				context.waitTicks(20 * 3);
			}
			context.waitTicks(20 * 5);
			server.vanillaPlayerLeaves("Alice");
			server.commandAndWait("save-all flush", "Saved the game", 600);

			List<String> stillZero = new ArrayList<>();
			for (int[] chunk : preSavedZero) {
				CompoundTag tag = readChunkTag(server.folder, chunk[0], chunk[1]);
				if (tag == null || Nbt.longValue(tag, "InhabitedTime") <= 0L) {
					stillZero.add(chunk[0] + "," + chunk[1]);
				}
			}
			if (!stillZero.isEmpty()) {
				throw new AssertionError(stillZero.size() + " of " + preSavedZero.size()
					+ " pre-saved chunks still have InhabitedTime = 0 on disk after Alice walked past them: " + stillZero);
			}

			server.join(context);
			context.waitFor(mc -> ShareClient.sharing() && MapSession.get() != null && MapSession.get().savedChunks() != null, 1200);
			ShareSettings settings = context.computeOnClient(mc -> ShareClient.settings());
			if (settings == null || settings.land() != ShareSettings.Land.VISITED) {
				throw new AssertionError("Expected share-land=visited, got " + settings);
			}
			for (int cx = CHECK_START_CHUNK_X; cx <= END_CHUNK_X; cx++) {
				for (int cz = -HALF_WIDTH; cz <= HALF_WIDTH; cz++) {
					int chunkX = cx;
					int chunkZ = cz;
					if (context.computeOnClient(mc -> MapSession.get().map().chunk(chunkX, chunkZ) != null)) {
						throw new AssertionError("Receiver loaded target chunk " + cx + "," + cz + " live: this wouldn't test sharing");
					}
				}
			}

			int ground = context.computeOnClient(mc -> mc.player.blockPosition().getY());
			context.setScreen(MapScreen::new);
			int midX = ((START_CHUNK_X + END_CHUNK_X) / 2) * 16 + 8;
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(Projection.u(midX, Z), Projection.v(midX, ground, Z), 0.75, TileKey.SURFACE));
			// Wait for all target chunks to be drawn from the server (or timeout so missing coordinates are reported).
			List<String> missing = List.of();
			for (int waited = 0; waited < 20 * 300; waited += 20) {
				missing = missingChunks(context);
				if (missing.isEmpty()) {
					break;
				}
				context.waitTicks(20);
			}
			context.waitFor(mc -> job().idle(), 6000);
			DioramaClientTest.settle(context, 200);
			context.takeScreenshot("shared-walk");

			int total = (END_CHUNK_X - CHECK_START_CHUNK_X + 1) * (HALF_WIDTH * 2 + 1);
			missing = missingChunks(context);
			Diorama.LOGGER.info("Shared walk strip (cx={}..{}, cz={}..{}): {}/{} drawn, {} missing {}",
				CHECK_START_CHUNK_X, END_CHUNK_X, -HALF_WIDTH, HALF_WIDTH, total - missing.size(), total, missing.size(), missing);
			context.setScreen(() -> null);
			RealServer.leave(context);
			if (!missing.isEmpty()) {
				throw new AssertionError("Missing " + missing.size() + " of " + total
					+ " visited chunks along Alice's walk: " + missing);
			}
		} finally {
			deleteTree(worldFolder);
		}
	}

	private static void deleteTree(Path root) {
		if (!Files.exists(root)) {
			return;
		}
		try (var walk = Files.walk(root)) {
			walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
				try {
					Files.deleteIfExists(path);
				} catch (IOException e) {
					throw new java.io.UncheckedIOException(e);
				}
			});
		} catch (IOException | java.io.UncheckedIOException e) {
			throw new AssertionError("Couldn't clear " + root, e);
		}
	}

	private static List<String> missingChunks(ClientGameTestContext context) {
		return context.computeOnClient(mc -> {
			SavedChunkImport fill = job();
			List<String> missing = new ArrayList<>();
			for (int cx = CHECK_START_CHUNK_X; cx <= END_CHUNK_X; cx++) {
				for (int cz = -HALF_WIDTH; cz <= HALF_WIDTH; cz++) {
					if (!fill.drewChunk(cx, cz)) {
						missing.add(cx + "," + cz);
					}
				}
			}
			return missing;
		});
	}

	private static @Nullable CompoundTag readChunkTag(Path serverFolder, int chunkX, int chunkZ) {
		String name = "r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".mca";
		for (Path region : List.of(serverFolder.resolve(WORLD + "/dimensions/minecraft/overworld/region"), serverFolder.resolve(WORLD + "/region"))) {
			Path file = region.resolve(name);
			if (!Files.isRegularFile(file)) {
				continue;
			}
			try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
				int index = ((chunkZ & 31) << 5) | (chunkX & 31);
				ByteBuffer locBuf = ByteBuffer.allocate(4);
				readFully(channel, locBuf, index * 4L);
				int loc = locBuf.getInt(0);
				if (loc == 0) {
					return null;
				}
				long start = ((long) (loc >>> 8)) * 4096L;
				ByteBuffer head = ByteBuffer.allocate(5);
				readFully(channel, head, start);
				int length = head.getInt(0);
				int version = head.get(4) & 0xFF;
				InputStream raw;
				if ((version & 0x80) != 0) {
					raw = Files.newInputStream(region.resolve("c." + chunkX + "." + chunkZ + ".mcc"));
					version &= 0x7F;
				} else {
					ByteBuffer data = ByteBuffer.allocate(length - 1);
					readFully(channel, data, start + 5);
					raw = new ByteArrayInputStream(data.array());
				}
				try (InputStream source = raw) {
					RegionFileVersion format = RegionFileVersion.fromId(version);
					if (format == null) {
						return null;
					}
					try (DataInputStream in = new DataInputStream(new BufferedInputStream(format.wrap(source)))) {
						return NbtIo.read(in);
					}
				}
			} catch (IOException e) {
				throw new AssertionError("Couldn't read chunk " + chunkX + "," + chunkZ + " from " + file, e);
			}
		}
		return null;
	}

	private static void readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
		while (buffer.hasRemaining()) {
			if (channel.read(buffer, position + buffer.position()) < 0) {
				throw new IOException("region file ends early");
			}
		}
	}

	private static SavedChunkImport job() {
		return MapSession.get().savedChunks();
	}
}
