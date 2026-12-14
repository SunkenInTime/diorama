package dev.diorama.api;

import org.jetbrains.annotations.ApiStatus;

/**
 * An addon's {@link ColumnTint} for some blocks, from {@link DioramaApi#columnTint}. Closing it
 * gives those blocks back the colour Diorama works out for them itself; the map is redrawn either
 * way. Experimental.
 */
@ApiStatus.Experimental
public interface TintHandle extends Handle {
	/** The most tint handles open at once, across all addons. */
	int MAX_OPEN = 64;

	/**
	 * Tells Diorama the tint's colours changed, such as when a season turns: it forgets the
	 * colours it asked for, and the map is redrawn as it comes into view. Redrawing costs about as
	 * much as changing the map's style, so call it when the colours change enough to see, not
	 * every tick. Does nothing once the handle is closed.
	 *
	 * @throws IllegalStateException if called off the client thread
	 */
	void refresh();
}
