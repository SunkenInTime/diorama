package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.Facing;
import dev.diorama.MapStyle;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.bake.BlockLooks;
import dev.diorama.bake.ChunkSource;
import dev.diorama.bake.MapPick;
import dev.diorama.bake.Overlays;
import dev.diorama.bake.TileBaker;
import dev.diorama.bake.TileImage;
import dev.diorama.bake.TileKey;
import dev.diorama.bake.TileSpots;
import dev.diorama.bake.TileSurface;
import dev.diorama.bake.TurnedSource;
import dev.diorama.data.ChunkSnapshot;
import dev.diorama.data.ChunkTags;
import dev.diorama.data.SavedChunk;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.jspecify.annotations.Nullable;

/**
 * Pins what the CPU tracer draws, bit for bit: every pixel, overlay bit, light, spot and pick of
 * a fixed set of bakes has to hash to what was recorded, so a change that is meant to keep the
 * tracer's output (a faster path, a cache, a refactor) can show that it did, and one pixel off
 * fails. {@code DIORAMA_TESTS=tracer-exact}, on its own or with other sections.
 *
 * <p>The bakes read a world this class makes up from a seed, not the game's: generated terrain
 * differs between runs in small ways (what has ticked, which chunks have arrived), and a hash
 * forgives nothing. The made-up world goes through the same door saved chunks do
 * ({@link ChunkTags#read}, {@link ChunkSnapshot#fromSave}), so the tracer reads real snapshots
 * with real block states, light, biomes and this game's own {@link BlockLooks}.
 *
 * <p>The recorded hashes are in {@code src/gametest/resources/tracer-exact/}, one file per
 * Minecraft data version and loader, since textures and tints can differ between them. Most
 * don't, and their file is one line, {@code same as <another file's name>}. The files with hashes
 * say in their first lines which commit's tracer made them.
 *
 * <ul>
 * <li>To check a change that should leave the output alone, run the section: it fails on any
 * difference and saves the pictures that differ as {@code screenshots/tracer-exact-*.png}.
 * <li>To check it against another commit on this machine instead of the recorded files (another
 * CPU architecture or Java may round the last bit of a sine differently): run that commit with
 * {@code DIORAMA_TRACER_RECORD=/some/file}, then this one with {@code DIORAMA_TRACER_EXPECT=/some/file}.
 * <li>After a change that is meant to alter what the tracer draws, record again with
 * {@code DIORAMA_TRACER_RECORD=1} and replace the files of the versions you ran. Each is written to
 * {@code tracer-exact/} in the game folder, and logged as {@code TRACER-EXACT <file> <output> <hash>}
 * lines, which is what comes back from a run on another machine.
 * </ul>
 *
 * <p>Not covered: builds above y 320 ({@code TallChunks}), which only a taller world has room
 * for; the {@code tall-world} section runs those in the game.
 */
public final class TracerExactTest {
	private static final int MIN_Y = -64;
	private static final int MAX_Y = 320;
	private static final int SECTIONS = (MAX_Y - MIN_Y) >> 4;
	private static final int SEA = 66;
	/** One above the tallest thing the overworld generator below can place. */
	private static final int OVERWORLD_TOP = 208;
	private static final int ROOF = 128;
	private static final long SEED = 0x44494F52414D41L;
	private static final int SIZE = Projection.TILE_PIXELS;

	private final BlockLooks looks;
	private final Map<String, String> hashes = new LinkedHashMap<>();
	private final Map<String, int[]> pictures = new LinkedHashMap<>();

	private final Path game;

	private TracerExactTest(BlockLooks looks, Path game) {
		this.looks = looks;
		this.game = game;
	}

	public static void run(ClientGameTestContext context) {
		Level level = context.computeOnClient(mc -> mc.level);
		TracerExactTest test = new TracerExactTest(context.computeOnClient(mc -> BlockLooks.get()), context.computeOnClient(mc -> mc.gameDirectory.toPath()));
		World overworld = new World(level, false, false);
		World nether = new World(level, true, false);
		World hollow = new World(level, false, true);
		List<Scene> scenes = test.scenes(overworld, nether, hollow);
		for (int i = 0; i < scenes.size(); i++) {
			Scene scene = scenes.get(i);
			long start = System.nanoTime();
			// On the client thread, as bench does: the style and facing are the game's own while a scene runs.
			context.runOnClient(mc -> {
				MapStyle style = MapStyle.get();
				Facing facing = Projection.facing();
				boolean fast = TileBaker.fast();
				try {
					MapStyle.set(scene.style);
					Projection.setFacing(scene.facing);
					TileBaker.setFast(scene.fast);
					scene.body.run();
				} finally {
					MapStyle.set(style);
					Projection.setFacing(facing);
					TileBaker.setFast(fast);
				}
			});
			Diorama.LOGGER.info("Tracer scene {} of {} took {} ms", i + 1, scenes.size(), (System.nanoTime() - start) / 1_000_000);
		}
		context.runOnClient(mc -> MapStyle.set(Settings.get().style()));
		DioramaClientTest.catchUp(context);
		test.finish();
	}

	private record Scene(MapStyle style, Facing facing, boolean fast, Runnable body) {
	}

	private List<Scene> scenes(World overworld, World nether, World hollow) {
		List<Scene> scenes = new ArrayList<>();
		ChunkSource sky = new View(overworld, false, false);
		ChunkSource holes = new View(overworld, true, false);
		ChunkSource depth = new View(overworld, false, true);
		ChunkSource depthHoles = new View(overworld, true, true);
		ChunkSource roofed = new View(nether, false, false);
		ChunkSource roofedHoles = new View(nether, true, false);
		TileKey a = new TileKey(TileKey.SURFACE, 3, 2);
		TileKey b = new TileKey(TileKey.SURFACE, -2, -3);
		// Over the lake, and over the world's x 0 and z 0.
		TileKey c = new TileKey(TileKey.SURFACE, 0, 0);
		Overlays overlays = new Overlays(SEED, true);
		MapStyle flat50 = MapStyle.FLAT.withPitch(50);
		MapStyle flat60 = MapStyle.FLAT.withPitch(60);
		int[][] saved = new int[1][];
		byte[][] savedLight = new byte[1][];
		int[][] savedSpots = new int[1][];

		// The sky view, in the looks players can pick and the parts of them a style can change.
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			TileImage image = TileBaker.bake(a, sky, this.looks, null, false);
			saved[0] = image.mips()[0];
			savedLight[0] = image.blockLight();
			savedSpots[0] = this.image("sky default a", image, sky, false, null);
		}));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> this.image("sky default b", TileBaker.bake(b, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false,
			() -> this.image("sky default a overlays", TileBaker.bake(a, sky, this.looks, null, false, null, overlays), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false,
			() -> this.image("sky default b overlays without slime", TileBaker.bake(b, sky, this.looks, null, false, null, new Overlays(null, true)), sky, false, null)));
		scenes.add(new Scene(flat50, Facing.NORTH, false, () -> this.image("sky flat 50 a", TileBaker.bake(a, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(flat60, Facing.NORTH, false, () -> this.image("sky flat 60 a", TileBaker.bake(a, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(flat60, Facing.NORTH, false, () -> this.image("sky flat 60 b", TileBaker.bake(b, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.BASELINE, Facing.NORTH, false, () -> this.image("sky baseline b", TileBaker.bake(b, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT.withBlockVariation(0.5F), Facing.NORTH, false,
			() -> this.image("sky block variation a", TileBaker.bake(a, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT.withSunElevation(MapStyle.MIN_SUN_ELEVATION), Facing.NORTH, false,
			() -> this.image("sky sun 25 a", TileBaker.bake(a, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT.withSunElevation(MapStyle.MAX_SUN_ELEVATION), Facing.NORTH, false,
			() -> this.image("sky sun 60 b", TileBaker.bake(b, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT.withSkyOcclusion(0).withCornerOcclusion(0).withHeightShade(0).withClearWater(false), Facing.NORTH, false,
			() -> this.image("sky no occlusion a", TileBaker.bake(a, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, true, () -> this.image("sky default a fast", TileBaker.bake(a, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, true,
			() -> this.image("sky default b fast overlays", TileBaker.bake(b, sky, this.looks, null, false, null, overlays), sky, false, null)));

		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false,
			() -> this.image("sky default c", TileBaker.bake(c, sky, this.looks, null, false, null, overlays), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT.withClearWater(false), Facing.NORTH, false,
			() -> this.image("sky murky water c", TileBaker.bake(c, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.BASELINE, Facing.NORTH, true, () -> this.image("sky baseline c fast", TileBaker.bake(c, sky, this.looks, null, false), sky, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			TileKey cut = new TileKey(62, 0, 0);
			this.image("cave through 62 c", TileBaker.bake(cut, sky, this.looks, null, false), sky, false, null);
			this.image("cave depth 62 c fog", TileBaker.bake(cut, depth, this.looks, null, true), depth, true, null);
			this.pixels("reference sky c", TileBaker.reference(c, sky, this.looks, false, null, null));
			this.surface("surface sky c", TileBaker.surface(c, 1, sky, this.looks, false, 0, 0, SIZE, 160));
			this.picks("pick sky c", new MapPick(sky, this.looks, c, false), c);
		}));

		// Re-bakes of the blocks a change touched, and a tile at the edge of what the map has, with
		// and without what was saved of it.
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.image("sky default a patches", TileBaker.bake(a, sky, this.looks, patches(), false), sky, false, null);
			this.image("sky default a patches overlays", TileBaker.bake(a, sky, this.looks, patches(), false, null, overlays), sky, false, null);
		}));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> this.image("sky default a holes", TileBaker.bake(a, holes, this.looks, null, false), holes, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.image("sky default a holes saved",
				TileBaker.bake(a, holes, this.looks, null, false, saved[0], savedLight[0], savedSpots[0], overlays), holes, false, savedSpots[0]);
			this.image("sky default a holes saved patches",
				TileBaker.bake(a, holes, this.looks, patches(), false, saved[0], savedLight[0], savedSpots[0], null), holes, false, savedSpots[0]);
		}));
		scenes.add(new Scene(flat60, Facing.NORTH, false, () -> this.image("sky flat 60 b holes", TileBaker.bake(b, holes, this.looks, null, false), holes, false, null)));

		// The map turned to face each other way.
		for (Facing facing : new Facing[] {Facing.EAST, Facing.SOUTH, Facing.WEST}) {
			ChunkSource turned = new TurnedSource(sky, facing);
			scenes.add(new Scene(MapStyle.DEFAULT, facing, false,
				() -> this.image("sky default a facing " + facing.id(), TileBaker.bake(a, turned, this.looks, null, false, null, overlays), turned, false, null)));
		}
		ChunkSource turnedCave = new TurnedSource(depth, Facing.WEST);
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.WEST, false,
			() -> this.image("cave depth 44 a facing west", TileBaker.bake(new TileKey(44, 3, 2), turnedCave, this.looks, null, true), turnedCave, true, null)));

		// Cave slices: seeing through rock (Xaero's cave mode) and the depth look, with and without fog of war.
		for (int cut : new int[] {44, 84, -20}) {
			TileKey ca = new TileKey(cut, 3, 2);
			TileKey cb = new TileKey(cut, -2, -3);
			scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
				this.image("cave through " + cut + " a", TileBaker.bake(ca, sky, this.looks, null, false), sky, false, null);
				this.image("cave through " + cut + " a fog", TileBaker.bake(ca, sky, this.looks, null, true, null, overlays), sky, true, null);
			}));
			scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
				this.image("cave depth " + cut + " a", TileBaker.bake(ca, depth, this.looks, null, false, null, overlays), depth, false, null);
				this.image("cave depth " + cut + " a fog", TileBaker.bake(ca, depth, this.looks, null, true), depth, true, null);
			}));
			scenes.add(new Scene(flat60, Facing.NORTH, false, () -> {
				this.image("cave through " + cut + " b flat 60", TileBaker.bake(cb, sky, this.looks, null, true), sky, true, null);
				this.image("cave depth " + cut + " b flat 60", TileBaker.bake(cb, depth, this.looks, null, false), depth, false, null);
			}));
		}
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			TileKey ca = new TileKey(44, 3, 2);
			this.image("cave depth 44 a patches", TileBaker.bake(ca, depth, this.looks, patches(), true), depth, true, null);
			this.image("cave through 44 a patches", TileBaker.bake(ca, sky, this.looks, patches(), false, null, overlays), sky, false, null);
			this.image("cave depth 44 a holes", TileBaker.bake(ca, depthHoles, this.looks, null, false), depthHoles, false, null);
			this.image("cave through 44 a holes fast", TileBaker.bake(ca, holes, this.looks, null, true), holes, true, null);
		}));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, true,
			() -> this.image("cave depth 44 a fast", TileBaker.bake(new TileKey(44, 3, 2), depth, this.looks, null, false), depth, false, null)));

		// Under a roof, as the Nether: the sky view with the rock over the first open space lifted
		// off, its slices, and a slice cut over the roof (#531).
		TileKey na = new TileKey(TileKey.SURFACE, 1, 1);
		TileKey nb = new TileKey(TileKey.SURFACE, -3, 2);
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.image("roof sky a", TileBaker.bake(na, roofed, this.looks, null, false), roofed, false, null);
			this.image("roof sky a fog overlays", TileBaker.bake(na, roofed, this.looks, null, true, null, overlays), roofed, true, null);
		}));
		scenes.add(new Scene(flat60, Facing.NORTH, false, () -> this.image("roof sky b flat 60", TileBaker.bake(nb, roofed, this.looks, null, false), roofed, false, null)));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.image("roof sky a patches", TileBaker.bake(na, roofed, this.looks, patches(), false), roofed, false, null);
			this.image("roof sky a holes", TileBaker.bake(na, roofedHoles, this.looks, null, false), roofedHoles, false, null);
		}));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, true, () -> this.image("roof sky b fast", TileBaker.bake(nb, roofed, this.looks, null, false), roofed, false, null)));
		for (int cut : new int[] {70, 40, 230}) {
			TileKey ca = new TileKey(cut, 1, 1);
			scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
				this.image("roof cave " + cut + " a", TileBaker.bake(ca, roofed, this.looks, null, false), roofed, false, null);
				this.image("roof cave " + cut + " a fog", TileBaker.bake(ca, roofed, this.looks, null, true, null, overlays), roofed, true, null);
			}));
		}
		ChunkSource turnedRoof = new TurnedSource(roofed, Facing.EAST);
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.EAST, false,
			() -> this.image("roof sky a facing east", TileBaker.bake(na, turnedRoof, this.looks, null, false), turnedRoof, false, null)));

		// What a GPU bake is checked against and the web map draws: four samples whatever the quality.
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, true, () -> {
			byte[] info = new byte[SIZE * SIZE];
			this.pixels("reference sky a", TileBaker.reference(a, sky, this.looks, false, overlays, info));
			this.put("reference sky a info", new Hash().bytes(info));
			int[] ground = new int[SIZE * SIZE];
			this.pixels("reference sky b ground", TileBaker.reference(b, sky, this.looks, ground));
			this.put("reference sky b ground z", new Hash().ints(ground));
		}));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.pixels("reference cave depth 44 a fog", TileBaker.reference(new TileKey(44, 3, 2), depth, this.looks, true, null, null));
			this.pixels("reference cave through 84 a", TileBaker.reference(new TileKey(84, 3, 2), sky, this.looks, false, null, null));
			this.pixels("reference roof sky a", TileBaker.reference(na, roofed, this.looks, false, null, null));
			this.pixels("reference roof cave 70 a fog", TileBaker.reference(new TileKey(70, 1, 1), roofed, this.looks, true, null, null));
		}));
		scenes.add(new Scene(flat60, Facing.NORTH, false, () -> this.pixels("reference sky a flat 60", TileBaker.reference(a, sky, this.looks, false, null, null))));

		// What crafts' shadows and moving lights read back from a tile.
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.surface("surface sky a", TileBaker.surface(a, 1, sky, this.looks, false, 96, 128, 256, 192));
			this.surface("surface sky b holes", TileBaker.surface(b, 1, holes, this.looks, false, 0, 320, SIZE, 96));
		}));
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.surface("surface cave depth 44 a fog", TileBaker.surface(new TileKey(44, 3, 2), 1, depth, this.looks, true, 64, 64, 320, 256));
			this.surface("surface cave through 84 a", TileBaker.surface(new TileKey(84, 3, 2), 1, sky, this.looks, false, 0, 0, 256, 256));
			this.surface("surface roof cave 70 a", TileBaker.surface(new TileKey(70, 1, 1), 1, roofed, this.looks, false, 128, 128, 256, 256));
			this.surface("surface roof sky a", TileBaker.surface(na, 1, roofed, this.looks, false, 0, 0, 128, 128));
		}));
		scenes.add(new Scene(flat60, Facing.NORTH, false, () -> this.surface("surface sky a flat 60", TileBaker.surface(a, 1, sky, this.looks, false, 200, 40, 240, 240))));
		for (MapStyle style : new MapStyle[] {MapStyle.DEFAULT, MapStyle.DEFAULT.withSunElevation(MapStyle.MIN_SUN_ELEVATION), flat60}) {
			scenes.add(new Scene(style, Facing.NORTH, false, () -> this.sunBlocked("sun blocked a " + style.pitchDegrees() + " " + style.sunElevation(), a, sky)));
		}

		// Where a click on the map lands.
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.picks("pick sky a", new MapPick(sky, this.looks, a, false), a);
			this.picks("pick sky a from world top", MapPick.fromWorldTop(sky, this.looks, a, false), a);
			this.picks("pick sky a holes", new MapPick(holes, this.looks, a, false), a);
			this.picks("pick sky a holes without guesses", new MapPick(holes, this.looks, a, false).withoutGuesses(), a);
			this.picks("pick sky a holes saved", new MapPick(holes, this.looks, a, false).passWhereSaved(savedSpots[0]), a);
			TileKey ca = new TileKey(44, 3, 2);
			this.picks("pick cave through 44 a fog", new MapPick(sky, this.looks, ca, true), ca);
			this.picks("pick cave depth 44 a", new MapPick(depth, this.looks, ca, false), ca);
			this.picks("pick roof sky a", new MapPick(roofed, this.looks, na, false), na);
			TileKey nc = new TileKey(70, 1, 1);
			this.picks("pick roof cave 70 a fog", new MapPick(roofed, this.looks, nc, true), nc);
		}));
		scenes.add(new Scene(flat60, Facing.NORTH, false, () -> this.picks("pick sky b flat 60", new MapPick(sky, this.looks, b, false), b)));
		ChunkSource turned = new TurnedSource(sky, Facing.SOUTH);
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.SOUTH, false, () -> this.picks("pick sky a facing south", new MapPick(turned, this.looks, a, false), a)));

		// The first bakes again, now that every cache the chunks keep between bakes is warm.
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			this.again("sky default a", TileBaker.bake(a, sky, this.looks, null, false));
			this.again("cave depth 44 a", TileBaker.bake(new TileKey(44, 3, 2), depth, this.looks, null, false, null, overlays));
			this.again("roof sky a", TileBaker.bake(na, roofed, this.looks, null, false));
		}));

		// Whole tiles of the sky view are drawn a quicker way (ColumnBaker), the rest ray by ray: hashes
		// recorded anew after a change to one would hide that the other no longer draws the same.
		scenes.add(new Scene(MapStyle.DEFAULT, Facing.NORTH, false, () -> {
			for (TileKey key : List.of(a, b, c)) {
				this.bothWays(key, sky, null);
				this.bothWays(key, holes, null);
			}
			this.bothWays(a, holes, savedSpots[0]);
			// Rays through the lake fall far under the world's middle here, past chunks the map doesn't have.
			for (TileKey key : List.of(a, c)) {
				this.bothWays(key, new View(hollow, false, false), null);
				this.bothWays(key, new View(hollow, true, false), savedSpots[0]);
			}
		}));
		return scenes;
	}

	/** A few re-bake blocks: corners, an edge, and some in the middle. */
	private static BitSet patches() {
		BitSet blocks = new BitSet();
		int perRow = SIZE / TileImage.BLOCK;
		for (int block : new int[] {0, perRow - 1, perRow * 5 + 7, perRow * 5 + 8, perRow * 9 + 3, perRow * (perRow - 1), perRow * perRow - 1}) {
			blocks.set(block);
		}
		return blocks;
	}

	/** Records everything a bake made, and the spots saved with it; returns the spots. */
	private int @Nullable [] image(String name, TileImage image, ChunkSource source, boolean fog, int @Nullable [] savedSpots) {
		this.put(name, imageHash(image));
		if (image.isFull()) {
			this.pictures.put(name, image.mips()[0]);
		}
		int[] spots = TileSpots.pick(image, source, this.looks, fog, savedSpots);
		this.put(name + " spots", new Hash().ints(spots));
		return spots;
	}

	private static Hash imageHash(TileImage image) {
		Hash hash = new Hash();
		if (image.failed()) {
			throw new AssertionError("The bake of " + image.key() + " failed");
		}
		if (image.isFull()) {
			for (int[] mip : image.mips()) {
				hash.ints(mip);
			}
			hash.bytes(image.coverage()).bytes(image.info()).bytes(image.blockLight());
		}
		for (TileImage.Patch patch : image.patches()) {
			hash.ints(new int[] {patch.blockX(), patch.blockY()});
			for (int[] mip : patch.mips()) {
				hash.ints(mip);
			}
			hash.bytes(patch.coverage()).bytes(patch.info()).bytes(patch.blockLight());
		}
		return hash;
	}

	/** A bake made earlier in the run has to come out the same once the chunks' caches are warm. */
	private void again(String name, TileImage image) {
		String first = this.hashes.get(name);
		String now = imageHash(image).hex();
		if (!now.equals(first)) {
			throw new AssertionError("Baking '" + name + "' twice in one run gave different tiles: " + first + " then " + now);
		}
	}

	/** A whole tile has to come out the same from the quicker way to draw it and from the tracer. */
	private void bothWays(TileKey key, ChunkSource source, int @Nullable [] savedSpots) {
		int[][] ground = new int[2][SIZE * SIZE];
		String[] hashes = new String[2];
		for (int i = 0; i < 2; i++) {
			TileBaker.QUICK = i == 0;
			try {
				hashes[i] = imageHash(TileBaker.bake(key, source, this.looks, null, false, null, null, savedSpots, null)).ints(TileBaker.reference(key, source, this.looks, ground[i])).hex();
			} finally {
				TileBaker.QUICK = true;
			}
		}
		if (!hashes[0].equals(hashes[1]) || !java.util.Arrays.equals(ground[0], ground[1])) {
			throw new AssertionError("ColumnBaker and the tracer draw " + key + " differently");
		}
	}

	private void pixels(String name, int[] pixels) {
		this.put(name, new Hash().ints(pixels));
		this.pictures.put(name, pixels);
	}

	private void surface(String name, TileSurface surface) {
		this.put(name, new Hash().floats(surface.y()).floats(surface.near()).booleans(surface.top()).bytes(surface.sun()).ints(surface.albedo()).ints(surface.light())
			.floats(surface.outline()));
	}

	/** Whether the sun reaches points spread over the ground of a tile and the air just above it. */
	private void sunBlocked(String name, TileKey key, ChunkSource source) {
		TileBaker baker = TileBaker.forSunChecks(source, this.looks, key.tileU() * SIZE, key.tileV() * SIZE, (key.tileU() + 1) * SIZE, (key.tileV() + 1) * SIZE);
		MapPick pick = new MapPick(source, this.looks, key, false);
		boolean[] blocked = new boolean[96 * 96 * 3];
		int at = 0;
		for (int row = 0; row < 96; row++) {
			for (int column = 0; column < 96; column++) {
				double u = key.minU() + (column + 0.31) * Projection.TILE_UNITS / 96.0;
				double v = key.minV() + (row + 0.57) * Projection.TILE_UNITS / 96.0;
				int found = pick.pick(u, v);
				for (int lift = 0; lift < 3; lift++) {
					blocked[at++] = found == MapPick.FOUND && baker.sunBlocked(u, pick.y + lift * 2.4 + 0.01, pick.z + 0.5 + lift * 0.21);
				}
			}
		}
		this.put(name, new Hash().booleans(blocked));
	}

	private void picks(String name, MapPick pick, TileKey key) {
		int n = 384;
		int[] found = new int[n * n * 3];
		int at = 0;
		for (int row = 0; row < n; row++) {
			for (int column = 0; column < n; column++) {
				int result = pick.pick(key.minU() + (column + 0.43) * Projection.TILE_UNITS / (double) n, key.minV() + (row + 0.29) * Projection.TILE_UNITS / (double) n);
				found[at++] = result;
				found[at++] = result == MapPick.FOUND ? pick.y : 0;
				found[at++] = result == MapPick.FOUND ? pick.z : 0;
			}
		}
		this.put(name, new Hash().ints(found));
	}

	private void put(String name, Hash hash) {
		if (this.hashes.put(name, hash.hex()) != null) {
			throw new AssertionError("Two outputs are named '" + name + "'");
		}
	}

	/** Compares with what was recorded, or records. */
	private void finish() {
		String key = ChunkTags.dataVersion() + "-" + loader();
		Path game = this.game;
		String record = System.getenv("DIORAMA_TRACER_RECORD");
		if (record != null && !record.isBlank()) {
			Path file = record.equals("1") ? game.resolve("tracer-exact").resolve(key + ".txt") : Path.of(record);
			StringBuilder text = new StringBuilder();
			text.append("# The CPU tracer's output for TracerExactTest, Minecraft data version and loader ").append(key).append(".\n");
			text.append("# Recorded on Java ").append(System.getProperty("java.version")).append(", ").append(System.getProperty("os.arch")).append(".\n");
			this.hashes.forEach((name, hash) -> {
				text.append(name).append('\t').append(hash).append('\n');
				// In the log too, which is what comes back from a run on another machine.
				Diorama.LOGGER.info("TRACER-EXACT\t{}\t{}\t{}", key, name, hash);
			});
			try {
				if (file.getParent() != null) {
					Files.createDirectories(file.getParent());
				}
				Files.writeString(file, text);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			// A few to look at, or with DIORAMA_TRACER_PICTURES=1 every tile, to set beside another commit's.
			this.savePictures(game, System.getenv("DIORAMA_TRACER_PICTURES") != null ? List.copyOf(this.pictures.keySet())
				: List.of("sky default a", "sky default b", "sky default c", "cave through 62 c", "sky flat 60 a", "sky default a holes", "cave depth 44 a", "cave through 44 a fog",
					"cave through 84 a", "roof sky a", "roof cave 70 a", "roof cave 230 a", "sky default a facing east"));
			Diorama.LOGGER.info("Recorded {} tracer hashes to {}", this.hashes.size(), file);
			return;
		}
		Map<String, String> expected = expected(key);
		List<String> wrong = new ArrayList<>();
		this.hashes.forEach((name, hash) -> {
			if (!hash.equals(expected.get(name))) {
				wrong.add(name);
			}
		});
		for (String name : expected.keySet()) {
			if (!this.hashes.containsKey(name)) {
				wrong.add(name + " (recorded, no longer baked)");
			}
		}
		if (!wrong.isEmpty()) {
			this.savePictures(game, wrong);
			throw new AssertionError(wrong.size() + " of " + this.hashes.size() + " tracer outputs differ from what was recorded for " + key
				+ " (pictures of the ones that are tiles are in screenshots/tracer-exact-*.png): " + String.join(", ", wrong));
		}
		Diorama.LOGGER.info("All {} tracer outputs match what was recorded for {}", this.hashes.size(), key);
	}

	private static Map<String, String> expected(String key) {
		String from = System.getenv("DIORAMA_TRACER_EXPECT");
		List<String> lines;
		try {
			if (from != null && !from.isBlank()) {
				lines = Files.readAllLines(Path.of(from));
			} else {
				lines = recorded(key);
				// Most versions draw the same: their files only name the one that holds the hashes.
				if (lines.size() == 1 && lines.get(0).startsWith("same as ")) {
					lines = recorded(lines.get(0).substring("same as ".length()).trim());
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		Map<String, String> expected = new LinkedHashMap<>();
		for (String line : lines) {
			int tab = line.indexOf('\t');
			if (!line.startsWith("#") && tab > 0) {
				expected.put(line.substring(0, tab), line.substring(tab + 1).trim());
			}
		}
		return expected;
	}

	private static List<String> recorded(String key) throws IOException {
		try (InputStream in = TracerExactTest.class.getResourceAsStream("/tracer-exact/" + key + ".txt")) {
			if (in == null) {
				throw new AssertionError("No tracer hashes are recorded for " + key
					+ ": run with DIORAMA_TRACER_RECORD=1 on a commit whose tracer is known good and add tracer-exact/" + key + ".txt to src/gametest/resources");
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
		}
	}

	private void savePictures(Path game, List<String> names) {
		for (String name : names) {
			int[] pixels = this.pictures.get(name);
			if (pixels == null) {
				continue;
			}
			BufferedImage image = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB);
			for (int i = 0; i < pixels.length; i++) {
				int abgr = pixels[i];
				image.setRGB(i % SIZE, i / SIZE, abgr & 0xFF00FF00 | (abgr & 0xFF) << 16 | abgr >> 16 & 0xFF);
			}
			try {
				Path file = game.resolve("screenshots").resolve("tracer-exact-" + name.replace(' ', '-') + ".png");
				Files.createDirectories(file.getParent());
				ImageIO.write(image, "png", file.toFile());
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
	}

	private static String loader() {
		//? if fabric {
		return "fabric";
		//?} else if neoforge {
		/*return "neoforge";
		*///?} else {
		/*return "forge";
		*///?}
	}

	private static final class Hash {
		private final MessageDigest digest;

		Hash() {
			try {
				this.digest = MessageDigest.getInstance("SHA-256");
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException(e);
			}
		}

		Hash ints(int @Nullable [] values) {
			if (values == null) {
				this.digest.update((byte) 0);
				return this;
			}
			ByteBuffer buffer = ByteBuffer.allocate(4 + values.length * 4);
			buffer.putInt(values.length);
			buffer.asIntBuffer().put(values);
			this.digest.update(buffer.array());
			return this;
		}

		Hash bytes(byte @Nullable [] values) {
			if (values == null) {
				this.digest.update((byte) 0);
				return this;
			}
			this.digest.update(ByteBuffer.allocate(4).putInt(values.length).array());
			this.digest.update(values);
			return this;
		}

		Hash floats(float[] values) {
			int[] bits = new int[values.length];
			for (int i = 0; i < values.length; i++) {
				// Every NaN the same: which NaN a missing value is isn't what the tracer promises.
				bits[i] = Float.floatToIntBits(values[i]);
			}
			return this.ints(bits);
		}

		Hash booleans(boolean[] values) {
			byte[] bytes = new byte[values.length];
			for (int i = 0; i < values.length; i++) {
				bytes[i] = (byte) (values[i] ? 1 : 0);
			}
			return this.bytes(bytes);
		}

		String hex() {
			StringBuilder hex = new StringBuilder();
			for (byte b : this.digest.digest()) {
				hex.append(String.format("%02x", b));
			}
			return hex.toString();
		}
	}

	/** A way of looking at a made-up world: with chunks the map doesn't have, in the depth look, under its roof. */
	private static final class View implements ChunkSource {
		private final World world;
		private final boolean holes;
		private final boolean depth;

		View(World world, boolean holes, boolean depth) {
			this.world = world;
			this.holes = holes;
			this.depth = depth;
		}

		@Override
		public @Nullable ChunkSnapshot chunk(int chunkX, int chunkZ) {
			// Scattered single chunks, and whole rows of them south of what's known.
			if (this.holes && (Math.floorMod(chunkX * 3 + chunkZ, 7) == 0 || Math.floorMod(chunkZ, 16) >= 13)) {
				return null;
			}
			return this.world.chunk(chunkX, chunkZ);
		}

		@Override
		public int minY() {
			return MIN_Y;
		}

		@Override
		public int maxY() {
			return MAX_Y;
		}

		@Override
		public int topY() {
			return this.world.nether ? ROOF : OVERWORLD_TOP;
		}

		@Override
		public int roof() {
			return this.world.nether ? ROOF : NO_ROOF;
		}

		@Override
		public boolean depthCaves() {
			return this.depth;
		}

		/** Every other 16x16 square of columns, so both seen and unseen ground get drawn. */
		@Override
		public boolean isSeen(int x, int y, int z) {
			return (((x >> 4) + (z >> 4)) & 1) == 0;
		}
	}

	/**
	 * A world made up from {@link #SEED}: each chunk is a function of its coordinates alone, so it's
	 * the same whatever order the bakes ask in. Hills, cliffs, a lake, trees, caves with water and
	 * lava, ores, lights, and builds of the blocks the tracer treats specially (slabs, stairs,
	 * fences, panes, glass, plants, water inside blocks); or, as the Nether, caverns under a roof
	 * over a lava sea.
	 */
	private static final class World {
		final boolean nether;
		/** Without what lies under {@link #SEA}'s section, as a server that shares its map leaves out what's underground. */
		private final boolean hollow;
		private final Level level;
		private final ChunkTags tags;
		// The latest chunks asked for: one dropped and asked for again is made again, the same.
		private final Map<Long, SavedChunk> saved = lru();
		private final Map<Long, ChunkSnapshot> snapshots = lru();
		private final List<BlockState> states = new ArrayList<>();
		private final Map<BlockState, Short> ids = new HashMap<>();

		World(Level level, boolean nether, boolean hollow) {
			this.level = level;
			this.nether = nether;
			this.hollow = hollow;
			this.tags = new ChunkTags(level, true);
			this.id(Blocks.AIR.defaultBlockState());
		}

		private static <T> Map<Long, T> lru() {
			return new LinkedHashMap<>(256, 0.75F, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<Long, T> eldest) {
					return this.size() > 1400;
				}
			};
		}

		synchronized ChunkSnapshot chunk(int chunkX, int chunkZ) {
			long key = ChunkSnapshot.key(chunkX, chunkZ);
			ChunkSnapshot snapshot = this.snapshots.get(key);
			if (snapshot == null) {
				SavedChunk[] around = new SavedChunk[9];
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						around[(dx + 1) * 3 + dz + 1] = this.saved(chunkX + dx, chunkZ + dz);
					}
				}
				// The blend radius the game starts with, whatever the options say.
				snapshot = ChunkSnapshot.fromSave(around[4], around, this.level, 2);
				this.snapshots.put(key, snapshot);
			}
			return snapshot;
		}

		private SavedChunk saved(int chunkX, int chunkZ) {
			long key = ChunkSnapshot.key(chunkX, chunkZ);
			SavedChunk chunk = this.saved.get(key);
			if (chunk == null) {
				chunk = this.tags.read(chunkX, chunkZ, this.tag(chunkX, chunkZ));
				if (!chunk.finished()) {
					throw new AssertionError("The made-up chunk " + chunkX + "," + chunkZ + " didn't read as a finished chunk");
				}
				this.saved.put(key, chunk);
			}
			return chunk;
		}

		private short id(BlockState state) {
			return this.ids.computeIfAbsent(state, s -> {
				this.states.add(s);
				return (short) (this.states.size() - 1);
			});
		}

		private short id(Block block) {
			return this.id(block.defaultBlockState());
		}

		/** The chunk as its save would have it. */
		private CompoundTag tag(int chunkX, int chunkZ) {
			Chunk chunk = new Chunk(this, chunkX, chunkZ);
			if (this.nether) {
				chunk.nether();
			} else {
				chunk.overworld();
			}
			chunk.light();
			CompoundTag tag = new CompoundTag();
			tag.putString(ChunkTags.STATUS, "minecraft:full");
			ListTag sections = new ListTag();
			for (int s = this.hollow ? (SEA - MIN_Y) >> 4 : 0; s < SECTIONS; s++) {
				CompoundTag section = new CompoundTag();
				section.putByte("Y", (byte) (s + (MIN_Y >> 4)));
				section.put("block_states", this.blockStates(chunk.blocks, s));
				CompoundTag biomes = new CompoundTag();
				ListTag biome = new ListTag();
				biome.add(StringTag.valueOf(chunk.biome(s)));
				biomes.put("palette", biome);
				section.put("biomes", biomes);
				byte[] blockLight = nibbles(chunk.blockLight, s, false);
				if (blockLight != null) {
					section.putByteArray("BlockLight", blockLight);
				}
				// A section without sky light takes the bottom of the nearest one above that has it: under a
				// roof, one dark section just over it darkens everything below.
				byte[] skyLight = nibbles(chunk.skyLight, s, this.nether ? s == (ROOF - MIN_Y) >> 4 : s <= chunk.topSection);
				if (skyLight != null) {
					section.putByteArray("SkyLight", skyLight);
				}
				sections.add(section);
			}
			tag.put("sections", sections);
			return tag;
		}

		private CompoundTag blockStates(short[] blocks, int section) {
			Map<Short, Integer> palette = new LinkedHashMap<>();
			int from = section << 12;
			for (int i = 0; i < 4096; i++) {
				palette.putIfAbsent(blocks[from + i], palette.size());
			}
			CompoundTag tag = new CompoundTag();
			ListTag names = new ListTag();
			for (short id : palette.keySet()) {
				names.add(NbtUtils.writeBlockState(this.states.get(id)));
			}
			tag.put("palette", names);
			if (palette.size() > 1) {
				int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
				int perLong = 64 / bits;
				long[] data = new long[(4096 + perLong - 1) / perLong];
				for (int i = 0; i < 4096; i++) {
					data[i / perLong] |= (long) palette.get(blocks[from + i]) << (i % perLong * bits);
				}
				tag.putLongArray("data", data);
			}
			return tag;
		}

		/** A section's light as the save packs it; null for a section that is all dark, unless {@code always}. */
		private static byte @Nullable [] nibbles(byte[] light, int section, boolean always) {
			byte[] packed = new byte[2048];
			boolean any = always;
			int from = section << 12;
			for (int i = 0; i < 4096; i++) {
				int value = light[from + i];
				any |= value != 0;
				packed[i >> 1] |= (byte) (value << ((i & 1) << 2));
			}
			return any ? packed : null;
		}
	}

	/** One chunk of a {@link World} being made: blocks and light indexed {@code ((y - MIN_Y) << 8) | (z << 4) | x}. */
	private static final class Chunk {
		private final World world;
		private final int x0;
		private final int z0;
		final short[] blocks = new short[256 * (MAX_Y - MIN_Y)];
		final byte[] blockLight = new byte[256 * (MAX_Y - MIN_Y)];
		final byte[] skyLight = new byte[256 * (MAX_Y - MIN_Y)];
		/** The highest section with a block in it. */
		int topSection;

		Chunk(World world, int chunkX, int chunkZ) {
			this.world = world;
			this.x0 = chunkX << 4;
			this.z0 = chunkZ << 4;
		}

		private short id(Block block) {
			return this.world.id(block);
		}

		private short id(BlockState state) {
			return this.world.id(state);
		}

		private boolean inside(int x, int y, int z) {
			return x >= this.x0 && x < this.x0 + 16 && z >= this.z0 && z < this.z0 + 16 && y >= MIN_Y && y < MAX_Y;
		}

		private int index(int x, int y, int z) {
			return ((y - MIN_Y) << 8) | ((z - this.z0) << 4) | (x - this.x0);
		}

		/** Places a block if it's in this chunk: builds are placed whole, by every chunk they cross. */
		private void put(int x, int y, int z, short id) {
			if (this.inside(x, y, z)) {
				this.blocks[this.index(x, y, z)] = id;
			}
		}

		private void put(int x, int y, int z, Block block) {
			this.put(x, y, z, this.id(block));
		}

		private void put(int x, int y, int z, BlockState state) {
			this.put(x, y, z, this.id(state));
		}

		private void putInAir(int x, int y, int z, short id) {
			if (this.inside(x, y, z) && this.blocks[this.index(x, y, z)] == 0) {
				this.blocks[this.index(x, y, z)] = id;
			}
		}

		private void fill(int x0, int y0, int z0, int x1, int y1, int z1, short id) {
			for (int x = Math.max(x0, this.x0); x <= Math.min(x1, this.x0 + 15); x++) {
				for (int z = Math.max(z0, this.z0); z <= Math.min(z1, this.z0 + 15); z++) {
					for (int y = Math.max(y0, MIN_Y); y <= Math.min(y1, MAX_Y - 1); y++) {
						this.blocks[this.index(x, y, z)] = id;
					}
				}
			}
		}

		private void fill(int x0, int y0, int z0, int x1, int y1, int z1, Block block) {
			this.fill(x0, y0, z0, x1, y1, z1, this.id(block));
		}

		String biome(int section) {
			int region = region(this.x0 + 8, this.z0 + 8);
			if (this.world.nether) {
				return new String[] {"minecraft:nether_wastes", "minecraft:crimson_forest", "minecraft:warped_forest", "minecraft:soul_sand_valley", "minecraft:basalt_deltas"}[region];
			}
			// One biome a chunk, so tints blend across chunk borders; caves have their own.
			if (section < 6 && (hash(SEED + 40, this.x0 >> 6, section >> 1, this.z0 >> 6) & 3) == 0) {
				return "minecraft:lush_caves";
			}
			return new String[] {"minecraft:plains", "minecraft:dark_forest", "minecraft:swamp", "minecraft:badlands", "minecraft:snowy_plains"}[region];
		}

		// The overworld.

		void overworld() {
			short stone = this.id(Blocks.STONE);
			short deepslate = this.id(Blocks.DEEPSLATE);
			short dirt = this.id(Blocks.DIRT);
			short water = this.id(Blocks.WATER);
			short lava = this.id(Blocks.LAVA);
			short[] ores = {this.id(Blocks.COAL_ORE), this.id(Blocks.IRON_ORE), this.id(Blocks.DIAMOND_ORE), this.id(Blocks.GRAVEL)};
			for (int x = this.x0; x < this.x0 + 16; x++) {
				for (int z = this.z0; z < this.z0 + 16; z++) {
					int region = region(x, z);
					int height = height(x, z);
					long column = hash(SEED + 20, x, 0, z);
					this.put(x, MIN_Y, z, Blocks.BEDROCK);
					for (int y = MIN_Y + 1; y <= height; y++) {
						short id = y < 0 ? deepslate : y < height - 3 ? stone : dirt;
						if (y < height - 3 && Long.remainderUnsigned(hash(SEED + 21, x, y, z), 53) == 0) {
							id = ores[(int) (hash(SEED + 22, x >> 2, y >> 2, z >> 2) & 3)];
						}
						if (y < height - 5 && y > MIN_Y + 3 && cave(x, y, z)) {
							id = y < -48 ? lava : y < 12 ? water : 0;
						}
						this.blocks[this.index(x, y, z)] = id;
					}
					// The top of the ground, and what stands on it.
					short top = switch (region) {
						case 3 -> this.id(height > 82 ? Blocks.STONE : Blocks.SAND);
						case 4 -> this.id(height > 112 ? Blocks.SNOW_BLOCK : Blocks.STONE);
						default -> this.id(Blocks.GRASS_BLOCK);
					};
					if (height < SEA) {
						this.put(x, height, z, (column & 7) == 0 ? Blocks.CLAY : (column & 7) < 4 ? Blocks.GRAVEL : Blocks.SAND);
						for (int y = height + 1; y <= SEA; y++) {
							this.blocks[this.index(x, y, z)] = water;
						}
						if (height < SEA - 1 && Long.remainderUnsigned(column, 9) == 0) {
							this.put(x, height + 1, z, Blocks.SEAGRASS);
						}
						if (Long.remainderUnsigned(column, 31) == 0) {
							this.put(x, SEA + 1, z, Blocks.LILY_PAD);
						} else if (region == 4 || Long.remainderUnsigned(column, 67) == 0) {
							this.put(x, SEA, z, Blocks.ICE);
						}
						continue;
					}
					this.blocks[this.index(x, height, z)] = top;
					this.decorate(x, height + 1, z, region, column);
				}
			}
			this.cavesLit();
			this.trees();
			this.builds();
		}

		/** Plants, snow and the odd block on the ground at {@code (x, y - 1, z)}. */
		private void decorate(int x, int y, int z, int region, long column) {
			int roll = (int) Long.remainderUnsigned(column >>> 8, 97);
			if (region == 4) {
				if (roll < 60) {
					this.put(x, y, z, Blocks.SNOW.defaultBlockState().setValue(BlockStateProperties.LAYERS, 1 + roll % 8));
				}
			} else if (region == 3) {
				if (roll < 3) {
					for (int i = 0; i <= roll; i++) {
						this.put(x, y + i, z, Blocks.CACTUS);
					}
				} else if (roll < 6) {
					this.put(x, y, z, Blocks.DEAD_BUSH);
				}
			} else if (roll < 14) {
				this.put(x, y, z, Blocks.FERN);
			} else if (roll < 20) {
				this.put(x, y, z, roll < 17 ? Blocks.POPPY : Blocks.DANDELION);
			} else if (roll < 24) {
				this.put(x, y, z, Blocks.TALL_GRASS.defaultBlockState().setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER));
				this.put(x, y + 1, z, Blocks.TALL_GRASS.defaultBlockState().setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
			} else if (roll == 24) {
				this.put(x, y, z, Blocks.PUMPKIN);
			} else if (roll == 25) {
				this.put(x, y, z, Blocks.TORCH);
			}
		}

		/** Lights and cobwebs on cave floors, glowstone in their walls. */
		private void cavesLit() {
			for (int x = this.x0; x < this.x0 + 16; x++) {
				for (int z = this.z0; z < this.z0 + 16; z++) {
					for (int y = MIN_Y + 4; y < 150; y++) {
						int i = this.index(x, y, z);
						if (this.blocks[i] != 0 || this.blocks[i - 256] == 0 || !this.solidAt(i - 256)) {
							continue;
						}
						int roll = (int) Long.remainderUnsigned(hash(SEED + 23, x, y, z), 211);
						if (y < height(x, z) - 5) {
							if (roll < 5) {
								this.blocks[i] = this.id(Blocks.TORCH);
							} else if (roll < 7) {
								this.blocks[i - 256] = this.id(Blocks.GLOWSTONE);
							} else if (roll < 10) {
								this.blocks[i] = this.id(Blocks.COBWEB);
							} else if (roll < 12) {
								this.blocks[i] = this.id(Blocks.COBBLESTONE_WALL);
							}
						}
					}
				}
			}
		}

		private boolean solidAt(int index) {
			return this.world.states.get(this.blocks[index]).canOcclude();
		}

		private void trees() {
			short[][] kinds = {
				{this.id(Blocks.OAK_LOG), this.id(Blocks.OAK_LEAVES)}, {this.id(Blocks.BIRCH_LOG), this.id(Blocks.BIRCH_LEAVES)},
				{this.id(Blocks.SPRUCE_LOG), this.id(Blocks.SPRUCE_LEAVES)}
			};
			for (int cellX = Math.floorDiv(this.x0 - 3, 7); cellX <= Math.floorDiv(this.x0 + 18, 7); cellX++) {
				for (int cellZ = Math.floorDiv(this.z0 - 3, 7); cellZ <= Math.floorDiv(this.z0 + 18, 7); cellZ++) {
					long roll = hash(SEED + 30, cellX, 0, cellZ);
					int x = cellX * 7 + 2 + (int) (roll & 3) % 3;
					int z = cellZ * 7 + 2 + (int) (roll >>> 2 & 3) % 3;
					int region = region(x, z);
					int ground = height(x, z);
					if (ground < SEA || region >= 3 || Long.remainderUnsigned(roll >>> 8, 100) >= (region == 1 ? 70 : 22)) {
						continue;
					}
					short[] kind = kinds[(int) Long.remainderUnsigned(roll >>> 20, 3)];
					int trunk = 4 + (int) (roll >>> 24 & 3);
					for (int dy = -2; dy <= 1; dy++) {
						int radius = dy < 0 ? 2 : 1;
						for (int dx = -radius; dx <= radius; dx++) {
							for (int dz = -radius; dz <= radius; dz++) {
								// Corners thinned out, as the game's trees.
								if (Math.abs(dx) == radius && Math.abs(dz) == radius && (hash(SEED + 31, x + dx, dy, z + dz) & 1) == 0) {
									continue;
								}
								this.putInAir(x + dx, ground + trunk + dy, z + dz, kind[1]);
							}
						}
					}
					for (int y = ground + 1; y <= ground + trunk; y++) {
						this.put(x, y, z, kind[0]);
					}
				}
			}
		}

		/** Builds, one to a 40-block square of the map, each kind in turn. */
		private void builds() {
			for (int cellX = Math.floorDiv(this.x0 - 40, 40); cellX <= Math.floorDiv(this.x0 + 16, 40); cellX++) {
				for (int cellZ = Math.floorDiv(this.z0 - 40, 40); cellZ <= Math.floorDiv(this.z0 + 16, 40); cellZ++) {
					long roll = hash(SEED + 50, cellX, 0, cellZ);
					int x = cellX * 40 + 4 + (int) Long.remainderUnsigned(roll, 16);
					int z = cellZ * 40 + 4 + (int) Long.remainderUnsigned(roll >>> 8, 16);
					// A build reaches a block or two past its sixteen-block square.
					if (x + 18 <= this.x0 || x - 2 > this.x0 + 15 || z + 18 <= this.z0 || z - 2 > this.z0 + 15) {
						continue;
					}
					int y = Math.max(height(x + 8, z + 8), SEA) + 1;
					switch (Math.floorMod(cellX + 3 * cellZ, 8)) {
						case 0 -> this.tower(x, y, z, roll);
						case 1 -> this.shapes(x, y, z);
						case 2 -> this.pavilion(x, y, z);
						case 3 -> this.deck(x, y, z);
						case 4 -> this.lavaPool(x, y, z);
						case 5 -> this.farm(x, y, z, roll);
						case 6 -> this.ravine(x, y, z);
						default -> this.posts(x, y, z, roll);
					}
				}
			}
		}

		private void tower(int x, int y, int z, long roll) {
			int height = 10 + (int) Long.remainderUnsigned(roll >>> 16, 22);
			this.fill(x, y - 6, z, x + 4, y + height, z + 4, Blocks.STONE_BRICKS);
			this.fill(x + 1, y, z + 1, x + 3, y + height - 1, z + 3, (short) 0);
			for (int up = 2; up < height - 1; up += 4) {
				this.put(x + 2, y + up, z, Blocks.GLASS_PANE.defaultBlockState().setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true));
				this.put(x, y + up, z + 2, Blocks.GLASS_PANE.defaultBlockState().setValue(BlockStateProperties.NORTH, true).setValue(BlockStateProperties.SOUTH, true));
				this.put(x + 4, y + up, z + 2, Blocks.GLASS);
			}
			for (int up = 0; up < height; up++) {
				this.put(x + 1, y + up, z + 2, Blocks.LADDER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST));
			}
			// A rim of slabs and stairs overhanging the walls.
			for (int i = -1; i <= 5; i++) {
				this.put(x + i, y + height, z - 1, Blocks.STONE_BRICK_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP));
				this.put(x + i, y + height, z + 5, Blocks.STONE_BRICK_STAIRS.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH)
					.setValue(BlockStateProperties.HALF, Half.TOP));
				this.put(x - 1, y + height, z + i, Blocks.STONE_BRICK_SLAB);
				this.put(x + 5, y + height, z + i, Blocks.STONE_BRICK_STAIRS.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST));
			}
			this.put(x, y + height + 1, z, Blocks.TORCH);
			this.put(x + 4, y + height + 1, z + 4, Blocks.LANTERN);
			this.put(x + 2, y + height + 1, z + 2, Blocks.SEA_LANTERN);
		}

		/** Every kind of block smaller than a cube, on a floor and standing in a pool. */
		private void shapes(int x, int y, int z) {
			this.fill(x, y - 4, z, x + 13, y - 1, z + 13, Blocks.SMOOTH_STONE);
			this.fill(x + 1, y - 1, z + 8, x + 12, y - 1, z + 12, Blocks.WATER);
			List<BlockState> shapes = new ArrayList<>();
			for (SlabType type : SlabType.values()) {
				shapes.add(Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, type));
			}
			for (Direction facing : new Direction[] {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST}) {
				shapes.add(Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, facing));
				shapes.add(Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, facing).setValue(BlockStateProperties.HALF, Half.TOP));
				shapes.add(Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, facing).setValue(BlockStateProperties.OPEN, facing.getAxis() == Direction.Axis.X));
			}
			shapes.add(Blocks.OAK_FENCE.defaultBlockState());
			shapes.add(Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.SOUTH, true));
			shapes.add(Blocks.COBBLESTONE_WALL.defaultBlockState());
			shapes.add(Blocks.IRON_BARS.defaultBlockState().setValue(BlockStateProperties.NORTH, true).setValue(BlockStateProperties.SOUTH, true));
			shapes.add(Blocks.GLASS_PANE.defaultBlockState().setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true));
			shapes.add(Blocks.MOSS_CARPET.defaultBlockState());
			for (int layers = 1; layers <= 8; layers += 2) {
				shapes.add(Blocks.SNOW.defaultBlockState().setValue(BlockStateProperties.LAYERS, layers));
			}
			shapes.add(Blocks.LANTERN.defaultBlockState());
			shapes.add(Blocks.END_ROD.defaultBlockState());
			shapes.add(Blocks.COBWEB.defaultBlockState());
			shapes.add(Blocks.CAMPFIRE.defaultBlockState());
			shapes.add(Blocks.COMPOSTER.defaultBlockState());
			shapes.add(Blocks.OAK_FENCE_GATE.defaultBlockState());
			shapes.add(Blocks.FARMLAND.defaultBlockState());
			shapes.add(Blocks.VINE.defaultBlockState().setValue(BlockStateProperties.UP, true));
			for (int i = 0; i < shapes.size(); i++) {
				int column = i % 6;
				int row = i / 6;
				if (row < 4) {
					this.put(x + 1 + column * 2, y + (i % 3 == 2 ? 1 : 0), z + 1 + row * 2, shapes.get(i));
					if (i % 3 == 2) {
						this.put(x + 1 + column * 2, y, z + 1 + row * 2, Blocks.OAK_PLANKS);
					}
				}
				BlockState state = shapes.get(i);
				if (state.hasProperty(BlockStateProperties.WATERLOGGED) && row < 5) {
					this.put(x + 1 + column * 2, y - 1, z + 8 + row, state.setValue(BlockStateProperties.WATERLOGGED, true));
				}
			}
		}

		private void pavilion(int x, int y, int z) {
			this.fill(x, y - 3, z, x + 8, y - 1, z + 8, Blocks.QUARTZ_BLOCK);
			Block[] glass = {Blocks.GLASS, Blocks.TINTED_GLASS, Blocks.ICE, Blocks.SLIME_BLOCK};
			for (int i = 0; i <= 8; i++) {
				for (int up = 0; up < 4; up++) {
					Block pane = glass[(i + up) & 3];
					this.put(x + i, y + up, z, pane);
					this.put(x + i, y + up, z + 8, pane);
					this.put(x, y + up, z + i, pane);
					this.put(x + 8, y + up, z + i, pane);
				}
				for (int j = 0; j <= 8; j++) {
					if (((i ^ j) & 2) == 0) {
						this.put(x + i, y + 4, z + j, glass[(i + j) & 3]);
					}
				}
			}
			this.put(x + 2, y, z + 2, Blocks.GLOWSTONE);
			this.put(x + 4, y, z + 4, Blocks.WATER);
			this.put(x + 6, y, z + 2, Blocks.SLIME_BLOCK);
			this.put(x + 2, y, z + 6, Blocks.HONEY_BLOCK);
			this.put(x + 6, y, z + 6, Blocks.ICE);
			this.put(x + 4, y, z + 2, Blocks.OAK_LEAVES);
		}

		/** A deck on posts: ground in the shade of something that doesn't touch it. */
		private void deck(int x, int y, int z) {
			this.fill(x, y - 5, z, x + 1, y + 7, z + 1, Blocks.OAK_LOG);
			this.fill(x + 12, y - 5, z + 4, x + 13, y + 7, z + 5, Blocks.OAK_LOG);
			this.fill(x - 1, y + 8, z - 1, x + 14, y + 8, z + 6, Blocks.OAK_PLANKS);
			for (int i = -1; i <= 14; i++) {
				this.put(x + i, y + 9, z - 1, Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true));
				this.put(x + i, y + 8, z + 7, Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP));
			}
			this.put(x + 6, y, z + 3, Blocks.CAMPFIRE);
			this.fill(x + 3, y, z + 1, x + 4, y, z + 4, Blocks.MOSS_CARPET);
			this.put(x + 9, y, z + 2, Blocks.HAY_BLOCK);
		}

		private void lavaPool(int x, int y, int z) {
			this.fill(x, y - 4, z, x + 9, y - 1, z + 9, Blocks.MAGMA_BLOCK);
			this.fill(x + 1, y - 3, z + 1, x + 8, y - 1, z + 8, Blocks.LAVA);
			this.fill(x + 4, y - 3, z + 4, x + 5, y + 1, z + 5, Blocks.OBSIDIAN);
			this.put(x + 4, y + 2, z + 4, Blocks.GLOWSTONE);
		}

		private void farm(int x, int y, int z, long roll) {
			this.fill(x, y - 3, z, x + 10, y - 2, z + 10, Blocks.DIRT);
			this.fill(x + 1, y - 1, z + 1, x + 9, y - 1, z + 9, this.id(Blocks.FARMLAND.defaultBlockState().setValue(BlockStateProperties.MOISTURE, 7)));
			this.fill(x + 5, y - 1, z + 1, x + 5, y - 1, z + 9, Blocks.WATER);
			for (int i = 0; i <= 10; i++) {
				this.put(x + i, y - 1, z, Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true));
				this.put(x + i, y - 1, z + 10, Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true));
				this.put(x, y - 1, z + i, Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.NORTH, true).setValue(BlockStateProperties.SOUTH, true));
				this.put(x + 10, y - 1, z + i, Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.NORTH, true).setValue(BlockStateProperties.SOUTH, true));
			}
			for (int i = 1; i <= 9; i++) {
				for (int j = 1; j <= 9; j++) {
					if (i != 5) {
						int age = (int) Long.remainderUnsigned(hash(roll, i, 0, j), 8);
						this.put(x + i, y, z + j, Blocks.WHEAT.defaultBlockState().setValue(BlockStateProperties.AGE_7, age));
					}
				}
			}
			for (int up = 0; up < 3; up++) {
				this.put(x + 4, y + up, z + 4, Blocks.SUGAR_CANE);
			}
			this.put(x + 6, y, z + 6, Blocks.COMPOSTER);
		}

		/** A cut down to water, with a wall across it and vines down its side. */
		private void ravine(int x, int y, int z) {
			this.fill(x + 4, y - 30, z, x + 8, y + 12, z + 15, (short) 0);
			this.fill(x + 4, y - 30, z, x + 8, y - 28, z + 15, Blocks.WATER);
			this.fill(x + 4, y - 2, z + 7, x + 8, y - 2, z + 7, Blocks.COBBLESTONE_WALL);
			for (int down = 1; down < 20; down++) {
				this.put(x + 4, y - down, z + 3, Blocks.VINE.defaultBlockState().setValue(BlockStateProperties.WEST, true));
				this.put(x + 8, y - down, z + 11, Blocks.VINE.defaultBlockState().setValue(BlockStateProperties.EAST, true));
			}
		}

		/** Thin posts of different heights: the narrowest shadows. */
		private void posts(int x, int y, int z, long roll) {
			Block[] posts = {Blocks.COBBLESTONE_WALL, Blocks.OAK_FENCE, Blocks.IRON_BARS, Blocks.END_ROD, Blocks.OAK_LOG, Blocks.GLASS_PANE};
			for (int i = 0; i < 4; i++) {
				for (int j = 0; j < 4; j++) {
					long post = hash(roll, i, 1, j);
					int height = 2 + (int) Long.remainderUnsigned(post, 11);
					Block block = posts[(int) Long.remainderUnsigned(post >>> 8, posts.length)];
					this.fill(x + i * 4, y - 6, z + j * 4, x + i * 4, y - 1, z + j * 4, Blocks.STONE_BRICKS);
					this.fill(x + i * 4, y, z + j * 4, x + i * 4, y + height, z + j * 4, block);
				}
			}
		}

		// Under a roof.

		void nether() {
			short rock = this.id(Blocks.NETHERRACK);
			short bedrock = this.id(Blocks.BEDROCK);
			short lava = this.id(Blocks.LAVA);
			short quartz = this.id(Blocks.NETHER_QUARTZ_ORE);
			for (int x = this.x0; x < this.x0 + 16; x++) {
				for (int z = this.z0; z < this.z0 + 16; z++) {
					int region = region(x, z);
					long column = hash(SEED + 60, x, 0, z);
					for (int y = 0; y < ROOF; y++) {
						short id = y <= (column & 3) || y >= ROOF - 1 - (column >>> 2 & 3) ? bedrock : rock;
						if (id == rock && y > 5 && y < ROOF - 6 && cavern(x, y, z)) {
							id = y <= 31 ? lava : 0;
						} else if (id == rock && Long.remainderUnsigned(hash(SEED + 61, x, y, z), 41) == 0) {
							id = quartz;
						}
						this.blocks[this.index(x, y, z)] = id;
					}
					// Floors and ceilings of the open space, by the biome.
					for (int y = 6; y < ROOF - 6; y++) {
						int i = this.index(x, y, z);
						if (this.blocks[i] != 0) {
							continue;
						}
						int roll = (int) Long.remainderUnsigned(hash(SEED + 62, x, y, z), 180);
						if (this.blocks[i - 256] == rock) {
							this.blocks[i - 256] = this.id(switch (region) {
								case 1 -> Blocks.CRIMSON_NYLIUM;
								case 2 -> Blocks.WARPED_NYLIUM;
								case 3 -> (column & 16) == 0 ? Blocks.SOUL_SAND : Blocks.SOUL_SOIL;
								case 4 -> (column & 16) == 0 ? Blocks.BASALT : Blocks.BLACKSTONE;
								default -> roll < 6 ? Blocks.MAGMA_BLOCK : Blocks.NETHERRACK;
							});
							// Stems and pillars stay inside the chunk that grows them.
							boolean inner = x - this.x0 >= 1 && x - this.x0 <= 14 && z - this.z0 >= 1 && z - this.z0 <= 14;
							if ((region == 1 || region == 2) && roll < 5 && inner) {
								this.stem(x, y, z, region == 1, 4 + roll);
							} else if (region == 4 && roll < 8) {
								for (int up = 0; up < 3 + roll && this.inside(x, y + up, z) && this.blocks[this.index(x, y + up, z)] == 0; up++) {
									this.put(x, y + up, z, Blocks.BASALT);
								}
							} else if (region == 1 && roll < 30) {
								this.put(x, y, z, Blocks.CRIMSON_ROOTS);
							}
						}
						if (this.blocks[i + 256] == rock && roll >= 170) {
							this.blocks[i + 256] = this.id(Blocks.GLOWSTONE);
							if (roll >= 176) {
								this.blocks[i] = this.id(Blocks.GLOWSTONE);
							}
						}
					}
				}
			}
			this.bridge();
		}

		private void stem(int x, int y, int z, boolean crimson, int height) {
			short stem = this.id(crimson ? Blocks.CRIMSON_STEM : Blocks.WARPED_STEM);
			short wart = this.id(crimson ? Blocks.NETHER_WART_BLOCK : Blocks.WARPED_WART_BLOCK);
			for (int up = 0; up < height; up++) {
				this.putInAir(x, y + up, z, stem);
			}
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					this.putInAir(x + dx, y + height, z + dz, wart);
					this.putInAir(x + dx, y + height - 1, z + dz, (dx + dz & 1) == 0 ? wart : this.id(Blocks.SHROOMLIGHT));
				}
			}
		}

		/** A fortress bridge across each 64-block square, fenced, on piers. */
		private void bridge() {
			for (int cellX = Math.floorDiv(this.x0 - 48, 64); cellX <= Math.floorDiv(this.x0 + 16, 64); cellX++) {
				for (int cellZ = Math.floorDiv(this.z0 - 8, 64); cellZ <= Math.floorDiv(this.z0 + 16, 64); cellZ++) {
					long roll = hash(SEED + 63, cellX, 0, cellZ);
					int x = cellX * 64 + 4;
					int z = cellZ * 64 + 8 + (int) Long.remainderUnsigned(roll, 40);
					int y = 52 + (int) Long.remainderUnsigned(roll >>> 8, 30);
					this.fill(x, y, z, x + 44, y, z + 2, Blocks.NETHER_BRICKS);
					this.fill(x, y + 1, z, x + 44, y + 1, z, this.id(Blocks.NETHER_BRICK_FENCE.defaultBlockState().setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true)));
					this.fill(x, y + 1, z + 2, x + 44, y + 1, z + 2, this.id(Blocks.NETHER_BRICK_FENCE.defaultBlockState().setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true)));
					for (int pier = 0; pier <= 44; pier += 11) {
						this.fill(x + pier, 6, z, x + pier, y - 1, z + 2, Blocks.NETHER_BRICKS);
					}
				}
			}
		}

		// Light, roughly as the game spreads it: what the tracer reads, not how it got there.

		void light() {
			int top = MIN_Y;
			int[] tops = new int[256];
			for (int column = 0; column < 256; column++) {
				int y = MAX_Y - 1;
				while (y > MIN_Y && !this.solidAt(((y - MIN_Y) << 8) | column)) {
					y--;
				}
				tops[column] = y;
				int highest = MAX_Y - 1;
				while (highest > MIN_Y && this.blocks[((highest - MIN_Y) << 8) | column] == 0) {
					highest--;
				}
				top = Math.max(top, highest);
			}
			this.topSection = (top - MIN_Y) >> 4;
			if (!this.world.nether) {
				// Full above the highest block that stops light, fading below it; none under a roof.
				for (int column = 0; column < 256; column++) {
					for (int y = MIN_Y; y < MAX_Y; y++) {
						int i = ((y - MIN_Y) << 8) | column;
						this.skyLight[i] = (byte) (y > tops[column] ? 15 : this.solidAt(i) ? 0 : Math.max(0, 15 - 2 * (tops[column] - y)));
					}
				}
			}
			short lava = this.world.id(Blocks.LAVA);
			for (int i = 0; i < this.blocks.length; i++) {
				int level = this.world.states.get(this.blocks[i]).getLightEmission();
				if (level == 0) {
					continue;
				}
				int ex = i & 15;
				int ez = i >> 4 & 15;
				int ey = i >> 8;
				// The lava sea lights the air over it without every one of its blocks spreading.
				if (this.blocks[i] == lava && (ey + 1 < MAX_Y - MIN_Y && this.blocks[i + 256] == lava || ((ex ^ ez) & 3) != 0)) {
					this.blockLight[i] = (byte) level;
					continue;
				}
				for (int dy = -level + 1; dy < level; dy++) {
					int y = ey + dy;
					if (y < 0 || y >= MAX_Y - MIN_Y) {
						continue;
					}
					int reach = level - Math.abs(dy);
					for (int dz = -reach + 1; dz < reach; dz++) {
						int z = ez + dz;
						if (z < 0 || z > 15) {
							continue;
						}
						int span = reach - Math.abs(dz);
						for (int dx = -span + 1; dx < span; dx++) {
							int x = ex + dx;
							if (x < 0 || x > 15) {
								continue;
							}
							int at = (y << 8) | (z << 4) | x;
							int light = span - Math.abs(dx);
							if (light > this.blockLight[at] && (at == i || !this.solidAt(at))) {
								this.blockLight[at] = (byte) light;
							}
						}
					}
				}
			}
		}
	}

	// The shape of the land: functions of a position and the seed, and nothing else.

	/** Which of five kinds of land a column is in: 96-block squares with wavy edges. */
	private static int region(int x, int z) {
		int wobbleX = (int) (noise(SEED + 1, x / 29.0, 0, z / 29.0) * 28);
		int wobbleZ = (int) (noise(SEED + 2, x / 29.0, 7, z / 29.0) * 28);
		return (int) Long.remainderUnsigned(hash(SEED + 3, Math.floorDiv(x + wobbleX, 96), 0, Math.floorDiv(z + wobbleZ, 96)), 5);
	}

	private static int height(int x, int z) {
		double wide = noise(SEED + 4, x / 57.0, 0, z / 57.0);
		double fine = noise(SEED + 5, x / 13.0, 0, z / 13.0);
		return switch (region(x, z)) {
			// Flat ground, hills, a lake, terraces with cliffs between, mountains.
			case 0 -> 72;
			case 1 -> 66 + (int) (wide * 26 + fine * 6);
			case 2 -> 48 + (int) (wide * 24 + fine * 4);
			case 3 -> 70 + 8 * (int) (wide * 5);
			default -> 78 + (int) (wide * wide * 70 + fine * 6);
		};
	}

	/** Winding tunnels and the odd big room. */
	private static boolean cave(int x, int y, int z) {
		double tunnel = noise(SEED + 6, x / 23.0, y / 15.0, z / 23.0);
		if (Math.abs(tunnel - 0.5) < 0.035) {
			return true;
		}
		return noise(SEED + 7, x / 41.0, y / 27.0, z / 41.0) > 0.76;
	}

	private static boolean cavern(int x, int y, int z) {
		return noise(SEED + 8, x / 37.0, y / 25.0, z / 37.0) + 0.3 * noise(SEED + 9, x / 11.0, y / 9.0, z / 11.0) > 0.66;
	}

	private static long hash(long seed, int x, int y, int z) {
		long h = seed + x * 0x9E3779B97F4A7C15L;
		h = mix(h) + y * 0xC2B2AE3D27D4EB4FL;
		h = mix(h) + z * 0x165667B19E3779F9L;
		return mix(h);
	}

	private static long mix(long h) {
		h ^= h >>> 33;
		h *= 0xFF51AFD7ED558CCDL;
		h ^= h >>> 33;
		h *= 0xC4CEB9FE1A85EC53L;
		return h ^ h >>> 33;
	}

	/** Smooth noise in 0..1 from the corners of the unit cube around a point. Only arithmetic every machine rounds alike. */
	private static double noise(long seed, double x, double y, double z) {
		int x0 = (int) Math.floor(x);
		int y0 = (int) Math.floor(y);
		int z0 = (int) Math.floor(z);
		double fx = smooth(x - x0);
		double fy = smooth(y - y0);
		double fz = smooth(z - z0);
		double low = lerp(fz, lerp(fx, corner(seed, x0, y0, z0), corner(seed, x0 + 1, y0, z0)), lerp(fx, corner(seed, x0, y0, z0 + 1), corner(seed, x0 + 1, y0, z0 + 1)));
		if (fy == 0) {
			return low;
		}
		double high = lerp(fz, lerp(fx, corner(seed, x0, y0 + 1, z0), corner(seed, x0 + 1, y0 + 1, z0)),
			lerp(fx, corner(seed, x0, y0 + 1, z0 + 1), corner(seed, x0 + 1, y0 + 1, z0 + 1)));
		return lerp(fy, low, high);
	}

	private static double corner(long seed, int x, int y, int z) {
		return (hash(seed, x, y, z) >>> 11) * 0x1.0p-53;
	}

	private static double smooth(double t) {
		return t * t * (3 - 2 * t);
	}

	private static double lerp(double t, double a, double b) {
		return a + t * (b - a);
	}
}
