package dev.diorama.bridge;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

import org.bukkit.World;

/**
 * A coloured rectangle or polygon Diorama paints on the ground on a player's minimap and full map,
 * the way it paints land claims. Immutable; start one with {@link #rectangle} or {@link #polygon},
 * then set its looks on the {@link Builder} and call {@link Builder#build()}.
 */
public final class Overlay {
	/** Most corners a polygon can have. */
	public static final int MAX_CORNERS = 256;
	/** Longest label, in characters. */
	public static final int MAX_LABEL = 64;

	/**
	 * One corner block of a polygon, as in WorldGuard's polygonal regions.
	 *
	 * @param x the block's x
	 * @param z the block's z
	 */
	public record Point(int x, int z) {
	}

	private final String id;
	private final String dimension;
	private final boolean polygon;
	private final List<Point> corners;
	private final int fill;
	private final int outline;
	private final int priority;
	private final int ttlSeconds;
	private final String label;

	private Overlay(Builder builder) {
		this.id = builder.id;
		this.dimension = builder.dimension;
		this.polygon = builder.polygon;
		this.corners = builder.corners;
		this.fill = builder.fill;
		this.outline = builder.outline;
		this.priority = builder.priority;
		this.ttlSeconds = builder.ttlSeconds;
		this.label = builder.label;
	}

	/**
	 * Starts a rectangle between two corner blocks, both inside it.
	 *
	 * @param id the overlay's ID in its namespace, 1 to 64 characters
	 * @param world the world it's painted in
	 * @param x1 one corner's x
	 * @param z1 one corner's z
	 * @param x2 the opposite corner's x
	 * @param z2 the opposite corner's z
	 * @return a builder for the rest of the overlay
	 */
	public static Builder rectangle(String id, World world, int x1, int z1, int x2, int z2) {
		return rectangle(id, Check.dimension(world), x1, z1, x2, z2);
	}

	/**
	 * Starts a rectangle between two corner blocks, both inside it.
	 *
	 * @param id the overlay's ID in its namespace, 1 to 64 characters
	 * @param dimension the dimension it's painted in, such as {@code minecraft:overworld}
	 * @param x1 one corner's x
	 * @param z1 one corner's z
	 * @param x2 the opposite corner's x
	 * @param z2 the opposite corner's z
	 * @return a builder for the rest of the overlay
	 */
	public static Builder rectangle(String id, String dimension, int x1, int z1, int x2, int z2) {
		return new Builder(id, dimension, false, List.of(new Point(x1, z1), new Point(x2, z2)));
	}

	/**
	 * Starts a polygon through corner blocks. A block is inside when it's inside the polygon or on
	 * its edge, as WorldGuard counts it.
	 *
	 * @param id the overlay's ID in its namespace, 1 to 64 characters
	 * @param world the world it's painted in
	 * @param corners 3 to 256 corner blocks, in order around the polygon
	 * @return a builder for the rest of the overlay
	 */
	public static Builder polygon(String id, World world, List<Point> corners) {
		return polygon(id, Check.dimension(world), corners);
	}

	/**
	 * Starts a polygon through corner blocks. A block is inside when it's inside the polygon or on
	 * its edge, as WorldGuard counts it.
	 *
	 * @param id the overlay's ID in its namespace, 1 to 64 characters
	 * @param dimension the dimension it's painted in, such as {@code minecraft:overworld}
	 * @param corners 3 to 256 corner blocks, in order around the polygon
	 * @return a builder for the rest of the overlay
	 */
	public static Builder polygon(String id, String dimension, List<Point> corners) {
		Objects.requireNonNull(corners, "corners");
		if (corners.size() < 3 || corners.size() > MAX_CORNERS) {
			throw new IllegalArgumentException("polygon \"" + id + "\" has " + corners.size() + " corners; it needs 3 to " + MAX_CORNERS);
		}
		return new Builder(id, dimension, true, List.copyOf(corners));
	}

	/** {@return the overlay's ID in its namespace} */
	public String id() {
		return id;
	}

	/** {@return the dimension it's painted in, such as {@code minecraft:overworld}} */
	public String dimension() {
		return dimension;
	}

	/** {@return true for a polygon, false for a rectangle} */
	public boolean isPolygon() {
		return polygon;
	}

	/** {@return a polygon's corners in order, or a rectangle's two opposite corners} */
	public List<Point> corners() {
		return corners;
	}

	/** {@return the fill colour, ARGB; alpha 0 for no fill} */
	public int fill() {
		return fill;
	}

	/** {@return the outline colour, ARGB; alpha 0 for no outline} */
	public int outline() {
		return outline;
	}

	/** {@return its priority: where overlays cover the same block, the highest shows} */
	public int priority() {
		return priority;
	}

	/** {@return seconds it shows for after the client gets it, or 0 until it's replaced} */
	public int ttlSeconds() {
		return ttlSeconds;
	}

	/** {@return the label in the full map's tooltip, or an empty string for none} */
	public String label() {
		return label;
	}

	/** Sets an overlay's looks. Every setting is optional. */
	public static final class Builder {
		private final String id;
		private final String dimension;
		private final boolean polygon;
		private final List<Point> corners;
		private int fill;
		private int outline;
		private int priority;
		private int ttlSeconds;
		private String label = "";

		private Builder(String id, String dimension, boolean polygon, List<Point> corners) {
			this.id = Check.id(id);
			this.dimension = Check.dimension(dimension);
			this.polygon = polygon;
			this.corners = corners;
		}

		/**
		 * Sets the fill colour. Without one it isn't filled.
		 *
		 * @param argb the colour as 0xAARRGGBB, such as 0x3300FF00 for 20% green
		 * @return this builder
		 */
		public Builder fill(int argb) {
			this.fill = argb;
			return this;
		}

		/**
		 * Sets the outline colour. Without one it has no outline.
		 *
		 * @param argb the colour as 0xAARRGGBB
		 * @return this builder
		 */
		public Builder outline(int argb) {
			this.outline = argb;
			return this;
		}

		/**
		 * Sets the label the full map's tooltip shows over it.
		 *
		 * @param label up to 64 characters; empty for none
		 * @return this builder
		 */
		public Builder label(String label) {
			this.label = Check.text("label", label, MAX_LABEL);
			return this;
		}

		/**
		 * Sets its priority. Where overlays cover the same block, the highest shows; 0 if not set.
		 *
		 * @param priority any number
		 * @return this builder
		 */
		public Builder priority(int priority) {
			this.priority = priority;
			return this;
		}

		/**
		 * Makes it disappear by itself, this long after the client gets it.
		 *
		 * @param ttl up to a day, rounded up to whole seconds; zero for until it's replaced
		 * @return this builder
		 */
		public Builder ttl(Duration ttl) {
			this.ttlSeconds = Check.ttl(ttl);
			return this;
		}

		/**
		 * Makes it disappear by itself, this many seconds after the client gets it.
		 *
		 * @param seconds 0 to 86,400; 0 for until it's replaced
		 * @return this builder
		 */
		public Builder ttl(int seconds) {
			this.ttlSeconds = Check.ttl(seconds);
			return this;
		}

		/** {@return the overlay} */
		public Overlay build() {
			return new Overlay(this);
		}
	}
}
