package dev.diorama.bridge;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Blocks and mobs a player's map and radar leave out. Immutable; make one with {@link #builder()},
 * or take {@link #none()}.
 */
public final class Filters {
	/** Most block or entity IDs in one {@code Filters}, each. */
	public static final int MAX_ENTRIES = 256;

	private static final Filters NONE = builder().build();

	private final List<String> blocks;
	private final List<String> entities;
	private final boolean hidePortals;

	private Filters(Builder builder) {
		this.blocks = List.copyOf(builder.blocks);
		this.entities = List.copyOf(builder.entities);
		this.hidePortals = builder.hidePortals;
	}

	/** {@return a builder with nothing hidden} */
	public static Builder builder() {
		return new Builder();
	}

	/** {@return filters that hide nothing} */
	public static Filters none() {
		return NONE;
	}

	/** {@return the block IDs and tags the map leaves out, as if they were air} */
	public List<String> blocks() {
		return blocks;
	}

	/** {@return the entity IDs and tags the radar leaves out} */
	public List<String> entities() {
		return entities;
	}

	/** {@return whether the map leaves out Nether portals, End portals, End gateways and their pins} */
	public boolean hidesPortals() {
		return hidePortals;
	}

	/** Collects what to hide. */
	public static final class Builder {
		private final Set<String> blocks = new LinkedHashSet<>();
		private final Set<String> entities = new LinkedHashSet<>();
		private boolean hidePortals;

		private Builder() {
		}

		/**
		 * Hides blocks on the map, as if they were air.
		 *
		 * @param blocks block IDs such as {@code minecraft:spawner}, or tags such as {@code #minecraft:portals}
		 * @return this builder
		 */
		public Builder hideBlocks(String... blocks) {
			return hideBlocks(Arrays.asList(blocks));
		}

		/**
		 * Hides blocks on the map, as if they were air.
		 *
		 * @param blocks block IDs such as {@code minecraft:spawner}, or tags such as {@code #minecraft:portals}
		 * @return this builder
		 */
		public Builder hideBlocks(Collection<String> blocks) {
			for (String block : blocks) {
				this.blocks.add(Check.key("block", block));
			}
			Check.count("blocks", this.blocks.size(), MAX_ENTRIES);
			return this;
		}

		/**
		 * Hides entities on the radar.
		 *
		 * @param entities entity IDs such as {@code minecraft:creeper}, or tags such as {@code #minecraft:raiders}
		 * @return this builder
		 */
		public Builder hideEntities(String... entities) {
			return hideEntities(Arrays.asList(entities));
		}

		/**
		 * Hides entities on the radar.
		 *
		 * @param entities entity IDs such as {@code minecraft:creeper}, or tags such as {@code #minecraft:raiders}
		 * @return this builder
		 */
		public Builder hideEntities(Collection<String> entities) {
			for (String entity : entities) {
				this.entities.add(Check.key("entity", entity));
			}
			Check.count("entities", this.entities.size(), MAX_ENTRIES);
			return this;
		}

		/**
		 * Hides Nether portals, End portals and End gateways on the map, and the pins Diorama puts on portals.
		 *
		 * @param hide whether to hide them
		 * @return this builder
		 */
		public Builder hidePortals(boolean hide) {
			this.hidePortals = hide;
			return this;
		}

		/** {@return the filters} */
		public Filters build() {
			return new Filters(this);
		}
	}
}
