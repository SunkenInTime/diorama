package dev.diorama.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.diorama.Diorama;
import dev.diorama.data.AtomicFiles;
import dev.diorama.share.OperatorWaypoints;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * The markers on the server's web map: the waypoints the server's operators placed for everyone
 * ({@link OperatorWaypoints}), as BlueMap's and Dynmap's marker commands place theirs. Players'
 * own waypoints stay on each player's computer.
 *
 * <p>What the page reads is {@code markers.json} beside the map's pictures, written from the
 * server's waypoints without those of dimensions the map leaves out: a waypoint's name and place
 * are meant to be public, but not in a dimension the owner has since turned the map off in.
 */
final class WebMarkers {
	static final String FILE = "markers.json";

	private final Path folder;
	/** Whether the page's file is what {@link #publish} last meant it to be; the map's web server serves it only then. */
	private volatile boolean published;

	WebMarkers(Path folder) {
		this.folder = folder;
	}

	/** Whether the page's file holds what it should: false before the first {@link #publish}, and after one that couldn't write it. */
	boolean published() {
		return this.published;
	}

	/**
	 * Writes what the page reads: every one of the server's waypoints but those in a dimension
	 * {@code leftOut} says yes to. They're read once the write before has finished, so writes from
	 * two threads leave the newest list. If it can't be written, the file from before may name a
	 * marker that should be gone (removed, or in a dimension turned off since): it's deleted if it
	 * can be, and not served either way.
	 */
	synchronized void publish(@Nullable OperatorWaypoints waypoints, Predicate<String> leftOut) {
		JsonArray list = new JsonArray();
		for (OperatorWaypoints.Placed marker : waypoints == null ? List.<OperatorWaypoints.Placed>of() : waypoints.all()) {
			if (leftOut.test(marker.dimension())) {
				continue;
			}
			JsonObject json = new JsonObject();
			json.addProperty("name", marker.name());
			json.addProperty("dimension", marker.dimension());
			json.addProperty("x", marker.x());
			json.addProperty("y", marker.y());
			json.addProperty("z", marker.z());
			list.add(json);
		}
		JsonObject json = new JsonObject();
		json.add("markers", list);
		Path file = this.folder.resolve(FILE);
		try {
			AtomicFiles.writeString(file, json.toString());
			this.published = true;
		} catch (IOException e) {
			this.published = false;
			boolean gone = false;
			try {
				Files.deleteIfExists(file);
				gone = true;
			} catch (IOException ignored) {
			}
			Diorama.LOGGER.warn("Couldn't write the web map's {}, so the page shows no markers until it can be written. {}", FILE,
				gone ? "The one from before is deleted." : "The one from before couldn't be deleted either: Diorama's own web server doesn't serve it, but a web server of your own still would, so delete " + file + " yourself.", e);
		}
	}
}
