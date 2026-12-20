package dev.diorama.render;

import dev.diorama.render.gpu.MapCanvas;
import dev.diorama.render.gpu.MapTexture;
import dev.diorama.render.gpu.Sampling;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
//? if >=1.21.6 {
import org.joml.Vector2f;
//?} else {
/*import org.joml.Matrix4f;
import org.joml.Vector3f;
*///?}

/**
 * Where the radar draws its icons: fills, game texture blits and the mod's own textures, each in
 * the GUI's current pose. A direct batch draws each one straight away. A batched one collects a
 * crowd of icons and draws them in a few draw calls instead of a handful per icon, which a mob farm
 * on the map turns into thousands a frame.
 *
 * <p>Batching keeps the picture: icons that overlap still draw in their order, and each icon's own
 * pieces still draw in theirs. Icons are put in layers, each one layer above the highest earlier
 * icon it overlaps, so no two icons in a layer overlap. Within a layer, the icons' pieces draw in
 * runs (an icon's first run of pieces of one texture, then its second, and so on), and pieces of
 * the same run and texture from different icons draw together, which only reorders pieces that
 * don't overlap. Items, which only the game's item renderer draws, are a run of their own: they
 * draw after the runs before them in their layer and before the runs after.
 *
 * <p>A measuring batch draws nothing: it only records where an icon's pieces would go, so the
 * round minimap can leave off icons that would cross its rim.
 *
 * <p>Batches that record are kept between frames with their arrays, so a crowd on the radar doesn't
 * grow them afresh every frame: {@link #draw()} ends a batch and hands it back. Don't touch one
 * after its draw.
 */
public final class IconBatch {
	/**
	 * The grid that finds overlaps, in GUI pixels per cell, and about the most cells it has; icons
	 * spread over a big screen get bigger cells. Coarser is cheaper and only adds layers.
	 */
	private static final float CELL = 2;
	private static final int MAX_CELLS = 1 << 16;
	/** The grid's storage, kept between frames, generation-stamped to avoid 256 KB Arrays.fill clears. Render thread only. */
	private static int[] grid = new int[0];
	private static int gridGen = 1;
	/** Below this icon count, exact O(N^2) AABB overlap stays in L1 cache and beats a 256 KB spatial grid. */
	private static final int PAIRWISE_LIMIT = 64;
	/**
	 * Recording batches handed back by {@link #draw()}, to be used again, apart from measuring ones,
	 * whose arrays only ever hold one icon. Render thread only.
	 */
	private static final ArrayDeque<IconBatch> SPARE = new ArrayDeque<>();
	private static final ArrayDeque<IconBatch> SPARE_MEASURING = new ArrayDeque<>();
	/**
	 * A kept batch whose arrays hold more than this many quads, and more than four times what its
	 * last frame needed, lets them go, so one huge crowd doesn't hold its memory for good.
	 */
	private static final int KEEP_QUADS = 4096;

	private GuiGraphicsExtractor graphics;
	/** Whether pieces are recorded rather than drawn as they come. */
	private final boolean batched;
	/** Whether recorded pieces are never drawn. */
	private final boolean measuring;
	// Per quad: its four corners (x y z, already in GUI coordinates), UVs, colour, texture and run.
	private float[] xyz = new float[0];
	private float[] uvs = new float[0];
	private int[] colors = new int[0];
	private int[] textureIds = new int[0];
	private int[] runs = new int[0];
	private int quads;
	/** Index 0 is "no texture"; each texture is an Identifier or a MapTexture with its sampling. */
	private final List<Object> textures = new ArrayList<>();
	private final Map<Object, Integer> textureIndex = new HashMap<>();
	/** The first quad of each finished icon, then the end of the last one (primitive array to avoid boxing). */
	private int[] iconStarts = new int[64];
	private int iconCount;
	private int run;
	private int lastTexture = -1;
	//? if >=1.21.6 {
	private final Vector2f at = new Vector2f();
	//?} else {
	/*private final Vector3f at = new Vector3f();
	*///?}
	// Scratch for draw(): the quads' order, each icon's bounds and layer, and one draw's quads.
	private long[] order = new long[0];
	private float[] bounds = new float[0];
	private int[] layers = new int[0];
	private float[] groupXyz = new float[0];
	private float[] groupUvs = new float[0];
	private int[] groupColors = new int[0];

	private record SampledTexture(MapTexture texture, Sampling sampling) {
	}

	/** An item, its 16-pixel square at (x, y) scaled by {@code scale}; its icon, run, and the quads before it. */
	private record ItemDraw(ItemStack stack, float x, float y, float scale, int icon, int run, int quadsBefore) {
	}

	private final List<ItemDraw> items = new ArrayList<>();
	private int itemsDrawn;

	private IconBatch(GuiGraphicsExtractor graphics, boolean batched, boolean measuring) {
		this.graphics = graphics;
		this.batched = batched;
		this.measuring = measuring;
		this.textures.add(null);
	}

	/** Draws everything as it comes. */
	public static IconBatch direct(GuiGraphicsExtractor graphics) {
		return new IconBatch(graphics, false, false);
	}

	/** Collects icons until {@link #draw()}. */
	public static IconBatch batched(GuiGraphicsExtractor graphics) {
		return kept(graphics, false);
	}

	/** Draws nothing; see {@link #inside} and {@link #clear}. End it with {@link #draw()} all the same, to hand it back. */
	public static IconBatch measuring(GuiGraphicsExtractor graphics) {
		return kept(graphics, true);
	}

	private static IconBatch kept(GuiGraphicsExtractor graphics, boolean measuring) {
		IconBatch batch = (measuring ? SPARE_MEASURING : SPARE).poll();
		if (batch == null) {
			return new IconBatch(graphics, true, measuring);
		}
		batch.graphics = graphics;
		return batch;
	}

	/** Empties a recording batch and keeps it for the next one; it held {@code used} quads. */
	private void handBack(int used) {
		this.clear();
		this.textures.clear();
		this.textures.add(null);
		this.textureIndex.clear();
		this.itemsDrawn = 0;
		this.graphics = null;
		if (this.colors.length > KEEP_QUADS && this.colors.length > used * 4) {
			this.xyz = new float[0];
			this.uvs = new float[0];
			this.colors = new int[0];
			this.textureIds = new int[0];
			this.runs = new int[0];
			this.order = new long[0];
			this.bounds = new float[0];
			this.layers = new int[0];
			this.groupXyz = new float[0];
			this.groupUvs = new float[0];
			this.groupColors = new int[0];
		}
		(this.measuring ? SPARE_MEASURING : SPARE).push(this);
	}

	public GuiGraphicsExtractor graphics() {
		return this.graphics;
	}

	/** A solid rectangle in the current pose, retaining fractional map positions. */
	public void fill(float x0, float y0, float x1, float y1, int argb) {
		if (!this.batched) {
			MapCanvas.of(this.graphics).solid(new float[] {x0, y0, x0, y1, x1, y1, x1, y0}, argb);
			return;
		}
		this.add(0, x0, y0, x1, y1, 0, 0, 0, 0, argb);
	}

	/** {@link MapCanvas#blit}: a {@code w} x {@code h} rectangle of a game texture at (u, v), drawn at (x, y) the same size. */
	public void blit(Identifier texture, int x, int y, int u, int v, int w, int h, int texW, int texH, int argb) {
		this.blit(texture, x, y, u, v, w, h, texW, texH, argb, false);
	}

	/** {@link #blit}, flipped left to right when {@code mirrored}. */
	public void blit(Identifier texture, int x, int y, int u, int v, int w, int h, int texW, int texH, int argb, boolean mirrored) {
		float u0 = (float) (mirrored ? u + w : u) / texW;
		float u1 = (float) (mirrored ? u : u + w) / texW;
		if (!this.batched) {
			if (!mirrored) {
				MapCanvas.of(this.graphics).blit(texture, x, y, u, v, w, h, texW, texH, argb);
				return;
			}
			// The game's own blit can't flip: one quad, its corners placed the way a batch places them.
			float[] xyz = new float[12];
			this.place(x, y, xyz, 0);
			this.place(x, y + h, xyz, 3);
			this.place(x + w, y + h, xyz, 6);
			this.place(x + w, y, xyz, 9);
			float v0 = (float) v / texH;
			float v1 = (float) (v + h) / texH;
			float[] uvs = {u0, v0, u0, v1, u1, v1, u1, v0};
			MapCanvas.of(this.graphics).blits(texture, xyz, uvs, new int[] {argb}, 1);
			return;
		}
		this.add(this.textureId(texture), x, y, x + w, y + h, u0, (float) v / texH, u1, (float) (v + h) / texH, argb);
	}

	/** {@link MapCanvas#rect}: an axis-aligned rectangle of one of the mod's textures. */
	public void rect(MapTexture texture, Sampling sampling, float x0, float y0, float x1, float y1, float u0, float v0, float u1, float v1, int argb) {
		if (!this.batched) {
			MapCanvas.of(this.graphics).rect(texture, sampling, x0, y0, x1, y1, u0, v0, u1, v1, argb);
			return;
		}
		this.add(this.textureId(new SampledTexture(texture, sampling)), x0, y0, x1, y1, u0, v0, u1, v1, argb);
	}

	/** {@link MapCanvas#playerFace}. Batched icons never carry faces, so a batch draws one straight away. */
	public void playerFace(AbstractClientPlayer player, int x, int y, int size, int argb) {
		if (this.measuring) {
			this.add(0, x, y, x + size, y + size, 0, 0, 0, 0, argb);
			return;
		}
		MapCanvas.of(this.graphics).playerFace(player, x, y, size, argb);
	}

	/** Whether every corner of every piece recorded since {@link #clear} is inside the circle. */
	public boolean inside(Circle circle) {
		return this.insideSince(0, circle);
	}

	/** Current quad count, for {@link #insideSince} and {@link #rollback} on a round view. */
	public int markQuads() {
		return this.quads;
	}

	/** Current item draw count, for {@link #rollback} on a round view. */
	public int markItems() {
		return this.items.size();
	}

	/** Whether every corner of every quad recorded from {@code fromQuad} onward is inside {@code circle}. */
	public boolean insideSince(int fromQuad, Circle circle) {
		float[] xyz = this.xyz;
		for (int p = fromQuad * 4, end = this.quads * 4; p < end; p++) {
			if (!circle.contains(xyz[p * 3], xyz[p * 3 + 1])) {
				return false;
			}
		}
		return true;
	}

	/** Discards all quads and items recorded since {@code quadMark}/{@code itemMark} (before {@link #endIcon}). */
	public void rollback(int quadMark, int itemMark) {
		this.quads = quadMark;
		while (this.items.size() > itemMark) {
			this.items.remove(this.items.size() - 1);
		}
		this.run = 0;
		this.lastTexture = -1;
	}

	/** Forgets everything recorded, to measure the next icon. */
	public void clear() {
		this.quads = 0;
		this.iconStarts[0] = 0;
		this.iconCount = 0;
		this.run = 0;
		this.lastTexture = -1;
		this.items.clear();
	}

	/**
	 * An item, its 16-pixel square at (x, y) scaled by {@code scale}, through the game's item
	 * renderer. Unlike the other pieces, (x, y) is in the pose the batch is drawn in, not the
	 * current one: pop back to it before calling.
	 */
	public void item(ItemStack stack, float x, float y, float scale) {
		if (this.measuring) {
			// Inside its slot, whose frame is measured.
			return;
		}
		if (!this.batched) {
			this.drawItem(stack, x, y, scale);
			return;
		}
		// A run of its own, and whatever comes after it in this icon (a caret) another.
		this.run++;
		this.items.add(new ItemDraw(stack, x, y, scale, this.iconCount, this.run, this.quads));
		this.run++;
		this.lastTexture = -1;
	}

	/** An item as {@link #item} places it, drawn now: under everything a batch holds. */
	public void itemUnder(ItemStack stack, float x, float y, float scale) {
		if (!this.measuring) {
			this.drawItem(stack, x, y, scale);
		}
	}

	private void drawItem(ItemStack stack, float x, float y, float scale) {
		GuiGraphicsExtractor graphics = this.graphics;
		graphics.pose().pushMatrix();
		graphics.pose().translate(x, y);
		graphics.pose().scale(scale);
		//? if <1.21.6 {
		/*// Every item drew at the same depth, and items test and write depth: each later one goes a
		// step nearer, so an earlier block item doesn't hide part of a later item over it. (The
		// icons' own pieces don't test depth, so they cover items in their order anyway.)
		com.mojang.blaze3d.vertex.PoseStack pose = graphics.pose();
		pose.translate(0, 0, 10 * Math.min(this.itemsDrawn++, 800));
		*///?}
		//? if >=26.1 {
		graphics.item(stack, 0, 0);
		//?} else {
		/*graphics.renderItem(stack, 0, 0);
		*///?}
		graphics.pose().popMatrix();
	}

	/** Ends an icon: everything since the last call is one icon. */
	public void endIcon() {
		if (this.batched && this.quads > this.iconStarts[this.iconCount]) {
			int next = this.iconCount + 1;
			if (next == this.iconStarts.length) {
				this.iconStarts = Arrays.copyOf(this.iconStarts, this.iconStarts.length * 2);
			}
			this.iconStarts[next] = this.quads;
			this.iconCount = next;
		}
		this.run = 0;
		this.lastTexture = -1;
	}

	private int textureId(Object texture) {
		return this.textureIndex.computeIfAbsent(texture, key -> {
			this.textures.add(key);
			return this.textures.size() - 1;
		});
	}

	// The corners in the order MapCanvas.rect gives them, through the current pose the way the GUI's
	// own fills and blits put them through it.
	private void add(int texture, float x0, float y0, float x1, float y1, float u0, float v0, float u1, float v1, int argb) {
		if (this.quads == this.colors.length) {
			int n = Math.max(64, this.quads * 2);
			this.xyz = Arrays.copyOf(this.xyz, n * 12);
			this.uvs = Arrays.copyOf(this.uvs, n * 8);
			this.colors = Arrays.copyOf(this.colors, n);
			this.textureIds = Arrays.copyOf(this.textureIds, n);
			this.runs = Arrays.copyOf(this.runs, n);
		}
		if (this.lastTexture >= 0 && texture != this.lastTexture) {
			this.run++;
		}
		this.lastTexture = texture;
		int q = this.quads++;
		this.colors[q] = argb;
		this.textureIds[q] = texture;
		this.runs[q] = this.run;
		this.corner(q, 0, x0, y0, u0, v0);
		this.corner(q, 1, x0, y1, u0, v1);
		this.corner(q, 2, x1, y1, u1, v1);
		this.corner(q, 3, x1, y0, u1, v0);
	}

	private void corner(int q, int i, float x, float y, float u, float v) {
		this.place(x, y, this.xyz, (q * 4 + i) * 3);
		int t = (q * 4 + i) * 2;
		this.uvs[t] = u;
		this.uvs[t + 1] = v;
	}

	/** Puts (x, y) in the current pose at {@code xyz[p]}. */
	private void place(float x, float y, float[] xyz, int p) {
		//? if >=1.21.6 {
		Vector2f at = this.graphics.pose().transformPosition(x, y, this.at);
		xyz[p] = at.x;
		xyz[p + 1] = at.y;
		//?} else {
		/*Matrix4f pose = this.graphics.pose().last().pose();
		Vector3f at = pose.transformPosition(x, y, 0, this.at);
		xyz[p] = at.x;
		xyz[p + 1] = at.y;
		xyz[p + 2] = at.z;
		*///?}
	}

	/**
	 * Draws what was collected, in as few draws as the layers and textures allow, and ends the batch.
	 * Call it inside the same scissor as the icons.
	 */
	public void draw() {
		int used = this.quads;
		this.drawCollected();
		if (this.batched) {
			this.handBack(used);
		}
	}

	private void drawCollected() {
		this.endIcon();
		int icons = this.iconCount;
		if (this.measuring) {
			return;
		}
		if (!this.batched || icons == 0) {
			for (int i = 0; i < this.items.size(); i++) {
				ItemDraw item = this.items.get(i);
				this.drawItem(item.stack(), item.x(), item.y(), item.scale());
			}
			this.items.clear();
			return;
		}
		int[] layers = this.layers(icons);
		int maxLayer = 0;
		for (int i = 0; i < icons; i++) {
			if (layers[i] > maxLayer) {
				maxLayer = layers[i];
			}
		}
		int maxRun = 0;
		int quads = this.quads;
		for (int q = 0; q < quads; q++) {
			if (this.runs[q] > maxRun) {
				maxRun = this.runs[q];
			}
		}
		// Sort the quads by layer, run and texture, keeping their order otherwise, as one long each:
		// layer, run, texture and quad in 15, 8, 16 and 24 bits. A crowd too big for that (tens of
		// thousands of icons stacked on one spot) draws in its own order, a draw per texture change.
		boolean sorted = maxLayer <= 0x7FFF && maxRun <= 0xFF && this.textures.size() <= 0x10000 && quads <= 0x1000000;
		if (this.order.length < quads) {
			this.order = new long[this.colors.length];
		}
		long[] order = this.order;
		int[] starts = this.iconStarts;
		for (int icon = 0; icon < icons; icon++) {
			long layerBits = (long) layers[icon] << 48;
			for (int q = starts[icon], end = starts[icon + 1]; q < end; q++) {
				order[q] = sorted ? layerBits | (long) this.runs[q] << 40 | (long) this.textureIds[q] << 24 | q : q;
			}
		}
		if (sorted) {
			Arrays.sort(order, 0, quads);
		}
		// Each item's place among the quads: before the first quad of a later layer and run, or, unsorted, of a later quad.
		int itemCount = this.items.size();
		long[] itemKeys = null;
		Integer[] itemOrder = null;
		if (itemCount > 0) {
			itemKeys = new long[itemCount];
			itemOrder = new Integer[itemCount];
			for (int i = 0; i < itemCount; i++) {
				ItemDraw item = this.items.get(i);
				itemKeys[i] = sorted ? (long) layers[item.icon()] << 8 | item.run() : item.quadsBefore();
				itemOrder[i] = i;
			}
			long[] keysRef = itemKeys;
			Arrays.sort(itemOrder, (a, b) -> Long.compare(keysRef[a], keysRef[b]));
		}
		int nextItem = 0;
		MapCanvas canvas = MapCanvas.of(this.graphics);
		if (this.groupColors.length < quads) {
			this.groupXyz = new float[this.colors.length * 12];
			this.groupUvs = new float[this.colors.length * 8];
			this.groupColors = new int[this.colors.length];
		}
		// Kept between frames: the canvas copies what it keeps.
		float[] groupXyz = this.groupXyz;
		float[] groupUvs = this.groupUvs;
		int[] groupColors = this.groupColors;
		int start = 0;
		while (start < quads) {
			long place = sorted ? order[start] >>> 40 : order[start];
			while (nextItem < itemCount && (sorted ? itemKeys[itemOrder[nextItem]] < place : itemKeys[itemOrder[nextItem]] <= place)) {
				ItemDraw item = this.items.get(itemOrder[nextItem++]);
				this.drawItem(item.stack(), item.x(), item.y(), item.scale());
			}
			// Unsorted, a group of quads stops where the next item goes.
			long stop = !sorted && nextItem < itemCount ? itemKeys[itemOrder[nextItem]] : Long.MAX_VALUE;
			int texture0 = this.textureIds[quad(order[start], sorted)];
			int count = 0;
			for (int i = start; i < quads && (sorted ? order[i] >>> 24 == order[start] >>> 24 : this.textureIds[(int) order[i]] == texture0 && order[i] < stop); i++) {
				int q = quad(order[i], sorted);
				System.arraycopy(this.xyz, q * 12, groupXyz, count * 12, 12);
				System.arraycopy(this.uvs, q * 8, groupUvs, count * 8, 8);
				groupColors[count++] = this.colors[q];
			}
			Object texture = this.textures.get(texture0);
			if (texture == null) {
				canvas.solids(groupXyz, groupColors, count);
			} else if (texture instanceof Identifier id) {
				canvas.blits(id, groupXyz, groupUvs, groupColors, count);
			} else {
				SampledTexture sampled = (SampledTexture) texture;
				canvas.rects(sampled.texture(), sampled.sampling(), groupXyz, groupUvs, groupColors, count);
			}
			start += count;
		}
		while (nextItem < itemCount) {
			ItemDraw item = this.items.get(itemOrder[nextItem++]);
			this.drawItem(item.stack(), item.x(), item.y(), item.scale());
		}
		this.items.clear();
	}

	private static int quad(long key, boolean sorted) {
		return sorted ? (int) (key & 0xFFFFFF) : (int) key;
	}

	/** Each icon's layer: one above the highest earlier icon it overlaps. */
	private int[] layers(int icons) {
		if (this.layers.length < icons) {
			this.bounds = new float[icons * 8];
			this.layers = new int[icons * 2];
		}
		int[] layers = this.layers;
		if (icons <= 1) {
			if (icons == 1) {
				layers[0] = 0;
			}
			return layers;
		}
		float[] bounds = this.bounds;
		int[] starts = this.iconStarts;
		float[] xyz = this.xyz;
		float minX = Float.MAX_VALUE;
		float minY = Float.MAX_VALUE;
		float maxX = -Float.MAX_VALUE;
		float maxY = -Float.MAX_VALUE;
		for (int icon = 0; icon < icons; icon++) {
			float x0 = Float.MAX_VALUE;
			float y0 = Float.MAX_VALUE;
			float x1 = -Float.MAX_VALUE;
			float y1 = -Float.MAX_VALUE;
			for (int p = starts[icon] * 4, end = starts[icon + 1] * 4; p < end; p++) {
				float x = xyz[p * 3];
				float y = xyz[p * 3 + 1];
				if (x < x0) x0 = x;
				if (x > x1) x1 = x;
				if (y < y0) y0 = y;
				if (y > y1) y1 = y;
			}
			bounds[icon * 4] = x0;
			bounds[icon * 4 + 1] = y0;
			bounds[icon * 4 + 2] = x1;
			bounds[icon * 4 + 3] = y1;
			if (x0 < minX) minX = x0;
			if (y0 < minY) minY = y0;
			if (x1 > maxX) maxX = x1;
			if (y1 > maxY) maxY = y1;
		}
		if (icons <= PAIRWISE_LIMIT) {
			// Exact O(N^2) overlap check avoids touching a 256 KB spatial grid for typical mob counts.
			for (int icon = 0; icon < icons; icon++) {
				float ax0 = bounds[icon * 4];
				float ay0 = bounds[icon * 4 + 1];
				float ax1 = bounds[icon * 4 + 2];
				float ay1 = bounds[icon * 4 + 3];
				int layer = 0;
				for (int prev = 0; prev < icon; prev++) {
					int prevLayer = layers[prev];
					if (prevLayer >= layer
						&& ax0 <= bounds[prev * 4 + 2] && ax1 >= bounds[prev * 4]
						&& ay0 <= bounds[prev * 4 + 3] && ay1 >= bounds[prev * 4 + 1]) {
						layer = prevLayer + 1;
					}
				}
				layers[icon] = layer;
			}
			return layers;
		}
		float cell = Math.max(CELL, (float) Math.sqrt((maxX - minX) * (maxY - minY) / MAX_CELLS));
		int columns = (int) ((maxX - minX) / cell) + 1;
		int rows = (int) ((maxY - minY) / cell) + 1;
		int cells = columns * rows;
		if (grid.length < cells) {
			grid = new int[cells];
			gridGen = 1;
		} else if (++gridGen > 0x7FFF) {
			Arrays.fill(grid, 0);
			gridGen = 1;
		}
		int gen = gridGen;
		int genStamp = gen << 16;
		// Each entry packs (gen << 16) | (layer + 1), avoiding an Arrays.fill over the whole grid.
		int[] above = grid;
		for (int icon = 0; icon < icons; icon++) {
			int c0 = (int) ((bounds[icon * 4] - minX) / cell);
			int r0 = (int) ((bounds[icon * 4 + 1] - minY) / cell);
			int c1 = (int) ((bounds[icon * 4 + 2] - minX) / cell);
			int r1 = (int) ((bounds[icon * 4 + 3] - minY) / cell);
			int layer = 0;
			for (int r = r0; r <= r1; r++) {
				int rowBase = r * columns;
				for (int c = c0; c <= c1; c++) {
					int v = above[rowBase + c];
					if ((v >>> 16) == gen) {
						int prev = v & 0xFFFF;
						if (prev > layer) {
							layer = prev;
						}
					}
				}
			}
			layers[icon] = layer;
			int stamped = genStamp | Math.min(layer + 1, 0xFFFF);
			for (int r = r0; r <= r1; r++) {
				int rowBase = r * columns;
				for (int c = c0; c <= c1; c++) {
					above[rowBase + c] = stamped;
				}
			}
		}
		return layers;
	}
}
