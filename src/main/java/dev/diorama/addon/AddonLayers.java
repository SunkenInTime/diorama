package dev.diorama.addon;

import dev.diorama.api.LayerContent;
import dev.diorama.api.MapLayer;
import dev.diorama.waypoint.WaypointStore;
import net.minecraft.client.Minecraft;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The layers of markers and lines addons have open ({@link MapLayer}), in the order they were
 * opened, which is the order the maps draw them in. Each holds the last content its addon handed
 * over, as the addon built it: replacing it swaps one reference, and nothing is copied or worked
 * out until a map draws it. The maps read {@link #open} every frame; with no layer open that is
 * one size check. Only the client thread changes or reads them.
 *
 * <p>Leaving a world or joining one empties every layer at that moment ({@link #onJoinOrLeave}),
 * and so does finding the world's key changed with no leave in between ({@link #sync}), so what
 * an addon showed in one world never shows in another.
 */
public final class AddonLayers {
	/** What owns a server plugin's layers ({@link #serverLayer}): never in the list of addons. */
	private static final Addon SERVER = new Addon("server", "Server", true);
	/** Every open layer, of every addon, oldest first. */
	private static final List<Layer> OPEN = new ArrayList<>();
	/** Moves whenever a layer opens, closes or is given new content, or an addon is switched on or off. */
	private static long changes;
	/** The world the layers' content is for: its store, and its key (null with no world). */
	private static @Nullable WaypointStore seenStore;
	private static @Nullable String seenKey;

	private AddonLayers() {
	}

	/**
	 * The player is leaving a world, or joining one (a network moving the player to another of its
	 * servers joins again without leaving): every layer is emptied now. Called where each loader's
	 * leave and join callbacks drop the waypoint store, so emptying never waits for a tick in
	 * between, which a quick return to a world with the same key would skip.
	 */
	public static void onJoinOrLeave() {
		seenStore = null;
		seenKey = null;
		empty();
		AddonView.letGoOfMemory();
	}

	/**
	 * Empties every layer if the world open isn't the one their content was handed over in: the
	 * world's key changed with no leave or join in between (a different key, so a different
	 * {@link dev.diorama.api.World#worldId}), or content was handed over with no world and one is
	 * known now. Asked each client tick, before
	 * a map draws the layers, and before a layer takes new content, so content handed over in the
	 * new world is never emptied for the old one's sake. With no layer open, nothing to do.
	 *
	 * <p>While the player is in a level whose world Diorama can't name yet, nothing happens: that
	 * is a dimension change on a server that names its worlds for Xaero's mods, and the world is
	 * known again a moment later, the same one or another.
	 */
	public static void sync() {
		if (OPEN.isEmpty()) {
			return;
		}
		WaypointStore store = CurrentWorld.store();
		if (store == seenStore) {
			return;
		}
		if (store == null && Minecraft.getInstance().level != null) {
			return;
		}
		seenStore = store;
		String key = store == null ? null : store.worldKey();
		if (Objects.equals(key, seenKey)) {
			return;
		}
		seenKey = key;
		empty();
	}

	private static void empty() {
		if (OPEN.isEmpty()) {
			return;
		}
		for (Layer layer : OPEN) {
			// A server's layers are the server's: they go when it says, or when the player leaves it.
			if (layer.owner != SERVER) {
				layer.content = LayerContent.EMPTY;
			}
		}
		changed();
	}

	/**
	 * A layer of a server plugin's markers ({@link dev.diorama.serverapi.ServerMarkers}), drawn
	 * with the addons' and the same way. It isn't any addon's, so no setting switches it off, and
	 * a change of world key doesn't empty it: the server's markers arrive as the player joins,
	 * often before the world is named, and are taken away when they leave. Close it when done.
	 */
	public static Layer serverLayer(String name) {
		return Layer.opened(SERVER, name);
	}

	/** Closes a {@link #serverLayer}, from whichever thread the player's leaving is heard on. */
	public static void closeServerLayer(Layer layer) {
		if (layer.owner == SERVER) {
			layer.release();
		}
	}

	/** The first layer to open takes the world open now as the one its content is for. */
	private static void seeWorldNow() {
		WaypointStore store = CurrentWorld.store();
		seenStore = store;
		seenKey = store == null ? null : store.worldKey();
	}

	/** The open layers, oldest first, those of addons the player switched off included: check {@link Layer#shown}. Don't change it. */
	public static List<Layer> open() {
		return OPEN;
	}

	/** A number that moves whenever what the layers would draw does: for tests and for caches. */
	public static long changes() {
		return changes;
	}

	static void changed() {
		changes++;
	}

	/** One addon's layer. */
	public static final class Layer implements MapLayer {
		private final Addon owner;
		private final String name;
		private LayerContent content = LayerContent.EMPTY;
		private boolean open;

		private Layer(Addon owner, String name, boolean open) {
			this.owner = owner;
			this.name = name;
			this.open = open;
			if (open) {
				if (OPEN.isEmpty()) {
					seeWorldNow();
				}
				OPEN.add(this);
				changed();
			}
		}

		/** Open, and drawn from the next frame on; its owner keeps it, to close it if it fails. */
		static Layer opened(Addon owner, String name) {
			return new Layer(owner, name, true);
		}

		/** One that never held anything, for an addon that was switched off. */
		static Layer closed(Addon owner, String name) {
			return new Layer(owner, name, false);
		}

		@Override
		public String name() {
			Addon.checkThread();
			return this.name;
		}

		@Override
		public void replace(LayerContent content) {
			Addon.checkThread();
			Objects.requireNonNull(content, "content");
			sync();
			if (this.open && content != this.content) {
				this.content = content;
				changed();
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

		/** What it shows, as its addon last handed it over. */
		public LayerContent content() {
			return this.content;
		}

		/** Whether the maps draw it: its addon runs and the player hasn't switched it off. */
		public boolean shown() {
			return this.open && this.owner.allowed();
		}

		/** The mod ID of the addon that opened it. */
		public String modId() {
			return this.owner.id();
		}

		/** The name it was opened with, without the thread check, for Diorama's own code and logs. */
		public String layerName() {
			return this.name;
		}

		/** Takes it off the maps. True if it was still open. */
		boolean release() {
			if (!this.open) {
				return false;
			}
			this.open = false;
			this.content = LayerContent.EMPTY;
			OPEN.remove(this);
			changed();
			return true;
		}

		@Override
		public String toString() {
			return "Layer " + this.name + " of " + this.owner.id() + (this.open ? "" : " (closed)");
		}
	}
}
