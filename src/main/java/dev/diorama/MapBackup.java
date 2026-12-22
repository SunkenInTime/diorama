package dev.diorama;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import dev.diorama.data.AtomicFiles;
import dev.diorama.drawing.Drawing;
import dev.diorama.drawing.DrawingStore;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointStore;
import dev.diorama.waypoint.Waypoints;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

/**
 * Backups of maps (#157): one {@code .zip} in {@code .minecraft/diorama-backups/} holding a map for
 * each dimension the player picked, with the waypoints and drawings made on them, to keep, to take
 * to another install or Minecraft version, or to send to a friend.
 *
 * <p>Inside: {@code backup.json} (see {@link Manifest}); {@code waypoints.txt}, the waypoints as a
 * person reads them, under a heading per dimension with the map's name; each map's folder as it is
 * on disk (tiles, fog of war and the rest) under {@code maps/<n>/}; then {@code waypoints.json} and
 * {@code drawings.json}. A backup holds at most one map per dimension, so a waypoint or drawing
 * belongs to the map of its dimension. Tile files are already compressed, so the zip stores them
 * without compressing again. Diorama's map files are the same on every Minecraft version and loader,
 * so a backup made on one opens on any other.
 *
 * <p>Importing never writes into a folder a map is reading: the backup is unpacked into a folder
 * of its own first, then moved into place on the client thread. A backup comes from anywhere, so
 * no file in it lands outside that folder, and it can't unpack to much more than its own size.
 */
public final class MapBackup {
	public static final int FORMAT = 1;
	private static final String MANIFEST = "backup.json";
	private static final String WAYPOINTS = "waypoints.json";
	private static final String READABLE = "waypoints.txt";
	private static final String DRAWINGS = "drawings.json";
	private static final String MAPS = "maps/";
	/**
	 * Beside a world's maps, a backup being unpacked, or a map it replaced on its way out; one a
	 * game that quit left is thrown away at the next import.
	 */
	private static final String UNPACKING = "importing-";
	/** More maps than any world has dimensions: what a backup listing more says is broken. */
	private static final int MAX_MAPS = 256;
	/**
	 * What a backup may unpack to, past its own size times this: tiles are stored as they are, so
	 * a real backup unpacks to about its size, even zipped again by hand.
	 */
	private static final int MAX_GROWTH = 4;
	private static final long GROWTH_ALLOWANCE = 64L << 20;
	/** The most {@code backup.json} may unpack to, read for every backup the Import screen lists. */
	private static final long MAX_MANIFEST = 1L << 20;
	/** One import at a time, from any screen: each throws away what an earlier one left unpacked. */
	private static final java.util.concurrent.atomic.AtomicBoolean IMPORTING = new java.util.concurrent.atomic.AtomicBoolean();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final DateTimeFormatter NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss");
	private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

	private MapBackup() {
	}

	/** What a backup says about itself, read without unpacking it. */
	public static final class Manifest {
		public int format = FORMAT;
		/** When it was made, in milliseconds. */
		public long made;
		/** The world's name as the player knows it: the save's, or the server's in the server list. */
		public String world = "";
		public List<MapEntry> maps = new ArrayList<>();
		public int waypoints;
		public int drawings;
	}

	public static final class MapEntry {
		public String dimension = "";
		public String name = "";
		/** When the map was made, if known. */
		public long created;
		public int tiles;
		public long bytes;
	}

	/** A dimension's map to put in a backup. */
	public record Choice(String dimension, String map) {
	}

	/** A backup in the folder, with what it says about itself, or why it can't be used. */
	public record Found(Path file, long size, @Nullable Manifest manifest, @Nullable String problem) {
	}

	/** {@code .minecraft/diorama-backups}. */
	public static Path folder() {
		return Minecraft.getInstance().gameDirectory.toPath().resolve("diorama-backups");
	}

	/** The name the world goes by in the save list or the server list, for the backup's file name. */
	public static String worldName() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.getSingleplayerServer() != null) {
			return mc.getSingleplayerServer().getWorldData().getLevelName();
		}
		return mc.getCurrentServer() != null ? mc.getCurrentServer().name : "World";
	}

	/** What a backup takes from the client thread, where the stores live, for writing off it. */
	public record Snapshot(String world, List<MapEntry> entries, List<Path> folders, List<Waypoint> waypoints, List<Drawing> drawings, String readable) {
	}

	/**
	 * Gathers what goes in a backup. Client thread. Waypoints are kept only from the folders asked
	 * for, by {@link WaypointStore#folderKey}; drawings only if asked for. A map that's open is saved
	 * and closed first, as on a dimension change, so its files on disk hold everything mapped until
	 * now; it opens again on the next tick.
	 */
	public static Snapshot gather(Maps maps, List<Choice> chosen, Set<String> folderKeys, boolean drawings) {
		WaypointStore waypointStore = WaypointStore.get();
		DrawingStore drawingStore = DrawingStore.get();
		List<MapEntry> entries = new ArrayList<>();
		List<Path> folders = new ArrayList<>();
		List<Waypoint> waypoints = new ArrayList<>();
		List<Drawing> shapes = new ArrayList<>();
		StringBuilder readable = new StringBuilder();
		String world = worldName();
		readable.append("# ").append(world).append(", ").append(LocalDateTime.now().format(WHEN)).append('\n');
		for (Choice choice : chosen) {
			if (choice.map().equals(maps.active(choice.dimension()))) {
				MapSession.mapChanged(choice.dimension());
			}
			MapEntry entry = new MapEntry();
			entry.dimension = choice.dimension();
			entry.name = maps.name(choice.dimension(), choice.map());
			entry.created = maps.list(choice.dimension()).stream().filter(i -> i.id().equals(choice.map())).mapToLong(Maps.Info::created).findFirst().orElse(0);
			entries.add(entry);
			folders.add(maps.tileFolder(choice.dimension(), choice.map()));
			List<Waypoint> kept = new ArrayList<>();
			if (waypointStore != null) {
				for (Waypoint waypoint : waypointStore.onMap(choice.dimension(), choice.map())) {
					if (folderKeys.contains(waypointStore.folderKey(waypoint))) {
						kept.add(copy(waypoint, Waypoint.class));
					}
				}
			}
			waypoints.addAll(kept);
			if (drawings && drawingStore != null) {
				for (Drawing drawing : drawingStore.onMap(choice.dimension(), choice.map())) {
					shapes.add(copy(drawing, Drawing.class));
				}
			}
			readable.append('\n').append(Waypoints.dimensionName(choice.dimension()).getString().toUpperCase(Locale.ROOT))
				.append(" - ").append(entry.name).append('\n');
			for (Waypoint waypoint : kept) {
				if (!waypoint.deleted) {
					readable.append(waypoint.name).append(": ").append(waypoint.x).append(' ').append(waypoint.y).append(' ').append(waypoint.z);
					if (!waypoint.folder.isBlank()) {
						readable.append("  (").append(waypoint.folder.trim()).append(')');
					}
					readable.append('\n');
				}
			}
		}
		return new Snapshot(world, entries, folders, waypoints, shapes, readable.toString());
	}

	/** Writes a backup and returns its file. Off the client thread. */
	public static Path write(Snapshot snapshot) throws IOException {
		Path folder = folder();
		Files.createDirectories(folder);
		String base = sanitize(snapshot.world()) + "_" + LocalDateTime.now().format(NAME);
		Path file;
		Path part;
		OutputStream stream;
		for (int i = 1; ; i++) {
			String name = i == 1 ? base + ".zip" : base + "_" + i + ".zip";
			Path candidate = folder.resolve(name);
			if (Files.exists(candidate)) {
				continue;
			}
			Path temp = candidate.resolveSibling(name + ".part");
			try {
				OutputStream created = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
				if (Files.exists(candidate)) {
					created.close();
					Files.deleteIfExists(temp);
					continue;
				}
				file = candidate;
				part = temp;
				stream = created;
				break;
			} catch (FileAlreadyExistsException e) {
				// Another export is writing this slot right now.
			}
		}
		try {
			try (ZipOutputStream zip = new ZipOutputStream(stream)) {
				Manifest manifest = new Manifest();
				manifest.made = System.currentTimeMillis();
				manifest.world = snapshot.world();
				manifest.waypoints = (int) snapshot.waypoints().stream().filter(w -> !w.deleted).count();
				manifest.drawings = snapshot.drawings().size();
				// Wait for any background save on each map folder before walking its files.
				List<List<Path>> files = new ArrayList<>();
				for (int i = 0; i < snapshot.entries().size(); i++) {
					Path mapFolder = snapshot.folders().get(i);
					MapSession.awaitFolder(mapFolder);
					List<Path> each = mapFiles(mapFolder);
					files.add(each);
					MapEntry entry = snapshot.entries().get(i);
					entry.tiles = (int) each.stream().filter(f -> f.toString().endsWith(".omt")).count();
					entry.bytes = each.stream().mapToLong(MapBackup::sizeOf).sum();
					manifest.maps.add(entry);
				}
				putText(zip, MANIFEST, GSON.toJson(manifest));
				putText(zip, READABLE, snapshot.readable());
				putText(zip, WAYPOINTS, GSON.toJson(snapshot.waypoints()));
				putText(zip, DRAWINGS, GSON.toJson(snapshot.drawings()));
				zip.setLevel(Deflater.NO_COMPRESSION);
				for (int i = 0; i < files.size(); i++) {
					Path root = snapshot.folders().get(i);
					for (Path each : files.get(i)) {
						String inside = MAPS + i + "/" + root.relativize(each).toString().replace('\\', '/');
						zip.putNextEntry(new ZipEntry(inside));
						try {
							Files.copy(each, zip);
						} catch (java.nio.file.NoSuchFileException e) {
							// Deleted while copying (an overview tile being rebuilt): the entry is left empty and skipped on import.
						}
						zip.closeEntry();
					}
				}
			}
			AtomicFiles.moveNew(part, file);
		} catch (IOException | RuntimeException e) {
			try {
				Files.deleteIfExists(part);
			} catch (IOException cleanup) {
				e.addSuppressed(cleanup);
			}
			throw e;
		}
		return file;
	}

	/** The backups in the folder, newest first. Reads each one's manifest only. Off the client thread. */
	public static List<Found> list() {
		List<Found> found = new ArrayList<>();
		Path folder = folder();
		if (!Files.isDirectory(folder)) {
			return found;
		}
		try (Stream<Path> files = Files.list(folder)) {
			for (Path file : files.filter(f -> f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip") && Files.isRegularFile(f)).toList()) {
				found.add(read(file));
			}
		} catch (IOException | java.io.UncheckedIOException e) {
			Diorama.LOGGER.warn("Couldn't list the backups in {}", folder, e);
		}
		found.sort(Comparator.comparingLong((Found f) -> f.manifest() == null ? 0 : f.manifest().made).reversed());
		return found;
	}

	/** One backup's manifest, or why it can't be used: {@code not_backup} or {@code newer}. */
	public static Found read(Path file) {
		long size = sizeOf(file);
		try (ZipFile zip = new ZipFile(file.toFile())) {
			ZipEntry entry = zip.getEntry(MANIFEST);
			if (entry == null) {
				return new Found(file, size, null, "not_backup");
			}
			Manifest manifest;
			try (InputStream in = bounded(zip.getInputStream(entry), MAX_MANIFEST)) {
				manifest = GSON.fromJson(new InputStreamReader(in, StandardCharsets.UTF_8), Manifest.class);
			}
			if (manifest == null || !clean(manifest)) {
				return new Found(file, size, null, "not_backup");
			}
			if (manifest.format > FORMAT) {
				return new Found(file, size, manifest, "newer");
			}
			return new Found(file, size, manifest, null);
		} catch (IOException | RuntimeException e) {
			return new Found(file, size, null, "not_backup");
		}
	}

	/**
	 * Whether a manifest read from a file can be used: one map per dimension, each with a
	 * dimension ID. Fills in what a hand edit left out.
	 */
	private static boolean clean(Manifest manifest) {
		if (manifest.maps == null || manifest.maps.isEmpty() || manifest.maps.size() > MAX_MAPS) {
			return false;
		}
		java.util.Set<String> dimensions = new java.util.HashSet<>();
		for (MapEntry entry : manifest.maps) {
			if (entry == null || entry.dimension == null || !entry.dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || !dimensions.add(entry.dimension)) {
				return false;
			}
			if (entry.name == null) {
				entry.name = "";
			}
		}
		if (manifest.world == null) {
			manifest.world = "";
		}
		return true;
	}

	/** A backup unpacked beside the maps it will become, waiting to be put in place on the client thread. */
	public record Unpacked(Manifest manifest, List<Path> folders, List<Waypoint> waypoints, List<Drawing> drawings) {
	}

	/** Whether an import is running now. */
	public static boolean importing() {
		return IMPORTING.get();
	}

	/** Starts an import unless one is running; {@link #importDone} ends it. */
	public static boolean startImport() {
		return IMPORTING.compareAndSet(false, true);
	}

	public static void importDone() {
		IMPORTING.set(false);
	}

	/**
	 * Unpacks each of the backup's maps into a folder of its own beside the world's maps, named so
	 * no map uses it. Off the client thread, between {@link #startImport} and {@link #importDone}.
	 * A backup is refused if a file in it would land outside its folder, it unpacks to far more
	 * than its size, or it lacks files its manifest lists.
	 */
	public static Unpacked unpack(Path file, Path worldFolder) throws IOException {
		Found found = read(file);
		if (found.manifest() == null || found.problem() != null) {
			throw new IOException("Not a backup this version can read: " + file);
		}
		Manifest manifest = found.manifest();
		discardLeftovers(worldFolder);
		List<Path> folders = new ArrayList<>();
		int[] tiles = new int[manifest.maps.size()];
		String stamp = Long.toHexString(System.nanoTime());
		long budget = found.size() * MAX_GROWTH + GROWTH_ALLOWANCE;
		try (ZipFile zip = new ZipFile(file.toFile())) {
			for (int i = 0; i < manifest.maps.size(); i++) {
				Path target = worldFolder.resolve(UNPACKING + stamp + "-" + i).toAbsolutePath().normalize();
				Files.createDirectories(target);
				folders.add(target);
			}
			Enumeration<? extends ZipEntry> entries = zip.entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				String name = entry.getName();
				if (entry.isDirectory() || !name.startsWith(MAPS)) {
					continue;
				}
				String rest = name.substring(MAPS.length());
				int slash = rest.indexOf('/');
				int index;
				try {
					index = Integer.parseInt(rest.substring(0, Math.max(0, slash)));
				} catch (NumberFormatException e) {
					continue;
				}
				if (index < 0 || index >= folders.size()) {
					continue;
				}
				Path root = folders.get(index);
				Path out = root.resolve(rest.substring(slash + 1)).toAbsolutePath().normalize();
				if (!out.startsWith(root) || out.equals(root)) {
					throw new IOException("A file in the backup points outside its map: " + name);
				}
				Files.createDirectories(out.getParent());
				try (InputStream in = zip.getInputStream(entry); OutputStream to = Files.newOutputStream(out)) {
					budget -= copy(in, to, budget);
				}
				if (name.endsWith(".omt")) {
					// Counted even when empty, an overview tile deleted while the backup was made, as export counted it.
					tiles[index]++;
				}
				if (Files.size(out) == 0) {
					Files.delete(out);
				}
			}
			for (int i = 0; i < tiles.length; i++) {
				if (tiles[i] < manifest.maps.get(i).tiles) {
					throw new IOException("The backup has " + tiles[i] + " of the " + manifest.maps.get(i).tiles + " tiles it lists for " + manifest.maps.get(i).dimension);
				}
			}
			List<Waypoint> waypoints = readList(zip, WAYPOINTS, new TypeToken<List<Waypoint>>() {
			}, budget);
			List<Drawing> drawings = readList(zip, DRAWINGS, new TypeToken<List<Drawing>>() {
			}, budget);
			if (waypoints.stream().filter(w -> !w.deleted).count() < manifest.waypoints || drawings.size() < manifest.drawings) {
				throw new IOException("The backup lacks waypoints or drawings it lists");
			}
			return new Unpacked(manifest, folders, waypoints, drawings);
		} catch (IOException | RuntimeException e) {
			for (Path folder : folders) {
				deleteTree(folder);
			}
			throw e;
		}
	}

	/** A stream that throws once more than {@code limit} bytes are read from it. */
	private static InputStream bounded(InputStream in, long limit) {
		return new java.io.FilterInputStream(in) {
			private long left = limit;

			@Override
			public int read() throws IOException {
				int read = super.read();
				if (read >= 0 && --this.left < 0) {
					throw new IOException("The backup unpacks to far more than its size");
				}
				return read;
			}

			@Override
			public int read(byte[] buffer, int offset, int length) throws IOException {
				int read = super.read(buffer, offset, length);
				if (read > 0 && (this.left -= read) < 0) {
					throw new IOException("The backup unpacks to far more than its size");
				}
				return read;
			}
		};
	}

	/** Copies at most {@code budget} bytes, and throws if there are more. Returns how many it copied. */
	private static long copy(InputStream in, OutputStream out, long budget) throws IOException {
		byte[] buffer = new byte[64 * 1024];
		long copied = 0;
		for (int read; (read = in.read(buffer)) >= 0; ) {
			copied += read;
			if (copied > budget) {
				throw new IOException("The backup unpacks to far more than its size");
			}
			out.write(buffer, 0, read);
		}
		return copied;
	}

	/**
	 * Lists each unpacked map as a new map of its dimension, beside the ones there, with its
	 * waypoints and drawings. Nothing is switched to. Client thread. Returns how many maps were
	 * added; a dimension whose map couldn't be listed keeps nothing from the backup.
	 */
	public static int addAsNew(Unpacked unpacked, Maps maps) {
		int added = 0;
		for (int i = 0; i < unpacked.manifest().maps.size(); i++) {
			MapEntry entry = unpacked.manifest().maps.get(i);
			String id = maps.newId(entry.dimension);
			Path target = maps.tileFolder(entry.dimension, id);
			Path from = unpacked.folders().get(i);
			try {
				AtomicFiles.moveNew(from, target);
			} catch (IOException e) {
				Diorama.LOGGER.error("Couldn't put the backup's {} map in place at {}", entry.dimension, target, e);
				deleteTree(from);
				continue;
			}
			if (!maps.addImported(entry.dimension, id, entry.name, entry.created)) {
				deleteTree(target);
				continue;
			}
			if (putMarkers(unpacked, entry.dimension, id, false)) {
				added++;
			}
		}
		return added;
	}

	/**
	 * Replaces the map in use in each of the backup's dimensions with the backup's: its tiles,
	 * waypoints and drawings. A map that's open is saved and closed first, as on a dimension
	 * change, and opens again on the next tick from the backup. Client thread. {@code confirmed}
	 * is the map that was in use in each dimension when the player confirmed: a dimension switched
	 * to another map since is left alone. Returns how many were replaced; one that couldn't be
	 * moved aside is left as it was.
	 */
	public static int replace(Unpacked unpacked, Maps maps, java.util.Map<String, String> confirmed) {
		int replaced = 0;
		for (int i = 0; i < unpacked.manifest().maps.size(); i++) {
			MapEntry entry = unpacked.manifest().maps.get(i);
			String id = maps.active(entry.dimension);
			Path target = maps.tileFolder(entry.dimension, id);
			Path from = unpacked.folders().get(i);
			if (!id.equals(confirmed.get(entry.dimension))) {
				Diorama.LOGGER.warn("Not replacing the {} map: another is in use than when the player confirmed", entry.dimension);
				deleteTree(from);
				continue;
			}
			MapSession.mapChanged(entry.dimension);
			MapSession.cancelAndAwaitFolder(target);
			// Kept outside the UNPACKING prefix so a failed rollback isn't cleaned up by the next import.
			Path old = target.resolveSibling("replaced-" + Long.toHexString(System.nanoTime()));
			try {
				if (Files.exists(target)) {
					AtomicFiles.moveNew(target, old);
				}
				AtomicFiles.moveNew(from, target);
			} catch (IOException e) {
				Diorama.LOGGER.error("Couldn't replace the {} map at {} with the backup's", entry.dimension, target, e);
				if (!Files.exists(target) && Files.exists(old)) {
					try {
						AtomicFiles.moveNew(old, target);
					} catch (IOException again) {
						Diorama.LOGGER.error("Couldn't put the map back from {}", old, again);
					}
				}
				deleteTree(from);
				continue;
			}
			if (putMarkers(unpacked, entry.dimension, id, true)) {
				deleteInBackground(old);
				replaced++;
			}
		}
		return replaced;
	}

	/** Puts or replaces the backup's waypoints and drawings of a dimension on that map. False if saving failed. */
	private static boolean putMarkers(Unpacked unpacked, String dimension, String map, boolean replace) {
		boolean saved = true;
		WaypointStore waypoints = WaypointStore.get();
		if (waypoints != null) {
			List<Waypoint> copies = unpacked.waypoints().stream().map(w -> copy(w, Waypoint.class)).toList();
			saved &= replace ? waypoints.replaceMap(dimension, map, copies) : waypoints.addToMap(dimension, map, copies);
		}
		DrawingStore drawings = DrawingStore.get();
		if (drawings != null) {
			List<Drawing> copies = unpacked.drawings().stream().map(d -> copy(d, Drawing.class)).toList();
			saved &= replace ? drawings.replaceMap(dimension, map, copies) : drawings.addToMap(dimension, map, copies);
		}
		return saved;
	}

	/** Throws away what a backup unpacked when it isn't going to be used. */
	public static void discard(Unpacked unpacked) {
		for (Path folder : unpacked.folders()) {
			deleteTree(folder);
		}
	}

	/** Folders a game that quit while unpacking left beside the world's maps. */
	private static void discardLeftovers(Path worldFolder) {
		if (!Files.isDirectory(worldFolder)) {
			return;
		}
		try (Stream<Path> folders = Files.list(worldFolder)) {
			for (Path folder : folders.filter(f -> f.getFileName().toString().startsWith(UNPACKING) && Files.isDirectory(f)).toList()) {
				deleteTree(folder);
			}
		} catch (IOException | java.io.UncheckedIOException e) {
			Diorama.LOGGER.warn("Couldn't look for unfinished imports in {}", worldFolder, e);
		}
	}

	private static <T> List<T> readList(ZipFile zip, String name, TypeToken<List<T>> type, long budget) throws IOException {
		ZipEntry entry = zip.getEntry(name);
		if (entry == null) {
			return List.of();
		}
		try (InputStream in = bounded(zip.getInputStream(entry), budget)) {
			JsonElement root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8));
			List<T> read = GSON.fromJson(root, type.getType());
			List<T> out = new ArrayList<>();
			if (read != null) {
				for (T item : read) {
					if (item != null) {
						out.add(item);
					}
				}
			}
			return out;
		}
	}

	private static <T> T copy(T item, Class<T> type) {
		return GSON.fromJson(GSON.toJson(item), type);
	}

	private static void putText(ZipOutputStream zip, String name, String text) throws IOException {
		zip.putNextEntry(new ZipEntry(name));
		zip.write(text.getBytes(StandardCharsets.UTF_8));
		zip.closeEntry();
	}

	/** A map folder's files, all levels, with what a writer left half-done left out. */
	private static List<Path> mapFiles(Path folder) throws IOException {
		if (!Files.isDirectory(folder)) {
			return List.of();
		}
		try (Stream<Path> files = Files.walk(folder)) {
			return files.filter(Files::isRegularFile).filter(f -> {
				String name = f.getFileName().toString();
				return !name.endsWith(".tmp") && !name.endsWith(".part");
			}).sorted().toList();
		} catch (java.io.UncheckedIOException e) {
			throw e.getCause();
		}
	}

	private static long sizeOf(Path file) {
		try {
			return Files.size(file);
		} catch (IOException e) {
			return 0;
		}
	}

	private static String sanitize(String name) {
		String cleaned = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "_").trim();
		return cleaned.isEmpty() ? "World" : cleaned.length() > 60 ? cleaned.substring(0, 60) : cleaned;
	}

	private static void deleteInBackground(Path folder) {
		Thread thread = new Thread(() -> deleteTree(folder), "diorama-backup-cleanup");
		thread.setDaemon(true);
		thread.start();
	}

	static void deleteTree(Path folder) {
		if (!Files.exists(folder)) {
			return;
		}
		try (Stream<Path> paths = Files.walk(folder)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(path);
			}
		} catch (IOException | java.io.UncheckedIOException e) {
			Diorama.LOGGER.warn("Couldn't delete {}", folder, e);
		}
	}
}
