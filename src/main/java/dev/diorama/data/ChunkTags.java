package dev.diorama.data;

import com.mojang.serialization.Codec;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * Reads a chunk as the save stores it, which has stayed the same from 1.18 on, with the game's own
 * codecs rather than its chunk loader: that one builds a whole chunk and, before 1.21.2, starts on
 * its light and points of interest as it goes. The world's save in singleplayer ({@link SavedChunks})
 * and the chunks a server shares both come this way. No client classes, so the server half uses it
 * too. It keeps nothing between reads, so threads can share one.
 */
public final class ChunkTags {
	/**
	 * A saved chunk's generation step, and for a chunk from before 1.18 the step it really reached
	 * (see {@link #finished}). 26.4 renamed both.
	 */
	//? if >=26.4 {
	public static final String STATUS = "status";
	public static final String RETROGEN = "retrogen";
	//?} else {
	/*public static final String STATUS = "Status";
	public static final String RETROGEN = "below_zero_retrogen";
	*///?}
	private final Level level;
	private final boolean withLight;
	private final Codec<PalettedContainer<BlockState>> blockStates;
	private final Codec<PalettedContainerRO<Holder<Biome>>> biomes;
	//? if >=26.4 {
	private final Codec<PalettedContainerRO<Holder<Biome>>> noiseBiomes;
	//?}
	private final int heightBits;

	/** What a chunk's save says about it without reading its blocks. */
	public record Summary(boolean finished, int maxY, int floorY) {
		public static final Summary UNFINISHED = new Summary(false, Integer.MIN_VALUE, Integer.MIN_VALUE);
	}

	/**
	 * For chunks of {@code level}, whose registries name the biomes. Block light is always kept;
	 * {@code withLight} keeps the sky light too, which only a view from under a roof draws.
	 */
	public ChunkTags(Level level, boolean withLight) {
		this.level = level;
		this.withLight = withLight;
		//? if >=1.21.9 {
		this.blockStates = level.palettedContainerFactory().blockStatesContainerCodec();
		this.biomes = level.palettedContainerFactory().biomeContainerCodec();
		//?} else {
		/*this.blockStates = PalettedContainer.codecRW(Block.BLOCK_STATE_REGISTRY, BlockState.CODEC, PalettedContainer.Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState());
		//? if >=1.21.2 {
		net.minecraft.core.Registry<Biome> registry = level.registryAccess().lookupOrThrow(Registries.BIOME);
		Holder<Biome> plains = registry.getOrThrow(Biomes.PLAINS);
		//?} else {
		net.minecraft.core.Registry<Biome> registry = level.registryAccess().registryOrThrow(Registries.BIOME);
		Holder<Biome> plains = registry.getHolderOrThrow(Biomes.PLAINS);
		//?}
		this.biomes = PalettedContainer.codecRO(registry.asHolderIdMap(), registry.holderByNameCodec(), PalettedContainer.Strategy.SECTION_BIOMES, plains);
		*///?}
		//? if >=26.4 {
		this.noiseBiomes = level.palettedContainerFactory().noiseBiomeContainerCodec();
		//?}
		this.heightBits = Mth.ceillog2(level.getHeight() + 1);
	}

	public Codec<PalettedContainer<BlockState>> blockStates() {
		return this.blockStates;
	}

	/** The chunk in {@code tag}, already brought up to this version. */
	public SavedChunk read(int chunkX, int chunkZ, CompoundTag tag) {
		boolean finished = finished(tag);
		int count = this.level.getSectionsCount();
		int minSection = this.level.getMinSectionY();
		PalettedContainer<BlockState>[] states = finished ? this.states(tag) : noStates(count);
		PalettedContainerRO<Holder<Biome>>[] biomes = this.biomes(tag);
		DataLayer[] blockLight = new DataLayer[count];
		DataLayer[] skyLight = new DataLayer[count];
		ListTag sections = Nbt.list(tag, "sections");
		for (int s = 0; s < sections.size(); s++) {
			CompoundTag section = Nbt.compound(sections, s);
			int i = Nbt.sectionY(section) - minSection;
			if (i < 0 || i >= count) {
				continue;
			}
			if (finished) {
				// Block light lights every view at night; sky light only the view from under a roof.
				blockLight[i] = light(section, "BlockLight");
				if (this.withLight) {
					skyLight[i] = light(section, "SkyLight");
				}
			}
		}
		boolean fromBlocks = finished && !hasHeights(tag);
		int[] surface = fromBlocks ? this.heights(states, minSection, Heightmap.Types.WORLD_SURFACE) : finished ? this.surface(tag) : null;
		int[] solid = fromBlocks ? this.heights(states, minSection, Heightmap.Types.MOTION_BLOCKING) : finished ? this.solid(tag) : null;
		finished &= surface != null && solid != null;
		return new SavedChunk(chunkX, chunkZ, finished, states, biomes, blockLight, skyLight, finished ? surface : new int[0], finished ? solid : new int[0]);
	}

	@SuppressWarnings("unchecked")
	private static PalettedContainer<BlockState>[] noStates(int count) {
		return new PalettedContainer[count];
	}

	/** Only the blocks of the chunk in {@code tag}, already brought up to this version: per section, null where the save has none. */
	private PalettedContainer<BlockState>[] states(CompoundTag tag) {
		int minSection = this.level.getMinSectionY();
		PalettedContainer<BlockState>[] states = noStates(this.level.getSectionsCount());
		ListTag sections = Nbt.list(tag, "sections");
		for (int s = 0; s < sections.size(); s++) {
			CompoundTag section = Nbt.compound(sections, s);
			int i = Nbt.sectionY(section) - minSection;
			if (i >= 0 && i < states.length) {
				states[i] = this.blockStates(section);
			}
		}
		return states;
	}

	/** Only the biomes of the chunk in {@code tag}, already brought up to this version: per section, null where the save has none. */
	@SuppressWarnings("unchecked")
	public @Nullable PalettedContainerRO<Holder<Biome>>[] biomes(CompoundTag tag) {
		int count = this.level.getSectionsCount();
		int minSection = this.level.getMinSectionY();
		PalettedContainerRO<Holder<Biome>>[] biomes = new PalettedContainerRO[count];
		ListTag sections = Nbt.list(tag, "sections");
		for (int s = 0; s < sections.size(); s++) {
			CompoundTag section = Nbt.compound(sections, s);
			int i = Nbt.sectionY(section) - minSection;
			if (i >= 0 && i < count) {
				//? if >=26.4 {
				if (!section.contains("biomes") && section.contains("noise_biomes")) {
					biomes[i] = this.fromNoise(Nbt.compound(section, "noise_biomes"));
					continue;
				}
				//?}
				biomes[i] = this.biomes.parse(NbtOps.INSTANCE, Nbt.compound(section, "biomes")).resultOrPartial(e -> {
				}).orElse(null);
			}
		}
		return biomes;
	}

	//? if >=26.4 {
	/**
	 * A section's biomes from its 4-block cells. A chunk saved before 26.4 keeps only those, as
	 * {@code noise_biomes}, until the game next loads it and works out a biome for each block, with
	 * the cell edges fuzzed; until then each block takes its own cell's biome.
	 */
	private @Nullable PalettedContainerRO<Holder<Biome>> fromNoise(CompoundTag noiseTag) {
		PalettedContainerRO<Holder<Biome>> cells = this.noiseBiomes.parse(NbtOps.INSTANCE, noiseTag).resultOrPartial(e -> {
		}).orElse(null);
		if (cells == null) {
			return null;
		}
		PalettedContainer<Holder<Biome>> blocks = this.level.palettedContainerFactory().createForBiomes();
		for (int y = 0; y < 16; y++) {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					blocks.getAndSetUnchecked(x, y, z, cells.get(x >> 2, y >> 2, z >> 2));
				}
			}
		}
		return blocks;
	}
	//?}

	/** A saved section's blocks, or null if it has none or they can't be read. */
	public @Nullable PalettedContainer<BlockState> blockStates(CompoundTag section) {
		return this.blockStates.parse(NbtOps.INSTANCE, Nbt.compound(section, "block_states")).resultOrPartial(e -> {
		}).orElse(null);
	}

	/**
	 * Whether the chunk's save has height maps. Some finished chunks have none, and their heights
	 * follow from their blocks: a shared chunk is sent without them, the game's Optimize World can
	 * erase them, and 26.4.1's upgrade drops them from every chunk saved before it, until the game
	 * next loads the chunk.
	 */
	public static boolean hasHeights(CompoundTag tag) {
		return Nbt.compound(tag, "Heightmaps").contains(Heightmap.Types.WORLD_SURFACE.getSerializationKey());
	}

	/**
	 * Whether {@link #summary} needs the whole chunk, brought up to this version, and not only the
	 * status and height maps a scan of the save picks out.
	 */
	public static boolean needsWhole(CompoundTag tag) {
		return fromOlderVersion(tag) || finished(tag) && !hasHeights(tag);
	}

	/** The chunk's {@link Summary}, from its height maps, or from its blocks if it has none. */
	public Summary summary(CompoundTag tag) {
		if (!finished(tag)) {
			return Summary.UNFINISHED;
		}
		if (!hasHeights(tag)) {
			PalettedContainer<BlockState>[] states = this.states(tag);
			int minSection = this.level.getMinSectionY();
			return summaryOf(this.heights(states, minSection, Heightmap.Types.WORLD_SURFACE), this.heights(states, minSection, Heightmap.Types.MOTION_BLOCKING));
		}
		int[] surface = this.surface(tag);
		int[] solid = this.solid(tag);
		return surface == null || solid == null ? Summary.UNFINISHED : summaryOf(surface, solid);
	}

	/** Each column's top block y, or null if the chunk's save has no such height map. */
	private int @Nullable [] surface(CompoundTag tag) {
		return this.heights(Nbt.longs(Nbt.compound(tag, "Heightmaps"), Heightmap.Types.WORLD_SURFACE.getSerializationKey()));
	}

	/** Each column's top block that stops movement or holds fluid, or null if the save has none. */
	private int @Nullable [] solid(CompoundTag tag) {
		return this.heights(Nbt.longs(Nbt.compound(tag, "Heightmaps"), Heightmap.Types.MOTION_BLOCKING.getSerializationKey()));
	}

	/** A saved height map as each column's top block y, or null if it's missing or the wrong size. */
	private int @Nullable [] heights(long @Nullable [] packed) {
		if (packed == null) {
			return null;
		}
		try {
			SimpleBitStorage storage = new SimpleBitStorage(this.heightBits, 256, packed);
			int[] heights = new int[256];
			int minY = this.level.getMinY();
			for (int i = 0; i < 256; i++) {
				// Saved as the first free y above the column, counted from the bottom of the world.
				heights[i] = storage.get(i) + minY - 1;
			}
			return heights;
		} catch (RuntimeException e) {
			return null;
		}
	}

	/**
	 * Each column's top block of the kind a height map counts, from the sections there are: below
	 * the lowest of them if a column has none there.
	 */
	private int[] heights(PalettedContainer<BlockState>[] states, int minSection, Heightmap.Types type) {
		java.util.function.Predicate<BlockState> counts = type.isOpaque();
		int lowest = Integer.MAX_VALUE;
		for (int i = 0; i < states.length; i++) {
			if (states[i] != null) {
				lowest = Math.min(lowest, (i + minSection) * 16 - 1);
			}
		}
		int[] heights = new int[256];
		java.util.Arrays.fill(heights, lowest == Integer.MAX_VALUE ? this.level.getMinY() - 1 : lowest);
		for (int column = 0; column < 256; column++) {
			int x = column & 15;
			int z = column >> 4;
			found:
			for (int i = states.length - 1; i >= 0; i--) {
				if (states[i] == null) {
					continue;
				}
				for (int y = 15; y >= 0; y--) {
					if (counts.test(states[i].get(x, y, z))) {
						heights[column] = (i + minSection) * 16 + y;
						break found;
					}
				}
			}
		}
		return heights;
	}

	/** How high a finished chunk reaches and how deep its sky view can see. */
	public static Summary summaryOf(int[] surface, int[] solid) {
		int top = Integer.MIN_VALUE;
		int floor = Integer.MAX_VALUE;
		for (int i = 0; i < 256; i++) {
			top = Math.max(top, surface[i]);
			floor = Math.min(floor, solid[i]);
		}
		// Water and shallow overhangs can hide blocks below the height map, as in ChunkSnapshot.
		return new Summary(true, top, floor - 24);
	}

	/**
	 * Whether a chunk's blocks are final. A pre-generator's terrain-only chunks aren't: they have
	 * no trees, ores or villages yet and no light, and look different once the game finishes them.
	 * A chunk from before 1.18 reads as not even started once upgraded, which only means the game
	 * has yet to add the new depths under it; {@code below_zero_retrogen} names what it really was.
	 */
	public static boolean finished(CompoundTag tag) {
		String status = Nbt.string(tag, STATUS);
		if (waiting(status)) {
			status = Nbt.string(Nbt.compound(tag, RETROGEN), "target_status");
			return status.endsWith("heightmaps") || status.endsWith("initialize_light") || status.endsWith("light") || status.endsWith("spawn") || status.endsWith("full");
		}
		return status.equals("full") || status.equals("minecraft:full");
	}

	/**
	 * Whether the chunk's biomes are its own. Generation fills them in at its third step; a chunk
	 * saved before that has Plains everywhere, the game's stand-in. A chunk from before 1.18 that is
	 * waiting for its new depths (see {@link #finished}) has had its biomes all along.
	 */
	public static boolean hasBiomes(CompoundTag tag) {
		String status = Nbt.string(tag, STATUS);
		if (waiting(status)) {
			return !Nbt.string(Nbt.compound(tag, RETROGEN), "target_status").isEmpty();
		}
		return !status.isEmpty() && !status.endsWith("structure_starts") && !status.endsWith("structure_references");
	}

	/**
	 * Whether a chunk's status is where an upgraded chunk waits for the game to redo some steps,
	 * whose retrogen then says what it really reached: {@code empty} for one from before 1.18, and
	 * from 26.4 {@code noise_biomes} for every chunk saved before 26.4 (see {@link #fromNoise}).
	 */
	private static boolean waiting(String status) {
		if ("empty".equals(status) || "minecraft:empty".equals(status)) {
			return true;
		}
		//? if >=26.4 {
		return status.equals("noise_biomes") || status.equals("minecraft:noise_biomes");
		//?} else {
		/*return false;
		*///?}
	}

	private static @Nullable DataLayer light(CompoundTag section, String name) {
		byte[] bytes = Nbt.bytes(section, name);
		return bytes == null || bytes.length != DataLayer.SIZE ? null : new DataLayer(bytes);
	}

	/**
	 * Whether an older version saved this chunk, so it goes through the game's upgrader before it's
	 * read. One at this version must not: the upgrader has nothing to do for it, and on 1.20.1 it
	 * still writes its context into the tag and takes it out again. A chunk the server has yet to
	 * write is read there as the very tag waiting to be written, so that change lands under the
	 * storage thread as it writes the tag, which fails halfway and leaves the chunk cut short in its
	 * region file. A chunk from an older version always comes from the file: its tag is the read's own.
	 */
	public static boolean fromOlderVersion(CompoundTag tag) {
		return NbtUtils.getDataVersion(tag, -1) < dataVersion();
	}

	/** This version's chunk data version: older chunks need upgrading before their fields mean what they say. */
	public static int dataVersion() {
		//? if >=1.21.6 {
		return SharedConstants.getCurrentVersion().dataVersion().version();
		//?} else {
		/*return SharedConstants.getCurrentVersion().getDataVersion().getVersion();
		*///?}
	}
}
