package dev.diorama.bridge;

import java.util.Collection;

/**
 * What a namespace shows one player, or everyone. Each call replaces everything this view showed of
 * that kind; the bridge sends the change within a tenth of a second, to every player whose Diorama is
 * ready, and again whenever a player's Diorama says it's ready. Callable from any thread. Not for
 * implementing.
 *
 * <p>Arguments are checked as you call: a message Bukkit couldn't send (over 32,766 bytes) throws
 * {@link IllegalArgumentException} here rather than being dropped later.
 *
 * <p>Setting the same thing again sends it again, so overlays and markers with a TTL start their
 * time over. A player's view does nothing once that player has left, so a result your plugin
 * works out after they quit isn't kept for their next visit.
 */
public interface NamespaceView {
	/**
	 * Replaces the overlays.
	 *
	 * @param overlays up to 256; empty to show none
	 * @throws IllegalArgumentException when there are too many, or the message would be too big
	 * @throws IllegalStateException when the namespace's plugin has been disabled
	 */
	void overlays(Collection<Overlay> overlays);

	/**
	 * Replaces the markers.
	 *
	 * @param markers up to 256; empty to show none
	 * @throws IllegalArgumentException when there are too many, or the message would be too big
	 * @throws IllegalStateException when the namespace's plugin has been disabled
	 */
	void markers(Collection<Marker> markers);

	/**
	 * Replaces the filters.
	 *
	 * @param filters what to hide; {@link Filters#none()} to hide nothing
	 * @throws IllegalArgumentException when the message would be too big
	 * @throws IllegalStateException when the namespace's plugin has been disabled
	 */
	void filters(Filters filters);

	/**
	 * Replaces the radar rule.
	 *
	 * @param rule which players the radar shows; {@link RadarRule#showAll()} for no rule
	 * @throws IllegalStateException when the namespace's plugin has been disabled
	 */
	void radar(RadarRule rule);

	/**
	 * Takes away every kind this view set. For {@link Namespace#everyone()}, the namespace then shows
	 * nothing except players' own state. For one player, they see the namespace's
	 * {@code everyone()} state again: to show them nothing instead, set empty lists, {@link Filters#none()}
	 * and {@link RadarRule#showAll()}.
	 *
	 * @throws IllegalStateException when the namespace's plugin has been disabled
	 */
	void clear();
}
