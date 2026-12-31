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
import org.jspecify.annotations.Nullable;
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
 * <p>Where the canvas can draw solid pieces and a texture's in one draw ({@link MapCanvas#drawsIcons}),
 * an icon of one texture and solid pieces (a head: its frame and its face) is all one run, and it
 * goes in the same layer as the earlier icons of that texture it overlaps, since one draw keeps
 * their order: a pen of animals stacked on a few spots draws in one draw rather than a few a head.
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
	/** The grid's storage, kept between frames, and the texture of the icons on top in each cell. Render thread only. */
	private static int[] grid = new int[0];
	private static int[] gridTextures = new int[0];
	/** For tests: off, solid pieces and pictures never draw together. */
	public static volatile boolean drawTogether = true;
	/** For tests: how many draws the batches have made, and how many batches drew. Render thread. */
	public static long draws;
	public static long batches;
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
	/** The first quad of each finished icon, then the end of the last one. */
	private final List<Integer> iconStarts = new ArrayList<>(List.of(0));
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
	/** Each icon's one texture, 0 if it has none, or -1 for more than one or an item. */
	private int[] iconTextures = new int[0];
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
		for (int p = 0; p < this.quads * 4; p++) {
			if (!circle.contains(this.xyz[p * 3], this.xyz[p * 3 + 1])) {
				return false;
			}
		}
		return true;
	}

	/** Forgets everything recorded, to measure the next icon. */
	public void clear() {
		this.quads = 0;
		this.iconStarts.clear();
		this.iconStarts.add(0);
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
		this.items.add(new ItemDraw(stack, x, y, scale, this.iconStarts.size() - 1, this.run, this.quads));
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
		if (this.batched && this.quads > this.iconStarts.get(this.iconStarts.size() - 1)) {
			this.iconStarts.add(this.quads);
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
		int icons = this.iconStarts.size() - 1;
		if (this.measuring) {
			return;
		}
		if (!this.batched || icons == 0) {
			for (ItemDraw item : this.items) {
				this.drawItem(item.stack(), item.x(), item.y(), item.scale());
			}
			this.items.clear();
			return;
		}
		batches++;
		MapCanvas canvas = MapCanvas.of(this.graphics);
		int[] kinds = drawTogether && canvas.drawsIcons() ? this.iconTextures(icons) : null;
		int[] layers = this.layers(icons, kinds);
		int maxLayer = Arrays.stream(layers, 0, icons).max().orElse(0);
		int maxRun = Arrays.stream(this.runs, 0, this.quads).max().orElse(0);
		// Sort the quads by layer, run and texture, keeping their order otherwise, as one long each:
		// layer, run, texture and quad in 15, 8, 16 and 24 bits. A crowd too big for that (tens of
		// thousands of icons stacked on one spot) draws in its own order, a draw per texture change.
		boolean sorted = maxLayer <= 0x7FFF && maxRun <= 0xFF && this.textures.size() <= 0x10000 && this.quads <= 0x1000000;
		int quads = this.quads;
		if (this.order.length < quads) {
			this.order = new long[this.colors.length];
		}
		long[] order = this.order;
		for (int icon = 0; icon < icons; icon++) {
			// An icon of one texture is one run of it, its solid pieces among its picture's.
			boolean together = kinds != null && kinds[icon] >= 0;
			for (int q = this.iconStarts.get(icon); q < this.iconStarts.get(icon + 1); q++) {
				long run = together ? 0 : this.runs[q];
				long texture = together ? kinds[icon] : this.textureIds[q];
				order[q] = sorted ? (long) layers[icon] << 48 | run << 40 | texture << 24 | q : q;
			}
		}
		if (sorted) {
			Arrays.sort(order, 0, quads);
		}
		// Each item's place among the quads: before the first quad of a later layer and run, or, unsorted, of a later quad.
		long[] itemKeys = new long[this.items.size()];
		Integer[] itemOrder = new Integer[this.items.size()];
		for (int i = 0; i < itemKeys.length; i++) {
			ItemDraw item = this.items.get(i);
			itemKeys[i] = sorted ? (long) layers[item.icon()] << 8 | item.run() : item.quadsBefore();
			itemOrder[i] = i;
		}
		Arrays.sort(itemOrder, (a, b) -> Long.compare(itemKeys[a], itemKeys[b]));
		int nextItem = 0;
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
			while (nextItem < itemOrder.length && (sorted ? itemKeys[itemOrder[nextItem]] < place : itemKeys[itemOrder[nextItem]] <= place)) {
				ItemDraw item = this.items.get(itemOrder[nextItem++]);
				this.drawItem(item.stack(), item.x(), item.y(), item.scale());
			}
			// A group of quads stops where the next item goes. Sorted, it goes on past its layer and run
			// while the texture is the same: in the order sorted, so still drawn in theirs.
			long stop = nextItem < itemOrder.length ? itemKeys[itemOrder[nextItem]] : Long.MAX_VALUE;
			int texture0 = sorted ? texture(order[start]) : this.textureIds[(int) order[start]];
			int count = 0;
			boolean solids = false;
			for (int i = start; i < quads && (sorted ? texture(order[i]) == texture0 && order[i] >>> 40 <= stop : this.textureIds[(int) order[i]] == texture0 && order[i] < stop); i++) {
				int q = quad(order[i], sorted);
				System.arraycopy(this.xyz, q * 12, groupXyz, count * 12, 12);
				if (this.textureIds[q] == texture0) {
					System.arraycopy(this.uvs, q * 8, groupUvs, count * 8, 8);
				} else {
					// A solid piece among a picture's: off the texture, which the icon shader draws as its colour.
					Arrays.fill(groupUvs, count * 8, count * 8 + 8, -1);
					solids = true;
				}
				groupColors[count++] = this.colors[q];
			}
			Object texture = this.textures.get(texture0);
			if (texture == null) {
				canvas.solids(groupXyz, groupColors, count);
			} else if (texture instanceof Identifier id) {
				if (solids) {
					canvas.iconBlits(id, groupXyz, groupUvs, groupColors, count);
				} else {
					canvas.blits(id, groupXyz, groupUvs, groupColors, count);
				}
			} else {
				SampledTexture sampled = (SampledTexture) texture;
				if (solids) {
					canvas.iconRects(sampled.texture(), sampled.sampling(), groupXyz, groupUvs, groupColors, count);
				} else {
					canvas.rects(sampled.texture(), sampled.sampling(), groupXyz, groupUvs, groupColors, count);
				}
			}
			draws++;
			start += count;
		}
		while (nextItem < itemOrder.length) {
			ItemDraw item = this.items.get(itemOrder[nextItem++]);
			this.drawItem(item.stack(), item.x(), item.y(), item.scale());
		}
		this.items.clear();
	}

	private static int quad(long key, boolean sorted) {
		return sorted ? (int) (key & 0xFFFFFF) : (int) key;
	}

	private static int texture(long sortedKey) {
		return (int) (sortedKey >>> 24 & 0xFFFF);
	}

	/** {@link #iconTextures}, worked out for each icon. */
	private int[] iconTextures(int icons) {
		if (this.iconTextures.length < icons) {
			this.iconTextures = new int[icons * 2];
		}
		int[] kinds = this.iconTextures;
		for (int icon = 0; icon < icons; icon++) {
			int kind = 0;
			for (int q = this.iconStarts.get(icon); q < this.iconStarts.get(icon + 1); q++) {
				int texture = this.textureIds[q];
				if (texture != 0 && texture != kind) {
					if (kind != 0) {
						kind = -1;
						break;
					}
					kind = texture;
				}
			}
			kinds[icon] = kind;
		}
		for (ItemDraw item : this.items) {
			kinds[item.icon()] = -1;
		}
		return kinds;
	}

	/**
	 * Each icon's layer: one above the highest earlier icon it overlaps, found on a grid over the
	 * icons' bounds. With {@code kinds} (see {@link #iconTextures}), an icon of one texture goes in
	 * the same layer as the highest it overlaps if that is of the same texture; no two of different
	 * textures overlap in a layer still.
	 */
	private int[] layers(int icons, int @Nullable [] kinds) {
		if (this.layers.length < icons) {
			this.bounds = new float[icons * 8];
			this.layers = new int[icons * 2];
		}
		float[] bounds = this.bounds;
		float minX = Float.MAX_VALUE;
		float minY = Float.MAX_VALUE;
		float maxX = -Float.MAX_VALUE;
		float maxY = -Float.MAX_VALUE;
		for (int icon = 0; icon < icons; icon++) {
			float x0 = Float.MAX_VALUE;
			float y0 = Float.MAX_VALUE;
			float x1 = -Float.MAX_VALUE;
			float y1 = -Float.MAX_VALUE;
			for (int p = this.iconStarts.get(icon) * 4; p < this.iconStarts.get(icon + 1) * 4; p++) {
				x0 = Math.min(x0, this.xyz[p * 3]);
				x1 = Math.max(x1, this.xyz[p * 3]);
				y0 = Math.min(y0, this.xyz[p * 3 + 1]);
				y1 = Math.max(y1, this.xyz[p * 3 + 1]);
			}
			bounds[icon * 4] = x0;
			bounds[icon * 4 + 1] = y0;
			bounds[icon * 4 + 2] = x1;
			bounds[icon * 4 + 3] = y1;
			minX = Math.min(minX, x0);
			minY = Math.min(minY, y0);
			maxX = Math.max(maxX, x1);
			maxY = Math.max(maxY, y1);
		}
		float cell = Math.max(CELL, (float) Math.sqrt((maxX - minX) * (maxY - minY) / MAX_CELLS));
		int columns = (int) ((maxX - minX) / cell) + 1;
		int rows = (int) ((maxY - minY) / cell) + 1;
		if (grid.length < columns * rows) {
			grid = new int[columns * rows];
			gridTextures = new int[columns * rows];
		} else {
			Arrays.fill(grid, 0, columns * rows, 0);
		}
		// The layer above the highest icon touching each cell so far, so 0 where none has, and that
		// icon's texture: all the icons in that layer touching a cell have the same one.
		int[] above = grid;
		int[] aboveTextures = gridTextures;
		int[] layers = this.layers;
		for (int icon = 0; icon < icons; icon++) {
			int c0 = (int) ((bounds[icon * 4] - minX) / cell);
			int r0 = (int) ((bounds[icon * 4 + 1] - minY) / cell);
			int c1 = (int) ((bounds[icon * 4 + 2] - minX) / cell);
			int r1 = (int) ((bounds[icon * 4 + 3] - minY) / cell);
			int kind = kinds == null ? -1 : kinds[icon];
			int layer = 0;
			for (int r = r0; r <= r1; r++) {
				for (int c = c0; c <= c1; c++) {
					int top = above[r * columns + c];
					// Over one of its own texture, in its layer; over any other, above it.
					layer = Math.max(layer, kind >= 0 && top > 0 && aboveTextures[r * columns + c] == kind ? top - 1 : top);
				}
			}
			layers[icon] = layer;
			for (int r = r0; r <= r1; r++) {
				Arrays.fill(above, r * columns + c0, r * columns + c1 + 1, layer + 1);
				Arrays.fill(aboveTextures, r * columns + c0, r * columns + c1 + 1, kind);
			}
		}
		return layers;
	}
}
