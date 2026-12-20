package dev.diorama.waypoint;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.TypeAdapter;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import dev.diorama.Diorama;
import dev.diorama.Maps;
import dev.diorama.Settings;
import dev.diorama.WorldKey;
import dev.diorama.api.EditResult;
import dev.diorama.api.MapId;
import dev.diorama.api.WaypointBatch;
import dev.diorama.data.AtomicFiles;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.dimension.DimensionType;
import org.jspecify.annotations.Nullable;

/**
 * The waypoints of one world, saved as JSON in {@code .minecraft/diorama/<world>/waypoints.json}.
 * Each was made on one of its dimension's maps ({@link Maps}), and only those of the map in use in
 * their dimension are listed and shown; the rest are kept aside and saved with them. Temporary
 * waypoints stay in memory only. Waystones' waystones ({@link Waystones}) aren't kept
 * here, but show with this world's waypoints, and which of them are hidden is saved with the folders.
 * Client thread only.
 *
 * <p>Every change to the waypoints goes through {@link #committed}, after its save: Diorama's own
 * (the screens, automatic pins, imports) and addons' ({@link #edit}) alike. It moves the
 * {@link #revision} on, which open screens follow, and which tells what addons read
 * ({@link WaypointSnapshots}) to make itself again the next time it's read. Nothing is made or
 * compared until then.
 */
public final class WaypointStore {
	/** How many death markers to keep; older ones are dropped as new deaths come in. */
	public static final int DEATHS_KEPT = 3;

	private static final Gson GSON = new GsonBuilder()
		.setPrettyPrinting()
		.registerTypeAdapter(UUID.class, new TypeAdapter<UUID>() {
			@Override
			public void write(JsonWriter out, UUID value) throws IOException {
				out.value(value.toString());
			}

			@Override
			public UUID read(JsonReader in) throws IOException {
				return UUID.fromString(in.nextString());
			}
		})
		.create();

	private static @Nullable WaypointStore current;
	/** How many times any store has written waypoints.json, for tests. */
	private static int saves;
	/** How many times any store has written folders.json, for tests. */
	private static int folderSaves;

	private final String worldKey;
	private final Path file;
	/** The waypoints of the maps in use. */
	private final List<Waypoint> waypoints = new ArrayList<>();
	/** The waypoints of the dimensions' other maps, saved with the rest but not shown. */
	private final List<Waypoint> elsewhere = new ArrayList<>();
	private final Path foldersFile;
	private Folders folders = new Folders();
	/**
	 * Which dimensions' waypoints the player picked in the waypoint list to show in another
	 * dimension too. Kept until they leave the world, as Xaero's Minimap keeps the dimension its
	 * waypoint list was switched to, so nothing about it is saved. A dimension's own waypoints in
	 * itself are another matter, kept with the hidden folders ({@link #showsIn}).
	 */
	private final Set<ShownIn> shownIn = new LinkedHashSet<>();
	/** Each dimension's coordinate scale, once known: 8 for the Nether, where a block is eight of the Overworld's. */
	private final Map<String, Double> scales = new HashMap<>();

	/** The copies {@link #shownIn} made last for each dimension, by the waypoint each stands in for, to be made again in place. */
	private final Map<String, Map<Waypoint, Waypoint>> copies = new HashMap<>();
	/** Cached {@link #in} and {@link #shownIn} lists per dimension so HUD draws don't rebuild them every frame. */
	private final Map<String, CachedIn> inCache = new HashMap<>();
	private final Map<String, CachedShownIn> shownInCache = new HashMap<>();
	private final Map<String, String> dimKeyCache = new HashMap<>();
	private final Map<String, String> dimOffKeyCache = new HashMap<>();
	private final Map<String, String> customKeyCache = new HashMap<>();
	private int shownInVersion;
	private int deathsCacheRev = -1;
	private boolean cachedHasDeaths;

	private record CachedIn(int revision, int outsideChanges, boolean portals, List<Waypoint> list) {
	}

	private record CachedShownIn(int revision, int outsideChanges, boolean portals, int shownInVersion, java.lang.ref.WeakReference<Object> level, List<Waypoint> list) {
	}
	/** What addons read of the waypoints. */
	private final WaypointSnapshots snapshots = new WaypointSnapshots(this);
	/**
	 * Goes up with every change to what's listed ({@link #committed}, and a switch of saved map),
	 * so a screen or a cache can tell it's out of date. Waystones count their own
	 * ({@link Waystones#changes}).
	 */
	private int revision;
	/**
	 * A write of folders.json failed, so it's owed: the next save of waypoints.json writes it too,
	 * or a waypoint's folder that was made but not saved would be lost on the next start.
	 */
	private boolean foldersOwed;

	/** {@code from}'s waypoints shown in {@code in}. */
	private record ShownIn(String in, String from) {
	}

	/**
	 * The player's own folders, which folders are hidden and the waypoint list's sort order, saved
	 * beside the waypoints in {@code folders.json}. Every dimension has a folder of its own without
	 * being listed here.
	 */
	private static final class Folders {
		List<String> custom = new ArrayList<>();
		/**
		 * Folder keys, as {@link #folderKey} makes them; hidden waystones' and server waypoints' keys ({@link #outsideKey});
		 * and the dimensions whose waypoints are all hidden in them ({@link #dimensionOffKey}).
		 */
		Set<String> hidden = new LinkedHashSet<>();
		/** A {@link WaypointSort} by name; none is Distance. Every folder of the world is sorted the same, as Xaero's sorts every set. */
		@Nullable String sort;
		boolean sortReversed;
	}

	private WaypointStore(String worldKey) {
		this.worldKey = worldKey;
		this.file = WorldKey.folder(worldKey).resolve("waypoints.json");
		this.foldersFile = WorldKey.folder(worldKey).resolve("folders.json");
		this.load();
		this.loadFolders();
	}

	/**
	 * The store for the world the client is in, loading it when the world changes. Null while the
	 * world isn't known, which includes a dimension change waiting for the server to name its
	 * level: the loaded store is kept through that, or its temporary waypoints would go.
	 */
	public static @Nullable WaypointStore get() {
		String key = WorldKey.current();
		if (key == null) {
			return null;
		}
		if (current == null || !current.worldKey.equals(key)) {
			current = new WaypointStore(key);
		}
		return current;
	}

	/**
	 * Called on leaving a world, and on joining one, since a network moves the player to another of
	 * its servers by joining again without leaving. Everything but temporary waypoints is already
	 * on disk, so dropping the loaded store is what makes those go: the next world reads its file.
	 */
	public static void onLeave() {
		current = null;
	}

	/** Opens the store saved under a world key, outside the usual current-world lookup. For tests and tools. */
	public static WaypointStore open(String worldKey) {
		return new WaypointStore(worldKey);
	}

	/** The store loaded last, kept through a dimension change; unlike {@link #get}, never loads one. */
	public static @Nullable WaypointStore peek() {
		return current;
	}

	/** How many times waypoints.json was written since the game started. For tests. */
	public static int saves() {
		return saves;
	}

	/** How many times folders.json was written since the game started. For tests. */
	public static int folderSaves() {
		return folderSaves;
	}

	/** The world key this store is for. */
	public String worldKey() {
		return this.worldKey;
	}

	/** Goes up with every change to the waypoints this store lists; see {@link #revision}. */
	public int revision() {
		return this.revision;
	}

	/**
	 * Whether this is one of the store's own waypoints, on any map, and not a portal pin the player
	 * deleted: false for one a screen still holds after it was deleted, by an addon say.
	 */
	public boolean holds(Waypoint waypoint) {
		if (waypoint.kind.isPortal() && waypoint.deleted) {
			return false;
		}
		for (Waypoint each : this.waypoints) {
			if (each == waypoint) {
				return true;
			}
		}
		for (Waypoint each : this.elsewhere) {
			if (each == waypoint) {
				return true;
			}
		}
		return false;
	}

	/** The ID addons know one of Diorama's map IDs by ({@link Maps}, empty for a dimension's first). */
	public static MapId mapId(String id) {
		return WaypointSnapshots.mapId(id);
	}

	/**
	 * A dimension switched to another of its maps: its waypoints become that map's. Temporary ones
	 * were set on the map that's gone, so they go with it.
	 */
	public static void mapChanged(String dimension) {
		WaypointStore store = current;
		if (store == null) {
			return;
		}
		String active = Maps.of(store.worldKey).active(dimension);
		store.waypoints.removeIf(w -> w.dimension.equals(dimension) && w.kind == Waypoint.Kind.TEMPORARY);
		List<Waypoint> leaving = store.waypoints.stream().filter(w -> w.dimension.equals(dimension) && !Maps.id(w.map).equals(active)).toList();
		List<Waypoint> coming = store.elsewhere.stream().filter(w -> w.dimension.equals(dimension) && Maps.id(w.map).equals(active)).toList();
		store.waypoints.removeAll(leaving);
		store.elsewhere.removeAll(coming);
		store.elsewhere.addAll(leaving);
		store.waypoints.addAll(coming);
		store.committed();
	}

	/** A map was deleted: the waypoints made on it go too. */
	public static void mapDeleted(String worldKey, String dimension, String map) {
		WaypointStore store = current != null && current.worldKey.equals(worldKey) ? current : new WaypointStore(worldKey);
		if (store.elsewhere.removeIf(w -> w.dimension.equals(dimension) && Maps.id(w.map).equals(map))) {
			store.save();
			store.committed();
		}
	}

	/** A dimension's map's own waypoints, temporary ones left out, for a backup. */
	public List<Waypoint> onMap(String dimension, String map) {
		List<Waypoint> out = new ArrayList<>();
		for (Waypoint waypoint : this.everyWaypoint()) {
			if (waypoint.dimension.equals(dimension) && Maps.id(waypoint.map).equals(map) && waypoint.kind != Waypoint.Kind.TEMPORARY) {
				out.add(waypoint);
			}
		}
		return out;
	}

	/**
	 * Puts waypoints from a backup on a dimension's map, shown if it's the map in use, with new IDs.
	 * Their folders are made if this world has none of that name. Those a hand edit broke are left out.
	 * Returns false if saving to disk failed.
	 */
	public boolean addToMap(String dimension, String map, List<Waypoint> added) {
		return this.putOnMap(dimension, map, added, false);
	}

	/** Replaces a dimension's map's waypoints with a backup's in one save. Returns false if saving failed. */
	public boolean replaceMap(String dimension, String map, List<Waypoint> added) {
		return this.putOnMap(dimension, map, added, true);
	}

	private boolean putOnMap(String dimension, String map, List<Waypoint> added, boolean clearFirst) {
		if (clearFirst) {
			java.util.function.Predicate<Waypoint> on = w -> w.dimension.equals(dimension) && Maps.id(w.map).equals(map);
			this.waypoints.removeIf(on);
			this.elsewhere.removeIf(on);
		}
		boolean inUse = Maps.of(this.worldKey).active(dimension).equals(map);
		boolean folders = false;
		for (Waypoint read : added) {
			Waypoint waypoint = normalise(read);
			if (waypoint == null || !waypoint.dimension.equals(dimension) || waypoint.kind == Waypoint.Kind.TEMPORARY) {
				continue;
			}
			waypoint.id = UUID.randomUUID();
			waypoint.map = Maps.noted(map);
			waypoint.folder = waypoint.folder.trim();
			if (!waypoint.folder.isEmpty() && this.folderName(waypoint.folder) == null) {
				this.folders.custom.add(waypoint.folder);
				folders = true;
			}
			(inUse ? this.waypoints : this.elsewhere).add(waypoint);
		}
		this.foldersOwed |= folders;
		boolean saved = this.save();
		this.committed();
		return saved;
	}

	/** How many waypoints a dimension's map has, for the Maps screen. */
	public int count(String dimension, String map) {
		int count = 0;
		for (List<Waypoint> list : List.of(this.waypoints, this.elsewhere)) {
			for (Waypoint waypoint : list) {
				if (waypoint.dimension.equals(dimension) && Maps.id(waypoint.map).equals(map) && waypoint.kind != Waypoint.Kind.TEMPORARY && !hidden(waypoint)) {
					count++;
				}
			}
		}
		return count;
	}

	/**
	 * Whether this is a portal pin kept out of the player's sight: they deleted it, or portal pins
	 * are turned off, by them or by a server plugin. Those stay in the file ({@link Portals}), and
	 * nothing lists them.
	 */
	private static boolean hidden(Waypoint waypoint) {
		return waypoint.kind.isPortal() && (waypoint.deleted || !portalPinsShown());
	}

	/** Whether portal pins show: the player turned them on, and the server's plugin didn't ask for no portals. */
	public static boolean portalPinsShown() {
		return Settings.get().portalMarkers && !dev.diorama.serverapi.ServerFilters.hidePortals();
	}

	public List<Waypoint> all() {
		return this.waypoints.stream().filter(w -> !hidden(w)).toList();
	}

	/**
	 * Every waypoint the player keeps, on every map of every dimension: what the file saves, less
	 * portal pins kept out of sight. For {@link WaypointExport}.
	 */
	public List<Waypoint> kept() {
		return this.everyWaypoint().stream().filter(w -> w.kind != Waypoint.Kind.TEMPORARY && !hidden(w)).toList();
	}

	/** The waypoints in a dimension on the map in use, hidden portal pins included. For {@link Portals}. */
	List<Waypoint> withHidden(String dimension) {
		return this.waypoints.stream().filter(w -> w.dimension.equals(dimension)).toList();
	}

	/** Whether this store currently holds any death waypoint; O(1) cached check for {@link Waypoints#watchDeaths}. */
	public boolean hasDeaths() {
		if (this.deathsCacheRev != this.revision) {
			boolean found = false;
			for (int i = 0; i < this.waypoints.size(); i++) {
				if (this.waypoints.get(i).kind == Waypoint.Kind.DEATH) {
					found = true;
					break;
				}
			}
			this.cachedHasDeaths = found;
			this.deathsCacheRev = this.revision;
		}
		return this.cachedHasDeaths;
	}

	/** The waypoints in a dimension, its known waystones and server waypoints included. */
	public List<Waypoint> in(String dimension) {
		int outside = outsideChanges();
		boolean portals = portalPinsShown();
		CachedIn cached = this.inCache.get(dimension);
		if (cached != null && cached.revision == this.revision && cached.outsideChanges == outside && cached.portals == portals) {
			return cached.list;
		}
		List<Waypoint> out = new ArrayList<>();
		for (Waypoint waypoint : this.waypoints) {
			if (waypoint.dimension.equals(dimension) && !hidden(waypoint)) {
				out.add(waypoint);
			}
		}
		for (Waypoint waystone : Waystones.in(dimension)) {
			out.add(this.withVisibility(waystone));
		}
		for (Waypoint placed : ServerWaypoints.in(dimension)) {
			out.add(this.withVisibility(placed));
		}
		List<Waypoint> immutable = Collections.unmodifiableList(out);
		this.inCache.put(dimension, new CachedIn(this.revision, outside, portals, immutable));
		return immutable;
	}

	/**
	 * What a map or the world shows in a dimension: its waypoints ({@link #in}), then those of each
	 * dimension picked to show there too, as copies at this dimension's coordinates
	 * ({@link Waypoint#scaled}). A copy's {@link Waypoint#source} is the waypoint to act on.
	 */
	public List<Waypoint> shownIn(String dimension) {
		int outside = outsideChanges();
		boolean portals = portalPinsShown();
		Object level = Minecraft.getInstance().level;
		CachedShownIn cached = this.shownInCache.get(dimension);
		if (cached != null && cached.revision == this.revision && cached.outsideChanges == outside
			&& cached.portals == portals && cached.shownInVersion == this.shownInVersion && cached.level.get() == level) {
			return cached.list;
		}
		List<Waypoint> own = this.in(dimension);
		List<Waypoint> out;
		if (!this.hasShownInFor(dimension)) {
			// Still note this dimension's coordinate scale when level changes, as before.
			this.coordinateScale(dimension);
			this.copies.remove(dimension);
			out = own;
		} else {
			List<Waypoint> combined = new ArrayList<>(own);
			this.addShownIn(dimension, combined);
			out = Collections.unmodifiableList(combined);
		}
		this.shownInCache.put(dimension, new CachedShownIn(this.revision, outside, portals, this.shownInVersion, new java.lang.ref.WeakReference<>(level), out));
		return out;
	}

	/**
	 * {@link #shownIn(String)} for a caller that asked {@link #in} for the dimension's own waypoints
	 * itself: {@code own} is that list, which another mod's hook on the call may have handed back
	 * shorter, or as a list that can't be added to (see {@link WaypointHud}).
	 */
	public List<Waypoint> shownIn(String dimension, List<Waypoint> own) {
		CachedIn cached = this.inCache.get(dimension);
		if (cached != null && own == cached.list) {
			return this.shownIn(dimension);
		}
		if (!this.hasShownInFor(dimension)) {
			this.coordinateScale(dimension);
			this.copies.remove(dimension);
			return own;
		}
		List<Waypoint> out = new ArrayList<>(own);
		this.addShownIn(dimension, out);
		return out;
	}

	private boolean hasShownInFor(String dimension) {
		if (this.shownIn.isEmpty()) {
			return false;
		}
		for (ShownIn pair : this.shownIn) {
			if (pair.in().equals(dimension)) {
				return true;
			}
		}
		return false;
	}

	/** Adds the copies of the waypoints picked to show in a dimension to its own, {@code out}. */
	private void addShownIn(String dimension, List<Waypoint> out) {
		// Asked every frame for the player's own dimension, which notes its scale while they're in it.
		double scale = this.coordinateScale(dimension);
		Map<Waypoint, Waypoint> previous = this.copies.getOrDefault(dimension, Map.of());
		Map<Waypoint, Waypoint> made = new IdentityHashMap<>();
		for (ShownIn pair : this.shownIn) {
			if (pair.in().equals(dimension)) {
				double divider = scale / this.coordinateScale(pair.from());
				for (Waypoint waypoint : this.in(pair.from())) {
					Waypoint copy = waypoint.scaled(divider, previous.get(waypoint));
					made.put(waypoint, copy);
					out.add(copy);
				}
			}
		}
		if (made.isEmpty()) {
			this.copies.remove(dimension);
		} else {
			this.copies.put(dimension, made);
		}
	}

	/**
	 * Whether {@code from}'s waypoints are shown in {@code in} too. A dimension's own are, unless the
	 * player switched them off there: then none of its waypoints show in it, whichever folder each
	 * is in (#452). Only a hidden folder hides its waypoints in one place and leaves the rest of the
	 * dimension's showing; this is for a dimension the player wants clear of them all.
	 */
	public boolean showsIn(String in, String from) {
		if (in.equals(from)) {
			return this.folders.hidden.isEmpty() || !this.folders.hidden.contains(this.cachedDimOffKey(in));
		}
		return this.shownIn.contains(new ShownIn(in, from));
	}

	/**
	 * Shows {@code from}'s waypoints in {@code in} too, or stops. For a dimension's own waypoints
	 * this is saved with the hidden folders, so a dimension switched off stays so: another
	 * dimension's are only shown for a while, as they are in Xaero's.
	 */
	public void setShownIn(String in, String from, boolean shown) {
		if (in.equals(from)) {
			this.setFolderHidden(dimensionOffKey(in), !shown);
		} else if (shown ? this.shownIn.add(new ShownIn(in, from)) : this.shownIn.remove(new ShownIn(in, from))) {
			this.shownInVersion++;
		}
	}

	/**
	 * A dimension's coordinate scale, as its dimension type gives it: the player's own dimension's
	 * from its level, another's from the singleplayer server, or from the dimension type of the
	 * same name, which the server sends and which the game's dimensions and most mods' have. 1 for
	 * one that can't be found, which leaves its waypoints where they are.
	 */
	public double coordinateScale(String dimension) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level != null && mc.level.dimension().identifier().toString().equals(dimension)) {
			double scale = mc.level.dimensionType().coordinateScale();
			this.scales.put(dimension, scale);
			return scale;
		}
		Double known = this.scales.get(dimension);
		if (known == null) {
			known = lookUpScale(mc, dimension);
			this.scales.put(dimension, known);
		}
		return known;
	}

	private static double lookUpScale(Minecraft mc, String dimension) {
		var server = mc.getSingleplayerServer();
		if (server != null) {
			for (ServerLevel level : server.getAllLevels()) {
				if (level.dimension().identifier().toString().equals(dimension)) {
					return level.dimensionType().coordinateScale();
				}
			}
		}
		if (mc.level != null) {
			//? if >=1.21.2 {
			Registry<DimensionType> types = mc.level.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
			//?} else {
			/*Registry<DimensionType> types = mc.level.registryAccess().registryOrThrow(Registries.DIMENSION_TYPE);
			*///?}
			for (Map.Entry<ResourceKey<DimensionType>, DimensionType> type : types.entrySet()) {
				if (type.getKey().identifier().toString().equals(dimension)) {
					return type.getValue().coordinateScale();
				}
			}
		}
		return 1;
	}

	/** The known waystones in every dimension, which sit in the Waystones folder. */
	public List<Waypoint> waystones() {
		List<Waypoint> out = new ArrayList<>();
		for (Waypoint waystone : Waystones.all()) {
			out.add(this.withVisibility(waystone));
		}
		return out;
	}

	/** The server's waypoints in every dimension, which sit in the Server folder. */
	public List<Waypoint> serverWaypoints() {
		List<Waypoint> out = new ArrayList<>();
		for (Waypoint placed : ServerWaypoints.all()) {
			out.add(this.withVisibility(placed));
		}
		return out;
	}

	/** What others own ({@link Waypoint.Kind#outside}): the waystones, then the server's waypoints. */
	public List<Waypoint> outside() {
		List<Waypoint> out = this.waystones();
		out.addAll(this.serverWaypoints());
		return out;
	}

	/** Moves on whenever Waystones or the server changes what they own. */
	public static int outsideChanges() {
		return Waystones.changes() + ServerWaypoints.changes();
	}

	/** Whether the owner of a waypoint that's {@link Waypoint.Kind#outside} still has it. */
	public static boolean outsideHas(Waypoint waypoint) {
		return waypoint.kind == Waypoint.Kind.SERVER ? ServerWaypoints.has(waypoint.id) : Waystones.has(waypoint.id);
	}

	/** Waystones and server waypoints arrive fresh from the server, so whether one is hidden comes from the folders file. */
	private Waypoint withVisibility(Waypoint outside) {
		outside.visible = !this.folders.hidden.contains(outsideKey(outside));
		return outside;
	}

	/** Hides or shows one waypoint. */
	public void setVisible(Waypoint waypoint, boolean visible) {
		waypoint.visible = visible;
		if (waypoint.kind.outside()) {
			this.setFolderHidden(outsideKey(waypoint), !visible);
		} else {
			this.save();
			this.committed();
		}
	}

	/** The key of a dimension's own folder. */
	public static String dimensionKey(String dimension) {
		return "dim:" + dimension;
	}

	/** The key saved with the hidden folders for a dimension whose own waypoints don't show in it. */
	private static String dimensionOffKey(String dimension) {
		return "all:" + dimension;
	}

	/** The key of the Waystones folder. */
	public static final String WAYSTONES_KEY = "waystones";
	/** The key of the Server folder, of the server's waypoints. */
	public static final String SERVER_KEY = "server";

	/** The key a hidden waystone or server waypoint is saved under, with the hidden folders. */
	private static String outsideKey(Waypoint waypoint) {
		return (waypoint.kind == Waypoint.Kind.SERVER ? "server:" : "waystone:") + waypoint.id;
	}

	/** The key of a custom folder. */
	public static String customKey(String name) {
		return "folder:" + name;
	}

	private String cachedDimKey(String dimension) {
		String key = this.dimKeyCache.get(dimension);
		if (key == null) {
			key = dimensionKey(dimension);
			this.dimKeyCache.put(dimension, key);
		}
		return key;
	}

	private String cachedDimOffKey(String dimension) {
		String key = this.dimOffKeyCache.get(dimension);
		if (key == null) {
			key = dimensionOffKey(dimension);
			this.dimOffKeyCache.put(dimension, key);
		}
		return key;
	}

	private String cachedCustomKey(String name) {
		String key = this.customKeyCache.get(name);
		if (key == null) {
			key = customKey(name);
			this.customKeyCache.put(name, key);
		}
		return key;
	}

	/**
	 * The folder a waypoint is in: Waystones for a waystone, Server for a server waypoint, else its
	 * custom folder if that still exists, else its dimension's.
	 */
	public String folderKey(Waypoint waypoint) {
		if (waypoint.kind == Waypoint.Kind.WAYSTONE) {
			return WAYSTONES_KEY;
		}
		if (waypoint.kind == Waypoint.Kind.SERVER) {
			return SERVER_KEY;
		}
		String folder = this.folderName(waypoint.folder);
		return folder != null ? this.cachedCustomKey(folder) : this.cachedDimKey(waypoint.dimension);
	}

	/**
	 * The custom folders in name order, capitals or not, as Xaero's Minimap lists its waypoint sets
	 * and as the waypoint list's Name order compares names: with many, the order they were made in
	 * is one only their maker could find a folder in. The file keeps them as they were made.
	 */
	public List<String> customFolders() {
		List<String> sorted = new ArrayList<>(this.folders.custom);
		sorted.sort(Comparator.<String, String>comparing(name -> name.toLowerCase(Locale.ROOT)).thenComparing(Comparator.naturalOrder()));
		return List.copyOf(sorted);
	}

	/** The custom folder with this name, any case, as it's spelled; null if there's none. */
	public @Nullable String folderName(@Nullable String name) {
		if (name == null || name.isBlank()) {
			return null;
		}
		for (String folder : this.folders.custom) {
			if (folder.equalsIgnoreCase(name.trim())) {
				return folder;
			}
		}
		return null;
	}

	/** Makes a custom folder; false if the name is blank or already taken. */
	public boolean addFolder(String name) {
		String trimmed = name.trim();
		if (trimmed.isEmpty() || this.folderName(trimmed) != null) {
			return false;
		}
		this.folders.custom.add(trimmed);
		this.saveFolders();
		// A waypoint can already name it (a hand edit, or one put back): it's in it now.
		this.committed();
		return true;
	}

	/** Renames a custom folder, taking its waypoints and its hidden state along; false if the new name won't do. */
	public boolean renameFolder(String old, String name) {
		String trimmed = name.trim();
		int index = this.folders.custom.indexOf(old);
		String clash = this.folderName(trimmed);
		if (index < 0 || trimmed.isEmpty() || clash != null && !clash.equals(old)) {
			return false;
		}
		// Its waypoints first, while the old name still finds the folder however they spell it.
		for (Waypoint waypoint : this.everyWaypoint()) {
			if (old.equals(this.folderName(waypoint.folder))) {
				waypoint.folder = trimmed;
			}
		}
		this.folders.custom.set(index, trimmed);
		if (this.folders.hidden.remove(customKey(old))) {
			this.folders.hidden.add(customKey(trimmed));
		}
		this.saveFolders();
		this.save();
		this.committed();
		return true;
	}

	/** Deletes a custom folder; its waypoints go back to their dimensions' folders. */
	public void deleteFolder(String name) {
		if (!this.folders.custom.contains(name)) {
			return;
		}
		for (Waypoint waypoint : this.everyWaypoint()) {
			if (name.equals(this.folderName(waypoint.folder))) {
				waypoint.folder = "";
			}
		}
		this.folders.custom.remove(name);
		this.folders.hidden.remove(customKey(name));
		this.saveFolders();
		this.save();
		this.committed();
	}

	public boolean folderHidden(String key) {
		return this.folders.hidden.contains(key);
	}

	/** Hides or shows a whole folder on the maps and in the world. */
	public void setFolderHidden(String key, boolean hidden) {
		if (hidden ? this.folders.hidden.add(key) : this.folders.hidden.remove(key)) {
			this.saveFolders();
			// A waystone's or server waypoint's own switch is kept here.
			this.committed();
		}
	}

	/** The order the waypoint list shows this world's folders in. */
	public WaypointSort sort() {
		return WaypointSort.named(this.folders.sort);
	}

	public boolean sortReversed() {
		return this.folders.sortReversed;
	}

	public void setSort(WaypointSort sort, boolean reversed) {
		if (sort != this.sort() || reversed != this.folders.sortReversed) {
			this.folders.sort = sort.name();
			this.folders.sortReversed = reversed;
			this.saveFolders();
		}
	}

	/**
	 * Whether a waypoint shows on the maps and in the world: it's visible, its folder isn't hidden,
	 * and its dimension's waypoints aren't switched off in it. A copy shown in another dimension
	 * goes by that dimension's switch instead, which made it ({@link #addShownIn}).
	 */
	public boolean shown(Waypoint waypoint) {
		if (!waypoint.visible) {
			return false;
		}
		if (this.folders.hidden.isEmpty()) {
			return true;
		}
		return !this.folderHidden(this.folderKey(waypoint))
			&& (waypoint.original != null || this.showsIn(waypoint.dimension, waypoint.dimension));
	}

	/** {@link #shown} for the current world's store; a waypoint with no store loaded goes by its own setting. */
	public static boolean isShown(Waypoint waypoint) {
		WaypointStore store = get();
		return store == null ? waypoint.visible : store.shown(waypoint);
	}

	/** Whether a waypoint shows on one of the three places: it's {@link #shown}, and set to show there. */
	public boolean shownOn(Waypoint waypoint, Waypoint.Surface surface) {
		return waypoint.showsOn(surface) && this.shown(waypoint);
	}

	/** {@link #shownOn} for the current world's store; a waypoint with no store loaded goes by its own settings. */
	public static boolean isShownOn(Waypoint waypoint, Waypoint.Surface surface) {
		return waypoint.showsOn(surface) && isShown(waypoint);
	}

	/**
	 * Whether a waypoint stands in the world as well as on the maps, where it's shown at all: every
	 * one but the portal pins, which the player can keep to the maps.
	 */
	public static boolean inWorld(Waypoint waypoint) {
		return !waypoint.kind.isPortal() || Settings.get().portalMarkersInWorld;
	}

	/**
	 * Whether a waypoint is near enough to the player to show in the world and on the minimap, by
	 * the waypoint distance setting; the map shows every waypoint. Deaths, temporary waypoints and
	 * the bed show at any distance: there are only a few, and they're the ones players head back to.
	 */
	public static boolean isNear(Waypoint waypoint, Entity player) {
		int limit = Settings.get().waypointDistance;
		if (limit <= 0 || waypoint.kind == Waypoint.Kind.DEATH || waypoint.kind == Waypoint.Kind.TEMPORARY || waypoint.kind == Waypoint.Kind.BED) {
			return true;
		}
		return waypoint.distanceTo(player.getX(), player.getY(), player.getZ()) <= limit;
	}

	/** Adds a waypoint to the map in use in its dimension. */
	public void add(Waypoint waypoint) {
		this.onMapInUse(waypoint);
		this.waypoints.add(waypoint);
		if (waypoint.kind == Waypoint.Kind.DEATH) {
			List<Waypoint> deaths = new ArrayList<>(this.waypoints.stream().filter(w -> w.kind == Waypoint.Kind.DEATH).toList());
			deaths.sort(Comparator.comparingLong(w -> w.created));
			for (int i = 0; i < deaths.size() - DEATHS_KEPT; i++) {
				this.waypoints.remove(deaths.get(i));
			}
		}
		this.save();
		this.committed();
	}

	/**
	 * Adds several waypoints with one save, for an import. Death markers among them don't push
	 * older ones out; the next death trims them as usual.
	 */
	public void addAll(List<Waypoint> added) {
		if (!added.isEmpty()) {
			added.forEach(this::onMapInUse);
			this.waypoints.addAll(added);
			this.save();
			this.committed();
		}
	}

	void onMapInUse(Waypoint waypoint) {
		waypoint.map = Maps.noted(Maps.of(this.worldKey).active(waypoint.dimension));
	}

	/** The shown waypoints and the other maps' together, for changes that apply to all of them. */
	private List<Waypoint> everyWaypoint() {
		List<Waypoint> all = new ArrayList<>(this.waypoints);
		all.addAll(this.elsewhere);
		return all;
	}

	/** Deletes a waypoint. A portal pin stays behind, hidden, or the portal would get a new one. */
	public void remove(Waypoint waypoint) {
		if (waypoint.kind.isPortal()) {
			waypoint.deleted = true;
			this.save();
			this.committed();
		} else {
			this.forget(waypoint);
		}
	}

	/** Drops a waypoint for good. */
	void forget(Waypoint waypoint) {
		this.waypoints.remove(waypoint);
		this.save();
		this.committed();
	}

	/** Call after changing a waypoint in place. */
	public void changed() {
		this.save();
		this.committed();
	}

	/** After a change to the waypoints and its save: the revision moves on. */
	private void committed() {
		this.revision++;
	}

	/** What the waypoint list shows: the waypoints of the maps in use but hidden portal pins, then the waystones and the server's. */
	List<Waypoint> listed() {
		List<Waypoint> out = new ArrayList<>(this.all());
		out.addAll(this.outside());
		return out;
	}

	WaypointSnapshots snapshots() {
		return this.snapshots;
	}

	/**
	 * What addons read ({@link dev.diorama.api.Waypoints#all}): the store as it is now, the same
	 * list until something in it changes. Made again here, when read, if anything changed since.
	 */
	public List<dev.diorama.api.Waypoint> published() {
		this.snapshots.refresh();
		return this.snapshots.all();
	}

	/** One waypoint of {@link #published()} by its ID. */
	public Optional<dev.diorama.api.Waypoint> published(UUID id) {
		this.snapshots.refresh();
		return this.snapshots.get(id);
	}

	/** What {@link dev.diorama.api.Waypoints#revision} reads: moves whenever {@link #published()} would be another list. */
	public long publishedRevision() {
		this.snapshots.refresh();
		return this.snapshots.revision();
	}

	/** What an addon's edit that wasn't applied did. */
	public static EditResult notApplied() {
		return WaypointEdits.NOT_APPLIED;
	}

	/**
	 * An addon's batch ({@link dev.diorama.api.Waypoints#edit}), for the world it was checked to be
	 * for: every step checked, then all of it applied, then folders.json written once if it made
	 * folders and waypoints.json once. A batch that ends up changing nothing saves nothing and
	 * moves no revision.
	 *
	 * @throws IllegalArgumentException if a step names a waypoint addons can't change; nothing changed
	 */
	public EditResult apply(String by, WaypointBatch batch) {
		WaypointEdits.Applied applied = WaypointEdits.apply(this, by, batch);
		if (!applied.changed()) {
			return applied.result(true);
		}
		// The new folders go to disk with the waypoints: folders.json first, as any owed write of it does.
		this.foldersOwed |= applied.madeFolders();
		boolean saved = this.save();
		this.committed();
		return applied.result(saved);
	}

	/** Every waypoint ID in use here: the store's, on any map, the waystones' and the server's. */
	Set<UUID> ids() {
		Set<UUID> ids = new HashSet<>();
		for (Waypoint waypoint : this.waypoints) {
			ids.add(waypoint.id);
		}
		for (Waypoint waypoint : this.elsewhere) {
			ids.add(waypoint.id);
		}
		for (Waypoint waypoint : Waystones.all()) {
			ids.add(waypoint.id);
		}
		for (Waypoint waypoint : ServerWaypoints.all()) {
			ids.add(waypoint.id);
		}
		return ids;
	}

	/** Adds an addon's waypoint to the map in use in its dimension, unsaved: part of {@link #edit}. */
	void addEdited(Waypoint waypoint) {
		this.onMapInUse(waypoint);
		this.waypoints.add(waypoint);
	}

	/** Removes a waypoint for an addon, unsaved: part of {@link #edit}. */
	void removeEdited(Waypoint waypoint) {
		this.waypoints.remove(waypoint);
	}

	/**
	 * A waypoint an addon put in one of the player's folders: the folder is made if there's none of
	 * that name, unsaved, and the waypoint takes the folder's spelling. Part of {@link #edit}, which
	 * writes folders.json once for the batch. True if it made one.
	 */
	boolean useFolder(Waypoint waypoint) {
		if (waypoint.folder.isEmpty()) {
			return false;
		}
		boolean made = false;
		String spelled = this.folderName(waypoint.folder);
		if (spelled == null) {
			spelled = waypoint.folder.trim();
			this.folders.custom.add(spelled);
			made = true;
		}
		waypoint.folder = spelled;
		return made;
	}

	/**
	 * Reads the file one entry at a time, so a single bad entry costs only itself. If anything
	 * couldn't be read, the file is copied aside first: the next save rewrites it, and the copy
	 * keeps whatever was lost.
	 */
	private void load() {
		if (!Files.isRegularFile(this.file)) {
			return;
		}
		boolean damaged = false;
		Maps maps = Maps.of(this.worldKey);
		try (Reader reader = Files.newBufferedReader(this.file, StandardCharsets.UTF_8)) {
			JsonElement root = JsonParser.parseReader(reader);
			if (!root.isJsonArray()) {
				damaged = true;
			} else {
				for (JsonElement element : root.getAsJsonArray()) {
					try {
						Waypoint waypoint = normalise(GSON.fromJson(element, Waypoint.class));
						if (waypoint != null) {
							(Maps.id(waypoint.map).equals(maps.active(waypoint.dimension)) ? this.waypoints : this.elsewhere).add(waypoint);
						} else {
							damaged = true;
						}
					} catch (RuntimeException e) {
						damaged = true;
						Diorama.LOGGER.warn("Skipping a waypoint in {} that couldn't be read: {}", this.file, element, e);
					}
				}
			}
		} catch (Exception e) {
			damaged = true;
			Diorama.LOGGER.error("Couldn't read waypoints from {}", this.file, e);
		}
		if (damaged) {
			Path backup = this.file.resolveSibling("waypoints.json.unreadable-" + System.currentTimeMillis());
			try {
				Files.copy(this.file, backup);
				Diorama.LOGGER.warn("Kept a copy of the unreadable waypoints file at {}", backup);
			} catch (IOException e) {
				Diorama.LOGGER.error("Couldn't back up {}", this.file, e);
			}
		}
	}

	/** Fills in anything a hand-edited or older file left out; null if the entry is unusable. */
	private static @Nullable Waypoint normalise(@Nullable Waypoint waypoint) {
		if (waypoint == null || waypoint.dimension == null) {
			return null;
		}
		if (waypoint.id == null) {
			waypoint.id = UUID.randomUUID();
		}
		if (waypoint.name == null || waypoint.name.isBlank()) {
			waypoint.name = "Waypoint";
		}
		if (waypoint.initials == null) {
			waypoint.initials = "";
		}
		if (waypoint.icon == null) {
			waypoint.icon = "";
		}
		if (waypoint.kind == null) {
			waypoint.kind = Waypoint.Kind.MANUAL;
		}
		if (waypoint.folder == null) {
			waypoint.folder = "";
		}
		if (waypoint.map != null && waypoint.map.isEmpty()) {
			waypoint.map = null;
		}
		waypoint.normaliseShownOn();
		return waypoint;
	}

	private void loadFolders() {
		if (!Files.isRegularFile(this.foldersFile)) {
			return;
		}
		try (Reader reader = Files.newBufferedReader(this.foldersFile, StandardCharsets.UTF_8)) {
			Folders read = GSON.fromJson(reader, Folders.class);
			if (read != null) {
				// Drop blank and repeated names a hand edit might have left.
				Folders clean = new Folders();
				if (read.custom != null) {
					for (String name : read.custom) {
						if (name != null && !name.isBlank() && clean.custom.stream().noneMatch(n -> n.equalsIgnoreCase(name.trim()))) {
							clean.custom.add(name.trim());
						}
					}
				}
				if (read.hidden != null) {
					clean.hidden.addAll(read.hidden);
				}
				clean.sort = read.sort;
				clean.sortReversed = read.sortReversed;
				this.folders = clean;
			}
		} catch (Exception e) {
			Diorama.LOGGER.error("Couldn't read waypoint folders from {}", this.foldersFile, e);
		}
	}

	/** Writes folders.json; false if the disk refused, which is logged. */
	private boolean saveFolders() {
		try {
			AtomicFiles.write(this.foldersFile, writer -> GSON.toJson(this.folders, writer));
			folderSaves++;
			this.foldersOwed = false;
			return true;
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.error("Couldn't save waypoint folders to {}", this.foldersFile, e);
			this.foldersOwed = true;
			return false;
		}
	}

	/**
	 * Writes to a temporary file and moves it over the old one, so a crash can't leave half a file.
	 * Writes folders.json first if an earlier write of it failed. False if the disk refused either,
	 * which is logged.
	 */
	private boolean save() {
		boolean folders = !this.foldersOwed || this.saveFolders();
		return this.saveWaypoints() && folders;
	}

	private boolean saveWaypoints() {
		try {
			AtomicFiles.write(this.file, writer ->
				GSON.toJson(this.everyWaypoint().stream().filter(w -> w.kind != Waypoint.Kind.TEMPORARY).toList(), writer));
			saves++;
			return true;
		} catch (IOException | RuntimeException e) {
			// Gson wraps writer failures (a full disk, say) in unchecked exceptions.
			Diorama.LOGGER.error("Couldn't save waypoints to {}", this.file, e);
			return false;
		}
	}
}
