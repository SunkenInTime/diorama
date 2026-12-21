package dev.diorama.bake;

import dev.diorama.MapStyle;
import dev.diorama.data.ChunkSnapshot;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * CPU software orthographic shadow map (16-bit fixed-point Z-buffer) for sky-view tiles.
 *
 * <p>Uses a single compact signed 16-bit depth buffer ({@code 0} = empty, {@code 1..32767} mapped
 * linearly over {@code [dMin, dMax]} at ~0.007-block precision, ~1.5–2 MB total to stay L3-resident),
 * paired with an exact height-envelope coarse grid ({@code y = d * ly + v * vy}), 5-point per-face
 * shadow classification (so ~85% of faces take the 1x analytic center fast path with zero per-sample
 * shadow work), slope-matched texel-center comparison, and fast bitmask DDA fallback under overhangs.
 */
final class CpuShadowMap {
	private static final float TEXELS_PER_BLOCK = 3.0F;
	private static final long MAX_TEXELS = 4_000_000L;
	private static final int COARSE_SHIFT = 3; // 8x8 texel coarse cells
	private static final int NUDGED_STEPS = 6;
	private static final float STEP = (float) (TileBaker.SHADOW_DISTANCE / NUDGED_STEPS);
	private static final float HALF_STEP = STEP * 0.5F;
	private static final float SHADOW_DIST = (float) TileBaker.SHADOW_DISTANCE;
	private static final float BIAS = 0.04F;
	private static final double SEAM_EPS = 1e-4;

	/** Return codes for {@link #classifyFace}: 0 = smooth lit, 1 = smooth shadowed, -1 = edge (use 4x). */
	static final int SMOOTH_LIT = 0;
	static final int SMOOTH_SHADOWED = 1;
	static final int NEEDS_4X = -1;

	// Orthonormal sun basis: L toward sun, U horizontal across sun, V up sun's face.
	final double lx, ly, lz;
	final double ux, uz;
	final double vx, vy, vz;
	private final double invLy, vyInvLy, invVx, invVz, invUx, invUz, invVy, lyInvVy;
	private final double dduSouth;
	private final float lyF, vyF, invLyF;
	private final float[] jU = new float[4];
	private final float[] jV = new float[4];
	private final float[] jL = new float[4];

	private final int bottom;
	/**
	 * A corner of the tile, which every x and z is taken from before it's turned to face the sun.
	 * Depths along the sun are kept as floats, and a float holds a position 20 million blocks out
	 * only to the nearest two blocks: without this, shadows far from the world's middle came and
	 * went in streaks. From here they're a few hundred blocks at most.
	 */
	private final int originX, originZ;
	private final double u0, v0;
	private final float scale;
	private final float invScale;
	private final int width, height;

	private final float dMin;
	private final float dToShort;
	private final float shortToD;
	private final short @Nullable [] zbuf;
	private final int coarseW, coarseH;
	private final float @Nullable [] coarseMaxY;
	private final boolean hasCasters;

	private CpuShadowMap(
		TileBaker baker, int xStart, int xEnd, int zMin, int zMax, int bottom, int topY
	) {
		this.bottom = bottom;
		this.originX = xStart;
		this.originZ = zMin;
		MapStyle style = baker.style;
		double elevation = Math.toRadians(style.sunElevation());
		double rawLx = Math.cos(elevation) * TileBaker.SUN_AZIMUTH_X;
		double rawLy = Math.sin(elevation);
		double rawLz = Math.cos(elevation) * TileBaker.SUN_AZIMUTH_Z;
		double ll = Math.sqrt(rawLx * rawLx + rawLy * rawLy + rawLz * rawLz);
		this.lx = rawLx / ll;
		this.ly = rawLy / ll;
		this.lz = rawLz / ll;

		double rawUx = -this.lz;
		double rawUz = this.lx;
		double ul = Math.sqrt(rawUx * rawUx + rawUz * rawUz);
		this.ux = rawUx / ul;
		this.uz = rawUz / ul;

		this.vx = -this.uz * this.ly;
		this.vy = this.uz * this.lx - this.ux * this.lz;
		this.vz = this.ux * this.ly;

		this.invLy = 1.0 / this.ly;
		this.vyInvLy = this.vy * this.invLy;
		this.invVx = 1.0 / this.vx;
		this.invVz = 1.0 / this.vz;
		this.invUx = 1.0 / this.ux;
		this.invUz = 1.0 / this.uz;
		this.invVy = 1.0 / this.vy;
		this.lyInvVy = this.ly * this.invVy;
		this.dduSouth = (this.lx - this.vx * this.lyInvVy) * this.invUx;
		this.lyF = (float) this.ly;
		this.vyF = (float) this.vy;
		this.invLyF = (float) this.invLy;

		for (int s = 0; s < 4; s++) {
			double[] j = TileBaker.SUN_JITTER[s];
			this.jU[s] = (float) (j[0] * this.ux + j[2] * this.uz);
			this.jV[s] = (float) (j[0] * this.vx + j[1] * this.vy + j[2] * this.vz);
			this.jL[s] = (float) (j[0] * this.lx + j[1] * this.ly + j[2] * this.lz);
		}

		double uMin = Double.MAX_VALUE, uMax = -Double.MAX_VALUE;
		double vMin = Double.MAX_VALUE, vMax = -Double.MAX_VALUE;
		int bx0 = xStart, bx1 = xEnd + 1;
		int by0 = bottom - 2, by1 = topY + 2;
		int bz0 = zMin - 2, bz1 = zMax + 2;
		for (int c = 0; c < 8; c++) {
			double px = ((c & 1) == 0 ? bx0 : bx1) - this.originX;
			double py = (c & 2) == 0 ? by0 : by1;
			double pz = ((c & 4) == 0 ? bz0 : bz1) - this.originZ;
			double su = px * this.ux + pz * this.uz;
			double sv = px * this.vx + py * this.vy + pz * this.vz;
			if (su < uMin) uMin = su;
			if (su > uMax) uMax = su;
			if (sv < vMin) vMin = sv;
			if (sv > vMax) vMax = sv;
		}
		double flat = TileBaker.SHADOW_DISTANCE * Math.cos(elevation);
		int reachX = (int) Math.ceil(flat * -TileBaker.SUN_AZIMUTH_X) + 1;
		int reachZ = (int) Math.ceil(flat * TileBaker.SUN_AZIMUTH_Z) + 1;
		int reachY = (int) Math.ceil(TileBaker.SHADOW_DISTANCE * Math.sin(elevation)) + 1;

		double dMinD = Double.MAX_VALUE, dMaxD = -Double.MAX_VALUE;
		int cx0 = xStart - reachX, cx1 = xEnd + 3;
		int cz0 = zMin - 2, cz1 = zMax + reachZ + 2;
		int cy0 = bottom - 2, cy1 = topY + reachY + 2;
		for (int c = 0; c < 8; c++) {
			double px = ((c & 1) == 0 ? cx0 : cx1) - this.originX;
			double py = (c & 2) == 0 ? cy0 : cy1;
			double pz = ((c & 4) == 0 ? cz0 : cz1) - this.originZ;
			double sd = px * this.lx + py * this.ly + pz * this.lz;
			if (sd < dMinD) dMinD = sd;
			if (sd > dMaxD) dMaxD = sd;
		}
		this.dMin = (float) (dMinD - 2.0);
		float dSpan = (float) Math.max(1.0, (dMaxD + 2.0) - this.dMin);
		this.dToShort = 32765.0F / dSpan;
		this.shortToD = dSpan / 32765.0F;

		double pad = 3.0;
		this.u0 = uMin - pad;
		this.v0 = vMin - pad;
		this.scale = TEXELS_PER_BLOCK;
		this.invScale = 1.0F / this.scale;
		this.width = Math.max(1, (int) Math.ceil((uMax + pad - this.u0) * this.scale));
		this.height = Math.max(1, (int) Math.ceil((vMax + pad - this.v0) * this.scale));

		if ((long) this.width * this.height > MAX_TEXELS) {
			this.zbuf = null;
			this.hasCasters = false;
			this.coarseW = 0;
			this.coarseH = 0;
			this.coarseMaxY = null;
			return;
		}
		this.zbuf = new short[this.width * this.height];
		this.hasCasters = this.rasterizeCasters(baker, xStart, xEnd, zMin, zMax, bottom, topY, reachX, reachZ, reachY);

		this.coarseW = (this.width + (1 << COARSE_SHIFT) - 1) >> COARSE_SHIFT;
		this.coarseH = (this.height + (1 << COARSE_SHIFT) - 1) >> COARSE_SHIFT;
		this.coarseMaxY = new float[this.coarseW * this.coarseH];
		if (this.hasCasters) {
			this.buildCoarseMaxY();
		} else {
			Arrays.fill(this.coarseMaxY, Float.NEGATIVE_INFINITY);
		}
	}

	static @Nullable CpuShadowMap build(TileBaker baker, int xStart, int xEnd, int zMin, int zMax, int bottom, int topY) {
		double sunDeg = baker.style.sunElevation();
		if (sunDeg < 1.0 || sunDeg > 89.0) {
			return null;
		}
		CpuShadowMap map = new CpuShadowMap(baker, xStart, xEnd, zMin, zMax, bottom, topY);
		return map.zbuf == null ? null : map;
	}

	private float decodeD(short s) {
		return this.dMin + (s - 1) * this.shortToD;
	}

	// A shape's boxes are added to its block as doubles: an int and a float add as floats, which
	// far from the world's middle have no room for the part of a block a box's edge is at.
	private boolean rasterizeCasters(
		TileBaker baker, int xStart, int xEnd, int zMin, int zMax, int bottom, int topY,
		int reachX, int reachZ, int reachY
	) {
		VoxelReader reader = baker.reader;
		Looks looks = baker.looks;

		int cx0 = xStart - reachX;
		int cx1 = xEnd + 2;
		int cz0 = zMin - 1;
		int cz1 = zMax + reachZ;
		int minY = reader.minY();
		int maxTop = topY + reachY;
		short[] zb = this.zbuf;
		boolean any = false;

		int chunkX0 = cx0 >> 4;
		int chunkX1 = cx1 >> 4;
		int chunkZ0 = cz0 >> 4;
		int chunkZ1 = cz1 >> 4;

		for (int chunkX = chunkX0; chunkX <= chunkX1; chunkX++) {
			int wx0 = Math.max(cx0, chunkX << 4);
			int wx1 = Math.min(cx1, (chunkX << 4) + 15);
			for (int chunkZ = chunkZ0; chunkZ <= chunkZ1; chunkZ++) {
				int wz0 = Math.max(cz0, chunkZ << 4);
				int wz1 = Math.min(cz1, (chunkZ << 4) + 15);
				ChunkSnapshot snap = reader.snapshot(wx0, wz0);
				if (snap == null) {
					continue;
				}
				ChunkBakeData.CasterChunk cc = reader.casterChunk(chunkX, chunkZ, bottom);
				if (cc != null) {
					int[] offsets = cc.offsets();
					int[] faces = cc.faces();
					for (int x = wx0; x <= wx1; x++) {
						int lxLocal = x & 15;
						for (int z = wz0; z <= wz1; z++) {
							int col = ((z & 15) << 4) | lxLocal;
							int from = offsets[col];
							int to = offsets[col + 1];
							if (from == to) {
								continue;
							}
							int colTop = Math.min(snap.surface(lxLocal, z & 15) + 1, maxTop);
							for (int k = from; k < to; k++) {
								int entry = faces[k];
								int y = (entry >> 4) + minY;
								int bits = entry & 15;
								if (y < bottom) {
									break;
								}
								if (bits == ChunkBakeData.SHAPE) {
									int id = faces[++k];
									if (y > colTop) {
										continue;
									}
									float[] boxes = looks.shapes[looks.shape[id]];
									for (int b = 0; b < boxes.length; b += 6) {
										double x0 = x + (double) boxes[b], y0 = y + (double) boxes[b + 1], z0 = z + (double) boxes[b + 2];
										double x1 = x + (double) boxes[b + 3], y1 = y + (double) boxes[b + 4], z1 = z + (double) boxes[b + 5];
										this.rasterTop(zb, x0, x1, y1, z0, z1);
										this.rasterWest(zb, x0, y0, y1, z0, z1);
										this.rasterSouth(zb, x0, x1, y0, y1, z1);
									}
									any = true;
									continue;
								}
								if (y > colTop) {
									continue;
								}
								if ((bits & ChunkBakeData.TOP) != 0) {
									this.rasterTop(zb, x, x + 1, y + 1, z, z + 1);
								}
								if ((bits & ChunkBakeData.WEST) != 0) {
									this.rasterWest(zb, x, y, y + 1, z, z + 1);
								}
								if ((bits & ChunkBakeData.SOUTH) != 0) {
									this.rasterSouth(zb, x, x + 1, y, y + 1, z + 1);
								}
								any = true;
							}
						}
					}
				} else {
					for (int x = wx0; x <= wx1; x++) {
						for (int z = wz0; z <= wz1; z++) {
							int colTop = Math.min(snap.surface(x & 15, z & 15) + 1, maxTop);
							long[] mayCast = null;
							int castY = Integer.MIN_VALUE;
							for (int y = colTop; y >= bottom; y--) {
								if (y >> 4 != castY) {
									castY = y >> 4;
									mayCast = reader.casterSection(chunkX, castY, chunkZ);
								}
								int idx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
								if (mayCast != null && ((mayCast[idx >> 6] >>> idx) & 1L) == 0L) {
									continue;
								}
								int solid = reader.solid(x, y, z);
								if (solid == 2) {
									int id = reader.state(x, y, z);
									int sh = id < 0 ? 0 : looks.shape[id];
									if (sh != 0) {
										float[] boxes = looks.shapes[sh];
										for (int b = 0; b < boxes.length; b += 6) {
											double x0 = x + (double) boxes[b], y0 = y + (double) boxes[b + 1], z0 = z + (double) boxes[b + 2];
											double x1 = x + (double) boxes[b + 3], y1 = y + (double) boxes[b + 4], z1 = z + (double) boxes[b + 5];
											this.rasterTop(zb, x0, x1, y1, z0, z1);
											this.rasterWest(zb, x0, y0, y1, z0, z1);
											this.rasterSouth(zb, x0, x1, y0, y1, z1);
										}
										any = true;
									}
								} else if (solid == 1) {
									if (reader.solid(x, y + 1, z) != 1) {
										this.rasterTop(zb, x, x + 1, y + 1, z, z + 1);
										any = true;
									}
									if (reader.solid(x - 1, y, z) != 1) {
										this.rasterWest(zb, x, y, y + 1, z, z + 1);
										any = true;
									}
									if (reader.solid(x, y, z + 1) != 1) {
										this.rasterSouth(zb, x, x + 1, y, y + 1, z + 1);
										any = true;
									}
								}
							}
						}
					}
				}
			}
		}
		return any;
	}

	private void rasterTop(short[] zbuf, double x0, double x1, double y1, double z0, double z1) {
		x0 -= this.originX;
		x1 -= this.originX;
		z0 -= this.originZ;
		z1 -= this.originZ;
		double yVy = y1 * this.vy;
		double vLo = x0 * this.vx + yVy + z1 * this.vz - SEAM_EPS;
		double vHi = x1 * this.vx + yVy + z0 * this.vz + SEAM_EPS;
		double sc = this.scale;
		int iv0 = Math.max(0, (int) Math.ceil((vLo - this.v0) * sc - 0.5));
		int iv1 = Math.min(this.height - 1, (int) Math.floor((vHi - this.v0) * sc - 0.5));
		if (iv0 > iv1) {
			return;
		}
		double uLoAll = x1 * this.ux + z1 * this.uz;
		double uHiAll = x0 * this.ux + z0 * this.uz;
		if (uHiAll < this.u0 || uLoAll > this.u0 + this.width * this.invScale) {
			return;
		}
		double x0Ly = x0 * this.ly;
		double x1Ly = x1 * this.ly;
		double z0Ly = z0 * this.ly;
		double z1Ly = z1 * this.ly;
		int w = this.width;
		double vStep = this.invScale;
		double v = this.v0 + (iv0 + 0.5) * vStep;
		double dS = 1.5 + (y1 * this.invLy - v * this.vyInvLy - this.dMin) * this.dToShort;
		double dSStep = -vStep * this.vyInvLy * this.dToShort;
		double u0 = this.u0;
		double invVz = this.invVz, invVx = this.invVx, uz = this.uz, ux = this.ux;

		for (int iv = iv0; iv <= iv1; iv++, v += vStep, dS += dSStep) {
			double vp = v - yVy;
			double vpUz = vp * uz;
			double vpUx = vp * ux;
			double uLo = Math.max((x1Ly + vpUz) * invVz, (vpUx - z1Ly) * invVx) - SEAM_EPS;
			double uHi = Math.min((x0Ly + vpUz) * invVz, (vpUx - z0Ly) * invVx) + SEAM_EPS;
			int iu0 = Math.max(0, (int) Math.ceil((uLo - u0) * sc - 0.5));
			int iu1 = Math.min(w - 1, (int) Math.floor((uHi - u0) * sc - 0.5));
			if (iu0 > iu1) continue;
			int di = (int) dS;
			short ds = di < 1 ? 1 : (di > 32767 ? 32767 : (short) di);
			int row = iv * w;
			for (int iu = iu0; iu <= iu1; iu++) {
				int idx = row + iu;
				if (ds > zbuf[idx]) zbuf[idx] = ds;
			}
		}
	}

	private void rasterWest(short[] zbuf, double x0, double y0, double y1, double z0, double z1) {
		x0 -= this.originX;
		z0 -= this.originZ;
		z1 -= this.originZ;
		double x0Ux = x0 * this.ux;
		double uLo = x0Ux + z1 * this.uz - SEAM_EPS;
		double uHi = x0Ux + z0 * this.uz + SEAM_EPS;
		double sc = this.scale;
		int iu0 = Math.max(0, (int) Math.ceil((uLo - this.u0) * sc - 0.5));
		int iu1 = Math.min(this.width - 1, (int) Math.floor((uHi - this.u0) * sc - 0.5));
		if (iu0 > iu1) {
			return;
		}
		double x0Vx = x0 * this.vx;
		double x0Lx = x0 * this.lx;
		double y0Vy = y0 * this.vy;
		double y1Vy = y1 * this.vy;
		int w = this.width;
		int h = this.height;
		double uStep = this.invScale;
		double vStep = this.invScale;
		double dToShort = this.dToShort;
		double dsStep = vStep * this.lyInvVy * dToShort;
		double u = this.u0 + (iu0 + 0.5) * uStep;
		double v0 = this.v0;

		for (int iu = iu0; iu <= iu1; iu++, u += uStep) {
			double z = (u - x0Ux) * this.invUz;
			double baseV = x0Vx + z * this.vz;
			int iv0 = Math.max(0, (int) Math.ceil((baseV + y0Vy - SEAM_EPS - v0) * sc - 0.5));
			int iv1 = Math.min(h - 1, (int) Math.floor((baseV + y1Vy + SEAM_EPS - v0) * sc - 0.5));
			if (iv0 > iv1) continue;
			double vFirst = v0 + (iv0 + 0.5) * vStep;
			double dFirst = x0Lx + (vFirst - baseV) * this.lyInvVy + z * this.lz;
			double dS = 1.5 + (dFirst - this.dMin) * dToShort;
			int idx = iv0 * w + iu;
			for (int iv = iv0; iv <= iv1; iv++, idx += w, dS += dsStep) {
				int di = (int) dS;
				short ds = di < 1 ? 1 : (di > 32767 ? 32767 : (short) di);
				if (ds > zbuf[idx]) zbuf[idx] = ds;
			}
		}
	}

	private void rasterSouth(short[] zbuf, double x0, double x1, double y0, double y1, double z1) {
		x0 -= this.originX;
		x1 -= this.originX;
		z1 -= this.originZ;
		double z1Uz = z1 * this.uz;
		double uLo = x1 * this.ux + z1Uz - SEAM_EPS;
		double uHi = x0 * this.ux + z1Uz + SEAM_EPS;
		double sc = this.scale;
		int iu0 = Math.max(0, (int) Math.ceil((uLo - this.u0) * sc - 0.5));
		int iu1 = Math.min(this.width - 1, (int) Math.floor((uHi - this.u0) * sc - 0.5));
		if (iu0 > iu1) {
			return;
		}
		double z1Vz = z1 * this.vz;
		double z1Lz = z1 * this.lz;
		double y0Vy = y0 * this.vy;
		double y1Vy = y1 * this.vy;
		int w = this.width;
		int h = this.height;
		double uStep = this.invScale;
		double vStep = this.invScale;
		double dToShort = this.dToShort;
		double dsStep = vStep * this.lyInvVy * dToShort;
		double u = this.u0 + (iu0 + 0.5) * uStep;
		double v0 = this.v0;

		for (int iu = iu0; iu <= iu1; iu++, u += uStep) {
			double x = (u - z1Uz) * this.invUx;
			double baseV = x * this.vx + z1Vz;
			int iv0 = Math.max(0, (int) Math.ceil((baseV + y0Vy - SEAM_EPS - v0) * sc - 0.5));
			int iv1 = Math.min(h - 1, (int) Math.floor((baseV + y1Vy + SEAM_EPS - v0) * sc - 0.5));
			if (iv0 > iv1) continue;
			double vFirst = v0 + (iv0 + 0.5) * vStep;
			double dFirst = x * this.lx + (vFirst - baseV) * this.lyInvVy + z1Lz;
			double dS = 1.5 + (dFirst - this.dMin) * dToShort;
			int idx = iv0 * w + iu;
			for (int iv = iv0; iv <= iv1; iv++, idx += w, dS += dsStep) {
				int di = (int) dS;
				short ds = di < 1 ? 1 : (di > 32767 ? 32767 : (short) di);
				if (ds > zbuf[idx]) zbuf[idx] = ds;
			}
		}
	}

	private void buildCoarseMaxY() {
		int cw = this.coarseW;
		int ch = this.coarseH;
		int w = this.width;
		int h = this.height;
		float[] rawY = new float[cw * ch];
		Arrays.fill(rawY, Float.NEGATIVE_INFINITY);
		short[] zbuf = this.zbuf;
		float ly = this.lyF;
		float vy = this.vyF;
		double v0 = this.v0;
		double vStep = this.invScale;

		for (int iv = 0; iv < h; iv++) {
			float vVy = (float) (v0 + (iv + 0.5) * vStep) * vy;
			int cRow = (iv >> COARSE_SHIFT) * cw;
			int zRow = iv * w;
			for (int iu = 0; iu < w; iu++) {
				short s = zbuf[zRow + iu];
				if (s != 0) {
					float y = this.decodeD(s) * ly + vVy;
					int ci = cRow + (iu >> COARSE_SHIFT);
					if (y > rawY[ci]) {
						rawY[ci] = y;
					}
				}
			}
		}
		float[] dilated = this.coarseMaxY;
		for (int cv = 0; cv < ch; cv++) {
			int v0i = Math.max(0, cv - 1);
			int v1i = Math.min(ch - 1, cv + 1);
			for (int cu = 0; cu < cw; cu++) {
				int u0i = Math.max(0, cu - 1);
				int u1i = Math.min(cw - 1, cu + 1);
				float m = Float.NEGATIVE_INFINITY;
				for (int y = v0i; y <= v1i; y++) {
					int row = y * cw;
					for (int x = u0i; x <= u1i; x++) {
						float val = rawY[row + x];
						if (val > m) m = val;
					}
				}
				dilated[cv * cw + cu] = m;
			}
		}
	}

	private float gapAt(double su, double sv, float sd) {
		int iu = (int) Math.floor((su - this.u0) * this.scale);
		int iv = (int) Math.floor((sv - this.v0) * this.scale);
		if (iu < 0 || iu >= this.width || iv < 0 || iv >= this.height) {
			return 0.0F;
		}
		short s = this.zbuf[iv * this.width + iu];
		return s == 0 ? Float.NEGATIVE_INFINITY : (this.decodeD(s) - sd);
	}

	/**
	 * Classifies a 1x1 block face as {@link #SMOOTH_LIT}, {@link #SMOOTH_SHADOWED}, or
	 * {@link #NEEDS_4X} by testing the height envelope first, then 5 sample points (4 corners with
	 * the 4 {@code SUN_JITTER} directions + center). Only faces straddling an actual shadow edge
	 * return {@link #NEEDS_4X}.
	 */
	int classifyFace(CpuRasterBaker raster, int x, int y, int z, boolean top, double[] sunJitX, double[] sunJitY, double[] sunJitZ) {
		if (y < this.bottom) {
			return NEEDS_4X;
		}
		if (!this.hasCasters) {
			return SMOOTH_LIT;
		}
		double cy = top ? (y + 1.0) : (y + 0.5);
		double cz = top ? (z + 0.5) : (z + 1.0);
		double cx = x + 0.5;
		// O(1) height-envelope early-out for flat top faces above all nearby casters
		if (top) {
			double ox = cx - this.originX;
			double oz = cz - this.originZ;
			double su = ox * this.ux + oz * this.uz;
			double sv = ox * this.vx + cy * this.vy + oz * this.vz;
			int iu = (int) Math.floor((su - this.u0) * this.scale);
			int iv = (int) Math.floor((sv - this.v0) * this.scale);
			if (iu >= 0 && iu < this.width && iv >= 0 && iv < this.height) {
				if (this.coarseMaxY[(iv >> COARSE_SHIFT) * this.coarseW + (iu >> COARSE_SHIFT)] <= (float) cy + 0.04F) {
					return SMOOTH_LIT;
				}
			}
		}
		// Test center (unjittered) + 4 outer corners with the 4 jitter directions
		boolean cShad = this.isShadowed(raster, cx, cy, cz, top, 0, false, raster.sunX, raster.sunY, raster.sunZ);
		double p0x = x + 0.02, p1x = x + 0.98;
		if (top) {
			double fy = y + 1.0;
			double p0z = z + 0.02, p1z = z + 0.98;
			if (this.isShadowed(raster, p0x, fy, p0z, true, 0, true, sunJitX[0], sunJitY[0], sunJitZ[0]) != cShad
				|| this.isShadowed(raster, p1x, fy, p0z, true, 1, true, sunJitX[1], sunJitY[1], sunJitZ[1]) != cShad
				|| this.isShadowed(raster, p0x, fy, p1z, true, 2, true, sunJitX[2], sunJitY[2], sunJitZ[2]) != cShad
				|| this.isShadowed(raster, p1x, fy, p1z, true, 3, true, sunJitX[3], sunJitY[3], sunJitZ[3]) != cShad) {
				return NEEDS_4X;
			}
		} else {
			double fz = z + 1.0;
			double p0y = y + 0.02, p1y = y + 0.98;
			if (this.isShadowed(raster, p0x, p1y, fz, false, 0, true, sunJitX[0], sunJitY[0], sunJitZ[0]) != cShad
				|| this.isShadowed(raster, p1x, p1y, fz, false, 1, true, sunJitX[1], sunJitY[1], sunJitZ[1]) != cShad
				|| this.isShadowed(raster, p0x, p0y, fz, false, 2, true, sunJitX[2], sunJitY[2], sunJitZ[2]) != cShad
				|| this.isShadowed(raster, p1x, p0y, fz, false, 3, true, sunJitX[3], sunJitY[3], sunJitZ[3]) != cShad) {
				return NEEDS_4X;
			}
		}
		return cShad ? SMOOTH_SHADOWED : SMOOTH_LIT;
	}

	boolean isShadowed(
		CpuRasterBaker raster, double px, double py, double pz, boolean top,
		int sample, boolean jittered, double sx, double sy, double sz
	) {
		if (py < this.bottom) {
			return raster.blockedFast(px, top ? py + 1e-4 : py, top ? pz : pz + 1e-4, sx, sy, sz);
		}
		if (!this.hasCasters) {
			return false;
		}
		double qx = px - this.originX;
		double qy = top ? py + 0.02 : py;
		double qz = (top ? pz : pz + 0.02) - this.originZ;
		double su = qx * this.ux + qz * this.uz;
		double sv = qx * this.vx + qy * this.vy + qz * this.vz;
		double sdD = qx * this.lx + qy * this.ly + qz * this.lz;

		double fu = (su - this.u0) * this.scale;
		double fv = (sv - this.v0) * this.scale;
		int iu = (int) Math.floor(fu);
		int iv = (int) Math.floor(fv);
		if (iu < 0 || iu >= this.width || iv < 0 || iv >= this.height) {
			return raster.blockedFast(px, top ? py + 1e-4 : py, top ? pz : pz + 1e-4, sx, sy, sz);
		}

		int ci = (iv >> COARSE_SHIFT) * this.coarseW + (iu >> COARSE_SHIFT);
		float maxDy = this.coarseMaxY[ci] - (float) py;
		if (maxDy <= 0.04F) {
			return false;
		}

		short rawS = this.zbuf[iv * this.width + iu];
		float g;
		if (rawS == 0) {
			g = Float.NEGATIVE_INFINITY;
		} else {
			double duTex = (iu + 0.5 - fu) * this.invScale;
			double dvTex = (iv + 0.5 - fv) * this.invScale;
			float sdTex = top
				? (float) (sdD - dvTex * this.vyInvLy)
				: (float) (sdD + duTex * this.dduSouth + dvTex * this.lyInvVy);
			g = this.decodeD(rawS) - sdTex;
		}

		if (g >= SHADOW_DIST) {
			return raster.blockedFast(px, top ? py + 1e-4 : py, top ? pz : pz + 1e-4, sx, sy, sz);
		}
		if (g > BIAS && g <= 0.45F) {
			return raster.blockedFast(px, top ? py + 1e-4 : py, top ? pz : pz + 1e-4, sx, sy, sz);
		}
		if (!jittered) {
			return g > BIAS;
		}
		float sd = (float) sdD;
		float ju = this.jU[sample];
		float jv = this.jV[sample];
		float jl = this.jL[sample];
		if (g > BIAS) {
			float there = this.gapAt(su + ju * g, sv + jv * g, sd + jl * g);
			if (there > 0.45F && there < SHADOW_DIST - 1.5F) {
				return true;
			}
			if (there >= -0.5F) {
				return raster.blockedFast(px, top ? py + 1e-4 : py, top ? pz : pz + 1e-4, sx, sy, sz);
			}
		}
		float maxT = maxDy * this.invLyF;
		int w = this.width;
		int h = this.height;
		short[] zbuf = this.zbuf;
		float scF = this.scale;
		float dfu = ju * scF * STEP;
		float dfv = jv * scF * STEP;
		float dsd = jl * STEP;
		float curFu = (float) fu + ju * scF * HALF_STEP;
		float curFv = (float) fv + jv * scF * HALF_STEP;
		float curSd = sd + jl * HALF_STEP;
		int lastIu = rawS == 0 ? iu : Integer.MIN_VALUE;
		int lastIv = rawS == 0 ? iv : Integer.MIN_VALUE;
		float t = HALF_STEP;
		for (int i = 0; i < NUDGED_STEPS; i++, t += STEP, curFu += dfu, curFv += dfv, curSd += dsd) {
			if (t - HALF_STEP > maxT) {
				break;
			}
			int tiu = curFu >= 0.0F ? (int) curFu : -1;
			int tiv = curFv >= 0.0F ? (int) curFv : -1;
			if (tiu == lastIu && tiv == lastIv) {
				continue;
			}
			if (tiu < 0 || tiu >= w || tiv < 0 || tiv >= h) {
				continue;
			}
			short sVal = zbuf[tiv * w + tiu];
			if (sVal == 0) {
				lastIu = tiu;
				lastIv = tiv;
				continue;
			}
			float gt = this.decodeD(sVal) - curSd;
			if (gt > BIAS && gt < SHADOW_DIST + 2.0F && Math.abs(gt - t) <= HALF_STEP + 0.5F) {
				float there = this.gapAt(su + ju * gt, sv + jv * gt, sd + jl * gt);
				if (there <= -0.35F) {
					continue;
				}
				if (there > 0.45F && there < SHADOW_DIST - 1.5F && Math.abs(there - gt) <= 1.0F) {
					return true;
				}
				return raster.blockedFast(px, top ? py + 1e-4 : py, top ? pz : pz + 1e-4, sx, sy, sz);
			}
		}
		return false;
	}
}
