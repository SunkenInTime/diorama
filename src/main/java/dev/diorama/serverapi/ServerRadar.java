package dev.diorama.serverapi;

import dev.diorama.Diorama;
import dev.diorama.share.ShareProtocol;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Which other players a server plugin lets the radar show this player
 * ({@link ShareProtocol#RADAR}): all, none, or only those it lists, per namespace. The strictest
 * rule wins: one namespace hiding every player hides them, and otherwise a player shows only if
 * every namespace with a list has them. It narrows what the server's other rules and the
 * player's settings allow, never widens it ({@link dev.diorama.ServerRules#radarAllowed}).
 * Client thread only.
 */
public final class ServerRadar {
	static final int NO_RULE = 0;
	static final int HIDE_ALL = 1;
	static final int ONLY_LISTED = 2;
	static final int MOST_LISTED = 1024;
	/** The least time between two of the player's requests to see players, in milliseconds. */
	static final long REQUEST_EVERY_MS = 2000;

	/** Each namespace's rule: null for hiding everyone, else the players it lets show. */
	private static final Map<String, Set<UUID>> RULES = new TreeMap<>();
	private static boolean hideAll;
	private static List<Set<UUID>> lists = List.of();
	private static int version;
	private static long lastRequest;

	private ServerRadar() {
	}

	static void receive(DataInputStream in) throws IOException {
		String namespace = ServerApi.namespace(in);
		int mode = in.readUnsignedByte();
		int count = in.readUnsignedShort();
		if (count > MOST_LISTED) {
			throw new IOException("a radar list of " + count + " players");
		}
		Set<UUID> listed = new HashSet<>();
		for (int i = 0; i < count; i++) {
			listed.add(new UUID(in.readLong(), in.readLong()));
		}
		if (mode == NO_RULE) {
			RULES.remove(namespace);
		} else if (!RULES.containsKey(namespace) && RULES.size() >= ServerApi.MOST_NAMESPACES) {
			Diorama.LOGGER.warn("The server's plugin sent radar rules for more than {} namespaces; {} is ignored", ServerApi.MOST_NAMESPACES, namespace);
			return;
		} else if (mode == HIDE_ALL) {
			RULES.put(namespace, null);
		} else if (mode == ONLY_LISTED) {
			RULES.put(namespace, Set.copyOf(listed));
		} else {
			// A mode from a later protocol: the strictest reading of a rule this one can't read.
			RULES.put(namespace, null);
		}
		combine();
	}

	private static void combine() {
		boolean hide = false;
		List<Set<UUID>> all = new ArrayList<>();
		for (Set<UUID> rule : RULES.values()) {
			if (rule == null) {
				hide = true;
			} else {
				all.add(rule);
			}
		}
		hideAll = hide;
		lists = List.copyOf(all);
		version++;
	}

	/** Bumped whenever the server's radar rules change. */
	public static int version() {
		return version;
	}

	/** Whether the server's plugin keeps this player off the radar. */
	public static boolean hides(UUID player) {
		if (hideAll) {
			return true;
		}
		for (Set<UUID> list : lists) {
			if (!list.contains(player)) {
				return true;
			}
		}
		return false;
	}

	/** Whether any rule is in force, for the settings screen and tests. */
	public static boolean any() {
		return !RULES.isEmpty();
	}

	/**
	 * Asks the server's plugin to let the player see {@code player} on the radar, everyone when
	 * empty: {@link ShareProtocol#RADAR_REQUEST}. False, sending nothing, when the server didn't say
	 * it takes these, or the player asked less than {@link #REQUEST_EVERY_MS} ago.
	 */
	public static boolean request(String player) {
		if (!ServerApi.serverTakes("radar_request")) {
			return false;
		}
		long now = System.currentTimeMillis();
		if (now - lastRequest < REQUEST_EVERY_MS) {
			return false;
		}
		lastRequest = now;
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(bytes)) {
			out.writeByte(ShareProtocol.RADAR_REQUEST);
			out.writeUTF("");
			out.writeUTF(player.length() > 16 ? player.substring(0, 16) : player);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		ShareProtocol.sendToServer(bytes.toByteArray());
		return true;
	}

	static void clear() {
		RULES.clear();
		combine();
		lastRequest = 0;
	}
}
