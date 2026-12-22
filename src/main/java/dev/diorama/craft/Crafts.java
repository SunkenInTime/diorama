package dev.diorama.craft;

import dev.diorama.Diorama;
import dev.diorama.bake.BlockLooks;
import dev.diorama.compat.CreateTrains;
import dev.diorama.render.MapLevel;
import dev.diorama.render.MapViewport;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/**
 * The moving crafts on one dimension's map: built structures that fly or roll around the world,
 * from whichever {@link Source}s are registered (trains, windmills, pistons, airships), drawn over the
 * tiles as their own blocks, live as they move, each with its shadow on the ground.
 * {@link CraftPainter} draws them.
 *
 * <p>A craft that stops and then leaves the client's view, because the player flew off without
 * it, stays on the map where it was left, and is saved with the map so it's still there next
 * time. It's dropped once the player comes back near and it isn't there, or, for a train's
 * carriage, once Create says it stands somewhere else ({@link FarTrains}).
 */
public final class Crafts {
	/** Ticks between reading a live craft's blocks again, in case they changed. */
	private static final int READ_EVERY = 600;
	/** Ticks between two reads of a craft whose blocks keep changing, like a ship being built on. */
	private static final int READ_CHANGED_AFTER = 10;
	/** Ticks after the last frame a map drew crafts that live re-reads stay active. */
	private static final int DRAW_WINDOW = 20;
	/** Ticks a craft has to stand still before it stays on the map once out of view. */
	private static final int PARK_AFTER = 100;
	/** Blocks a craft's origin has to move to count as moving. */
	private static final double STILL = 0.25;
	/** Within this many blocks (across) of a parked craft the client would see it, if it were there. */
	private static final double NEAR = 48;
	/** Ticks the player has to be near a parked craft that doesn't show up before it's dropped. */
	private static final int GONE_AFTER = 100;
	private static final int SAVE_EVERY = 1200;
	/** Ticks between looking whether parked carriages still stand where Create says its trains are: as often as it says. */
	private static final int TRAINS_EVERY = 5;
	/** Blocks a train's wheel may be outside a parked craft's box and still be taken for standing in it. */
	private static final int WHEEL_SLACK = 1;

	/** Where crafts come from: a mod that moves built structures around the world. */
	public interface Source {
		/** The crafts the client has in this level now. Client thread, every tick. */
		List<Body> bodies(ClientLevel level);
	}

	private static final List<Source> SOURCES = new CopyOnWriteArrayList<>();

	/** Adds a source of crafts, for every map from now on. */
	public static void register(Source source) {
		SOURCES.add(source);
	}

	private final ClientLevel level;
	/** Told the world box of the blocks a craft took out of the world or put back. */
	private final Consumer<int[]> worldChanged;
	private final @Nullable Path file;
	private final Map<UUID, Craft> crafts = new HashMap<>();
	private final CraftPainter painter;
	private @Nullable CompletableFuture<List<CraftFile.Saved>> loading;
	private boolean dirty;
	private long savedAt;
	private long lastTick;
	/** Tick of the last {@link #draw}, or -1 before any map has drawn crafts. */
	private volatile long lastDrawnTick = -1;

	/**
	 * {@code worldChanged} hears where a craft came out of the world or went back into it. A
	 * craft can be assembled from the world's blocks and leave them again when it's taken apart,
	 * and the map isn't always told of those block changes, so it looks again there.
	 */
	public Crafts(ClientLevel level, MapLevel ground, @Nullable Path folder, Consumer<int[]> worldChanged) {
		this.level = level;
		this.worldChanged = worldChanged;
		this.painter = new CraftPainter(ground);
		this.file = folder == null ? null : folder.resolve("crafts.bin");
		if (this.file != null) {
			Path from = this.file;
			this.loading = CompletableFuture.supplyAsync(() -> CraftFile.read(from), CraftPainter.BAKER).exceptionally(e -> {
				Diorama.LOGGER.warn("Couldn't read the parked crafts from {}", from, e);
				return List.of();
			});
		}
	}

	/** Keeps the crafts in step with the level. Client thread, every tick. */
	public void tick(@Nullable Entity viewer, long tick) {
		this.lastTick = tick;
		BlockLooks looks = BlockLooks.get();
		if (looks == null) {
			return;
		}
		this.restore(tick);
		boolean shown = this.lastDrawnTick >= 0 && tick - this.lastDrawnTick <= DRAW_WINDOW;
		Set<UUID> live = new HashSet<>();
		List<Body> bodies = new ArrayList<>();
		for (Source source : SOURCES) {
			bodies.addAll(source.bodies(this.level));
		}
		for (Body body : bodies) {
			live.add(body.id());
			Craft craft = this.crafts.computeIfAbsent(body.id(), Craft::new);
			// What was saved has no body's coordinates, so it's read again before it's placed.
			boolean back = craft.parked;
			if (back) {
				craft.parked = false;
				craft.needsRead = true;
				this.dirty = true;
			}
			craft.body = body;
			craft.nearSince = -1;
			if ((tick + (craft.id.hashCode() & 0x7FFFFFFF)) % READ_EVERY == 0) {
				craft.readDue = true;
			}
			// Re-reading a craft's blocks scans its chunks on the client thread; skip periodic and
			// edit-driven re-reads while moving with no map showing crafts, catching up once one opens or it settles.
			boolean canRead = shown || craft.settled;
			boolean need = craft.blocks == null || craft.needsRead && (back || tick - craft.readAt >= READ_CHANGED_AFTER);
			boolean due = canRead && craft.readDue && tick - craft.readAt >= READ_CHANGED_AFTER;
			boolean changed = canRead && body.version() != craft.version && tick - craft.readAt >= READ_CHANGED_AFTER;
			double[] prevCenter = craft.posed && craft.blocks != null ? craft.center(craft.pose) : null;
			if (need || due || changed) {
				this.reread(craft, body, looks, tick, false);
			}
			if (craft.blocks != null && !craft.needsRead && body.pose(craft.blocks.min(), 1, craft.pose)) {
				double[] nextCenter = craft.center(craft.pose);
				if (prevCenter != null) {
					double dx = nextCenter[0] - prevCenter[0];
					double dy = nextCenter[1] - prevCenter[1];
					double dz = nextCenter[2] - prevCenter[2];
					craft.vx = dx;
					craft.vy = dy;
					craft.vz = dz;
					craft.speed = Math.sqrt(dx * dx + dy * dy + dz * dz);
				} else {
					craft.vx = 0;
					craft.vy = 0;
					craft.vz = 0;
					craft.speed = 0;
				}
				if (!craft.posed || distance(craft.pose, craft.anchor) > STILL) {
					System.arraycopy(craft.pose, 0, craft.anchor, 0, 3);
					craft.movedAt = tick;
					if (craft.settled) {
						craft.settled = false;
						this.dirty = true;
					}
				}
				craft.posed = true;
				if (!craft.settled && tick - craft.movedAt >= PARK_AFTER) {
					craft.settled = true;
					this.dirty = true;
					if (body.version() != craft.version || craft.readDue) {
						this.reread(craft, body, looks, tick, true);
					}
				}
				if (!craft.announced) {
					craft.announced = true;
					this.worldChanged.accept(craft.box(craft.pose));
				}
			}
		}
		Iterator<Craft> it = this.crafts.values().iterator();
		while (it.hasNext()) {
			Craft craft = it.next();
			if (live.contains(craft.id)) {
				continue;
			}
			if (craft.body != null) {
				// Just left the client's view: keep it where it stopped, or let it go if it was moving.
				// Don't re-read here: a dropped Sable plot may already have empty chunks on the client.
				craft.body = null;
				if (!craft.posed || craft.blocks == null || tick - craft.movedAt < PARK_AFTER) {
					if (craft.posed) {
						this.worldChanged.accept(craft.box(craft.pose));
					}
					craft.close();
					it.remove();
					continue;
				}
				craft.parked = true;
				craft.speed = 0;
				craft.vx = 0;
				craft.vy = 0;
				craft.vz = 0;
				craft.nearSince = -1;
				this.dirty = true;
			}
			if (craft.parked && viewer != null) {
				double[] c = craft.center(craft.pose);
				double dx = c[0] - viewer.getX();
				double dz = c[2] - viewer.getZ();
				if (dx * dx + dz * dz < NEAR * NEAR) {
					if (craft.nearSince < 0) {
						craft.nearSince = tick;
					} else if (tick - craft.nearSince > GONE_AFTER) {
						this.worldChanged.accept(craft.box(craft.pose));
						craft.close();
						it.remove();
						this.dirty = true;
					}
				} else {
					craft.nearSince = -1;
				}
			}
		}
		if (tick % TRAINS_EVERY == 0 && CreateTrains.known()) {
			this.trainsLeft();
		}
		if (this.dirty && tick - this.savedAt >= SAVE_EVERY) {
			this.savedAt = tick;
			this.save(tick, false);
		}
	}

	/**
	 * Drops the parked carriages that have left: Create says where its trains are while the full
	 * map is open, and a carriage that has driven off since it was parked is drawn where it is now.
	 * A carriage Create gives no place for keeps its picture, as does anything that isn't one.
	 */
	private void trainsLeft() {
		String here = this.level.dimension().identifier().toString();
		for (CreateTrains.Carriage carriage : CreateTrains.carriages()) {
			Craft craft = this.crafts.get(carriage.craft());
			if (craft == null || !craft.parked || craft.blocks == null || carriage.dimension().equals(here) && holds(craft, carriage)) {
				continue;
			}
			this.worldChanged.accept(craft.box(craft.pose));
			craft.close();
			this.crafts.remove(carriage.craft());
			this.dirty = true;
		}
	}

	/** Whether this carriage of a far train is parked on the map where it stands, so it needs no marker. */
	boolean parkedAt(CreateTrains.Carriage carriage) {
		Craft craft = this.crafts.get(carriage.craft());
		return craft != null && craft.parked && craft.blocks != null && holds(craft, carriage);
	}

	/** Whether both outer wheels of a carriage are in a craft's box where it was parked. */
	private static boolean holds(Craft craft, CreateTrains.Carriage carriage) {
		int[] box = craft.box(craft.pose);
		return within(box, carriage.first()) && within(box, carriage.second());
	}

	private static boolean within(int[] box, net.minecraft.world.phys.Vec3 at) {
		return at.x >= box[0] - WHEEL_SLACK && at.x <= box[3] + 1 + WHEEL_SLACK
			&& at.y >= box[1] - WHEEL_SLACK && at.y <= box[4] + 1 + WHEEL_SLACK
			&& at.z >= box[2] - WHEEL_SLACK && at.z <= box[5] + 1 + WHEEL_SLACK;
	}

	private static double distance(double[] pose, double[] anchor) {
		double dx = pose[0] - anchor[0];
		double dy = pose[1] - anchor[1];
		double dz = pose[2] - anchor[2];
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	private void restore(long tick) {
		if (this.loading == null || !this.loading.isDone()) {
			return;
		}
		List<CraftFile.Saved> saved = this.loading.getNow(List.of());
		this.loading = null;
		for (CraftFile.Saved s : saved) {
			Body.Blocks blocks = s.decode(this.level);
			if (blocks == null || this.crafts.containsKey(s.id())) {
				continue;
			}
			Craft craft = new Craft(s.id());
			craft.blocks = blocks;
			craft.states = CraftFile.states(blocks.blocks());
			System.arraycopy(s.pose(), 0, craft.pose, 0, 12);
			craft.posed = true;
			craft.parked = true;
			craft.movedAt = tick - PARK_AFTER;
			this.crafts.put(s.id(), craft);
		}
		if (!saved.isEmpty() && Diorama.DEBUG) {
			Diorama.LOGGER.info("Restored {} parked crafts", saved.size());
		}
	}

	private void reread(Craft craft, Body body, BlockLooks looks, long tick, boolean updatePose) {
		craft.readAt = tick;
		Body.Blocks read = body.read(looks);
		// A read that failed is asked again, not taken for the new version.
		if (read == null) {
			return;
		}
		boolean minChanged = craft.blocks != null && !java.util.Arrays.equals(read.min(), craft.blocks.min());
		boolean changed = craft.blocks == null || !read.blocks().looksLike(craft.blocks.blocks(), looks) || minChanged;
		// Keep blocks and pose coherent whenever the grid origin shifts or the caller won't re-pose after.
		if (changed && (updatePose || craft.posed && minChanged)) {
			double[] nextPose = new double[12];
			if (!body.pose(read.min(), 1, nextPose)) {
				return;
			}
			System.arraycopy(nextPose, 0, craft.pose, 0, 12);
		}
		craft.version = body.version();
		craft.readDue = false;
		craft.needsRead = false;
		if (changed) {
			craft.blocks = read;
			craft.states = CraftFile.states(read.blocks());
			this.dirty = true;
		}
	}

	/** Writes the crafts that would stay on the map if the player left now: on the baker thread, unless {@code now}. */
	private void save(long tick, boolean now) {
		if (this.file == null || this.loading != null) {
			return;
		}
		this.dirty = false;
		List<CraftFile.Saved> keep = new ArrayList<>();
		for (Craft craft : this.crafts.values()) {
			if (craft.blocks != null && craft.posed && (craft.parked || tick - craft.movedAt >= PARK_AFTER)) {
				keep.add(CraftFile.Saved.of(craft.id, craft.pose, craft.blocks, craft.states));
			}
		}
		// On the baker thread either way, so two writes never overlap.
		Path file = this.file;
		CompletableFuture<Void> written = CompletableFuture.runAsync(() -> CraftFile.write(file, keep), CraftPainter.BAKER);
		if (now) {
			written.join();
		}
	}

	/**
	 * Frees the textures on the client thread and saves parked crafts asynchronously on
	 * {@link CraftPainter#BAKER}, returning a future that completes once the file is written.
	 */
	public CompletableFuture<Void> closeAsync(long tick) {
		List<CraftFile.Saved> keep = new ArrayList<>();
		Set<UUID> liveIds = new HashSet<>();
		for (Craft craft : this.crafts.values()) {
			liveIds.add(craft.id);
			if (craft.blocks != null && craft.posed && (craft.parked || tick - craft.movedAt >= PARK_AFTER)) {
				keep.add(CraftFile.Saved.of(craft.id, craft.pose, craft.blocks, craft.states));
			}
		}
		for (Craft craft : this.crafts.values()) {
			craft.close();
		}
		this.crafts.clear();
		if (this.file == null) {
			this.loading = null;
			return CompletableFuture.completedFuture(null);
		}
		Path file = this.file;
		CompletableFuture<List<CraftFile.Saved>> loading = this.loading;
		this.loading = null;
		boolean wasDirty = this.dirty;
		this.dirty = false;
		if (loading != null) {
			if (!wasDirty && keep.isEmpty() && liveIds.isEmpty()) {
				return loading.thenRun(() -> {
				});
			}
			return loading.thenAcceptAsync(saved -> {
				List<CraftFile.Saved> merged = new ArrayList<>(keep);
				for (CraftFile.Saved s : saved) {
					if (!liveIds.contains(s.id())) {
						merged.add(s);
					}
				}
				CraftFile.write(file, merged);
			}, CraftPainter.BAKER);
		}
		return CompletableFuture.runAsync(() -> CraftFile.write(file, keep), CraftPainter.BAKER);
	}

	/** Saves and frees the textures. Client thread. */
	public void close(long tick) {
		this.closeAsync(tick).join();
	}

	/** Whether the map has this craft, live or parked. */
	public boolean has(UUID id) {
		return this.crafts.containsKey(id);
	}

	/** The blocks of a craft whose picture of them is drawn on the map now, or null. Client thread. */
	public Body.@Nullable Blocks shown(UUID id) {
		Craft craft = this.crafts.get(id);
		if (craft == null || craft.blocks == null || craft.texture == null || craft.pending != null
			|| craft.imageFrom == null || craft.imageFrom.blocks() != craft.blocks.blocks()) {
			return null;
		}
		return craft.blocks;
	}

	/** Draws the crafts and their shadows over a view of the map. Render thread. */
	public void draw(GuiGraphicsExtractor graphics, MapViewport.View view, float partialTick, float opacity) {
		this.lastDrawnTick = this.lastTick;
		this.painter.draw(graphics, view, this.crafts.values(), partialTick, opacity);
	}
}
