package dev.diorama.bridge;

import java.util.Collection;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import dev.diorama.bridge.Wire.Kind;

/**
 * A namespace's state, kept as the encoded messages that set it: the bytes a player gets are the
 * same whether they come from the player's own state or everyone's.
 */
final class NamespaceImpl implements Namespace {
	private final BridgeCore core;
	private final Plugin owner;
	private final String name;
	private final AtomicReferenceArray<byte[]> everyone = new AtomicReferenceArray<>(Kind.ALL.length);
	private final ConcurrentHashMap<UUID, AtomicReferenceArray<byte[]>> players = new ConcurrentHashMap<>();
	private final NamespaceView everyoneView = new View(null);
	private volatile boolean released;

	NamespaceImpl(BridgeCore core, Plugin owner, String name) {
		this.core = core;
		this.owner = owner;
		this.name = name;
	}

	@Override
	public String name() {
		return name;
	}

	@Override
	public Plugin owner() {
		return owner;
	}

	@Override
	public NamespaceView player(Player player) {
		return new View(Objects.requireNonNull(player, "player").getUniqueId());
	}

	@Override
	public NamespaceView everyone() {
		return everyoneView;
	}

	/** The message a player should have of a kind: their own, else everyone's, else null for none. */
	byte[] effective(UUID player, Kind kind) {
		AtomicReferenceArray<byte[]> own = players.get(player);
		if (own != null) {
			byte[] message = own.get(kind.ordinal());
			if (message != null) {
				return message;
			}
		}
		return everyone.get(kind.ordinal());
	}

	void forget(UUID player) {
		players.remove(player);
	}

	void release() {
		released = true;
	}

	@Override
	public String toString() {
		return "Namespace " + name + " of " + owner.getName();
	}

	private final class View implements NamespaceView {
		/** null for everyone. */
		private final UUID player;

		View(UUID player) {
			this.player = player;
		}

		@Override
		public void overlays(Collection<Overlay> overlays) {
			set(Kind.OVERLAYS, Wire.overlays(name, Objects.requireNonNull(overlays, "overlays")));
		}

		@Override
		public void markers(Collection<Marker> markers) {
			set(Kind.MARKERS, Wire.markers(name, Objects.requireNonNull(markers, "markers")));
		}

		@Override
		public void filters(Filters filters) {
			set(Kind.FILTERS, Wire.filters(name, Objects.requireNonNull(filters, "filters")));
		}

		@Override
		public void radar(RadarRule rule) {
			set(Kind.RADAR, Wire.radar(name, Objects.requireNonNull(rule, "rule")));
		}

		@Override
		public void clear() {
			checkLive();
			if (player == null) {
				for (Kind kind : Kind.ALL) {
					everyone.set(kind.ordinal(), null);
				}
			} else {
				players.remove(player);
			}
			for (Kind kind : Kind.ALL) {
				changed(kind);
			}
		}

		private void set(Kind kind, byte[] message) {
			checkLive();
			if (player == null) {
				everyone.set(kind.ordinal(), message);
			} else {
				players.computeIfAbsent(player, p -> new AtomicReferenceArray<>(Kind.ALL.length)).set(kind.ordinal(), message);
			}
			changed(kind);
		}

		private void changed(Kind kind) {
			if (player == null) {
				core.changedForEveryone(name, kind);
			} else {
				core.changedFor(player, name, kind);
			}
		}

		private void checkLive() {
			if (released) {
				throw new IllegalStateException("namespace \"" + name + "\" was released when " + owner.getName() + " was disabled");
			}
		}
	}
}
