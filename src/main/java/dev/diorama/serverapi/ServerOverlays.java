package dev.diorama.serverapi;

import dev.diorama.Diorama;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

/**
 * A server plugin's rectangles and polygons on the ground ({@link dev.diorama.share.ShareProtocol#OVERLAYS}),
 * such as WorldGuard regions coloured by who the player is in them. The maps paint them over the
 * ground they cover the way they paint land claims, a tile at a time off the render thread
 * ({@code dev.diorama.render.OverlayPaint}), so they follow the land's shape in the map's 3D view
 * and stay under fog of war. Each namespace's message replaces what it showed; an overlay with a
 * TTL goes when it's up.
 *
 * <p>Once a tick a change in the player's dimension makes a new {@link Snapshot}, which any thread
 * can read. Everything else here is client thread only.
 */
public final class ServerOverlays {
	static final int MOST_PER_NAMESPACE = 256;
	static final int MOST_CORNERS = 256;
	static final int LONGEST_LABEL = 64;
	/**
	 * The most polygon corners all namespaces' overlays have together: what a tile's painting can
	 * cost is bounded by them. A message that would pass it is dropped.
	 */
	static final int MOST_CORNERS_IN_ALL = 16_384;
	/** Kept within the world's border, so nothing past it overflows the math. */
	private static final int WORLD = 30_000_000;

	/**
	 * One overlay: blocks from {@code (minX, minZ)} to {@code (maxX, maxZ)}, all of them for a
	 * rectangle, and those inside or on the edge of {@code corners} ({@code x0, z0, x1, z1, ...})
	 * for a polygon, as WorldGuard counts a polygonal region's blocks.
	 */
	public record Overlay(String namespace, String id, String dimension, int minX, int minZ, int maxX, int maxZ,
		int @Nullable [] corners, int fill, int outline, int priority, long expires, String label) {

		/** Whether the overlay covers this block. Any thread. */
		public boolean covers(int x, int z) {
			if (x < this.minX || x > this.maxX || z < this.minZ || z > this.maxZ) {
				return false;
			}
			return this.corners == null || inPolygon(this.corners, x, z);
		}

		/** Whether it would paint the same as another: everything but when it ends. */
		boolean looksLike(Overlay other) {
			return this.dimension.equals(other.dimension) && this.minX == other.minX && this.minZ == other.minZ && this.maxX == other.maxX
				&& this.maxZ == other.maxZ && Arrays.equals(this.corners, other.corners) && this.fill == other.fill && this.outline == other.outline
				&& this.priority == other.priority && this.label.equals(other.label);
		}
	}

	/**
	 * WorldGuard's test for a block in a polygonal region, so a region's overlay covers its blocks:
	 * on an edge or a corner is inside, and otherwise the even-odd rule.
	 */
	static boolean inPolygon(int[] corners, int x, int z) {
		int n = corners.length / 2;
		boolean inside = false;
		int x1;
		int z1;
		int x2;
		int z2;
		int xOld = corners[(n - 1) * 2];
		int zOld = corners[(n - 1) * 2 + 1];
		for (int i = 0; i < n; i++) {
			int xNew = corners[i * 2];
			int zNew = corners[i * 2 + 1];
			if (xNew == x && zNew == z) {
				return true;
			}
			if (xNew > xOld) {
				x1 = xOld;
				x2 = xNew;
				z1 = zOld;
				z2 = zNew;
			} else {
				x1 = xNew;
				x2 = xOld;
				z1 = zNew;
				z2 = zOld;
			}
			if (x1 <= x && x <= x2) {
				long crossproduct = ((long) z - z1) * (x2 - x1) - ((long) z2 - z1) * (x - x1);
				if (crossproduct == 0) {
					if ((z1 <= z) == (z <= z2)) {
						return true;
					}
				} else if (crossproduct < 0 && x1 != x) {
					inside = !inside;
				}
			}
			xOld = xNew;
			zOld = zNew;
		}
		return inside;
	}

	/** The overlays in one dimension at one moment, lowest priority first, so the last that covers a block is the one it shows. Never changed. */
	public static final class Snapshot {
		public static final Snapshot NONE = new Snapshot(null, new Overlay[0]);
		private final @Nullable String dimension;
		private final Overlay[] overlays;

		Snapshot(@Nullable String dimension, Overlay[] overlays) {
			this.dimension = dimension;
			this.overlays = overlays;
		}

		public boolean isEmpty() {
			return this.overlays.length == 0;
		}

		/** The overlays any of whose blocks lie in this box of blocks (inclusive), lowest priority first. */
		public List<Overlay> in(int x0, int z0, int x1, int z1) {
			List<Overlay> out = new ArrayList<>();
			for (Overlay overlay : this.overlays) {
				if (overlay.maxX >= x0 && overlay.minX <= x1 && overlay.maxZ >= z0 && overlay.minZ <= z1) {
					out.add(overlay);
				}
			}
			return out;
		}

		/** Whether any overlay may lie in this box of chunks (inclusive). */
		public boolean mayHaveAny(int chunkX0, int chunkZ0, int chunkX1, int chunkZ1) {
			return !this.in(chunkX0 << 4, chunkZ0 << 4, (chunkX1 << 4) + 15, (chunkZ1 << 4) + 15).isEmpty();
		}

		/** Whether the overlays painted in this box of chunks differ between two snapshots. */
		public boolean differsIn(Snapshot other, int chunkX0, int chunkZ0, int chunkX1, int chunkZ1) {
			if (other == this) {
				return false;
			}
			int x0 = chunkX0 << 4;
			int z0 = chunkZ0 << 4;
			int x1 = (chunkX1 << 4) + 15;
			int z1 = (chunkZ1 << 4) + 15;
			List<Overlay> mine = this.in(x0, z0, x1, z1);
			List<Overlay> theirs = other.in(x0, z0, x1, z1);
			if (mine.size() != theirs.size()) {
				return true;
			}
			for (int i = 0; i < mine.size(); i++) {
				if (!mine.get(i).looksLike(theirs.get(i))) {
					return true;
				}
			}
			return false;
		}

		/** The overlay a block shows, the one on top, or null. */
		public @Nullable Overlay at(int x, int z) {
			for (int i = this.overlays.length - 1; i >= 0; i--) {
				if (this.overlays[i].covers(x, z)) {
					return this.overlays[i];
				}
			}
			return null;
		}
	}

	/** Each namespace's overlays as sent, in every dimension. */
	private static final Map<String, List<Overlay>> SENT = new TreeMap<>();
	private static volatile Snapshot current = Snapshot.NONE;
	private static boolean changed;
	/** The soonest any overlay ends, 0 for none. */
	private static long nextExpiry;

	private ServerOverlays() {
	}

	/** The overlays in the player's dimension as they stand, for any thread. */
	public static Snapshot get() {
		return current;
	}

	static void receive(DataInputStream in) throws IOException {
		String namespace = ServerApi.namespace(in);
		int count = in.readUnsignedShort();
		if (count > MOST_PER_NAMESPACE) {
			throw new IOException(count + " overlays in " + namespace);
		}
		List<Overlay> overlays = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			overlays.add(overlay(namespace, ServerApi.entry(in)));
		}
		if (overlays.isEmpty()) {
			if (SENT.remove(namespace) == null) {
				return;
			}
		} else if (!SENT.containsKey(namespace) && SENT.size() >= ServerApi.MOST_NAMESPACES) {
			Diorama.LOGGER.warn("The server's plugin sent overlays for more than {} namespaces; {} is ignored", ServerApi.MOST_NAMESPACES, namespace);
			return;
		} else if (cornersWith(namespace, overlays) > MOST_CORNERS_IN_ALL) {
			Diorama.LOGGER.warn("The server's plugin sent overlays with more than {} polygon corners in all; {}'s are ignored", MOST_CORNERS_IN_ALL, namespace);
			return;
		} else {
			SENT.put(namespace, List.copyOf(overlays));
		}
		changed = true;
		nextExpiry = 0;
		for (List<Overlay> sent : SENT.values()) {
			for (Overlay overlay : sent) {
				if (overlay.expires != 0 && (nextExpiry == 0 || overlay.expires < nextExpiry)) {
					nextExpiry = overlay.expires;
				}
			}
		}
	}

	/** The corners every namespace's polygons would have with {@code namespace}'s replaced by {@code overlays}. */
	private static int cornersWith(String namespace, List<Overlay> overlays) {
		int corners = 0;
		for (Map.Entry<String, List<Overlay>> entry : SENT.entrySet()) {
			if (!entry.getKey().equals(namespace)) {
				corners += corners(entry.getValue());
			}
		}
		return corners + corners(overlays);
	}

	private static int corners(List<Overlay> overlays) {
		int corners = 0;
		for (Overlay overlay : overlays) {
			corners += overlay.corners() == null ? 0 : overlay.corners().length / 2;
		}
		return corners;
	}

	private static Overlay overlay(String namespace, DataInputStream in) throws IOException {
		String id = in.readUTF();
		String dimension = in.readUTF();
		int shape = in.readUnsignedByte();
		int minX;
		int minZ;
		int maxX;
		int maxZ;
		int[] corners = null;
		if (shape == 0) {
			int x1 = clamp(in.readInt());
			int z1 = clamp(in.readInt());
			int x2 = clamp(in.readInt());
			int z2 = clamp(in.readInt());
			minX = Math.min(x1, x2);
			maxX = Math.max(x1, x2);
			minZ = Math.min(z1, z2);
			maxZ = Math.max(z1, z2);
		} else if (shape == 1) {
			int n = in.readUnsignedShort();
			if (n < 3 || n > MOST_CORNERS) {
				throw new IOException("a polygon of " + n + " corners");
			}
			corners = new int[n * 2];
			minX = Integer.MAX_VALUE;
			minZ = Integer.MAX_VALUE;
			maxX = Integer.MIN_VALUE;
			maxZ = Integer.MIN_VALUE;
			for (int i = 0; i < n; i++) {
				int x = clamp(in.readInt());
				int z = clamp(in.readInt());
				corners[i * 2] = x;
				corners[i * 2 + 1] = z;
				minX = Math.min(minX, x);
				maxX = Math.max(maxX, x);
				minZ = Math.min(minZ, z);
				maxZ = Math.max(maxZ, z);
			}
		} else {
			throw new IOException("an overlay of shape " + shape);
		}
		int fill = in.readInt();
		int outline = in.readInt();
		int priority = in.readInt();
		long expires = ServerApi.expires(in.readInt());
		String label = in.readUTF();
		if (label.length() > LONGEST_LABEL) {
			label = label.substring(0, LONGEST_LABEL);
		}
		return new Overlay(namespace, id, dimension, minX, minZ, maxX, maxZ, corners, fill, outline, priority, expires, label);
	}

	private static int clamp(int coordinate) {
		return Math.max(-WORLD, Math.min(WORLD, coordinate));
	}

	/** Each client tick: overlays whose time is up go, and a change in the player's dimension makes a new snapshot. */
	static void tick(long now) {
		if (nextExpiry != 0 && now >= nextExpiry) {
			nextExpiry = 0;
			for (Map.Entry<String, List<Overlay>> entry : SENT.entrySet()) {
				List<Overlay> left = new ArrayList<>();
				for (Overlay overlay : entry.getValue()) {
					if (overlay.expires == 0 || overlay.expires > now) {
						left.add(overlay);
						if (overlay.expires != 0 && (nextExpiry == 0 || overlay.expires < nextExpiry)) {
							nextExpiry = overlay.expires;
						}
					}
				}
				if (left.size() != entry.getValue().size()) {
					entry.setValue(List.copyOf(left));
					changed = true;
				}
			}
			SENT.values().removeIf(List::isEmpty);
		}
		Minecraft mc = Minecraft.getInstance();
		String dimension = mc.level == null ? null : mc.level.dimension().identifier().toString();
		Snapshot snapshot = current;
		if (dimension == null || SENT.isEmpty()) {
			if (snapshot != Snapshot.NONE) {
				current = Snapshot.NONE;
			}
			changed = false;
			return;
		}
		if (!changed && dimension.equals(snapshot.dimension)) {
			return;
		}
		changed = false;
		List<Overlay> here = new ArrayList<>();
		for (List<Overlay> sent : SENT.values()) {
			for (Overlay overlay : sent) {
				if (overlay.dimension.equals(dimension)) {
					here.add(overlay);
				}
			}
		}
		// Stable: the same priority keeps the namespaces' order, and each message's own.
		here.sort(Comparator.comparingInt(Overlay::priority));
		current = new Snapshot(dimension, here.toArray(new Overlay[0]));
	}

	static void clear() {
		SENT.clear();
		current = Snapshot.NONE;
		changed = false;
		nextExpiry = 0;
	}
}
