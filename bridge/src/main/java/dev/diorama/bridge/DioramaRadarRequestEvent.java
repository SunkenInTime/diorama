package dev.diorama.bridge;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired when a player asks to see other players on their radar (Diorama's
 * {@code /diorama radar request}). The bridge does nothing else with it: check a permission, then
 * send them a new {@link RadarRule}, or don't. At most one every 2 seconds per player. Fired on the
 * thread the server hands the bridge plugin messages on, and asynchronous when that isn't the main
 * thread.
 */
public final class DioramaRadarRequestEvent extends Event {
	private static final HandlerList HANDLERS = new HandlerList();

	private final Player player;
	private final String target;

	DioramaRadarRequestEvent(Player player, String target, boolean async) {
		super(async);
		this.player = player;
		this.target = target;
	}

	/** {@return the name of the player they ask to see, or an empty string for everyone} */
	public String getTarget() {
		return target;
	}

	/** {@return whether they ask to see every player} */
	public boolean isEveryone() {
		return target.isEmpty();
	}

	/** {@return the player} */
	public Player getPlayer() {
		return player;
	}

	@Override
	public HandlerList getHandlers() {
		return HANDLERS;
	}

	/** {@return the handlers, as Bukkit requires of every event} */
	public static HandlerList getHandlerList() {
		return HANDLERS;
	}
}
