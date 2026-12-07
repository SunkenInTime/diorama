package dev.diorama.bridge;

import java.time.Duration;
import java.util.Objects;
import java.util.regex.Pattern;

import org.bukkit.World;

/** Argument checks shared by the value types, each failing with a message a plugin author can act on. */
final class Check {
	static final int MAX_TTL_SECONDS = 86_400;
	private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9_.-]{1,32}");

	private Check() {
	}

	static String namespace(String name) {
		Objects.requireNonNull(name, "namespace");
		if (!NAMESPACE.matcher(name).matches()) {
			throw new IllegalArgumentException("namespace \"" + name + "\" must be 1 to 32 characters of a-z 0-9 _ . -");
		}
		return name;
	}

	static String id(String id) {
		Objects.requireNonNull(id, "id");
		if (id.isEmpty() || id.length() > 64) {
			throw new IllegalArgumentException("id \"" + id + "\" must be 1 to 64 characters, not " + id.length());
		}
		return id;
	}

	static String dimension(World world) {
		Objects.requireNonNull(world, "world");
		return world.getKey().toString();
	}

	static String dimension(String dimension) {
		Objects.requireNonNull(dimension, "dimension");
		if (dimension.isEmpty() || dimension.length() > 256) {
			throw new IllegalArgumentException("dimension \"" + dimension + "\" must be 1 to 256 characters, such as minecraft:overworld");
		}
		return dimension;
	}

	static String text(String what, String text, int max) {
		Objects.requireNonNull(text, what);
		if (text.length() > max) {
			throw new IllegalArgumentException(what + " \"" + text + "\" is " + text.length() + " characters; at most " + max);
		}
		return text;
	}

	static String key(String what, String key) {
		Objects.requireNonNull(key, what);
		if (key.isEmpty() || key.length() > 256) {
			throw new IllegalArgumentException(what + " \"" + key + "\" must be 1 to 256 characters, such as minecraft:spawner");
		}
		return key;
	}

	static int ttl(long seconds) {
		if (seconds < 0 || seconds > MAX_TTL_SECONDS) {
			throw new IllegalArgumentException("ttl " + seconds + " s must be 0 to " + MAX_TTL_SECONDS + " seconds (0: until replaced)");
		}
		return (int) seconds;
	}

	/** Whole seconds, rounded up so that half a second doesn't become 0, which means forever. */
	static int ttl(Duration ttl) {
		Objects.requireNonNull(ttl, "ttl");
		if (ttl.isNegative()) {
			throw new IllegalArgumentException("ttl " + ttl + " is negative");
		}
		long seconds = ttl.getSeconds() + (ttl.getNano() > 0 ? 1 : 0);
		return ttl(seconds);
	}

	static int count(String what, int count, int max) {
		if (count > max) {
			throw new IllegalArgumentException(count + " " + what + "; at most " + max + " in one message");
		}
		return count;
	}
}
