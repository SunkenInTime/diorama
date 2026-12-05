package dev.diorama.share;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Properties;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Shared reader and updater for {@code config/diorama-server.properties}. Each server feature
 * declares its own {@link Entry} defaults; existing owner-set keys are preserved and missing keys
 * are appended atomically without clobbering the file on crash or full disk.
 */
public final class ServerProperties {
	public static final String FILE = "diorama-server.properties";

	/** One setting in {@code diorama-server.properties}: its key, comment block, and default value. */
	public record Entry(String key, String comment, String defaultValue) {
	}

	private ServerProperties() {
	}

	public static Path path(Path configFolder) {
		return configFolder.resolve(FILE);
	}

	/**
	 * Reads {@code config/diorama-server.properties}, optionally appending any missing {@code entries}.
	 * Returns {@code null} if an existing file cannot be read or parsed, so callers can apply their
	 * own fail-safe defaults without overwriting it.
	 */
	public static @Nullable Properties load(
		Path configFolder,
		List<Entry> entries,
		boolean addMissing,
		Consumer<Exception> onReadError,
		Consumer<IOException> onWriteError
	) {
		return load(configFolder, null, entries, addMissing, onReadError, onWriteError);
	}

	/** Same as {@link #load(Path, List, boolean, Consumer, Consumer)}, with an optional header written when creating a new file. */
	public static @Nullable Properties load(
		Path configFolder,
		@Nullable String header,
		List<Entry> entries,
		boolean addMissing,
		Consumer<Exception> onReadError,
		Consumer<IOException> onWriteError
	) {
		Path file = path(configFolder);
		boolean exists = Files.exists(file);
		if (!exists && !addMissing) {
			return new Properties();
		}
		Properties properties = new Properties();
		if (exists) {
			try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				properties.load(reader);
			} catch (IOException | IllegalArgumentException e) {
				onReadError.accept(e);
				return null;
			}
		}
		if (addMissing) {
			StringBuilder missing = new StringBuilder();
			for (Entry entry : entries) {
				if (!properties.containsKey(entry.key())) {
					if (!exists && header != null && missing.isEmpty()) {
						missing.append(header);
					}
					missing.append('\n').append(entry.comment()).append(entry.key()).append('=').append(entry.defaultValue()).append('\n');
				}
			}
			if (!missing.isEmpty()) {
				try {
					Files.createDirectories(configFolder);
					String existing = exists ? Files.readString(file, StandardCharsets.UTF_8) : "";
					String separator = !existing.isEmpty() && !existing.endsWith("\n") ? "\n" : "";
					writeAtomically(file, existing + separator + missing);
				} catch (IOException e) {
					onWriteError.accept(e);
				}
			}
		}
		return properties;
	}

	private static void writeAtomically(Path file, String text) throws IOException {
		Path temp = Files.createTempFile(file.getParent(), FILE + ".", ".tmp");
		try {
			Files.writeString(temp, text, StandardCharsets.UTF_8);
			try {
				Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException | RuntimeException e) {
			try {
				Files.deleteIfExists(temp);
			} catch (IOException suppressed) {
				e.addSuppressed(suppressed);
			}
			throw e;
		}
	}
}
