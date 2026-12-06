package dev.diorama.data;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Atomic sibling-temp writes and moves, with {@link AtomicMoveNotSupportedException} fallback
 * and temporary-file cleanup when writing or moving fails.
 */
public final class AtomicFiles {
	private AtomicFiles() {
	}

	@FunctionalInterface
	public interface WriterConsumer {
		void write(Writer out) throws IOException;
	}

	@FunctionalInterface
	public interface StreamConsumer {
		void write(OutputStream out) throws IOException;
	}

	public static Path tempSibling(Path file) {
		return file.resolveSibling(file.getFileName() + ".tmp");
	}

	/** Replaces {@code to} with {@code from}, falling back when the filesystem cannot rename atomically. */
	public static void moveReplacing(Path from, Path to) throws IOException {
		try {
			Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/**
	 * Moves {@code from} to {@code to}, which mustn't exist yet: if it does, this throws
	 * {@link java.nio.file.FileAlreadyExistsException} and leaves both alone. Not
	 * {@code ATOMIC_MOVE}, which replaces an existing file on Windows and Linux alike. On one
	 * filesystem a plain move is still a single rename; on Windows it refuses an existing target
	 * atomically, elsewhere Java checks just before renaming.
	 */
	public static void moveNew(Path from, Path to) throws IOException {
		Files.move(from, to);
	}

	public static void write(Path file, WriterConsumer writer) throws IOException {
		write(file, tempSibling(file), writer);
	}

	public static void write(Path file, Path temp, WriterConsumer writer) throws IOException {
		ensureParent(file);
		boolean created = false;
		try {
			try (Writer out = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
				created = true;
				writer.write(out);
			}
			moveReplacing(temp, file);
		} catch (IOException | RuntimeException e) {
			if (created) {
				deleteTemp(temp, e);
			}
			throw e;
		}
	}

	public static void writeStream(Path file, StreamConsumer writer) throws IOException {
		writeStream(file, tempSibling(file), writer);
	}

	public static void writeStream(Path file, Path temp, StreamConsumer writer) throws IOException {
		ensureParent(file);
		boolean created = false;
		try {
			try (OutputStream out = Files.newOutputStream(temp)) {
				created = true;
				writer.write(out);
			}
			moveReplacing(temp, file);
		} catch (IOException | RuntimeException e) {
			if (created) {
				deleteTemp(temp, e);
			}
			throw e;
		}
	}

	public static void writeString(Path file, CharSequence text) throws IOException {
		write(file, out -> out.append(text));
	}

	public static void writeBytes(Path file, byte[] bytes) throws IOException {
		writeStream(file, out -> out.write(bytes));
	}

	private static void ensureParent(Path file) throws IOException {
		Path parent = file.toAbsolutePath().getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
	}

	private static void deleteTemp(Path temp, Throwable cause) {
		try {
			Files.deleteIfExists(temp);
		} catch (IOException cleanup) {
			cause.addSuppressed(cleanup);
		}
	}
}
