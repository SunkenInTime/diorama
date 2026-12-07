package dev.diorama.serverapi;

import dev.diorama.Diorama;
import dev.diorama.addon.AddonLayers;
import dev.diorama.api.DimensionId;
import dev.diorama.api.LayerContent;
import dev.diorama.api.Marker;
import dev.diorama.api.ResourceId;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A server plugin's own markers ({@link dev.diorama.share.ShareProtocol#MARKERS}): an event, a
 * shop, a raid. They show on the minimap and the full map as addons' markers do, a layer for each
 * namespace ({@link AddonLayers#serverLayer}), and players can't change them. Each namespace's
 * message replaces what it showed; a marker with a TTL goes when it's up. Client thread only.
 */
public final class ServerMarkers {
	static final int MOST_PER_NAMESPACE = 256;

	/** One marker as the map draws it, and when it goes (0 for never). */
	private record Sent(Marker marker, long expires) {
	}

	private static final Map<String, List<Sent>> SENT = new TreeMap<>();
	private static final Map<String, AddonLayers.Layer> LAYERS = new TreeMap<>();
	private static long nextExpiry;

	private ServerMarkers() {
	}

	static void receive(DataInputStream in) throws IOException {
		String namespace = ServerApi.namespace(in);
		int count = in.readUnsignedShort();
		if (count > MOST_PER_NAMESPACE) {
			throw new IOException(count + " markers in " + namespace);
		}
		List<Sent> markers = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			Sent sent = marker(ServerApi.entry(in));
			if (sent != null) {
				markers.add(sent);
			}
		}
		if (markers.isEmpty()) {
			SENT.remove(namespace);
		} else if (!SENT.containsKey(namespace) && SENT.size() >= ServerApi.MOST_NAMESPACES) {
			Diorama.LOGGER.warn("The server's plugin sent markers for more than {} namespaces; {} is ignored", ServerApi.MOST_NAMESPACES, namespace);
			return;
		} else {
			SENT.put(namespace, List.copyOf(markers));
		}
		show(namespace);
		findNextExpiry();
	}

	/** A marker from its entry, or null for one the map can't place: a dimension that can't be one. */
	private static Sent marker(DataInputStream in) throws IOException {
		in.readUTF();
		String dimension = in.readUTF();
		int x = in.readInt();
		int y = in.readInt();
		int z = in.readInt();
		int rgb = in.readInt() & 0xFFFFFF;
		String icon = in.readUTF();
		String text = in.readUTF();
		long expires = ServerApi.expires(in.readInt());
		DimensionId where;
		try {
			where = DimensionId.of(dimension);
		} catch (IllegalArgumentException e) {
			return null;
		}
		x = Math.max(-Marker.MAX_COORDINATE, Math.min(Marker.MAX_COORDINATE, x));
		z = Math.max(-Marker.MAX_COORDINATE, Math.min(Marker.MAX_COORDINATE, z));
		y = Math.max(-Marker.MAX_HEIGHT, Math.min(Marker.MAX_HEIGHT, y));
		// Where a player would stand on the block, as a waypoint is placed.
		Marker.Builder builder = Marker.builder(where, x + 0.5, y, z + 0.5).rgb(rgb);
		if (!icon.isEmpty()) {
			try {
				builder.icon(ResourceId.of(icon));
			} catch (IllegalArgumentException e) {
				// Not an ID: the dot in its colour.
			}
		}
		if (!text.isEmpty()) {
			String label = text.length() > Marker.MAX_LABEL_LENGTH ? text.substring(0, Marker.MAX_LABEL_LENGTH) : text;
			try {
				builder.label(label);
			} catch (IllegalArgumentException e) {
				// Characters a label can't have: the marker without it.
			}
		}
		return new Sent(builder.build(), expires);
	}

	/** Hands a namespace's markers as they stand to its layer, opening or closing it as needed. */
	private static void show(String namespace) {
		List<Sent> sent = SENT.get(namespace);
		AddonLayers.Layer layer = LAYERS.get(namespace);
		if (sent == null) {
			if (layer != null) {
				AddonLayers.closeServerLayer(layer);
				LAYERS.remove(namespace);
			}
			return;
		}
		if (layer == null) {
			layer = AddonLayers.serverLayer(namespace);
			LAYERS.put(namespace, layer);
		}
		LayerContent.Builder content = LayerContent.builder();
		for (Sent one : sent) {
			content.add(one.marker());
		}
		layer.replace(content.build());
	}

	private static void findNextExpiry() {
		nextExpiry = 0;
		for (List<Sent> sent : SENT.values()) {
			for (Sent one : sent) {
				if (one.expires() != 0 && (nextExpiry == 0 || one.expires() < nextExpiry)) {
					nextExpiry = one.expires();
				}
			}
		}
	}

	/** Each client tick: markers whose time is up go. */
	static void tick(long now) {
		if (nextExpiry == 0 || now < nextExpiry) {
			return;
		}
		for (String namespace : new ArrayList<>(SENT.keySet())) {
			List<Sent> sent = SENT.get(namespace);
			List<Sent> left = new ArrayList<>();
			for (Sent one : sent) {
				if (one.expires() == 0 || one.expires() > now) {
					left.add(one);
				}
			}
			if (left.size() != sent.size()) {
				if (left.isEmpty()) {
					SENT.remove(namespace);
				} else {
					SENT.put(namespace, List.copyOf(left));
				}
				show(namespace);
			}
		}
		findNextExpiry();
	}

	static void clear() {
		SENT.clear();
		for (AddonLayers.Layer layer : LAYERS.values()) {
			AddonLayers.closeServerLayer(layer);
		}
		LAYERS.clear();
		nextExpiry = 0;
	}

	/** For tests: how many markers the server's plugins show now. */
	public static int count() {
		int count = 0;
		for (List<Sent> sent : SENT.values()) {
			count += sent.size();
		}
		return count;
	}
}
