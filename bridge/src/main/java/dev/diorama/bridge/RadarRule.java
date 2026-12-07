package dev.diorama.bridge;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Which other players a player's radar shows. The strictest rule across namespaces wins: any
 * namespace hiding every player hides them, and otherwise a player shows only if every namespace
 * with a list has them. Immutable.
 */
public final class RadarRule {
	/** Most players {@link #onlyPlayers} takes. */
	public static final int MAX_PLAYERS = 1024;

	/** What a rule does. */
	public enum Mode {
		/** No rule from this namespace: the radar shows whom it would anyway. */
		SHOW_ALL,
		/** The radar shows no players. */
		HIDE_ALL,
		/** The radar shows only the listed players. */
		ONLY
	}

	private static final RadarRule SHOW_ALL = new RadarRule(Mode.SHOW_ALL, List.of());
	private static final RadarRule HIDE_ALL = new RadarRule(Mode.HIDE_ALL, List.of());

	private final Mode mode;
	private final List<UUID> players;

	private RadarRule(Mode mode, List<UUID> players) {
		this.mode = mode;
		this.players = players;
	}

	/** {@return no rule from this namespace, so the radar shows whom it would anyway} */
	public static RadarRule showAll() {
		return SHOW_ALL;
	}

	/** {@return a rule that hides every player} */
	public static RadarRule hideAllPlayers() {
		return HIDE_ALL;
	}

	/**
	 * A rule that shows only these players.
	 *
	 * @param players up to 1,024 player UUIDs; an empty list hides every player
	 * @return the rule
	 */
	public static RadarRule onlyPlayers(Collection<UUID> players) {
		Objects.requireNonNull(players, "players");
		LinkedHashSet<UUID> unique = new LinkedHashSet<>();
		for (UUID player : players) {
			unique.add(Objects.requireNonNull(player, "player"));
		}
		Check.count("radar players", unique.size(), MAX_PLAYERS);
		return new RadarRule(Mode.ONLY, List.copyOf(unique));
	}

	/** {@return what the rule does} */
	public Mode mode() {
		return mode;
	}

	/** {@return the players an {@link Mode#ONLY} rule shows; empty for the other modes} */
	public List<UUID> players() {
		return players;
	}
}
