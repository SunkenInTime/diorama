package dev.diorama.share;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.diorama.Diorama;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.jspecify.annotations.Nullable;

/**
 * The waypoints a server's operators placed for everyone ({@code /diorama-server waypoint add}):
 * spawn, a shop, a nether hub. Every player with Diorama gets them in a Server folder of their
 * own, which they can hide but not change, as Xaero's Minimap lists a server's waypoints; the
 * server's web map shows the same places as its markers. Players' own waypoints never come here:
 * they stay on each player's computer.
 *
 * <p>Kept in the world folder, in the file the web map's markers were kept in before they were
 * these, so a server's markers from then are its waypoints now. Every Diorama player hears the
 * whole list as they join and again whenever it changes ({@link ShareProtocol#WAYPOINTS}), less
 * those in a dimension the server keeps off the map. Server thread, but {@link #all}.
 */
public final class OperatorWaypoints {
	/** In the world folder. */
	public static final String STORE = "diorama-web-markers.json";
	public static final int MOST = 500;
	public static final int LONGEST_NAME = 48;
	private static volatile @Nullable OperatorWaypoints running;

	/** A named place. Its name is its own: no two have the same {@link #key}. */
	public record Placed(String name, String dimension, int x, int y, int z) {
	}

	private final MinecraftServer server;
	private final Path store;
	private final List<Placed> placed = new ArrayList<>();
	/** The store couldn't be read: nothing is written over it, and no one is told of any. */
	private boolean unreadable;
	/**
	 * The players whose Diorama listens, by their connection: respawning makes a new
	 * {@link ServerPlayer} on the same connection, while someone who reconnects without Diorama has
	 * a new connection with no channel to send on.
	 */
	private final Map<UUID, Object> listeners = new HashMap<>();
	/** Told after every change: the web map, to write its page's markers again. */
	private final List<Runnable> watchers = new CopyOnWriteArrayList<>();

	private OperatorWaypoints(MinecraftServer server, Path store) {
		this.server = server;
		this.store = store;
		if (!Files.isRegularFile(store)) {
			return;
		}
		try {
			JsonObject json = JsonParser.parseString(Files.readString(store, StandardCharsets.UTF_8)).getAsJsonObject();
			for (JsonElement element : json.getAsJsonArray("markers")) {
				JsonObject one = element.getAsJsonObject();
				this.placed.add(new Placed(one.get("name").getAsString(), one.get("dimension").getAsString(),
					one.get("x").getAsInt(), one.get("y").getAsInt(), one.get("z").getAsInt()));
			}
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.warn("Couldn't read the server's waypoints in {}; it stays as it is, and no one sees them until it's mended", store, e);
			this.placed.clear();
			this.unreadable = true;
		}
	}

	/** A server started, dedicated or singleplayer. */
	static void started(MinecraftServer server) {
		running = new OperatorWaypoints(server, server.getWorldPath(LevelResource.ROOT).resolve(STORE));
	}

	static void stopped(MinecraftServer server) {
		OperatorWaypoints waypoints = running;
		if (waypoints != null && waypoints.server == server) {
			running = null;
		}
	}

	/** This server's waypoints, or null before it started. */
	public static @Nullable OperatorWaypoints of(MinecraftServer server) {
		OperatorWaypoints waypoints = running;
		return waypoints != null && waypoints.server == server ? waypoints : null;
	}

	/** A player's Diorama listens, as they join: they hear the waypoints, if there are any. */
	static void listening(ServerPlayer player) {
		OperatorWaypoints waypoints = of(player.level().getServer());
		if (waypoints != null) {
			waypoints.listeners.put(player.getUUID(), player.connection);
			List<Placed> all = waypoints.all();
			if (!all.isEmpty()) {
				ShareProtocol.send(player, waypoints.message(all));
			}
		}
	}

	/** Has {@code watcher} run after every change, until the server stops. */
	public void watch(Runnable watcher) {
		this.watchers.add(watcher);
	}

	/** Any thread: the web map reads them on its own. */
	public synchronized List<Placed> all() {
		return List.copyOf(this.placed);
	}

	/** Whether they can be changed: not while a store that couldn't be read would be written over. */
	public synchronized boolean writable() {
		return !this.unreadable;
	}

	/** The one with this name, whatever its case, or null. */
	public synchronized @Nullable Placed named(String name) {
		for (Placed one : this.placed) {
			if (key(one.name()).equals(key(name))) {
				return one;
			}
		}
		return null;
	}

	/**
	 * What makes a name its own: the name in lower case. A player's Diorama keeps each waypoint's
	 * Hide by the same key, so two names it can't tell apart are never both kept.
	 */
	public static String key(String name) {
		return name.toLowerCase(Locale.ROOT);
	}

	/** Places one, moving the one of that name if there is one. False if it couldn't be saved; nothing changes then. */
	public boolean put(Placed waypoint) {
		synchronized (this) {
			List<Placed> before = List.copyOf(this.placed);
			this.placed.removeIf(one -> key(one.name()).equals(key(waypoint.name())));
			this.placed.add(waypoint);
			if (!this.saved(before)) {
				return false;
			}
		}
		this.changed();
		return true;
	}

	/** Takes one away. False if it couldn't be saved; nothing changes then. */
	public boolean remove(Placed waypoint) {
		synchronized (this) {
			List<Placed> before = List.copyOf(this.placed);
			this.placed.remove(waypoint);
			if (!this.saved(before)) {
				return false;
			}
		}
		this.changed();
		return true;
	}

	private boolean saved(List<Placed> before) {
		try {
			JsonArray list = new JsonArray();
			for (Placed one : this.placed) {
				JsonObject json = new JsonObject();
				json.addProperty("name", one.name());
				json.addProperty("dimension", one.dimension());
				json.addProperty("x", one.x());
				json.addProperty("y", one.y());
				json.addProperty("z", one.z());
				list.add(json);
			}
			JsonObject json = new JsonObject();
			json.add("markers", list);
			write(this.store, json.toString());
			return true;
		} catch (IOException e) {
			Diorama.LOGGER.warn("Couldn't save the server's waypoints in {}", this.store, e);
			this.placed.clear();
			this.placed.addAll(before);
			return false;
		}
	}

	/** Tells every listening player the list as it is now, then the watchers. */
	private void changed() {
		byte[] message = this.message(this.all());
		Iterator<Map.Entry<UUID, Object>> it = this.listeners.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<UUID, Object> entry = it.next();
			ServerPlayer player = this.server.getPlayerList().getPlayer(entry.getKey());
			if (player == null || player.connection != entry.getValue()) {
				it.remove();
				continue;
			}
			ShareProtocol.send(player, message);
		}
		for (Runnable watcher : this.watchers) {
			watcher.run();
		}
	}

	/** Whether players are told of one: not in a dimension the server keeps off the map. */
	public boolean sent(Placed waypoint) {
		return !ShareServer.locks(this.server).mapOffDimensions().contains(waypoint.dimension());
	}

	/**
	 * {@link ShareProtocol#WAYPOINTS}: an empty string where the shared map's messages name a
	 * dimension, so a Diorama from before this message drops it; a count; and each waypoint's name,
	 * dimension, x, y and z.
	 */
	private byte[] message(List<Placed> all) {
		List<Placed> sent = all.stream().filter(this::sent).toList();
		try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream out = new DataOutputStream(bytes)) {
			out.writeByte(ShareProtocol.WAYPOINTS);
			out.writeUTF("");
			out.writeShort(sent.size());
			for (Placed one : sent) {
				out.writeUTF(one.name());
				out.writeUTF(one.dimension());
				out.writeInt(one.x());
				out.writeInt(one.y());
				out.writeInt(one.z());
			}
			out.flush();
			return bytes.toByteArray();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Writes a file whole or not at all. */
	public static void write(Path file, String text) throws IOException {
		Path part = file.resolveSibling(file.getFileName() + ".part");
		Files.writeString(part, text, StandardCharsets.UTF_8);
		Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
	}
}
