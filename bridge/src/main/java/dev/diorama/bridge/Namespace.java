package dev.diorama.bridge;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * A plugin's own set of overlays, markers, filters and radar rule, for each player and for
 * everyone. Claim one with {@link DioramaBridge#namespace}. Not for implementing.
 */
public interface Namespace {
	/** {@return the namespace's name} */
	String name();

	/** {@return the plugin that owns it} */
	Plugin owner();

	/**
	 * What one player sees from this namespace. Of each kind, a player's own state replaces the
	 * namespace's {@link #everyone()} state for them. It's forgotten when they leave.
	 *
	 * @param player an online player
	 * @return the player's view
	 */
	NamespaceView player(Player player);

	/**
	 * What every player sees from this namespace, unless they have their own state of that kind.
	 * Players who join later get it too.
	 *
	 * @return the view for everyone
	 */
	NamespaceView everyone();
}
