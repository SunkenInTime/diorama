package dev.diorama.bridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * The bytes of Diorama's server messages on {@code diorama:share} (docs/server-api.md, "The
 * protocol"). Every message is a u8 kind, an empty utf, then the body, big-endian as
 * DataOutputStream writes it.
 */
final class Wire {
	static final String CHANNEL = "diorama:share";
	static final int PROTOCOL_VERSION = 1;
	/** Bukkit's Messenger.MAX_MESSAGE_SIZE: it refuses a larger message. */
	static final int MAX_MESSAGE = 32_766;
	static final int MAX_ITEMS = 256;
	static final String RADAR_REQUEST_FEATURE = "radar_request";

	static final int HELLO = 9;
	static final int RADAR_REQUEST = 14;

	/** The four kinds a namespace sets, each replacing what that namespace showed of it. */
	enum Kind {
		OVERLAYS(10, "overlays"),
		FILTERS(11, "filters"),
		MARKERS(12, "markers"),
		RADAR(13, "radar");

		static final Kind[] ALL = values();

		final int id;
		final String noun;

		Kind(int id, String noun) {
			this.id = id;
			this.noun = noun;
		}
	}

	private Wire() {
	}

	/**
	 * The server's hello: version 1, the features it takes from clients, and {@code instance}, a
	 * number new each time the bridge starts, so a client that heard another one before forgets
	 * what that one sent, which a bridge being disabled can't take away itself.
	 */
	static byte[] hello(List<String> features, long instance) {
		return message(HELLO, out -> {
			out.writeShort(PROTOCOL_VERSION);
			out.writeShort(features.size());
			for (String feature : features) {
				out.writeUTF(feature);
			}
			out.writeLong(instance);
		}, "hello");
	}

	static byte[] overlays(String namespace, Collection<Overlay> overlays) {
		List<Overlay> list = List.copyOf(overlays);
		Check.count("overlays", list.size(), MAX_ITEMS);
		return message(Kind.OVERLAYS.id, out -> {
			out.writeUTF(namespace);
			out.writeShort(list.size());
			for (Overlay overlay : list) {
				entry(out, e -> {
					e.writeUTF(overlay.id());
					e.writeUTF(overlay.dimension());
					e.writeByte(overlay.isPolygon() ? 1 : 0);
					List<Overlay.Point> corners = overlay.corners();
					if (overlay.isPolygon()) {
						e.writeShort(corners.size());
						for (Overlay.Point corner : corners) {
							e.writeInt(corner.x());
							e.writeInt(corner.z());
						}
					} else {
						e.writeInt(corners.get(0).x());
						e.writeInt(corners.get(0).z());
						e.writeInt(corners.get(1).x());
						e.writeInt(corners.get(1).z());
					}
					e.writeInt(overlay.fill());
					e.writeInt(overlay.outline());
					e.writeInt(overlay.priority());
					e.writeInt(overlay.ttlSeconds());
					e.writeUTF(overlay.label());
				});
			}
		}, "overlays message for namespace \"" + namespace + "\"");
	}

	static byte[] markers(String namespace, Collection<Marker> markers) {
		List<Marker> list = List.copyOf(markers);
		Check.count("markers", list.size(), MAX_ITEMS);
		return message(Kind.MARKERS.id, out -> {
			out.writeUTF(namespace);
			out.writeShort(list.size());
			for (Marker marker : list) {
				entry(out, e -> {
					e.writeUTF(marker.id());
					e.writeUTF(marker.dimension());
					e.writeInt(marker.x());
					e.writeInt(marker.y());
					e.writeInt(marker.z());
					e.writeInt(marker.color());
					e.writeUTF(marker.icon());
					e.writeUTF(marker.text());
					e.writeInt(marker.ttlSeconds());
				});
			}
		}, "markers message for namespace \"" + namespace + "\"");
	}

	static byte[] filters(String namespace, Filters filters) {
		return message(Kind.FILTERS.id, out -> {
			out.writeUTF(namespace);
			strings(out, filters.blocks());
			strings(out, filters.entities());
			strings(out, filters.hidesPortals() ? List.of("hide_portals") : List.of());
		}, "filters message for namespace \"" + namespace + "\"");
	}

	static byte[] radar(String namespace, RadarRule rule) {
		return message(Kind.RADAR.id, out -> {
			out.writeUTF(namespace);
			out.writeByte(switch (rule.mode()) {
				case SHOW_ALL -> 0;
				case HIDE_ALL -> 1;
				case ONLY -> 2;
			});
			List<UUID> players = rule.players();
			out.writeShort(players.size());
			for (UUID player : players) {
				out.writeLong(player.getMostSignificantBits());
				out.writeLong(player.getLeastSignificantBits());
			}
		}, "radar message for namespace \"" + namespace + "\"");
	}

	/** The message that takes away everything a namespace showed of a kind. */
	static byte[] empty(Kind kind, String namespace) {
		return switch (kind) {
			case OVERLAYS -> overlays(namespace, List.of());
			case FILTERS -> filters(namespace, Filters.none());
			case MARKERS -> markers(namespace, List.of());
			case RADAR -> radar(namespace, RadarRule.showAll());
		};
	}

	/** A client's hello answer, or null if the bytes aren't one. */
	static DioramaClient readHello(byte[] message) {
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(message))) {
			if (in.readUnsignedByte() != HELLO) {
				return null;
			}
			in.readUTF();
			int version = in.readUnsignedShort();
			String diorama = in.readUTF();
			int count = Math.min(in.readUnsignedShort(), 64);
			List<String> features = new ArrayList<>(count);
			for (int i = 0; i < count; i++) {
				features.add(in.readUTF());
			}
			return new DioramaClient(version, diorama, features);
		} catch (IOException e) {
			return null;
		}
	}

	/** The player a radar request asks to see ("" for everyone), or null if the bytes aren't one. */
	static String readRadarRequest(byte[] message) {
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(message))) {
			if (in.readUnsignedByte() != RADAR_REQUEST) {
				return null;
			}
			in.readUTF();
			return in.readUTF();
		} catch (IOException e) {
			return null;
		}
	}

	private static void strings(DataOutputStream out, List<String> strings) throws IOException {
		out.writeShort(strings.size());
		for (String string : strings) {
			out.writeUTF(string);
		}
	}

	private interface Body {
		void write(DataOutputStream out) throws IOException;
	}

	private static void entry(DataOutputStream out, Body body) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
		body.write(new DataOutputStream(bytes));
		out.writeShort(bytes.size());
		bytes.writeTo(out);
	}

	private static byte[] message(int kind, Body body, String what) {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
		DataOutputStream out = new DataOutputStream(bytes);
		try {
			out.writeByte(kind);
			out.writeUTF("");
			body.write(out);
			out.flush();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		if (bytes.size() > MAX_MESSAGE) {
			throw new IllegalArgumentException(what + " is " + bytes.size() + " bytes; Bukkit sends at most " + MAX_MESSAGE
				+ ". Send fewer, or shorter labels, or split them across namespaces");
		}
		return bytes.toByteArray();
	}
}
