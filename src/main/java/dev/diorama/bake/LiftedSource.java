package dev.diorama.bake;

import dev.diorama.data.ChunkSnapshot;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A chunk source with the floating land taken off its chunks ({@link FloatingLand}), so a bake
 * through it draws the ground that land hides. Everything else is the source's own: chunks with
 * nothing floating are the very same snapshots, and share what earlier bakes worked out for them.
 * For one bake, on one thread; give it a source that keeps its answers ({@link PinnedSource}), as
 * the floating land was found in.
 */
public final class LiftedSource implements ChunkSource {
	private final ChunkSource base;
	private final FloatingLand floating;
	private final Map<Long, @Nullable ChunkSnapshot> chunks = new HashMap<>();

	public LiftedSource(ChunkSource base, FloatingLand floating) {
		this.base = base;
		this.floating = floating;
	}

	@Override
	public @Nullable ChunkSnapshot chunk(int chunkX, int chunkZ) {
		long key = ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
		if (this.chunks.containsKey(key)) {
			return this.chunks.get(key);
		}
		ChunkSnapshot chunk = this.base.chunk(chunkX, chunkZ);
		if (chunk != null) {
			short[] lift = this.floating.lift(chunkX, chunkZ);
			if (lift != null) {
				chunk = chunk.lifted(lift);
			}
		}
		this.chunks.put(key, chunk);
		return chunk;
	}

	/** The source's own, land and all: rays only start from it, and higher is as right. */
	@Override
	public int topBelow(int chunkX, int chunkZ, int ceiling) {
		return this.base.topBelow(chunkX, chunkZ, ceiling);
	}

	@Override
	public int minY() {
		return this.base.minY();
	}

	@Override
	public int maxY() {
		return this.base.maxY();
	}

	@Override
	public int topY() {
		return this.base.topY();
	}

	@Override
	public int roof() {
		return this.base.roof();
	}

	@Override
	public boolean depthCaves() {
		return this.base.depthCaves();
	}

	@Override
	public boolean isSeen(int x, int y, int z) {
		return this.base.isSeen(x, y, z);
	}
}
