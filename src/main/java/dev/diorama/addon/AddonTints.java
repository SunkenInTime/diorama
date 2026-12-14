package dev.diorama.addon;

import dev.diorama.api.ColumnTint;
import dev.diorama.api.ResourceId;
import dev.diorama.api.TintHandle;
import dev.diorama.data.ChunkSnapshot;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * The blocks addons tint from a {@link ColumnTint} of their own ({@link TintHandle}), for blocks
 * the game tints from an addon's data (a climate, a season) with no biome colour asked for, which
 * the map would otherwise give one colour everywhere.
 *
 * <p>A look's {@code tint} names the handle as {@link #FIRST} plus its slot ({@link #kind}). A
 * bake reads the colours per chunk ({@link #color}): asked of the addon every fourth column, on the
 * chunk's corners and those of the chunk beyond, so neighbouring chunks meet on the same colour,
 * and blended in between, as the biome tints are blended. The colours are kept with the chunk
 * itself, so its turned views share them, until the handle is refreshed or closed.
 *
 * <p>Handles open, close and refresh on the client thread; bakes read them from any thread.
 */
public final class AddonTints {
	/** Look tints from this one up are a handle's: {@code FIRST + slot}. Below are the biome's. */
	public static final byte FIRST = 16;
	/** How far apart the columns asked of the addon are: four, as the game keeps biomes. */
	private static final int STEP = 4;
	private static final int SAMPLES = 16 / STEP + 1;

	/** The open handles by slot, null where none is. */
	private static final AtomicReferenceArray<@Nullable Tint> SLOTS = new AtomicReferenceArray<>(TintHandle.MAX_OPEN);
	/** Block ID to slot, of every open handle. Replaced whole on the client thread, read anywhere. */
	private static volatile Map<String, Integer> byBlock = Map.of();
	/** Moves whenever a handle opens or closes, so the map's block colours are worked out again. */
	private static volatile int changes;
	/** Every colour a handle hands out is stamped with its own number, never reused. */
	private static final AtomicInteger STAMPS = new AtomicInteger();
	/** A handle was refreshed or closed since the map last redrew for it. Client thread. */
	private static boolean redraw;

	private AddonTints() {
	}

	/**
	 * The look tint for a block some handle takes, or {@code TINT_NONE} (0) if none does. Any
	 * thread: called as a look is worked out, once per state.
	 */
	public static byte kind(BlockState state) {
		Map<String, Integer> blocks = byBlock;
		if (blocks.isEmpty()) {
			return 0;
		}
		Integer slot = blocks.get(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
		return slot == null ? 0 : (byte) (FIRST + slot);
	}

	/** Whether a look tint is a handle's. */
	public static boolean isAddon(byte kind) {
		return kind >= FIRST;
	}

	/** Moves whenever a handle opens or closes. */
	public static int changes() {
		return changes;
	}

	/** Whether the map should drop its tiles for a refreshed or closed handle; asking clears it. Client thread. */
	public static boolean takeRedraw() {
		boolean was = redraw;
		redraw = false;
		return was;
	}

	/**
	 * The handle's colour for a column of a snapshot, a turned view's included, as {@code
	 * 0xRRGGBB}; -1 if the handle is gone or its addon failed, for the look's own colour. Any
	 * thread.
	 *
	 * @param x the column's x in the snapshot's space, as a bake reads it
	 * @param z the column's z in the snapshot's space
	 */
	public static int color(byte kind, ChunkSnapshot snapshot, int x, int z) {
		Tint tint = SLOTS.get(kind - FIRST);
		if (tint == null || tint.failed) {
			return -1;
		}
		int worldX = snapshot.worldX(x, z);
		int worldZ = snapshot.worldZ(x, z);
		ChunkSnapshot chunk = snapshot.chunk();
		// Read once: a refresh between asking and keeping would file old colours under the new stamp.
		int stamp = tint.stamp;
		int[] columns = chunk.addonTint(kind - FIRST, stamp);
		if (columns == null) {
			columns = tint.columns(worldX & ~15, worldZ & ~15);
			if (columns == null) {
				return -1;
			}
			chunk.setAddonTint(kind - FIRST, stamp, columns);
		}
		return columns[((worldZ & 15) << 4) | (worldX & 15)];
	}

	/**
	 * The handle's colour for one column of the world, asked of the addon now, for what reads the
	 * world live rather than a bake; the look's fixed tint ({@code constantTint}, -1 for none) if
	 * the handle is gone or its addon failed. Client thread.
	 */
	public static int colorAt(byte kind, int worldX, int worldZ, int constantTint) {
		Tint tint = SLOTS.get(kind - FIRST);
		int color = tint == null ? -1 : tint.ask(worldX, worldZ);
		return color >= 0 ? color : constantTint < 0 ? 0xFFFFFF : constantTint;
	}

	/** Opens a handle for an addon, which keeps it to close it if it fails. Client thread. */
	static Tint open(Addon owner, Set<ResourceId> blocks, ColumnTint tint) {
		Objects.requireNonNull(blocks, "blocks");
		Objects.requireNonNull(tint, "tint");
		if (blocks.isEmpty()) {
			throw new IllegalArgumentException("No blocks to tint");
		}
		Map<String, Integer> taken = byBlock;
		for (ResourceId block : blocks) {
			Objects.requireNonNull(block, "a block");
			if (taken.containsKey(block.toString())) {
				throw new IllegalArgumentException(block + " already takes its tint from an open handle; close that one first");
			}
		}
		int slot = -1;
		for (int i = 0; i < TintHandle.MAX_OPEN && slot < 0; i++) {
			if (SLOTS.get(i) == null) {
				slot = i;
			}
		}
		if (slot < 0) {
			throw new IllegalStateException(TintHandle.MAX_OPEN + " tint handles are open already, the most there can be: close one first");
		}
		Tint handle = new Tint(owner, tint, slot, Set.copyOf(blocks), true);
		SLOTS.set(slot, handle);
		Map<String, Integer> next = new HashMap<>(taken);
		for (ResourceId block : handle.blocks) {
			next.put(block.toString(), slot);
		}
		byBlock = Map.copyOf(next);
		changes++;
		return handle;
	}

	/** One that tints nothing, for an addon that was switched off. */
	static Tint closed(Addon owner, Set<ResourceId> blocks, ColumnTint tint) {
		return new Tint(owner, tint, -1, Set.copyOf(blocks), false);
	}

	/** One addon's tint for some blocks. */
	static final class Tint implements TintHandle {
		private final Addon owner;
		private final ColumnTint tint;
		private final int slot;
		private final Set<ResourceId> blocks;
		private boolean open;
		/** The stamp on the colours it hands out now; a new one on each refresh. */
		private volatile int stamp = STAMPS.incrementAndGet();
		/** Its addon threw from {@link ColumnTint#color}: nothing more is asked of it. */
		private volatile boolean failed;

		private Tint(Addon owner, ColumnTint tint, int slot, Set<ResourceId> blocks, boolean open) {
			this.owner = owner;
			this.tint = tint;
			this.slot = slot;
			this.blocks = blocks;
			this.open = open;
		}

		@Override
		public void refresh() {
			Addon.checkThread();
			if (this.open) {
				this.stamp = STAMPS.incrementAndGet();
				redraw = true;
			}
		}

		@Override
		public void close() {
			Addon.checkThread();
			if (this.release()) {
				this.owner.forget(this);
			}
		}

		@Override
		public boolean isOpen() {
			Addon.checkThread();
			return this.open;
		}

		/** Gives its blocks back their own colour. True if it was still open. Client thread. */
		boolean release() {
			if (!this.open) {
				return false;
			}
			this.open = false;
			SLOTS.set(this.slot, null);
			Map<String, Integer> next = new HashMap<>(byBlock);
			next.values().removeIf(slot -> slot == this.slot);
			byBlock = Map.copyOf(next);
			changes++;
			redraw = true;
			return true;
		}

		/** The chunk's 256 colours, from every fourth column blended; null if the addon threw. */
		private int @Nullable [] columns(int chunkWorldX, int chunkWorldZ) {
			int[] samples = new int[SAMPLES * SAMPLES];
			for (int sz = 0; sz < SAMPLES; sz++) {
				for (int sx = 0; sx < SAMPLES; sx++) {
					int color = this.ask(chunkWorldX + sx * STEP, chunkWorldZ + sz * STEP);
					if (color < 0) {
						return null;
					}
					samples[sz * SAMPLES + sx] = color;
				}
			}
			int[] columns = new int[256];
			for (int z = 0; z < 16; z++) {
				int sz = z / STEP;
				float fz = (z % STEP) / (float) STEP;
				for (int x = 0; x < 16; x++) {
					int sx = x / STEP;
					float fx = (x % STEP) / (float) STEP;
					int c00 = samples[sz * SAMPLES + sx];
					int c10 = samples[sz * SAMPLES + sx + 1];
					int c01 = samples[(sz + 1) * SAMPLES + sx];
					int c11 = samples[(sz + 1) * SAMPLES + sx + 1];
					columns[(z << 4) | x] = blend(c00, c10, c01, c11, fx, fz, 16) << 16
						| blend(c00, c10, c01, c11, fx, fz, 8) << 8
						| blend(c00, c10, c01, c11, fx, fz, 0);
				}
			}
			return columns;
		}

		private static int blend(int c00, int c10, int c01, int c11, float fx, float fz, int shift) {
			float top = (c00 >> shift & 0xFF) * (1 - fx) + (c10 >> shift & 0xFF) * fx;
			float bottom = (c01 >> shift & 0xFF) * (1 - fx) + (c11 >> shift & 0xFF) * fx;
			return Math.round(top * (1 - fz) + bottom * fz);
		}

		/**
		 * Asks the addon for one column, from whichever thread a bake runs on. If it throws, it's
		 * asked nothing more, and the client thread switches it off as for any other failure; an
		 * error the JVM can't go on from goes up here.
		 */
		int ask(int worldX, int worldZ) {
			if (this.failed) {
				return -1;
			}
			try {
				return this.tint.color(worldX, worldZ) & 0xFFFFFF;
			} catch (Throwable thrown) {
				Error fatal = Addon.fatal(thrown);
				if (fatal != null) {
					throw fatal;
				}
				this.failed = true;
				Minecraft.getInstance().execute(() -> this.owner.fail("ColumnTint.color", thrown));
				return -1;
			}
		}

		@Override
		public String toString() {
			return "Tint of " + this.owner.id() + " for " + this.blocks.size() + " blocks" + (this.open ? "" : " (closed)");
		}
	}
}
