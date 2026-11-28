package dev.diorama.drawing;

import dev.diorama.Diorama;
import dev.diorama.share.ShareProtocol;
import dev.diorama.share.SharedDrawings;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/**
 * The client's half of {@link SharedDrawings}: the drawings shared on the server the player is on,
 * which it keeps in memory only, and the player's own shares and erasures on their way there.
 *
 * <p>A drawing being shared stays among the player's own ({@link DrawingStore}) until the server
 * sends it back as shared, which is when that copy goes. So a share the server refuses, or one cut
 * off by leaving, is still the player's own drawing, on their disk. Client thread.
 */
public final class ServerDrawings {
	/** How long a refusal shows in place of draw mode's help line. */
	private static final long SAID_MS = 6000;

	private static boolean available;
	private static boolean canShare;
	private static boolean canEraseAny;
	/** In the order the server has them, which is the order they draw in. */
	private static final Map<UUID, Drawing> shared = new LinkedHashMap<>();
	/** Drawings asked to be shared, until the server says yes or no. */
	private static final Set<UUID> pending = new HashSet<>();
	/**
	 * Restores of other players' drawings sent by undo, until the server says yes or no, so a
	 * refusal puts the undo entry back even if an earlier removal reply arrives first.
	 */
	private static final Map<UUID, Runnable> restoring = new HashMap<>();
	/** The player's own drawings now shared, whose own copy goes once their world's drawings are open. */
	private static final Set<UUID> moved = new HashSet<>();
	/** Whether what's drawn next is shared: off on each server until the player turns it on there. */
	private static boolean shareNew;
	private static @Nullable Component said;
	private static long saidAt;

	private ServerDrawings() {
	}

	/** Whether the server shares drawings. */
	public static boolean available() {
		return available;
	}

	/** Whether what's drawn next is shared, where the server lets the player share. */
	public static boolean shareNew() {
		return shareNew && canShare();
	}

	static void shareNew(boolean on) {
		shareNew = on;
	}

	/** Whether the player can share drawings here. */
	public static boolean canShare() {
		return available && canShare;
	}

	/** Whether the player can erase a shared drawing: their own, or anyone's for an operator. */
	public static boolean canErase(Drawing drawing) {
		return canEraseAny || mine(drawing);
	}

	/** Whether the player drew a shared drawing. */
	public static boolean mine(Drawing drawing) {
		Minecraft mc = Minecraft.getInstance();
		return drawing.owner != null && mc.player != null && drawing.owner.equals(mc.player.getUUID());
	}

	/** Whether a drawing is one of the server's. */
	public static boolean has(Drawing drawing) {
		return shared.get(drawing.id) == drawing;
	}

	/** Whether a drawing of the player's own is waiting to be shared. */
	public static boolean sharing(Drawing drawing) {
		return pending.contains(drawing.id);
	}

	/** The shared drawings in a dimension, oldest first. */
	public static List<Drawing> in(String dimension) {
		List<Drawing> out = new ArrayList<>();
		for (Drawing drawing : shared.values()) {
			if (drawing.dimension.equals(dimension)) {
				out.add(drawing);
			}
		}
		return out;
	}

	/** Whether a drawing with this ID is shared; its own copy then isn't drawn. */
	static boolean sharedId(UUID id) {
		return shared.containsKey(id);
	}

	/**
	 * Asks the server to share one of the player's own drawings. It stays theirs, as drawn, until the
	 * server sends it back. A pen stroke with more points than a shared one can have is shared thinned.
	 */
	public static void share(Drawing drawing) {
		if (!canShare()) {
			return;
		}
		double[] points = drawing.points;
		if (drawing.pointCount() > SharedDrawings.MAX_POINTS) {
			List<double[]> list = new ArrayList<>();
			for (int i = 0; i + 1 < points.length; i += 2) {
				list.add(new double[] {points[i], points[i + 1]});
			}
			double tolerance = 0.25;
			while (points.length / 2 > SharedDrawings.MAX_POINTS) {
				points = DrawMode.thin(list, tolerance);
				tolerance *= 2;
			}
		}
		pending.add(drawing.id);
		SharedDrawings.Entry entry = entry(drawing);
		ShareProtocol.sendToServer(SharedDrawings.ask(new SharedDrawings.Entry(entry.id(), entry.owner(), entry.ownerName(), entry.kind(), entry.dimension(),
			entry.color(), entry.turns(), entry.text(), points), null, null));
	}

	/**
	 * Takes a shared drawing off the map, the player's own or, for an operator, anyone's; or takes
	 * back one being shared. By ID: undo holds the player's own copy, which the shared one replaced.
	 */
	public static void remove(Drawing drawing) {
		shared.remove(drawing.id);
		pending.remove(drawing.id);
		restoring.remove(drawing.id);
		ShareProtocol.sendToServer(SharedDrawings.askRemove(drawing.id));
	}

	/**
	 * Puts back a shared drawing that was erased, as whoever drew it: undo. For the player's own
	 * drawing, keeps a personal copy until the server acknowledges the restore (same as
	 * {@link #share}), so neither an earlier removal reply nor disconnecting can lose it. For
	 * another player's drawing, runs {@code onRefused} if the server refuses the restore.
	 */
	static void restore(Drawing drawing, @Nullable Runnable onRefused) {
		if (!available) {
			return;
		}
		if (mine(drawing)) {
			DrawingStore store = DrawingStore.get();
			if (store != null && !store.holds(drawing.id)) {
				Drawing own = new Drawing(drawing.kind, drawing.dimension, drawing.color, drawing.points, drawing.text);
				own.id = drawing.id;
				own.turns = drawing.turns;
				store.add(own);
			}
			pending.add(drawing.id);
		} else {
			shared.put(drawing.id, drawing);
			if (onRefused != null) {
				restoring.put(drawing.id, onRefused);
			}
		}
		ShareProtocol.sendToServer(SharedDrawings.ask(entry(drawing), drawing.owner, drawing.ownerName));
	}

	/** Stops sharing one of the player's own drawings: it's theirs alone again, kept on their disk. */
	public static void unshare(Drawing drawing) {
		DrawingStore store = DrawingStore.get();
		if (store == null || !has(drawing)) {
			return;
		}
		remove(drawing);
		Drawing own = new Drawing(drawing.kind, drawing.dimension, drawing.color, drawing.points, drawing.text);
		own.id = drawing.id;
		own.turns = drawing.turns;
		store.add(own);
	}

	/** What the server said no to last, while it's recent; null otherwise. */
	public static @Nullable Component said() {
		return said != null && System.currentTimeMillis() - saidAt < SAID_MS ? said : null;
	}

	/** A drawings message from the server. */
	public static void receive(byte[] data) {
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
			in.readUnsignedByte();
			in.readUTF();
			int kind = in.readUnsignedByte();
			if (kind == SharedDrawings.HELLO) {
				int version = in.readUnsignedShort();
				if (version != SharedDrawings.VERSION) {
					Diorama.LOGGER.info("The server's Diorama shares drawings in another way (version {}, this one {}); not sharing them", version, SharedDrawings.VERSION);
					return;
				}
				available = true;
				canShare = in.readBoolean();
				canEraseAny = in.readBoolean();
				return;
			}
			if (!available) {
				return;
			}
			switch (kind) {
				case SharedDrawings.ADD -> {
					boolean joining = in.readBoolean();
					int count = in.readInt();
					for (int i = 0; i < count; i++) {
						Drawing drawing = drawing(SharedDrawings.read(in, true));
						restoring.remove(drawing.id);
						Drawing known = shared.get(drawing.id);
						if (known != null) {
							// The same object, so undo still finds it.
							known.update(drawing);
						} else {
							shared.put(drawing.id, drawing);
						}
						// The player's own copy goes only when this answers their share, or when, as they
						// join, it's theirs: a share answered after they left. Not one they took back and
						// then put back with undo before the answer came.
						if (pending.remove(drawing.id) || joining && mine(drawing)) {
							moved.add(drawing.id);
						}
					}
					DrawingStore store = DrawingStore.get();
					if (store != null) {
						settle(store);
					}
				}
				case SharedDrawings.REMOVE -> {
					shared.remove(new UUID(in.readLong(), in.readLong()));
				}
				case SharedDrawings.REFUSED -> {
					UUID id = new UUID(in.readLong(), in.readLong());
					int why = in.readUnsignedByte();
					pending.remove(id);
					shared.remove(id);
					Runnable retry = restoring.remove(id);
					if (retry != null) {
						retry.run();
					}
					said = Component.translatable("diorama.draw.shared.refused." + switch (why) {
						case SharedDrawings.NOT_ALLOWED -> "not_allowed";
						case SharedDrawings.YOUR_LIMIT -> "your_limit";
						case SharedDrawings.FULL -> "full";
						case SharedDrawings.NOT_YOURS -> "not_yours";
						case SharedDrawings.BUSY -> "busy";
						default -> "bad";
					}, SharedDrawings.PER_PLAYER);
					saidAt = System.currentTimeMillis();
				}
				default -> {
				}
			}
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.warn("Couldn't read a message about shared drawings", e);
		}
	}

	/** Lets go of the player's own copies of drawings now shared, once their world's drawings are open. */
	static void settle(DrawingStore store) {
		if (!moved.isEmpty()) {
			store.forget(moved);
			moved.clear();
		}
	}

	/** Left the server, or a network moved the player to another of its servers: the server's drawings go. */
	public static void clear() {
		available = false;
		shareNew = false;
		moved.clear();
		canShare = false;
		canEraseAny = false;
		shared.clear();
		pending.clear();
		restoring.clear();
		said = null;
	}

	private static SharedDrawings.Entry entry(Drawing drawing) {
		return new SharedDrawings.Entry(drawing.id, new UUID(0, 0), "", drawing.kind.ordinal(), drawing.dimension, drawing.color, drawing.turns, drawing.text, drawing.points);
	}

	private static Drawing drawing(SharedDrawings.Entry entry) {
		Drawing.Kind[] kinds = Drawing.Kind.values();
		Drawing drawing = new Drawing(kinds[Math.min(entry.kind(), kinds.length - 1)], entry.dimension(), entry.color(), entry.points(), entry.text());
		drawing.id = entry.id();
		drawing.turns = entry.turns();
		drawing.owner = entry.owner();
		drawing.ownerName = entry.ownerName();
		return drawing;
	}
}
