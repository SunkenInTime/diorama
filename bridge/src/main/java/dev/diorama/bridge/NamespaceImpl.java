package dev.diorama.bridge;

import java.util.Collection;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.bukkit.Bukkit;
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
	/** Each player's own state, for the visit it was set in: a new visit is a new {@link Player}. */
	private final ConcurrentHashMap<UUID, Visit> players = new ConcurrentHashMap<>();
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
		return new View(Objects.requireNonNull(player, "player"));
	}

	@Override
	public NamespaceView everyone() {
		return everyoneView;
	}

	/** One visit's own state: who it's for, and a message of each kind or null. */
	private record Visit(Player player, AtomicReferenceArray<byte[]> messages) {
	}

	/** The message a player should have of a kind: their own, else everyone's, else null for none. */
	byte[] effective(UUID player, Kind kind) {
		Visit own = players.get(player);
		if (own != null) {
			byte[] message = own.messages().get(kind.ordinal());
			if (message != null) {
				return message;
			}
		}
		return everyone.get(kind.ordinal());
	}

	/** Whether a player has state of their own of a kind, which an everyone change leaves alone. */
	boolean hasOwn(UUID player, Kind kind) {
		Visit own = players.get(player);
		return own != null && own.messages().get(kind.ordinal()) != null;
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
		private final Player player;

		View(Player player) {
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
				// Only this visit's: a callback from before the player rejoined leaves the new visit alone.
				Visit visit = players.get(player.getUniqueId());
				if (visit == null || visit.player() != player) {
					return;
				}
				players.remove(player.getUniqueId(), visit);
			}
			// Not forced: what the player sees now differs from what they had, or needn't be sent
			// again (an everyone marker they had timed out stays timed out).
			for (Kind kind : Kind.ALL) {
				if (player == null) {
					core.changedForEveryone(name, kind, false);
				} else {
					core.changedFor(player.getUniqueId(), name, kind, false);
				}
			}
		}

		private void set(Kind kind, byte[] message) {
			checkLive();
			if (player == null) {
				everyone.set(kind.ordinal(), message);
			} else {
				if (gone()) {
					return;
				}
				// A visit before this one is replaced; a newer one is left alone.
				Visit visit = players.compute(player.getUniqueId(), (uuid, old) -> old != null && old.player() == player || gone() ? old
					: new Visit(player, new AtomicReferenceArray<>(Kind.ALL.length)));
				if (visit == null) {
					return;
				}
				if (visit.player() != player) {
					return;
				}
				visit.messages().set(kind.ordinal(), message);
				// Quit while this was being set: what was set goes with the rest of their visit.
				if (gone()) {
					players.remove(player.getUniqueId(), visit);
					return;
				}
			}
			changed(kind);
		}

		/**
		 * Whether this view's player has left: a plugin that worked something out for them after
		 * they quit changes nothing, so their next visit starts without it.
		 */
		private boolean gone() {
			// The same player joining again is a new Player: Paper's isOnline() goes by the UUID.
			return !player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player;
		}

		private void changed(Kind kind) {
			if (player == null) {
				core.changedForEveryone(name, kind, true);
			} else {
				core.changedFor(player.getUniqueId(), name, kind, true);
			}
		}

		private void checkLive() {
			if (released) {
				throw new IllegalStateException("namespace \"" + name + "\" was released when " + owner.getName() + " was disabled");
			}
		}
	}
}
