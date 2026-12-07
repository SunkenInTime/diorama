package dev.diorama.serverapi;

import dev.diorama.Diorama;
import dev.diorama.share.ShareProtocol;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a server plugin tells Diorama over the share channel, on a Spigot, Paper or Folia server
 * that can't run Diorama itself (docs/server-api.md has the messages, byte by byte): ground
 * overlays ({@link ServerOverlays}), blocks and mobs left out ({@link ServerFilters}), markers
 * ({@link ServerMarkers}) and which players the radar shows ({@link ServerRadar}).
 *
 * <p>The plugin says hello first, once the client has registered the channel, and Diorama answers
 * with what it takes, so the plugin knows this Diorama has these messages. Each of the four kinds
 * replaces everything one of the plugin's namespaces showed of it. All of it is the server's for
 * as long as the player is on it: {@link #clear} forgets it on leaving and when a proxy moves the
 * player to another server. Client thread only.
 */
public final class ServerApi {
	/** The protocol's version, in each side's hello. */
	public static final int VERSION = 1;
	/** What this Diorama takes, in its hello. */
	static final List<String> FEATURES = List.of("overlays", "filters", "markers", "radar", "radar_request");
	/** The most namespaces each kind keeps: a message for one more is dropped. */
	static final int MOST_NAMESPACES = 32;
	/** The longest a TTL can be, in seconds: a day. */
	static final int LONGEST_TTL = 86_400;
	private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9_.-]{1,32}");

	/** What the server said it takes from clients, in its hello; empty before one. */
	private static Set<String> serverTakes = Set.of();
	/** Whether the server has said hello since the player joined it. */
	private static boolean heard;
	/** Which start of the plugin said the last hello, or null if it didn't say. */
	private static @org.jspecify.annotations.Nullable Long lastInstance;

	private ServerApi() {
	}

	/** A message of {@link ShareProtocol#HELLO} or a kind after it, from the server. */
	public static void receive(byte[] data) {
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
			int kind = in.readUnsignedByte();
			// The empty string older Diorama reads as a dimension.
			in.readUTF();
			switch (kind) {
				case ShareProtocol.HELLO -> hello(in);
				case ShareProtocol.OVERLAYS -> ServerOverlays.receive(in);
				case ShareProtocol.FILTERS -> ServerFilters.receive(in);
				case ShareProtocol.MARKERS -> ServerMarkers.receive(in);
				case ShareProtocol.RADAR -> ServerRadar.receive(in);
				default -> {
				}
			}
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.warn("Couldn't read a message from the server's plugin (kind {})", data[0], e);
		}
	}

	private static void hello(DataInputStream in) throws IOException {
		int version = in.readUnsignedShort();
		int count = in.readUnsignedShort();
		Set<String> takes = new HashSet<>();
		for (int i = 0; i < count; i++) {
			String feature = in.readUTF();
			if (takes.size() < 64) {
				takes.add(feature);
			}
		}
		// Which start of the plugin this is, if it says: a plugin that was disabled or reloaded
		// couldn't take away what it sent, so a new start's hello does.
		Long instance = in.available() >= 8 ? in.readLong() : null;
		if (heard && instance != null && !instance.equals(lastInstance)) {
			Diorama.LOGGER.info("The server's plugin started again; forgetting what it sent before");
			ServerOverlays.clear();
			ServerFilters.clear();
			ServerMarkers.clear();
			ServerRadar.clear();
		}
		lastInstance = instance;
		boolean first = !heard;
		heard = true;
		serverTakes = Set.copyOf(takes);
		if (first) {
			Diorama.LOGGER.info("The server's plugin speaks Diorama's plugin protocol {}, and takes {}", version, takes);
		}
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(bytes)) {
			out.writeByte(ShareProtocol.HELLO);
			out.writeUTF("");
			out.writeShort(VERSION);
			out.writeUTF(dev.diorama.render.gpu.GpuBakeCheck.modVersion());
			out.writeShort(FEATURES.size());
			for (String feature : FEATURES) {
				out.writeUTF(feature);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		ShareProtocol.sendToServer(bytes.toByteArray());
	}

	/** Whether the server said, in its hello, that it takes this from clients, such as {@code radar_request}. */
	public static boolean serverTakes(String feature) {
		return serverTakes.contains(feature);
	}

	/** A namespace as a message names it, or an exception if it isn't one. */
	static String namespace(DataInputStream in) throws IOException {
		String namespace = in.readUTF();
		if (!NAMESPACE.matcher(namespace).matches()) {
			throw new IOException("a namespace named \"" + namespace + "\"");
		}
		return namespace;
	}

	/** One entry of a list: its length, then that many bytes, of which the fields this version knows are read and the rest skipped. */
	static DataInputStream entry(DataInputStream in) throws IOException {
		byte[] bytes = new byte[in.readUnsignedShort()];
		in.readFully(bytes);
		return new DataInputStream(new ByteArrayInputStream(bytes));
	}

	/** When something sent now with this TTL ends, by {@link System#currentTimeMillis}; 0 for never. */
	static long expires(int ttlSeconds) {
		return ttlSeconds <= 0 ? 0 : System.currentTimeMillis() + Math.min(ttlSeconds, LONGEST_TTL) * 1000L;
	}

	/** Each client tick: takes away overlays and markers whose time is up. */
	public static void tick() {
		long now = System.currentTimeMillis();
		ServerOverlays.tick(now);
		ServerMarkers.tick(now);
		ServerFilters.tick();
	}

	/**
	 * Left the server, or a proxy moved the player to another: everything a plugin sent is
	 * forgotten. Fabric can say the connection closed on the network thread, while the client
	 * thread draws the markers' layers and times them out, so that's left to the client thread.
	 */
	public static void clear() {
		net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
		if (mc.isSameThread()) {
			clearNow();
		} else {
			mc.execute(ServerApi::clearNow);
		}
	}

	private static void clearNow() {
		serverTakes = Set.of();
		heard = false;
		lastInstance = null;
		ServerOverlays.clear();
		ServerFilters.clear();
		ServerMarkers.clear();
		ServerRadar.clear();
	}
}
