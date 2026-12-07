package dev.diorama.bridge;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired once a player's Diorama answers the bridge's hello, after they join. State set from a
 * listener is sent with the rest of theirs. Fired on the thread the server hands the bridge plugin
 * messages on, and asynchronous when that isn't the main thread.
 */
public final class DioramaClientReadyEvent extends Event {
	private static final HandlerList HANDLERS = new HandlerList();

	private final Player player;
	private final DioramaClient client;

	DioramaClientReadyEvent(Player player, DioramaClient client, boolean async) {
		super(async);
		this.player = player;
		this.client = client;
	}

	/** {@return the player's Diorama} */
	public DioramaClient getClient() {
		return client;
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
