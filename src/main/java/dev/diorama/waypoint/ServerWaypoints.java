package dev.diorama.waypoint;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The waypoints the server's operators placed for everyone ({@code /diorama-server waypoint add}),
 * as the server's Diorama sent them, shown in a Server folder of their own, as Xaero's Minimap
 * lists a server's waypoints. The server owns them: they aren't saved here, and can't be edited or
 * deleted; the player can hide each one, or the whole folder, which folders.json keeps. Client
 * thread only.
 */
public final class ServerWaypoints {
	/** Gold, one of the {@link Waypoint#PALETTE} colours, and no other automatic pin's. */
	static final int COLOUR = 0xFFFFC53D;
	/** The longest list a message is read as: the server keeps 500 at most. */
	private static final int MOST = 1000;

	private static List<Waypoint> known = List.of();
	/** Counts changes to what's known, so a screen showing them can tell when to show them again. */
	private static int changes;

	private ServerWaypoints() {
	}

	/**
	 * The whole list, as {@link dev.diorama.share.ShareProtocol#WAYPOINTS} carries it after its
	 * kind and the empty string. Each comes as a new object, as a waystone does, so a menu still
	 * open on one acts at the place it shows; the list finds a selected one again by its ID.
	 */
	public static void receive(DataInputStream in) throws IOException {
		int count = in.readUnsignedShort();
		if (count > MOST) {
			throw new IOException("a list of " + count + " waypoints");
		}
		Map<UUID, Long> created = new HashMap<>();
		for (Waypoint waypoint : known) {
			created.put(waypoint.id, waypoint.created);
		}
		List<Waypoint> now = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			String name = in.readUTF();
			String dimension = in.readUTF();
			int x = in.readInt();
			int y = in.readInt();
			int z = in.readInt();
			UUID id = id(name);
			if (now.stream().anyMatch(w -> w.id.equals(id))) {
				continue;
			}
			Waypoint waypoint = new Waypoint();
			waypoint.id = id;
			// First heard of then, as far as this game knows: the list's Date order keeps it in place.
			waypoint.created = created.getOrDefault(id, waypoint.created);
			waypoint.kind = Waypoint.Kind.SERVER;
			waypoint.name = name;
			waypoint.initials = Waypoint.initialsFor(name);
			waypoint.x = x;
			waypoint.y = y;
			waypoint.z = z;
			waypoint.dimension = dimension;
			waypoint.color = COLOUR;
			now.add(waypoint);
		}
		known = List.copyOf(now);
		changes++;
	}

	/**
	 * A server waypoint's ID, from its name, which is its own on the server whatever its case: the
	 * same each time the server sends it, so the player's Hide stays on it, moved or not.
	 */
	public static UUID id(String name) {
		return UUID.nameUUIDFromBytes(("diorama-server-waypoint:" + dev.diorama.share.OperatorWaypoints.key(name)).getBytes(StandardCharsets.UTF_8));
	}

	static List<Waypoint> in(String dimension) {
		List<Waypoint> out = new ArrayList<>();
		for (Waypoint waypoint : known) {
			if (waypoint.dimension.equals(dimension)) {
				out.add(waypoint);
			}
		}
		return out;
	}

	static List<Waypoint> all() {
		return known;
	}

	/** Whether the server still has a waypoint with this ID. */
	public static boolean has(UUID id) {
		for (Waypoint waypoint : known) {
			if (waypoint.id.equals(id)) {
				return true;
			}
		}
		return false;
	}

	static int changes() {
		return changes;
	}

	/** Left the server, or a network moved the player to another of its servers. */
	public static void clear() {
		if (!known.isEmpty()) {
			known = List.of();
			changes++;
		}
	}
}
