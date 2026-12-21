package dev.diorama.serverapi;

import dev.diorama.Diorama;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Blocks the map leaves out and entities the radar leaves out, as a server plugin asks
 * ({@link dev.diorama.share.ShareProtocol#FILTERS}): by ID or by tag, and portals with one flag.
 * Every namespace's filters apply together. They change only what Diorama draws, never what the
 * server sends the game.
 *
 * <p>The blocks go into the block colour table, which takes a hidden block as air: a change makes
 * a new table, and the map draws its tiles again ({@link dev.diorama.bake.BlockLooks#isStale}).
 * The table and the bakers read a {@link Blocks} as it was when the table was made, on any
 * thread; everything else here is client thread only.
 */
public final class ServerFilters {
	static final int MOST_ENTRIES = 256;
	static final String HIDE_PORTALS = "hide_portals";

	/**
	 * The blocks to leave out, all namespaces' together, with tags worked out into their blocks as
	 * the filters came: so filters that hide nothing more, such as a tag this game doesn't have,
	 * keep the same table and the map isn't drawn again for them. Never changed once made; a
	 * change of filters makes a new one, and {@link #NONE} is the one without any.
	 */
	public record Blocks(Set<Block> blocks) {
		public static final Blocks NONE = new Blocks(Set.of());

		/** Whether the map leaves this block out. Any thread. */
		public boolean hides(BlockState state) {
			return this.blocks.contains(state.getBlock());
		}

		public boolean any() {
			return !this.blocks.isEmpty();
		}
	}

	/** One namespace's filters, as sent. */
	private record Sent(List<String> blocks, List<String> entities, boolean portals) {
	}

	private static final Map<String, Sent> SENT = new TreeMap<>();
	private static volatile Blocks blocks = Blocks.NONE;
	private static Set<EntityType<?>> entityTypes = Set.of();
	private static List<TagKey<EntityType<?>>> entityTags = List.of();
	private static boolean portals;
	private static int version;
	/** Whether any namespace filters by tag, so the tags are worked out again now and then. */
	private static boolean byTag;
	private static int ticks;
	/** How often tag filters are worked out again, in ticks: a server's /reload can change a tag's blocks. */
	private static final int RETAG_TICKS = 100;

	private ServerFilters() {
	}

	static void receive(DataInputStream in) throws IOException {
		String namespace = ServerApi.namespace(in);
		List<String> blockIds = strings(in);
		List<String> entityIds = strings(in);
		boolean hidePortals = false;
		for (String flag : strings(in)) {
			hidePortals |= flag.equals(HIDE_PORTALS);
		}
		Sent sent = new Sent(blockIds, entityIds, hidePortals);
		if (blockIds.isEmpty() && entityIds.isEmpty() && !hidePortals) {
			SENT.remove(namespace);
		} else if (!SENT.containsKey(namespace) && SENT.size() >= ServerApi.MOST_NAMESPACES) {
			Diorama.LOGGER.warn("The server's plugin sent filters for more than {} namespaces; {} is ignored", ServerApi.MOST_NAMESPACES, namespace);
			return;
		} else {
			SENT.put(namespace, sent);
		}
		combine();
	}

	private static List<String> strings(DataInputStream in) throws IOException {
		int count = in.readUnsignedShort();
		if (count > MOST_ENTRIES) {
			throw new IOException("a filter list of " + count);
		}
		List<String> out = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			out.add(in.readUTF());
		}
		return out;
	}

	/** Works the namespaces' lists out into what the map and the radar ask. IDs nothing has are skipped. */
	private static void combine() {
		Set<Block> hiddenBlocks = new LinkedHashSet<>();
		Set<TagKey<Block>> blockTags = new LinkedHashSet<>();
		Set<EntityType<?>> types = new HashSet<>();
		Set<TagKey<EntityType<?>>> typeTags = new LinkedHashSet<>();
		boolean hidePortals = false;
		for (Sent sent : SENT.values()) {
			for (String id : sent.blocks()) {
				if (id.startsWith("#")) {
					Identifier tag = Identifier.tryParse(id.substring(1));
					if (tag != null) {
						blockTags.add(TagKey.create(Registries.BLOCK, tag));
					}
				} else {
					Identifier name = Identifier.tryParse(id);
					if (name != null) {
						BuiltInRegistries.BLOCK.getOptional(name).ifPresent(hiddenBlocks::add);
					}
				}
			}
			for (String id : sent.entities()) {
				if (id.startsWith("#")) {
					Identifier tag = Identifier.tryParse(id.substring(1));
					if (tag != null) {
						typeTags.add(TagKey.create(Registries.ENTITY_TYPE, tag));
					}
				} else {
					Identifier name = Identifier.tryParse(id);
					if (name != null) {
						BuiltInRegistries.ENTITY_TYPE.getOptional(name).ifPresent(types::add);
					}
				}
			}
			hidePortals |= sent.portals();
		}
		if (hidePortals) {
			blockTags.add(BlockTags.PORTALS);
		}
		if (!blockTags.isEmpty()) {
			for (Block block : BuiltInRegistries.BLOCK) {
				for (TagKey<Block> tag : blockTags) {
					if (block.builtInRegistryHolder().is(tag)) {
						hiddenBlocks.add(block);
						break;
					}
				}
			}
		}
		Blocks now = new Blocks(Set.copyOf(hiddenBlocks));
		// The same filters again keep the same table: a plugin sends them again after every hello.
		if (!now.equals(blocks)) {
			blocks = now.any() ? now : Blocks.NONE;
		}
		byTag = !blockTags.isEmpty() || !typeTags.isEmpty();
		entityTypes = Set.copyOf(types);
		entityTags = List.copyOf(typeTags);
		portals = hidePortals;
		version++;
	}

	/** Bumped whenever the entity filters change, so the radar's tick cache doesn't wait a tick. */
	public static int version() {
		return version;
	}

	/** The blocks to leave out now, any thread; the block colour table keeps the one it was made with. */
	public static Blocks blocks() {
		return blocks;
	}

	/**
	 * Each client tick: with filters by tag, works them out again now and then, as a server's
	 * /reload sends new tags. The map is drawn again only if that changes the blocks.
	 */
	static void tick() {
		if (byTag && ++ticks % RETAG_TICKS == 0) {
			combine();
		}
	}

	/** Whether the radar leaves this entity out. */
	public static boolean hides(Entity entity) {
		if (entityTypes.isEmpty() && entityTags.isEmpty()) {
			return false;
		}
		EntityType<?> type = entity.getType();
		if (entityTypes.contains(type)) {
			return true;
		}
		for (TagKey<EntityType<?>> tag : entityTags) {
			if (type.builtInRegistryHolder().is(tag)) {
				return true;
			}
		}
		return false;
	}

	/** Whether the server asked for no portals: none on the map, and no pins on them. */
	public static boolean hidePortals() {
		return portals;
	}

	static void clear() {
		SENT.clear();
		combine();
	}

	/** For tests: the namespace's filters as the server sent them, or null. */
	public static @Nullable String sent(String namespace) {
		Sent sent = SENT.get(namespace);
		return sent == null ? null : sent.toString();
	}
}
