package dev.diorama.bridge;

import java.time.Duration;

import org.bukkit.World;

/**
 * A server marker on a player's minimap and full map, which they can't edit or delete. Immutable;
 * start one with {@link #at}, then set its looks on the {@link Builder} and call
 * {@link Builder#build()}.
 */
public final class Marker {
	/** Longest text, in characters. */
	public static final int MAX_TEXT = 32;

	private final String id;
	private final String dimension;
	private final int x;
	private final int y;
	private final int z;
	private final int color;
	private final String icon;
	private final String text;
	private final int ttlSeconds;

	private Marker(Builder builder) {
		this.id = builder.id;
		this.dimension = builder.dimension;
		this.x = builder.x;
		this.y = builder.y;
		this.z = builder.z;
		this.color = builder.color;
		this.icon = builder.icon;
		this.text = builder.text;
		this.ttlSeconds = builder.ttlSeconds;
	}

	/**
	 * Starts a marker on a block.
	 *
	 * @param id the marker's ID in its namespace, 1 to 64 characters
	 * @param world the world it's in
	 * @param x the x of the block it stands on
	 * @param y the y of the block it stands on
	 * @param z the z of the block it stands on
	 * @return a builder for the rest of the marker
	 */
	public static Builder at(String id, World world, int x, int y, int z) {
		return at(id, Check.dimension(world), x, y, z);
	}

	/**
	 * Starts a marker on a block.
	 *
	 * @param id the marker's ID in its namespace, 1 to 64 characters
	 * @param dimension the dimension it's in, such as {@code minecraft:overworld}
	 * @param x the x of the block it stands on
	 * @param y the y of the block it stands on
	 * @param z the z of the block it stands on
	 * @return a builder for the rest of the marker
	 */
	public static Builder at(String id, String dimension, int x, int y, int z) {
		return new Builder(id, dimension, x, y, z);
	}

	/** {@return the marker's ID in its namespace} */
	public String id() {
		return id;
	}

	/** {@return the dimension it's in, such as {@code minecraft:overworld}} */
	public String dimension() {
		return dimension;
	}

	/** {@return the x of the block it stands on} */
	public int x() {
		return x;
	}

	/** {@return the y of the block it stands on} */
	public int y() {
		return y;
	}

	/** {@return the z of the block it stands on} */
	public int z() {
		return z;
	}

	/** {@return its colour, 0xRRGGBB} */
	public int color() {
		return color;
	}

	/** {@return its waypoint icon, such as {@code diorama:danger}, or an empty string for a dot} */
	public String icon() {
		return icon;
	}

	/** {@return the text the full map shows by it, or an empty string for none} */
	public String text() {
		return text;
	}

	/** {@return seconds it shows for after the client gets it, or 0 until it's replaced} */
	public int ttlSeconds() {
		return ttlSeconds;
	}

	/** Sets a marker's looks. Every setting is optional. */
	public static final class Builder {
		private final String id;
		private final String dimension;
		private final int x;
		private final int y;
		private final int z;
		private int color = 0xFFFFFF;
		private String icon = "";
		private String text = "";
		private int ttlSeconds;

		private Builder(String id, String dimension, int x, int y, int z) {
			this.id = Check.id(id);
			this.dimension = Check.dimension(dimension);
			this.x = x;
			this.y = y;
			this.z = z;
		}

		/**
		 * Sets its icon. Without one it's a dot.
		 *
		 * @param icon a waypoint icon, such as {@code diorama:danger}, from any resource pack's
		 *     {@code assets/<namespace>/textures/waypoint_icons/<path>.png}; empty for a dot
		 * @return this builder
		 */
		public Builder icon(String icon) {
			this.icon = Check.text("icon", icon, 256);
			return this;
		}

		/**
		 * Sets the colour of its dot, or of a placeholder when the client lacks its icon. White if
		 * not set.
		 *
		 * @param rgb the colour as 0xRRGGBB; anything above the low 24 bits is ignored
		 * @return this builder
		 */
		public Builder color(int rgb) {
			this.color = rgb & 0xFFFFFF;
			return this;
		}

		/**
		 * Sets the text the full map shows by it.
		 *
		 * @param text up to 32 characters; empty for none
		 * @return this builder
		 */
		public Builder text(String text) {
			this.text = Check.text("marker text", text, MAX_TEXT);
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

		/** {@return the marker} */
		public Marker build() {
			return new Marker(this);
		}
	}
}
