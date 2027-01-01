package dev.diorama.render;

import org.jspecify.annotations.Nullable;

/**
 * Shows the ground the player is on while land floating far above is drawn over them
 * ({@link UnderMap}), for one map on screen. The map is drawn at an angle, so an island high up
 * lands on ground far north of it, and a player there would see the island and nothing of where
 * they are. Xaero's switches to the player's own level when something is over their head; this is
 * the same for a map where "over" is where the land is drawn. The ground opens from the arrow
 * outwards until all of that land is gone, and closes again once it's no longer over them or
 * they've climbed up to it. Render thread.
 */
public final class GroundOpening {
	/**
	 * How long the ground takes to open around the player, and to close again. Not final: the game
	 * test stretches it to its own pace, to take frames of it.
	 */
	private static long openMs = 300;

	/** How far the ground is open, 0 for not at all to 1 for everywhere. */
	private float open;
	private long at = -1;
	/** How far from the player the floating land over them was last drawn. */
	private double reach;
	// The opening as last set on the map's viewport: its middle, how far it reaches, and the land it takes off.
	private double u;
	private double v;
	private double radius;
	private int fromY;

	/**
	 * Sets the viewport's opening for this frame: around map point {@code (u, v)}, where a player
	 * whose feet are at {@code feet} is drawn, for land within {@code most} of it. With no
	 * {@code under} (the setting off, a cave view, another dimension) the ground is closed at once.
	 */
	public void update(MapViewport viewport, @Nullable UnderMap under, double u, double v, double feet, double most) {
		long now = System.currentTimeMillis();
		float step = this.at < 0 ? 0 : (now - this.at) / (float) openMs;
		this.at = now;
		this.u = u;
		this.v = v;
		this.radius = 0;
		if (under == null) {
			this.open = 0;
			viewport.opening(0, 0, 0, 0);
			return;
		}
		this.fromY = (int) Math.floor(feet) + UnderMap.ABOVE;
		under.wantAround(u, v, most);
		boolean covered = under.landOver(u, v) >= this.fromY;
		this.open = covered ? Math.min(1, this.open + step) : Math.max(0, this.open - step);
		if (this.open <= 0) {
			viewport.opening(0, 0, 0, 0);
			return;
		}
		if (this.open >= 1) {
			this.radius = Double.POSITIVE_INFINITY;
		} else {
			// Only while it opens or closes: how far that land reaches is looked up all round.
			double reach = under.reach(u, v, most, this.fromY);
			if (reach > 0) {
				this.reach = reach + 1;
			}
			// Quick at first, then settling, either way.
			this.radius = (1 - (1 - this.open) * (1 - this.open)) * this.reach;
		}
		viewport.opening(u, v, this.radius, this.fromY);
	}

	/**
	 * Whether the map last drawn shows the ground behind floating land at map point {@code (u, v)},
	 * and not the land: what's under the mouse there is the ground.
	 */
	public boolean shows(@Nullable UnderMap under, double u, double v) {
		if (under == null || this.radius <= 0 || Math.abs(u - this.u) > MapViewport.OPENING_REACH || Math.abs(v - this.v) > MapViewport.OPENING_REACH) {
			return false;
		}
		// By the block's middle, as the opening is drawn along whole blocks.
		return (Double.isInfinite(this.radius) || Math.hypot(Math.floor(u) + 0.5 - this.u, Math.floor(v) + 0.5 - this.v) < this.radius) && under.landOver(u, v) >= this.fromY;
	}
}
