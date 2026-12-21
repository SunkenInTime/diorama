package dev.diorama.bake;

import dev.diorama.MapStyle;
import dev.diorama.Projection;
import dev.diorama.data.ChunkSnapshot;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Column-sweep software rasterizer for sky-view map tiles.
 *
 * <p>Because the camera looks due north and down, rays in a single block column {@code x} share the
 * same {@code v} sample rows and only ever move in decreasing {@code y} and decreasing {@code z}.
 * Walking each column front-to-back with an active sub-row bitset, open-cell bitset and
 * {@link VoxelReader#openFrom} visits only visible non-air cells, computing albedo, corner AO,
 * sky occlusion and overlay flags once per face instead of once per sample.
 */
final class CpuRasterBaker {
	private static final float SKY_TOTAL_WEIGHT;
	static final byte[][] SKY_DX;
	static final byte[][] SKY_DY;
	static final byte[][] SKY_DZ;

	private static final byte SEC_UNREAD = 0;
	private static final byte SEC_EMPTY = 1;
	private static final byte SEC_FULL_ONLY = 2;
	private static final byte SEC_HAS_PARTIAL = 3;
	private static final byte SEC_MISSING = 4;

	private static final int SKY_CACHE_SIZE = 2048;
	private static final int SKY_CACHE_MASK = SKY_CACHE_SIZE - 1;

	static {
		double total = 0;
		for (double w : TileBaker.SKY_WEIGHTS) {
			total += w;
		}
		SKY_TOTAL_WEIGHT = (float) total;
		int rays = TileBaker.SKY_RAYS.length;
		SKY_DX = new byte[rays][];
		SKY_DY = new byte[rays][];
		SKY_DZ = new byte[rays][];
		for (int r = 0; r < rays; r++) {
			double[] d = TileBaker.SKY_RAYS[r];
			double dx = Math.abs(d[0]) < 1e-12 ? 0.0 : d[0];
			double dy = Math.abs(d[1]) < 1e-12 ? 0.0 : d[1];
			double dz = Math.abs(d[2]) < 1e-12 ? 0.0 : d[2];
			double ox = dx * 1e-3, oy = dy * 1e-3, oz = dz * 1e-3;
			int cx = (int) Math.floor(ox);
			int cy = (int) Math.floor(oy);
			int cz = (int) Math.floor(oz);
			int maxN = TileBaker.SKY_REACH * 3 + 2;
			byte[] bdx = new byte[maxN];
			byte[] bdy = new byte[maxN];
			byte[] bdz = new byte[maxN];
			int n = 0;
			bdx[n] = (byte) cx;
			bdy[n] = (byte) cy;
			bdz[n] = (byte) cz;
			n++;
			int stepX = dx > 0 ? 1 : -1;
			int stepY = dy > 0 ? 1 : -1;
			int stepZ = dz > 0 ? 1 : -1;
			double tDeltaX = dx == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx);
			double tDeltaY = dy == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dy);
			double tDeltaZ = dz == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);
			double tMaxX = dx == 0 ? Double.MAX_VALUE : (dx > 0 ? cx + 1 - ox : ox - cx) * tDeltaX;
			double tMaxY = dy == 0 ? Double.MAX_VALUE : (dy > 0 ? cy + 1 - oy : oy - cy) * tDeltaY;
			double tMaxZ = dz == 0 ? Double.MAX_VALUE : (dz > 0 ? cz + 1 - oz : oz - cz) * tDeltaZ;
			for (int i = 0; i < TileBaker.SKY_REACH * 3; i++) {
				if (Math.min(tMaxX, Math.min(tMaxY, tMaxZ)) > TileBaker.SKY_REACH) {
					break;
				}
				if (tMaxX < tMaxY && tMaxX < tMaxZ) {
					cx += stepX;
					tMaxX += tDeltaX;
				} else if (tMaxY < tMaxZ) {
					cy += stepY;
					tMaxY += tDeltaY;
				} else {
					cz += stepZ;
					tMaxZ += tDeltaZ;
				}
				bdx[n] = (byte) cx;
				bdy[n] = (byte) cy;
				bdz[n] = (byte) cz;
				n++;
			}
			SKY_DX[r] = Arrays.copyOf(bdx, n);
			SKY_DY[r] = Arrays.copyOf(bdy, n);
			SKY_DZ[r] = Arrays.copyOf(bdz, n);
		}
	}

	/** Fast exp(-x) for x >= 0; max error < 5e-5 (~0.01/255). */
	private static float fastExpNeg(float x) {
		if (x <= 0.0F) {
			return 1.0F;
		}
		float t = x * 1.44269504F;
		if (t >= 30.0F) {
			return 0.0F;
		}
		int k = (int) t;
		float f = t - k;
		float pow2k = Float.intBitsToFloat((127 - k) << 23);
		float poly = 1.0F + f * (-0.69314718F + f * (0.24022651F + f * (-0.05550411F + f * 0.00842478F)));
		return pow2k * poly;
	}

	private final TileBaker baker;
	private final VoxelReader reader;
	private final Looks looks;
	private final MapStyle style;
	private final Lighting lighting;
	private final double sin;
	private final double cos;
	private final double invSin;
	private final double invCos;
	private final int startY;
	private final int limitY;
	private final int rayTop;
	private final double depthOrigin;
	final double sunX;
	final double sunY;
	final double sunZ;
	private final double[] sunJitX = new double[4];
	private final double[] sunJitY = new double[4];
	private final double[] sunJitZ = new double[4];
	private final double[] southLambert = new double[4];
	private final float[] light = new float[3];
	private final float ambient;
	private final float sunStrength;
	private final float skyOcclusion;
	private final float heightShade;
	private final float blockVariation;
	private final float cornerOcclusion;
	private final boolean clearWater;
	private final float sunTintR, sunTintG, sunTintB;
	private final float shadowTintR, shadowTintG, shadowTintB;
	private final float saturation;
	private final float exposure;
	private final float outline;
	private @Nullable CpuShadowMap shadowMap;

	// Flat section grid for O(1) solid/partial/empty lookups
	private int secX0, secY0, secZ0;
	private int secNx, secNy, secNz;
	private int secXz;
	private byte[] secState;
	private byte[] secTopY;
	private long[][] secSolid;
	private long[][] secPartial;
	private int[] chunkSolidTop;

	// Chunk-aligned per-column solid heightmap (colTop = highest solid y+1, colRun = bottom of top solid run)
	private int hmX0, hmZ0, hmW, hmH;
	private short[] colTop;
	private short[] colRun;
	private int[][] skyRayOff;

	// 2x2-block grid of max colTop within +-12 blocks for O(1) skyAt=1.0 early-out
	private int surfX0, surfZ0, surfW, surfH;
	private int[] maxSurf12;

	// 4-slice L1/L2-resident cache for skyAt(x, y, z) on columns x-1, x, x+1, x+2
	private int curSkyX = Integer.MIN_VALUE;
	private int skyStamp;
	private final int[] sliceStamp = new int[4];
	private final int[][] sliceKey = new int[4][SKY_CACHE_SIZE];
	private final int[][] sliceCellStamp = new int[4][SKY_CACHE_SIZE];
	private final float[][] sliceVal = new float[4][SKY_CACHE_SIZE];
	private it.unimi.dsi.fastutil.longs.@Nullable Long2FloatOpenHashMap skyFallback;

	// Column-reused buffers
	private int[] openFrom = new int[0];
	private long[] aboveZ;
	private long[] hereZ;
	private long[] active;
	private byte[] laneMask;
	private long[] waterBits;
	private long[] waterFullBits;
	private long[] overBits;
	private int[] waterId;
	private double[] waterT;
	private int[] waterBy;
	private int[] waterBz;
	private float[] overR;
	private float[] overG;
	private float[] overB;
	private float[] through;

	// Per-column pixel accumulators (size h * 4 lanes, indexed (py << 2) | lane)
	private float[] accR;
	private float[] accG;
	private float[] accB;
	private float[] accD;
	private float[] accW;
	private int[] accLight;
	private byte[] accKnown;
	private byte[] accOverlay;
	private int[] accGround;

	// Per-face shading state (avoids giant method frames / register spilling in C2)
	private float fArF, fAgF, fAbF, fAlbedoLum, fGlow, fTopHeightMul;
	private float fAo00, fAo10, fAo01, fAo11;
	private float fSky00, fSky10, fSky01, fSky11;
	private float fConstR, fConstG, fConstB, fSouthCenterLambert;
	private int fBlockLight, fOvBase, fOvSpawn;
	private boolean fConstColor, fFaceSmooth, fFaceShadowed, fOvWest, fOvNorth;

	private static final int[] SUB_CNT = new int[16];
	private static final double[] AVG_R_OFF = new double[16];
	private static final double[] AVG_X_OFF = new double[16];
	static {
		for (int sub = 1; sub < 16; sub++) {
			int cnt = 0;
			double rSum = 0, xSum = 0;
			for (int k = 0; k < 4; k++) {
				if ((sub & (1 << k)) != 0) {
					cnt++;
					rSum += k;
					xSum += TileBaker.SAMPLES[k][0];
				}
			}
			SUB_CNT[sub] = cnt;
			AVG_R_OFF[sub] = rSum / cnt;
			AVG_X_OFF[sub] = xSum / cnt;
		}
	}

	// Last-water-cell cache
	private int cachedWaterX = Integer.MIN_VALUE;
	private int cachedWaterBy = Integer.MIN_VALUE;
	private int cachedWaterBz = Integer.MIN_VALUE;
	private int cachedWaterId = Integer.MIN_VALUE;
	private float cwr, cwg, cwb;
	private float ckr, ckg, ckb;
	private float cDeepR, cDeepG, cDeepB;
	private float cWaterHeightFactor;
	private float cwSky00, cwSky10, cwSky01, cwSky11;

	private CpuRasterBaker(TileBaker baker) {
		this.baker = baker;
		this.reader = baker.reader;
		this.looks = baker.looks;
		this.style = baker.style;
		this.lighting = baker.lighting;
		this.sin = baker.sin;
		this.cos = baker.cos;
		this.invSin = baker.invSin;
		this.invCos = baker.invCos;
		this.startY = baker.startY;
		this.limitY = baker.limitY;
		this.rayTop = baker.rayTop;
		this.depthOrigin = baker.depthOrigin;
		this.sunX = baker.sunX;
		this.sunY = baker.sunY;
		this.sunZ = baker.sunZ;
		for (int s = 0; s < 4; s++) {
			double[] j = TileBaker.SUN_JITTER[s];
			this.sunJitX[s] = this.sunX + j[0];
			this.sunJitY[s] = this.sunY + j[1];
			this.sunJitZ[s] = this.sunZ + j[2];
			this.southLambert[s] = Math.max(0, this.sunJitZ[s]) / this.sunJitY[s];
		}
		this.ambient = this.style.ambient();
		this.sunStrength = this.style.sunStrength();
		this.skyOcclusion = this.style.skyOcclusion();
		this.heightShade = this.style.heightShade();
		this.blockVariation = this.style.blockVariation();
		this.cornerOcclusion = this.style.cornerOcclusion();
		this.clearWater = this.style.clearWater();
		float[] st = this.style.sunTint();
		float[] sht = this.style.shadowTint();
		this.sunTintR = st[0];
		this.sunTintG = st[1];
		this.sunTintB = st[2];
		this.shadowTintR = sht[0];
		this.shadowTintG = sht[1];
		this.shadowTintB = sht[2];
		this.saturation = this.style.saturation();
		this.exposure = this.style.exposure();
		this.outline = this.style.outline();
	}

	private void advanceSkyColumn(int x) {
		if (x == this.curSkyX + 1) {
			// Rotate slices: [0]=x-1, [1]=x, [2]=x+1, [3]=x+2
			int[] k0 = this.sliceKey[0];
			int[] cs0 = this.sliceCellStamp[0];
			float[] v0 = this.sliceVal[0];
			for (int i = 0; i < 3; i++) {
				this.sliceKey[i] = this.sliceKey[i + 1];
				this.sliceCellStamp[i] = this.sliceCellStamp[i + 1];
				this.sliceVal[i] = this.sliceVal[i + 1];
				this.sliceStamp[i] = this.sliceStamp[i + 1];
			}
			this.sliceKey[3] = k0;
			this.sliceCellStamp[3] = cs0;
			this.sliceVal[3] = v0;
			this.sliceStamp[3] = ++this.skyStamp;
		} else {
			for (int i = 0; i < 4; i++) {
				this.sliceStamp[i] = ++this.skyStamp;
			}
		}
		this.curSkyX = x;
	}

	private void initSectionGrid(int xStart, int xEnd, int zMin, int zMax, int minY, int maxY) {
		int sx0 = (xStart - TileBaker.SHADOW_REACH_X - 2) >> 4;
		int sx1 = (xEnd + TileBaker.SKY_REACH + 2) >> 4;
		int sz0 = (zMin - TileBaker.SKY_REACH - 2) >> 4;
		int sz1 = (zMax + TileBaker.SHADOW_REACH_Z + 2) >> 4;
		int sy0 = (minY - 1) >> 4;
		int sy1 = (Math.min(maxY, this.rayTop) + 1) >> 4;
		this.secX0 = sx0;
		this.secY0 = sy0;
		this.secZ0 = sz0;
		this.secNx = Math.max(1, sx1 - sx0 + 1);
		this.secNy = Math.max(1, sy1 - sy0 + 1);
		this.secNz = Math.max(1, sz1 - sz0 + 1);
		this.secXz = this.secNx * this.secNz;
		int total = this.secNx * this.secNy * this.secNz;
		this.secState = new byte[total];
		this.secTopY = new byte[total];
		this.secSolid = new long[total][];
		this.secPartial = new long[total][];
		this.chunkSolidTop = new int[this.secNx * this.secNz];
		Arrays.fill(this.chunkSolidTop, Integer.MAX_VALUE);

		// Build chunk-aligned per-column solid heightmap (colTop, colRun) for O(1) sky & shadow air-skips
		int hmX0 = sx0 << 4;
		int hmZ0 = sz0 << 4;
		int hmW = this.secNx << 4;
		int hmH = this.secNz << 4;
		this.hmX0 = hmX0;
		this.hmZ0 = hmZ0;
		this.hmW = hmW;
		this.hmH = hmH;
		short[] colTop = new short[hmW * hmH];
		short[] colRun = new short[hmW * hmH];
		this.colTop = colTop;
		this.colRun = colRun;

		int[] topArr = new int[256];
		int[] runArr = new int[256];
		long[] foundTop = new long[4];
		long[] doneRun = new long[4];
		int rayTopLim = this.rayTop;
		int secY0Local = this.secY0;
		int secY1Local = this.secY0 + this.secNy - 1;
		for (int cz = sz0; cz < sz0 + this.secNz; cz++) {
			int gz = cz - sz0;
			int baseRow = (gz << 4) * hmW;
			for (int cx = sx0; cx < sx0 + this.secNx; cx++) {
				int gx = cx - sx0;
				int baseCol = gx << 4;
				ChunkSnapshot snap = this.reader.snapshot(cx << 4, cz << 4);
				if (snap == null) {
					this.chunkSolidTop[gz * this.secNx + gx] = Integer.MIN_VALUE;
					for (int lz = 0; lz < 16; lz++) {
						int off = baseRow + lz * hmW + baseCol;
						Arrays.fill(colTop, off, off + 16, Short.MIN_VALUE);
						Arrays.fill(colRun, off, off + 16, Short.MAX_VALUE);
					}
					continue;
				}
				if (snap.maxY == Integer.MIN_VALUE) {
					this.chunkSolidTop[gz * this.secNx + gx] = Integer.MIN_VALUE;
					for (int lz = 0; lz < 16; lz++) {
						int off = baseRow + lz * hmW + baseCol;
						Arrays.fill(colTop, off, off + 16, (short) (Short.MIN_VALUE + 1));
						Arrays.fill(colRun, off, off + 16, Short.MAX_VALUE);
					}
					continue;
				}
				int topSec = Math.min(secY1Local, Math.min((rayTopLim - 1) >> 4, snap.maxY >> 4));
				int botSec = Math.max(secY0Local, snap.minSectionY);
				foundTop[0] = foundTop[1] = foundTop[2] = foundTop[3] = 0L;
				doneRun[0] = doneRun[1] = doneRun[2] = doneRun[3] = 0L;
				int chunkMaxTop = Integer.MIN_VALUE;
				for (int sy = topSec; sy >= botSec; sy--) {
					int gidx = (sy - secY0Local) * this.secXz + gz * this.secNx + gx;
					byte st = this.secState[gidx];
					if (st == SEC_UNREAD) {
						st = this.loadSection(cx, sy, cz, gidx);
					}
					if (st == SEC_EMPTY || st == SEC_MISSING) {
						int endedY = (sy + 1) << 4;
						for (int w = 0; w < 4; w++) {
							long act = foundTop[w] & ~doneRun[w];
							if (act != 0L) {
								for (long b = act; b != 0L; b &= b - 1) {
									runArr[(w << 6) | Long.numberOfTrailingZeros(b)] = endedY;
								}
								doneRun[w] |= act;
							}
						}
						if ((doneRun[0] & doneRun[1] & doneRun[2] & doneRun[3]) == -1L) {
							break;
						}
						continue;
					}
					long[] solid = this.secSolid[gidx];
					int lyStart = Math.min(15, (this.secTopY[gidx] & 0xFF) - 1);
					int secBaseY = sy << 4;
					if (secBaseY + lyStart >= rayTopLim) {
						lyStart = rayTopLim - 1 - secBaseY;
					}
					if (lyStart < 15) {
						int endedY = secBaseY + 16;
						for (int w = 0; w < 4; w++) {
							long act = foundTop[w] & ~doneRun[w];
							if (act != 0L) {
								for (long b = act; b != 0L; b &= b - 1) {
									runArr[(w << 6) | Long.numberOfTrailingZeros(b)] = endedY;
								}
								doneRun[w] |= act;
							}
						}
						if ((doneRun[0] & doneRun[1] & doneRun[2] & doneRun[3]) == -1L) {
							break;
						}
					}
					for (int ly = lyStart; ly >= 0; ly--) {
						int y1 = secBaseY + ly + 1;
						int wBase = ly << 2;
						for (int w = 0; w < 4; w++) {
							long s = solid[wBase | w];
							long act = foundTop[w] & ~doneRun[w];
							long ended = act & ~s;
							if (ended != 0L) {
								for (long b = ended; b != 0L; b &= b - 1) {
									runArr[(w << 6) | Long.numberOfTrailingZeros(b)] = y1;
								}
								doneRun[w] |= ended;
							}
							long newTop = s & ~foundTop[w];
							if (newTop != 0L) {
								if (y1 > chunkMaxTop) {
									chunkMaxTop = y1;
								}
								for (long b = newTop; b != 0L; b &= b - 1) {
									topArr[(w << 6) | Long.numberOfTrailingZeros(b)] = y1;
								}
								foundTop[w] |= newTop;
							}
						}
						if ((doneRun[0] & doneRun[1] & doneRun[2] & doneRun[3]) == -1L) {
							break;
						}
					}
					if ((doneRun[0] & doneRun[1] & doneRun[2] & doneRun[3]) == -1L) {
						break;
					}
				}
				int botY = botSec << 4;
				int emptyTop = botSec <= snap.minSectionY ? (Short.MIN_VALUE + 1) : botY;
				for (int w = 0; w < 4; w++) {
					long stillOpen = foundTop[w] & ~doneRun[w];
					for (long b = stillOpen; b != 0L; b &= b - 1) {
						runArr[(w << 6) | Long.numberOfTrailingZeros(b)] = botY;
					}
					long missingTop = ~foundTop[w];
					for (long b = missingTop; b != 0L; b &= b - 1) {
						int ci = (w << 6) | Long.numberOfTrailingZeros(b);
						topArr[ci] = emptyTop;
						runArr[ci] = Short.MAX_VALUE;
					}
				}
				if (chunkMaxTop != Integer.MIN_VALUE) {
					this.chunkSolidTop[gz * this.secNx + gx] = chunkMaxTop;
				} else if (botSec <= snap.minSectionY) {
					this.chunkSolidTop[gz * this.secNx + gx] = Integer.MIN_VALUE;
				}
				for (int lz = 0; lz < 16; lz++) {
					int srcOff = lz << 4;
					int dstOff = baseRow + lz * hmW + baseCol;
					for (int lx = 0; lx < 16; lx++) {
						colTop[dstOff + lx] = (short) topArr[srcOff + lx];
						colRun[dstOff + lx] = (short) runArr[srcOff + lx];
					}
				}
			}
		}

		// Build 2x2-block max solid colTop grid, dilated by +/-6 cells (+/-12..13 blocks) for O(1) sky=1.0 early-out
		if (this.skyOcclusion > 0) {
			this.skyRayOff = new int[SKY_DX.length][];
			for (int r = 0; r < SKY_DX.length; r++) {
				byte[] rdx = SKY_DX[r];
				byte[] rdz = SKY_DZ[r];
				int[] roff = new int[rdx.length];
				for (int k = 0; k < rdx.length; k++) {
					roff[k] = rdz[k] * hmW + rdx[k];
				}
				this.skyRayOff[r] = roff;
			}
			int bx0 = hmX0 >> 1;
			int bz0 = hmZ0 >> 1;
			this.surfX0 = bx0;
			this.surfZ0 = bz0;
			this.surfW = hmW >> 1;
			this.surfH = hmH >> 1;
			int[] raw = new int[this.surfW * this.surfH];
			for (int gz = 0; gz < this.surfH; gz++) {
				int r0 = (gz << 1) * hmW;
				int r1 = r0 + hmW;
				int outRow = gz * this.surfW;
				for (int gx = 0; gx < this.surfW; gx++) {
					int c0 = gx << 1;
					int m0 = Math.max(colTop[r0 + c0], colTop[r0 + c0 + 1]);
					int m1 = Math.max(colTop[r1 + c0], colTop[r1 + c0 + 1]);
					int m = Math.max(m0, m1);
					raw[outRow + gx] = m <= Short.MIN_VALUE + 1 ? Integer.MIN_VALUE : m;
				}
			}
			// Separable 1D max filter of radius 7 (covers 14 blocks > SKY_REACH=12)
			int rad = 7;
			int[] tmp = new int[this.surfW * this.surfH];
			for (int gz = 0; gz < this.surfH; gz++) {
				int row = gz * this.surfW;
				for (int gx = 0; gx < this.surfW; gx++) {
					int m = Integer.MIN_VALUE;
					int a = Math.max(0, gx - rad), b = Math.min(this.surfW - 1, gx + rad);
					for (int k = a; k <= b; k++) {
						if (raw[row + k] > m) m = raw[row + k];
					}
					tmp[row + gx] = m;
				}
			}
			this.maxSurf12 = new int[this.surfW * this.surfH];
			for (int gz = 0; gz < this.surfH; gz++) {
				int a = Math.max(0, gz - rad), b = Math.min(this.surfH - 1, gz + rad);
				int outRow = gz * this.surfW;
				for (int gx = 0; gx < this.surfW; gx++) {
					int m = Integer.MIN_VALUE;
					for (int k = a; k <= b; k++) {
						int v = tmp[k * this.surfW + gx];
						if (v > m) m = v;
					}
					this.maxSurf12[outRow + gx] = m;
				}
			}
		}
	}

	private int chunkTop(int cx, int cz) {
		int ix = cx - this.secX0;
		int iz = cz - this.secZ0;
		if (ix < 0 || ix >= this.secNx || iz < 0 || iz >= this.secNz) {
			return this.rayTop;
		}
		int idx = iz * this.secNx + ix;
		int top = this.chunkSolidTop[idx];
		if (top == Integer.MAX_VALUE) {
			// Ensure chunk is in reader cache, then get exact solidTop (excludes water and plants!)
			ChunkSnapshot snap = this.reader.snapshot(cx << 4, cz << 4);
			top = snap == null ? Integer.MIN_VALUE : this.reader.solidTop(cx, cz, cx, cz);
			this.chunkSolidTop[idx] = top;
		}
		return top;
	}

	private int boxSolidTop(int cx0, int cz0, int cx1, int cz1) {
		int top = Integer.MIN_VALUE;
		for (int cx = cx0; cx <= cx1; cx++) {
			for (int cz = cz0; cz <= cz1; cz++) {
				int t = this.chunkTop(cx, cz);
				if (t > top) {
					top = t;
				}
			}
		}
		return top;
	}

	private byte loadSection(int sx, int sy, int sz, int idx) {
		long[] solid = this.reader.solidSection(sx, sy, sz);
		if (solid == null) {
			this.secState[idx] = SEC_MISSING;
			return SEC_MISSING;
		}
		if (VoxelReader.nothingSolid(solid)) {
			this.secState[idx] = SEC_EMPTY;
			return SEC_EMPTY;
		}
		this.secSolid[idx] = solid;
		// Highest occupied local y + 1 (0..16) in this section for fast per-section height skips
		int topLocal = 0;
		for (int w = 63; w >= 0; w--) {
			if (solid[w] != 0L) {
				topLocal = (w >> 2) + 1;
				break;
			}
		}
		this.secTopY[idx] = (byte) topLocal;
		long[] partial = this.reader.partialSection(sx, sy, sz);
		if (partial != null && !VoxelReader.nothingSolid(partial)) {
			this.secPartial[idx] = partial;
			this.secState[idx] = SEC_HAS_PARTIAL;
			return SEC_HAS_PARTIAL;
		}
		this.secState[idx] = SEC_FULL_ONLY;
		return SEC_FULL_ONLY;
	}

	/** Fast solid check for corner AO & sky occlusion using colTop/colRun + flat section grid. */
	private boolean occludesFast(int x, int y, int z) {
		int hx = x - this.hmX0;
		int hz = z - this.hmZ0;
		if (hx >= 0 && hx < this.hmW && hz >= 0 && hz < this.hmH && y < this.rayTop) {
			int cIdx = hz * this.hmW + hx;
			if (y >= this.colTop[cIdx]) {
				return false;
			}
			if (y >= this.colRun[cIdx]) {
				return true;
			}
		}
		int sx = x >> 4, sy = y >> 4, sz = z >> 4;
		int gx = sx - this.secX0, gy = sy - this.secY0, gz = sz - this.secZ0;
		if (gx < 0 || gx >= this.secNx || gy < 0 || gy >= this.secNy || gz < 0 || gz >= this.secNz) {
			return this.baker.occludes(x, y, z);
		}
		int gidx = gy * this.secXz + gz * this.secNx + gx;
		byte state = this.secState[gidx];
		if (state == SEC_UNREAD) {
			state = this.loadSection(sx, sy, sz, gidx);
		}
		if (state == SEC_EMPTY || state == SEC_MISSING) {
			return false;
		}
		int idx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
		return ((this.secSolid[gidx][idx >> 6] >>> idx) & 1L) != 0L;
	}

	/** Fast precomputed-offset sky occlusion at integer block corner (x, y, z) using 4-slice cache + open-corner 2x2 interpolation. */
	float skyAt(int x, int y, int z) {
		int rel = x - this.curSkyX + 1; // 0=x-1, 1=x, 2=x+1, 3=x+2
		if (rel < 0 || rel > 3) {
			return this.skyAtFallback(x, y, z);
		}
		int[] cacheKey = this.sliceKey[rel];
		int[] cacheStamp = this.sliceCellStamp[rel];
		float[] cacheVal = this.sliceVal[rel];
		int stamp = this.sliceStamp[rel];
		int yzKey = ((z & 0xFFFFF) << 12) | ((y + 2048) & 0xFFF);
		int slot = ((yzKey ^ (yzKey >>> 11)) * 0x9E3779B9) >>> (32 - 11);
		for (int p = 0; p < 16; p++) {
			int i = (slot + p) & SKY_CACHE_MASK;
			if (cacheStamp[i] != stamp) {
				float sky = this.computeOrInterpSky(x, y, z);
				cacheKey[i] = yzKey;
				cacheStamp[i] = stamp;
				cacheVal[i] = sky;
				return sky;
			}
			if (cacheKey[i] == yzKey) {
				return cacheVal[i];
			}
		}
		return this.skyAtFallback(x, y, z);
	}

	/** Exact cached sky lookup for even-grid anchor corners (never recurses into interpolation). */
	private float skyExactCached(int x, int y, int z) {
		int rel = x - this.curSkyX + 1;
		if (rel < 0 || rel > 3) {
			return this.skyAtFallback(x, y, z);
		}
		int[] cacheKey = this.sliceKey[rel];
		int[] cacheStamp = this.sliceCellStamp[rel];
		float[] cacheVal = this.sliceVal[rel];
		int stamp = this.sliceStamp[rel];
		int yzKey = ((z & 0xFFFFF) << 12) | ((y + 2048) & 0xFFF);
		int slot = ((yzKey ^ (yzKey >>> 11)) * 0x9E3779B9) >>> (32 - 11);
		for (int p = 0; p < 16; p++) {
			int i = (slot + p) & SKY_CACHE_MASK;
			if (cacheStamp[i] != stamp) {
				float sky = this.computeSky(x, y, z);
				cacheKey[i] = yzKey;
				cacheStamp[i] = stamp;
				cacheVal[i] = sky;
				return sky;
			}
			if (cacheKey[i] == yzKey) {
				return cacheVal[i];
			}
		}
		return this.skyAtFallback(x, y, z);
	}

	private boolean isOpenCorner(int x, int y, int z) {
		return !this.occludesFast(x - 1, y, z - 1) && !this.occludesFast(x, y, z - 1)
			&& !this.occludesFast(x - 1, y, z) && !this.occludesFast(x, y, z);
	}

	private float computeOrInterpSky(int x, int y, int z) {
		int oddX = x & 1;
		int oddZ = z & 1;
		if ((oddX | oddZ) != 0 && this.isOpenCorner(x, y, z)) {
			if (oddX == 0) {
				if (this.isOpenCorner(x, y, z - 1) && this.isOpenCorner(x, y, z + 1)) {
					return 0.5F * (this.skyExactCached(x, y, z - 1) + this.skyExactCached(x, y, z + 1));
				}
			} else if (oddZ == 0) {
				if (this.isOpenCorner(x - 1, y, z) && this.isOpenCorner(x + 1, y, z)) {
					return 0.5F * (this.skyExactCached(x - 1, y, z) + this.skyExactCached(x + 1, y, z));
				}
			} else if (this.isOpenCorner(x - 1, y, z - 1) && this.isOpenCorner(x + 1, y, z - 1)
				&& this.isOpenCorner(x - 1, y, z + 1) && this.isOpenCorner(x + 1, y, z + 1)) {
				return 0.25F * (
					this.skyExactCached(x - 1, y, z - 1) + this.skyExactCached(x + 1, y, z - 1)
					+ this.skyExactCached(x - 1, y, z + 1) + this.skyExactCached(x + 1, y, z + 1)
				);
			}
		}
		return this.computeSky(x, y, z);
	}

	private float skyAtFallback(int x, int y, int z) {
		long key = ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | ((y + 2048) & 0xFFF);
		if (this.skyFallback == null) {
			this.skyFallback = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap();
			this.skyFallback.defaultReturnValue(-1.0F);
		}
		float cached = this.skyFallback.get(key);
		if (cached >= 0) {
			return cached;
		}
		float sky = this.computeSky(x, y, z);
		this.skyFallback.put(key, sky);
		return sky;
	}

	private float computeSky(int x, int y, int z) {
		int sx2 = (x >> 1) - this.surfX0;
		int sz2 = (z >> 1) - this.surfZ0;
		int top = this.rayTop;
		if (this.maxSurf12 != null && sx2 >= 0 && sx2 < this.surfW && sz2 >= 0 && sz2 < this.surfH) {
			int surfTop = this.maxSurf12[sz2 * this.surfW + sx2];
			if (surfTop < top) {
				top = surfTop;
			}
		}
		if (y >= top) {
			return 1.0F;
		}

		int hx = x - this.hmX0;
		int hz = z - this.hmZ0;
		if (hx >= TileBaker.SKY_REACH && hx < this.hmW - TileBaker.SKY_REACH
			&& hz >= TileBaker.SKY_REACH && hz < this.hmH - TileBaker.SKY_REACH) {
			short[] colTop = this.colTop;
			short[] colRun = this.colRun;
			int[][] rayOff = this.skyRayOff;
			int baseC = hz * this.hmW + hx;
			double open = 0;
			for (int r = 0; r < SKY_DX.length; r++) {
				byte[] rdx = SKY_DX[r];
				byte[] rdy = SKY_DY[r];
				byte[] rdz = SKY_DZ[r];
				int[] roff = rayOff[r];
				boolean hit = false;
				int len = rdy.length;
				for (int k = 0; k < len; k++) {
					int cy = y + rdy[k];
					if (cy >= top) {
						break;
					}
					int cIdx = baseC + roff[k];
					if (cy >= colTop[cIdx]) {
						continue;
					}
					if (cy >= colRun[cIdx] || this.occludesSectionOnly(x + rdx[k], cy, z + rdz[k])) {
						hit = true;
						break;
					}
				}
				if (!hit) {
					open += TileBaker.SKY_WEIGHTS[r];
				}
			}
			return (float) (open / SKY_TOTAL_WEIGHT);
		}

		// Out-of-heightmap fallback (rare extreme z)
		double open = 0;
		for (int r = 0; r < SKY_DX.length; r++) {
			byte[] rdx = SKY_DX[r];
			byte[] rdy = SKY_DY[r];
			byte[] rdz = SKY_DZ[r];
			boolean hit = false;
			int len = rdx.length;
			for (int k = 0; k < len; k++) {
				int cy = y + rdy[k];
				if (cy >= top) {
					break;
				}
				if (this.occludesFast(x + rdx[k], cy, z + rdz[k])) {
					hit = true;
					break;
				}
			}
			if (!hit) {
				open += TileBaker.SKY_WEIGHTS[r];
			}
		}
		return (float) (open / SKY_TOTAL_WEIGHT);
	}

	private boolean occludesSectionOnly(int x, int y, int z) {
		int sx = x >> 4, sy = y >> 4, sz = z >> 4;
		int gx = sx - this.secX0, gy = sy - this.secY0, gz = sz - this.secZ0;
		if (gx < 0 || gx >= this.secNx || gy < 0 || gy >= this.secNy || gz < 0 || gz >= this.secNz) {
			return this.baker.occludes(x, y, z);
		}
		int gidx = gy * this.secXz + gz * this.secNx + gx;
		byte state = this.secState[gidx];
		if (state == SEC_UNREAD) {
			state = this.loadSection(sx, sy, sz, gidx);
		}
		if (state == SEC_EMPTY || state == SEC_MISSING) {
			return false;
		}
		int idx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
		return ((this.secSolid[gidx][idx >> 6] >>> idx) & 1L) != 0L;
	}

	boolean blockedFast(double ox, double oy, double oz, double dx, double dy, double dz) {
		double ix = 1.0 / dx;
		double iy = 1.0 / dy;
		double iz = 1.0 / dz;
		int cx = (int) Math.floor(ox);
		int cy = (int) Math.floor(oy);
		int cz = (int) Math.floor(oz);

		int top = this.rayTop;
		if (dy > 0) {
			double ex = ox + dx * TileBaker.SHADOW_DISTANCE;
			double ez = oz + dz * TileBaker.SHADOW_DISTANCE;
			top = Math.min(top, this.boxSolidTop(
				((int) Math.floor(Math.min(ox, ex)) - 1) >> 4, ((int) Math.floor(Math.min(oz, ez)) - 1) >> 4,
				((int) Math.floor(Math.max(ox, ex)) + 1) >> 4, ((int) Math.floor(Math.max(oz, ez)) + 1) >> 4
			));
		}
		if (cy >= top) {
			return false;
		}

		int secX0 = this.secX0, secY0 = this.secY0, secZ0 = this.secZ0;
		int secNx = this.secNx, secNy = this.secNy, secNz = this.secNz;
		int secXz = this.secXz;
		byte[] secState = this.secState;
		long[][] secSolid = this.secSolid;
		long[][] secPartial = this.secPartial;
		int hmX0 = this.hmX0, hmZ0 = this.hmZ0, hmW = this.hmW, hmH = this.hmH;
		short[] colTop = this.colTop;

		int sx = Integer.MIN_VALUE, sy = Integer.MIN_VALUE, sz = Integer.MIN_VALUE;
		byte state = SEC_EMPTY;
		long[] solid = null;
		long[] partial = null;

		int hx0 = cx - hmX0, hz0 = cz - hmZ0;
		boolean startMayHit = true;
		if (hx0 >= 0 && hx0 < hmW && hz0 >= 0 && hz0 < hmH) {
			short ct = colTop[hz0 * hmW + hx0];
			if (ct == Short.MIN_VALUE || cy >= ct) {
				startMayHit = false;
			}
		}
		if (startMayHit) {
			sx = cx >> 4;
			sy = cy >> 4;
			sz = cz >> 4;
			int gx = sx - secX0, gy = sy - secY0, gz = sz - secZ0;
			if (gx >= 0 && gx < secNx && gy >= 0 && gy < secNy && gz >= 0 && gz < secNz) {
				int gidx = gy * secXz + gz * secNx + gx;
				state = secState[gidx];
				if (state == SEC_UNREAD) {
					state = this.loadSection(sx, sy, sz, gidx);
				}
				solid = secSolid[gidx];
				partial = secPartial[gidx];
			} else {
				solid = this.reader.solidSection(sx, sy, sz);
				partial = solid == null ? null : this.reader.partialSection(sx, sy, sz);
				state = solid == null ? SEC_MISSING : (VoxelReader.nothingSolid(solid) ? SEC_EMPTY : (partial != null && !VoxelReader.nothingSolid(partial) ? SEC_HAS_PARTIAL : SEC_FULL_ONLY));
			}
			if (state == SEC_FULL_ONLY || state == SEC_HAS_PARTIAL) {
				int idx = ((cy & 15) << 8) | ((cz & 15) << 4) | (cx & 15);
				if (((solid[idx >> 6] >>> idx) & 1L) != 0L) {
					if (state == SEC_FULL_ONLY || ((partial[idx >> 6] >>> idx) & 1L) == 0L
						|| this.baker.meetsShape(cx, cy, cz, ox, oy, oz, dx, dy, dz, ix, iy, iz)) {
						return true;
					}
				}
			}
		}

		int stepX = dx > 0 ? 1 : -1;
		int stepY = dy > 0 ? 1 : -1;
		int stepZ = dz > 0 ? 1 : -1;
		double tDeltaX = dx == 0 ? Double.MAX_VALUE : Math.abs(ix);
		double tDeltaY = dy == 0 ? Double.MAX_VALUE : Math.abs(iy);
		double tDeltaZ = dz == 0 ? Double.MAX_VALUE : Math.abs(iz);
		double tMaxX = dx == 0 ? Double.MAX_VALUE : (dx > 0 ? cx + 1 - ox : ox - cx) * tDeltaX;
		double tMaxY = dy == 0 ? Double.MAX_VALUE : (dy > 0 ? cy + 1 - oy : oy - cy) * tDeltaY;
		double tMaxZ = dz == 0 ? Double.MAX_VALUE : (dz > 0 ? cz + 1 - oz : oz - cz) * tDeltaZ;

		for (int i = 0; i < 96; i++) {
			if (Math.min(tMaxX, Math.min(tMaxY, tMaxZ)) > TileBaker.SHADOW_DISTANCE) {
				return false;
			}
			if (tMaxX < tMaxY && tMaxX < tMaxZ) {
				cx += stepX;
				tMaxX += tDeltaX;
			} else if (tMaxY < tMaxZ) {
				cy += stepY;
				tMaxY += tDeltaY;
				if (cy >= top) {
					return false;
				}
			} else {
				cz += stepZ;
				tMaxZ += tDeltaZ;
			}
			int hx = cx - hmX0, hz = cz - hmZ0;
			if (hx >= 0 && hx < hmW && hz >= 0 && hz < hmH) {
				short ct = colTop[hz * hmW + hx];
				if (ct == Short.MIN_VALUE) {
					return false;
				}
				if (cy >= ct) {
					continue;
				}
			}
			int nsx = cx >> 4, nsy = cy >> 4, nsz = cz >> 4;
			if (nsx != sx || nsy != sy || nsz != sz) {
				sx = nsx;
				sy = nsy;
				sz = nsz;
				int gx = sx - secX0, gy = sy - secY0, gz = sz - secZ0;
				if (gx >= 0 && gx < secNx && gy >= 0 && gy < secNy && gz >= 0 && gz < secNz) {
					int gidx = gy * secXz + gz * secNx + gx;
					state = secState[gidx];
					if (state == SEC_UNREAD) {
						state = this.loadSection(sx, sy, sz, gidx);
					}
					solid = secSolid[gidx];
					partial = secPartial[gidx];
				} else {
					solid = this.reader.solidSection(sx, sy, sz);
					partial = solid == null ? null : this.reader.partialSection(sx, sy, sz);
					state = solid == null ? SEC_MISSING : (VoxelReader.nothingSolid(solid) ? SEC_EMPTY : (partial != null && !VoxelReader.nothingSolid(partial) ? SEC_HAS_PARTIAL : SEC_FULL_ONLY));
				}
			}
			if (state == SEC_EMPTY) {
				continue;
			}
			if (state == SEC_MISSING) {
				return false;
			}
			int idx = ((cy & 15) << 8) | ((cz & 15) << 4) | (cx & 15);
			if (((solid[idx >> 6] >>> idx) & 1L) != 0L) {
				if (state == SEC_FULL_ONLY || ((partial[idx >> 6] >>> idx) & 1L) == 0L
					|| this.baker.meetsShape(cx, cy, cz, ox, oy, oz, dx, dy, dz, ix, iy, iz)) {
					return true;
				}
			}
		}
		return false;
	}

	private static final double SPOT_EDGE = 1e-6;
	private int @Nullable [] spotsOut;
	private long @Nullable [] spotUnmet;
	private int[] spotRecheck = new int[16];
	private int spotRechecks;

	static int @Nullable [] bakeSky(
		TileBaker baker, int px0, int py0, int width, int height,
		int[] out, byte @Nullable [] info, byte @Nullable [] blockLight, boolean wantSpots
	) {
		CpuRasterBaker rb = new CpuRasterBaker(baker);
		if (wantSpots && baker.looks instanceof BlockLooks && px0 == 0 && py0 == 0
			&& width == Projection.TILE_PIXELS && height == Projection.TILE_PIXELS
			&& baker.key.lod() == 0 && !baker.cave && baker.source.roof() == ChunkSource.NO_ROOF) {
			rb.spotsOut = new int[TileSpots.COLUMNS * TileSpots.ROWS];
			rb.spotUnmet = new long[TileSpots.ROWS >> 6];
		}
		rb.run(px0, py0, width, height, out, info, blockLight);
		if (rb.spotsOut != null && rb.spotRechecks > 0) {
			double minV = baker.key.minV();
			MapPick pick = new MapPick(baker.source, (BlockLooks) baker.looks, baker.key, baker.fogOfWar).passWhereSaved(baker.savedSpots);
			for (int k = 0; k < rb.spotRechecks; k++) {
				int i = rb.spotRecheck[k];
				double v = TileSpots.v(minV, i / TileSpots.COLUMNS);
				rb.spotsOut[i] = switch (pick.pick(baker.key.minU() + i % TileSpots.COLUMNS + 0.5, v)) {
					case MapPick.FOUND -> TileSpots.encode(pick.y, pick.z, v);
					case MapPick.NOTHING -> TileSpots.NOTHING;
					default -> TileSpots.MISSING;
				};
			}
		}
		return rb.spotsOut;
	}

	private void meetSpot(long[] unmet, int column, double minV, double sin, double cos, int y, int z, boolean unknown) {
		int[] spots = this.spotsOut;
		double lo = z * sin - (y + 1) * cos;
		double hi = (z + 1) * sin - y * cos;
		int first = Math.max(0, (int) Math.floor((lo - minV) * Projection.PIXELS_PER_UNIT - 0.5) - 1);
		int last = Math.min(TileSpots.ROWS - 1, (int) Math.ceil((hi - minV) * Projection.PIXELS_PER_UNIT - 0.5) + 1);
		for (int row = first; row <= last; row++) {
			long bit = 1L << row;
			if ((unmet[row >> 6] & bit) == 0L) {
				continue;
			}
			double v = TileSpots.v(minV, row);
			if (v <= lo - SPOT_EDGE || v >= hi + SPOT_EDGE) {
				continue;
			}
			unmet[row >> 6] &= ~bit;
			int i = row * TileSpots.COLUMNS + column;
			if (v < lo + SPOT_EDGE || v > hi - SPOT_EDGE) {
				if (this.spotRechecks == this.spotRecheck.length) {
					this.spotRecheck = Arrays.copyOf(this.spotRecheck, this.spotRechecks * 2);
				}
				this.spotRecheck[this.spotRechecks++] = i;
			} else {
				spots[i] = unknown ? TileSpots.MISSING : TileSpots.encode(y + 1, z, v);
			}
		}
	}

	private void run(
		int px0, int py0, int width, int height,
		int[] out, byte @Nullable [] info, byte @Nullable [] blockLight
	) {
		int border = this.outline > 0 ? 1 : 0;
		float edge = TileBaker.outlineDepth(false);
		int w = width + 2 * border;
		int h = height + 2 * border;
		int[] pixels = border == 0 ? out : new int[w * h];
		float[] depth = border == 0 ? null : new float[w * h];
		float[] waterBuf = border == 0 ? null : new float[w * h];

		double[][] samples = TileBaker.fast() && !this.baker.fourSamples ? TileBaker.FAST_SAMPLES : TileBaker.SAMPLES;
		int numSamples = samples.length;
		boolean four = numSamples == 4;
		double[] sampleX = new double[numSamples];
		for (int s = 0; s < numSamples; s++) {
			sampleX[s] = samples[s][0];
		}

		double minU = this.baker.key.minU();
		double minV = this.baker.key.minV();
		int minUInt = (int) Math.floor(minU);
		double vBase = minV + (py0 - border + samples[0][1]) * 0.25;
		double dv = 0.25 / numSamples;
		double invDv = 4.0 * numSamples;
		int R = h * numSamples;
		int words = (R + 63) >> 6;

		this.active = new long[words];
		this.laneMask = new byte[R];
		this.waterBits = new long[words];
		this.waterFullBits = new long[words];
		this.overBits = new long[words];
		int slots = R << 2;
		this.waterId = new int[slots];
		this.waterT = new double[slots];
		this.waterBy = new int[slots];
		this.waterBz = new int[slots];
		this.overR = new float[slots];
		this.overG = new float[slots];
		this.overB = new float[slots];
		this.through = new float[slots];

		int colPixels = h << 2;
		this.accR = new float[colPixels];
		this.accG = new float[colPixels];
		this.accB = new float[colPixels];
		this.accD = new float[colPixels];
		this.accW = new float[colPixels];
		this.accLight = blockLight != null ? new int[colPixels] : null;
		this.accKnown = new byte[colPixels];
		this.accOverlay = info != null ? new byte[colPixels] : null;
		this.accGround = this.baker.groundOut != null ? new int[colPixels] : null;

		int zMin = (int) Math.floor((vBase + this.limitY * this.cos) * this.invSin) - 1;
		int zMax = (int) Math.floor((vBase + (R - 1) * dv + this.startY * this.cos) * this.invSin) + 1;
		int zSpan = zMax - zMin + 1;
		this.openFrom = new int[zSpan];
		int zWords = (zSpan + 63) >> 6;
		this.aboveZ = new long[zWords];
		this.hereZ = new long[zWords];

		int xStart = minUInt + Math.floorDiv(px0 - border, 4);
		int xEnd = minUInt + Math.floorDiv(px0 + w - 1 - border, 4);

		int estBottom = Integer.MAX_VALUE;
		int estTop = this.limitY;
		for (int cx = xStart >> 4; cx <= xEnd >> 4; cx++) {
			for (int cz = zMin >> 4; cz <= zMax >> 4; cz++) {
				ChunkSnapshot snap = this.reader.snapshot(cx << 4, cz << 4);
				if (snap != null) {
					if (snap.floorY < estBottom) estBottom = snap.floorY;
					if (snap.maxY > estTop) estTop = snap.maxY;
				}
			}
		}
		int smBottom = estBottom == Integer.MAX_VALUE ? this.limitY : Math.max(this.limitY, estBottom);
		int smTop = Math.min(this.startY, Math.max(smBottom + 1, estTop));
		int smZMin = Math.max(zMin, (int) Math.floor((vBase + smBottom * this.cos) * this.invSin) - 4);
		int smZMax = Math.min(zMax, (int) Math.floor((vBase + (R - 1) * dv + smTop * this.cos) * this.invSin) + 4);

		this.initSectionGrid(xStart, xEnd, smZMin, smZMax, smBottom, this.rayTop);

		this.shadowMap = CpuShadowMap.build(this.baker, xStart, xEnd, smZMin, smZMax, smBottom, smTop);

		boolean needDepth = depth != null;
		float sat = this.saturation;
		float exp = this.exposure;
		int[] linToSrgb = TileBaker.LINEAR_TO_SRGB;

		for (int x = xStart; x <= xEnd; x++) {
			this.advanceSkyColumn(x);
			int col0 = (x - minUInt) * 4 - px0 + border;
			int laneStart = Math.max(0, -col0);
			int laneEnd = Math.min(3, w - 1 - col0);
			int initMask = ((1 << (laneEnd - laneStart + 1)) - 1) << laneStart;
			this.sweepColumn(x, laneStart, laneEnd, initMask, R, words, four, numSamples, sampleX, vBase, dv, invDv, zMin, zMax, zSpan,
				info != null, blockLight != null, this.baker.groundOut != null);

			for (int py = 0; py < h; py++) {
				int iy = py - border;
				boolean inY = iy >= 0 && iy < height;
				int baseSlot = py << 2;
				int rowIdx = py * w + col0;
				for (int lane = laneStart; lane <= laneEnd; lane++) {
					int slot = baseSlot | lane;
					int known = this.accKnown[slot] & 0xFF;
					int px = col0 + lane;
					int outIdx = rowIdx + lane;
					if (known > 0) {
						float invK = 1.0F / known;
						float cr = this.accR[slot] * invK;
						float cg = this.accG[slot] * invK;
						float cb = this.accB[slot] * invK;
						float lum = 0.2126F * cr + 0.7152F * cg + 0.0722F * cb;
						int ri = (int) ((lum + (cr - lum) * sat) * exp * 4095.0F);
						int gi = (int) ((lum + (cg - lum) * sat) * exp * 4095.0F);
						int bi = (int) ((lum + (cb - lum) * sat) * exp * 4095.0F);
						if (ri < 0) ri = 0; else if (ri > 4095) ri = 4095;
						if (gi < 0) gi = 0; else if (gi > 4095) gi = 4095;
						if (bi < 0) bi = 0; else if (bi > 4095) bi = 4095;
						int alpha = known == numSamples ? 255 : (known * 255 / numSamples);
						pixels[outIdx] = (alpha << 24) | (linToSrgb[bi] << 16) | (linToSrgb[gi] << 8) | linToSrgb[ri];
						if (inY) {
							int ix = px - border;
							if (ix >= 0 && ix < width) {
								if (blockLight != null) {
									blockLight[iy * width + ix] = (byte) BlockLight.encode(this.accLight[slot], known);
								}
								if (info != null) {
									info[iy * width + ix] = this.accOverlay[slot];
								}
								if (this.baker.groundOut != null) {
									this.baker.groundOut[(py0 + iy) * Projection.TILE_PIXELS + px0 + ix] = this.accGround[slot];
								}
							}
						}
						if (needDepth) {
							depth[outIdx] = this.accD[slot] * invK;
							waterBuf[outIdx] = this.accW[slot] * invK;
						}
					} else if (needDepth) {
						depth[outIdx] = Float.NaN;
						waterBuf[outIdx] = 0;
					}
				}
			}
		}

		if (border == 0) {
			return;
		}
		float outlineStrength = this.outline;
		float invFade = 1.0F / TileBaker.OUTLINE_WATER_FADE;
		for (int y = 0; y < height; y++) {
			int row = (y + 1) * w + 1;
			int outRow = y * width;
			for (int x = 0; x < width; x++) {
				int i = row + x;
				int pixel = pixels[i];
				float here = depth[i];
				if (pixel != 0 && (here - depth[i - 1] > edge || here - depth[i + 1] > edge || here - depth[i - w] > edge || here - depth[i + w] > edge)) {
					float o = waterBuf[i] == 0.0F ? 1.0F : fastExpNeg(waterBuf[i] * invFade);
					pixel = TileBaker.darken(pixel, 1 - outlineStrength * o);
				}
				out[outRow + x] = pixel;
			}
		}
	}

	private void sweepColumn(
		int x, int laneStart, int laneEnd, int initMask, int R, int words, boolean four, int numSamples, double[] sampleX,
		double vBase, double dv, double invDv, int zMin, int zMax, int zSpan,
		boolean wantInfo, boolean wantBlockLight, boolean wantGround
	) {
		Arrays.fill(this.accR, 0);
		Arrays.fill(this.accG, 0);
		Arrays.fill(this.accB, 0);
		Arrays.fill(this.accD, 0);
		Arrays.fill(this.accW, 0);
		Arrays.fill(this.accKnown, (byte) 0);
		if (wantBlockLight) {
			Arrays.fill(this.accLight, 0);
		}
		if (wantInfo) {
			Arrays.fill(this.accOverlay, (byte) 0);
		}
		if (wantGround) {
			Arrays.fill(this.accGround, Integer.MIN_VALUE);
		}

		Arrays.fill(this.active, -1L);
		int tailBits = R & 63;
		if (tailBits != 0) {
			this.active[words - 1] = (1L << tailBits) - 1L;
		}
		Arrays.fill(this.laneMask, (byte) initMask);
		Arrays.fill(this.waterBits, 0L);
		Arrays.fill(this.waterFullBits, 0L);
		Arrays.fill(this.overBits, 0L);

		int colTop = this.limitY;
		int[] chunkOpen = null;
		int lastCz = Integer.MIN_VALUE;
		int cx = x >> 4;
		int lx = x & 15;
		int[] openFrom = this.openFrom;
		for (int i = 0; i < zSpan; i++) {
			int z = zMin + i;
			int cz = z >> 4;
			if (cz != lastCz) {
				lastCz = cz;
				chunkOpen = this.reader.openFrom(cx, cz);
			}
			int of = chunkOpen == null ? Integer.MAX_VALUE : chunkOpen[((z & 15) << 4) | lx];
			openFrom[i] = of;
			if (of > colTop) {
				colTop = of;
			}
		}

		long[] active = this.active;
		byte[] laneMask = this.laneMask;
		long[] waterBits = this.waterBits;
		long[] waterFullBits = this.waterFullBits;
		long[] overBits = this.overBits;
		long[] aboveZ = this.aboveZ;
		long[] hereZ = this.hereZ;
		Arrays.fill(aboveZ, -1L);
		int zTail = zSpan & 63;
		if (zTail != 0) {
			aboveZ[aboveZ.length - 1] = (1L << zTail) - 1L;
		}
		double sin = this.sin;
		double cos = this.cos;
		double invSin = this.invSin;
		double invCos = this.invCos;
		int minActiveR = 0;
		int maxActiveR = R - 1;
		int yStart = Math.min(this.startY - 1, colTop - 1);

		int spotCol = x - (int) Math.floor(this.baker.key.minU());
		long[] unmet = this.spotsOut != null && spotCol >= 0 && spotCol < TileSpots.COLUMNS ? this.spotUnmet : null;
		if (unmet != null) {
			Arrays.fill(unmet, -1L);
		}
		double minVSpot = this.baker.key.minV();

		for (int y = yStart; y >= this.limitY; y--) {
			minActiveR = nextBit(active, minActiveR, maxActiveR);
			if (minActiveR < 0) {
				break;
			}
			maxActiveR = prevBit(active, minActiveR, maxActiveR);

			double yCos = y * cos;
			double y1Cos = (y + 1) * cos;
			double vMinAct = vBase + minActiveR * dv;
			double vMaxAct = vBase + maxActiveR * dv;
			int zLo = Math.max(zMin, (int) Math.floor((vMinAct + yCos) * invSin) - 1);
			int zHi = Math.min(zMax, (int) Math.floor((vMaxAct + y1Cos) * invSin));
			int loI = zLo - zMin;
			int hiI = zHi - zMin;
			Arrays.fill(hereZ, 0L);

			boolean anyOpen = false;
			boolean carry = false;
			int zi = hiI;
			while (zi >= loI) {
				if (!carry) {
					zi = prevBit(aboveZ, loI, zi);
					if (zi < 0) {
						break;
					}
				}
				if (openFrom[zi] <= y) {
					int k = zi - 1;
					while (k >= loI && openFrom[k] <= y) {
						k--;
					}
					setBits(hereZ, k + 1, zi);
					anyOpen = true;
					carry = true;
					zi = k;
					continue;
				}
				int z = zMin + zi;
				double vLo = z * sin - y1Cos;
				double vCorner = vLo + sin;
				double vHi = vCorner + cos;

				int rLo = (int) Math.floor((vLo - vBase) * invDv) + 1;
				if (rLo < minActiveR) {
					rLo = minActiveR;
				} else {
					while (rLo > minActiveR && vBase + (rLo - 1) * dv > vLo) rLo--;
					while (rLo <= maxActiveR && vBase + rLo * dv <= vLo) rLo++;
				}
				int rHi = (int) Math.ceil((vHi - vBase) * invDv) - 1;
				if (rHi > maxActiveR) {
					rHi = maxActiveR;
				} else {
					while (rHi < maxActiveR && vBase + (rHi + 1) * dv < vHi) rHi++;
					while (rHi >= rLo && vBase + rHi * dv >= vHi) rHi--;
				}
				int firstR = rLo <= rHi ? nextBit(active, rLo, rHi) : -1;
				if (firstR < 0) {
					if (unmet == null) {
						carry = false;
						zi--;
						continue;
					}
					int spotLo = Math.max(0, (int) Math.floor((vLo - minVSpot) * Projection.PIXELS_PER_UNIT - 0.5) - 1);
					int spotHi = Math.min(TileSpots.ROWS - 1, (int) Math.ceil((vHi - minVSpot) * Projection.PIXELS_PER_UNIT - 0.5) + 1);
					if (spotLo > spotHi || nextBit(unmet, spotLo, spotHi) < 0) {
						carry = false;
						zi--;
						continue;
					}
				}

				int id = this.reader.state(x, y, z);
				if (id == VoxelReader.UNKNOWN) {
					if (!this.baker.passesMissing(x, y, z) && !TileSpots.passedWhenSaved(this.baker.key, this.baker.savedSpots, x, y, z)) {
						for (int r = firstR; r >= 0; r = nextBit(active, r + 1, rHi)) {
							active[r >> 6] &= ~(1L << r);
							laneMask[r] = 0;
						}
						if (unmet != null) {
							this.meetSpot(unmet, spotCol, minVSpot, sin, cos, y, z, true);
						}
						carry = false;
						zi--;
						continue;
					}
					id = VoxelReader.AIR_ID;
				}

				byte kind = this.looks.kind[id];
				if (unmet != null && (kind == BlockLooks.SOLID || kind == BlockLooks.LAVA || kind == BlockLooks.WATER)) {
					this.meetSpot(unmet, spotCol, minVSpot, sin, cos, y, z, false);
				}
				if (kind == BlockLooks.AIR) {
					hereZ[zi >> 6] |= 1L << zi;
					anyOpen = true;
					carry = true;
					zi--;
					continue;
				}
				int shape = (kind == BlockLooks.SOLID || kind == BlockLooks.GLASS) ? this.looks.shape[id] : 0;
				if (shape != 0) {
					if (firstR >= 0) {
						this.handlePartial(id, kind, shape, x, y, z, firstR, rHi, vBase, dv, four, sampleX, vCorner, wantInfo, wantBlockLight, wantGround);
					}
					hereZ[zi >> 6] |= 1L << zi;
					anyOpen = true;
					carry = true;
					zi--;
					continue;
				}

				boolean opens = false;
				switch (kind) {
					case BlockLooks.SOLID, BlockLooks.LAVA -> {
						if (firstR >= 0) {
							this.shadeFullBlock(id, kind, x, y, z, firstR, rHi, vBase, dv, four, sampleX, vCorner, wantInfo, wantBlockLight, wantGround);
						}
					}
					case BlockLooks.WATER -> {
						opens = true;
						if (firstR < 0) {
							break;
						}
						for (int r = nextDryBit(active, waterFullBits, firstR, rHi); r >= 0; r = nextDryBit(active, waterFullBits, r + 1, rHi)) {
							int wIdx = r >> 6;
							long bit = 1L << r;
							int mask = laneMask[r] & 0xFF;
							boolean already = (waterBits[wIdx] & bit) != 0L;
							double vr = vBase + r * dv;
							double tEntry = vr < vCorner
								? (this.startY - (y + 1)) * invSin
								: ((vr + this.startY * cos) * invSin - (z + 1)) * invCos;
							int baseSlot = r << 2;
							if (!already) {
								waterBits[wIdx] |= bit;
								for (int lane = 0; lane < 4; lane++) {
									this.waterId[baseSlot | lane] = -1;
								}
							}
							for (int m = mask; m != 0; m &= m - 1) {
								int lane = Integer.numberOfTrailingZeros(m);
								int slot = baseSlot | lane;
								if (this.waterId[slot] < 0) {
									this.waterId[slot] = id;
									this.waterT[slot] = tEntry;
									this.waterBy[slot] = y;
									this.waterBz[slot] = z;
								}
							}
							// Every currently active lane of sub-row r is now in water!
							waterFullBits[wIdx] |= bit;
						}
					}
					case BlockLooks.PLANT, BlockLooks.GLASS -> {
						opens = true;
						if (firstR < 0) {
							break;
						}
						float w = kind == BlockLooks.PLANT ? 0.4F : 0.25F;
						float invW = 1.0F - w;
						this.baker.albedo(id, x, z, true);
						float ar = this.baker.albedoR * w;
						float ag = this.baker.albedoG * w;
						float ab = this.baker.albedoB * w;
						for (int r = firstR; r >= 0; r = nextBit(active, r + 1, rHi)) {
							long bit = 1L << r;
							int mask = laneMask[r] & 0xFF;
							boolean already = (overBits[r >> 6] & bit) != 0L;
							int baseSlot = r << 2;
							if (!already) {
								overBits[r >> 6] |= bit;
								for (int lane = 0; lane < 4; lane++) {
									int slot = baseSlot | lane;
									this.overR[slot] = 0;
									this.overG[slot] = 0;
									this.overB[slot] = 0;
									this.through[slot] = 1.0F;
								}
							}
							for (int m = mask; m != 0; m &= m - 1) {
								int lane = Integer.numberOfTrailingZeros(m);
								int slot = baseSlot | lane;
								float thr = this.through[slot];
								this.overR[slot] += thr * ar;
								this.overG[slot] += thr * ag;
								this.overB[slot] += thr * ab;
								this.through[slot] = thr * invW;
							}
						}
					}
					default -> {
						opens = true;
					}
				}
				if (opens) {
					hereZ[zi >> 6] |= 1L << zi;
					anyOpen = true;
				}
				carry = opens;
				zi--;
			}
			if (!anyOpen) {
				break;
			}
			long[] tmpZ = aboveZ;
			aboveZ = hereZ;
			hereZ = tmpZ;
		}
		this.aboveZ = aboveZ;
		this.hereZ = hereZ;

		if (unmet != null) {
			int borderOff = this.outline > 0 ? 1 : 0;
			int nSamp = four ? 4 : 1;
			for (int w = 0; w < unmet.length; w++) {
				for (long bits = unmet[w]; bits != 0L; bits &= bits - 1) {
					int row = (w << 6) + Long.numberOfTrailingZeros(bits);
					int r0 = (row + borderOff) * nSamp;
					if (nextBit(active, r0, r0 + nSamp - 1) < 0) {
						if (this.spotRechecks == this.spotRecheck.length) {
							this.spotRecheck = Arrays.copyOf(this.spotRecheck, this.spotRechecks * 2);
						}
						this.spotRecheck[this.spotRechecks++] = row * TileSpots.COLUMNS + spotCol;
					} else {
						this.spotsOut[row * TileSpots.COLUMNS + spotCol] = TileSpots.NOTHING;
					}
				}
			}
		}

		// Finalize any rays still active past limitY (deep water or void)
		for (int r = nextBit(active, 0, R - 1); r >= 0; r = nextBit(active, r + 1, R - 1)) {
			int mask = laneMask[r] & 0xFF;
			int py = four ? (r >> 2) : r;
			int s = four ? (r & 3) : 0;
			double vr = vBase + r * dv;
			double y0 = this.startY;
			double z0 = (vr + y0 * cos) * invSin;
			double tEnd = (y0 - this.limitY) * invSin;
			double hitY = y0 - tEnd * sin;
			double hitZ = z0 - tEnd * cos;
			float d = (float) (-(sin * hitY + cos * hitZ) - this.depthOrigin);
			boolean hasWater = (waterBits[r >> 6] & (1L << r)) != 0L;
			int baseSlot = r << 2;
			int pixBase = py << 2;
			for (int m = mask; m != 0; m &= m - 1) {
				int lane = Integer.numberOfTrailingZeros(m);
				int slot = baseSlot | lane;
				int pixSlot = pixBase | lane;
				float rr, gg, bb, wd = 0;
				int wid = hasWater ? this.waterId[slot] : -1;
				if (wid >= 0) {
					double u = x + (lane + sampleX[s]) * 0.25;
					this.mixWater(wid, x, this.waterBy[slot], this.waterBz[slot], u, y0, z0, this.waterT[slot], this.waterT[slot] + 64.0, s, 0, 0, 0);
					rr = this.mwR;
					gg = this.mwG;
					bb = this.mwB;
					wd = this.mwDepth;
					if (s == 0 && wantGround) {
						this.accGround[pixSlot] = this.waterBz[slot];
					}
				} else {
					rr = 0.01F;
					gg = 0.01F;
					bb = 0.015F;
				}
				this.accR[pixSlot] += rr;
				this.accG[pixSlot] += gg;
				this.accB[pixSlot] += bb;
				this.accD[pixSlot] += d;
				this.accW[pixSlot] += wd;
				this.accKnown[pixSlot]++;
			}
		}
	}

	private void shadeFullBlock(
		int id, byte kind, int x, int y, int z, int firstR, int rHi,
		double vBase, double dv, boolean four, double[] sampleX, double vCorner,
		boolean wantInfo, boolean wantBlockLight, boolean wantGround
	) {
		long[] active = this.active;
		int rSouthStart = firstR;
		while (rSouthStart <= rHi && vBase + rSouthStart * dv < vCorner) {
			rSouthStart++;
		}
		int rTopEnd = rSouthStart - 1;

		if (firstR <= rTopEnd) {
			int firstTop = nextBit(active, firstR, rTopEnd);
			if (firstTop >= 0) {
				this.shadeFullFace(id, kind, x, y, z, true, firstTop, rTopEnd, vBase, dv, four, sampleX, wantInfo, wantBlockLight, wantGround);
			}
		}
		if (rSouthStart <= rHi) {
			int firstSouth = nextBit(active, rSouthStart, rHi);
			if (firstSouth >= 0) {
				this.shadeFullFace(id, kind, x, y, z, false, firstSouth, rHi, vBase, dv, four, sampleX, wantInfo, wantBlockLight, wantGround);
			}
		}
	}

	private void shadeFullFace(
		int id, byte kind, int x, int y, int z, boolean top, int firstR, int lastR,
		double vBase, double dv, boolean four, double[] sampleX,
		boolean wantInfo, boolean wantBlockLight, boolean wantGround
	) {
		this.baker.albedo(id, x, z, top);
		float ar = this.baker.albedoR;
		float ag = this.baker.albedoG;
		float ab = this.baker.albedoB;
		if (this.blockVariation > 0) {
			float nudge = 1 + this.blockVariation * TileBaker.blockNoise(x, y, z);
			ar *= nudge;
			ag *= nudge;
			ab *= nudge;
		}
		if (kind == BlockLooks.LAVA) {
			float crust = 1 + 0.3F * TileBaker.blockNoise(x, y, z);
			ar *= crust;
			ag *= crust * crust;
			ab *= crust;
		}
		float albedoLum = Math.max(0.05F, 0.2126F * ar + 0.7152F * ag + 0.0722F * ab);

		int frontY = top ? y + 1 : y;
		int frontZ = top ? z : z + 1;
		int emissionByte = this.looks.emission[id];
		float glow = emissionByte > 0 ? (0.35F + (emissionByte / 15.0F) * 0.85F) : 0.0F;
		int faceBlockLight = wantBlockLight ? Math.max(this.reader.blockLight(x, frontY, frontZ), emissionByte) : 0;

		float ao00, ao10, ao01, ao11;
		int lx = x & 15, ly = frontY & 15, lz = frontZ & 15;
		boolean sameSec = top ? (lx >= 1 && lx <= 14 && lz >= 1 && lz <= 14) : (lx >= 1 && lx <= 14 && ly >= 1 && ly <= 14);
		if (sameSec) {
			int sx = x >> 4, sy = frontY >> 4, sz = frontZ >> 4;
			int gx = sx - this.secX0, gy = sy - this.secY0, gz = sz - this.secZ0;
			if (gx >= 0 && gx < this.secNx && gy >= 0 && gy < this.secNy && gz >= 0 && gz < this.secNz) {
				int gidx = gy * this.secXz + gz * this.secNx + gx;
				byte st = this.secState[gidx];
				if (st == SEC_UNREAD) {
					st = this.loadSection(sx, sy, sz, gidx);
				}
				if (st == SEC_EMPTY || st == SEC_MISSING || (top && frontY >= ((sy << 4) + (this.secTopY[gidx] & 0xFF)))) {
					ao00 = 1.0F;
					ao10 = 1.0F;
					ao01 = 1.0F;
					ao11 = 1.0F;
				} else {
					long[] solid = this.secSolid[gidx];
					if (top) {
						int base = (ly << 8) | (lz << 4) | lx;
						boolean n = ((solid[(base - 16) >> 6] >>> (base - 16)) & 1L) != 0L;
						boolean s = ((solid[(base + 16) >> 6] >>> (base + 16)) & 1L) != 0L;
						boolean w = ((solid[(base - 1) >> 6] >>> (base - 1)) & 1L) != 0L;
						boolean e = ((solid[(base + 1) >> 6] >>> (base + 1)) & 1L) != 0L;
						ao00 = TileBaker.corner(w, n, ((solid[(base - 17) >> 6] >>> (base - 17)) & 1L) != 0L);
						ao10 = TileBaker.corner(e, n, ((solid[(base - 15) >> 6] >>> (base - 15)) & 1L) != 0L);
						ao01 = TileBaker.corner(w, s, ((solid[(base + 15) >> 6] >>> (base + 15)) & 1L) != 0L);
						ao11 = TileBaker.corner(e, s, ((solid[(base + 17) >> 6] >>> (base + 17)) & 1L) != 0L);
					} else {
						int base = (ly << 8) | (lz << 4) | lx;
						boolean up = ((solid[(base + 256) >> 6] >>> (base + 256)) & 1L) != 0L;
						boolean dn = ((solid[(base - 256) >> 6] >>> (base - 256)) & 1L) != 0L;
						boolean w = ((solid[(base - 1) >> 6] >>> (base - 1)) & 1L) != 0L;
						boolean e = ((solid[(base + 1) >> 6] >>> (base + 1)) & 1L) != 0L;
						ao00 = TileBaker.corner(w, up, ((solid[(base + 255) >> 6] >>> (base + 255)) & 1L) != 0L);
						ao10 = TileBaker.corner(e, up, ((solid[(base + 257) >> 6] >>> (base + 257)) & 1L) != 0L);
						ao01 = TileBaker.corner(w, dn, ((solid[(base - 257) >> 6] >>> (base - 257)) & 1L) != 0L);
						ao11 = TileBaker.corner(e, dn, ((solid[(base - 255) >> 6] >>> (base - 255)) & 1L) != 0L);
					}
				}
			} else {
				sameSec = false;
				ao00 = ao10 = ao01 = ao11 = 1.0F;
			}
		} else {
			ao00 = ao10 = ao01 = ao11 = 1.0F;
		}
		if (!sameSec) {
			if (top) {
				boolean n = this.occludesFast(x, frontY, z - 1);
				boolean s = this.occludesFast(x, frontY, z + 1);
				boolean w = this.occludesFast(x - 1, frontY, z);
				boolean e = this.occludesFast(x + 1, frontY, z);
				ao00 = TileBaker.corner(w, n, this.occludesFast(x - 1, frontY, z - 1));
				ao10 = TileBaker.corner(e, n, this.occludesFast(x + 1, frontY, z - 1));
				ao01 = TileBaker.corner(w, s, this.occludesFast(x - 1, frontY, z + 1));
				ao11 = TileBaker.corner(e, s, this.occludesFast(x + 1, frontY, z + 1));
			} else {
				boolean up = this.occludesFast(x, y + 1, frontZ);
				boolean down = this.occludesFast(x, y - 1, frontZ);
				boolean w = this.occludesFast(x - 1, y, frontZ);
				boolean e = this.occludesFast(x + 1, y, frontZ);
				ao00 = TileBaker.corner(w, up, this.occludesFast(x - 1, y + 1, frontZ));
				ao10 = TileBaker.corner(e, up, this.occludesFast(x + 1, y + 1, frontZ));
				ao01 = TileBaker.corner(w, down, this.occludesFast(x - 1, y - 1, frontZ));
				ao11 = TileBaker.corner(e, down, this.occludesFast(x + 1, y - 1, frontZ));
			}
		}

		float sky00 = 1, sky10 = 1, sky01 = 1, sky11 = 1;
		float skyOcc = this.skyOcclusion;
		if (skyOcc > 0) {
			if (top) {
				sky00 = this.skyAt(x, frontY, z);
				sky10 = this.skyAt(x + 1, frontY, z);
				sky01 = this.skyAt(x, frontY, z + 1);
				sky11 = this.skyAt(x + 1, frontY, z + 1);
			} else {
				sky00 = this.skyAt(x, y + 1, frontZ);
				sky10 = this.skyAt(x + 1, y + 1, frontZ);
				sky01 = this.skyAt(x, y, frontZ);
				sky11 = this.skyAt(x + 1, y, frontZ);
			}
		}

		int faceOvBase = 0;
		int faceOvSpawn = 0;
		boolean ovCheckWest = false;
		boolean ovCheckNorth = false;
		if (wantInfo && kind == BlockLooks.SOLID) {
			ovCheckWest = (x & 15) == 0;
			ovCheckNorth = top && (z & 15) == 0;
			Overlays ov = this.baker.overlays;
			Long seed = ov.slimeSeed();
			if (seed != null && this.baker.isSlimeChunk(x >> 4, z >> 4, seed)) {
				faceOvBase |= Overlays.SLIME;
			}
			if (ov.spawnSpots() && top && this.looks.spawnOn[id]) {
				int feet = this.reader.state(x, y + 1, z);
				int head = this.reader.state(x, y + 2, z);
				if (feet != VoxelReader.UNKNOWN && head != VoxelReader.UNKNOWN && this.looks.spawnIn[feet] && this.looks.spawnIn[head]
					&& this.reader.blockLight(x, y + 1, z) == 0) {
					int sky = this.reader.skyLight(x, y + 1, z);
					faceOvSpawn = sky <= Overlays.DAYLIGHT_SPAWN_LIMIT ? Overlays.SPAWN_ANY_TIME : Overlays.SPAWN_AT_NIGHT;
				}
			}
		}

		float facing = top ? 1.0F : TileBaker.SIDE;
		float arF = ar * facing;
		float agF = ag * facing;
		float abF = ab * facing;
		float ambBase = this.ambient;
		float sunStr = this.sunStrength;
		float cornerOcc = this.cornerOcclusion;
		float hShade = this.heightShade;
		float sunTR = this.sunTintR, sunTG = this.sunTintG, sunTB = this.sunTintB;
		float shTR = this.shadowTintR, shTG = this.shadowTintG, shTB = this.shadowTintB;
		float topHeightMul = (top && hShade != 0.0F)
			? (1.0F + hShade * Math.max(-1.0F, Math.min(1.0F, (y + 1 - 64) * (1.0F / 64.0F))))
			: 1.0F;
		CpuShadowMap sm = this.shadowMap;
		int faceShadow = sm != null
			? sm.classifyFace(this, x, y, z, top, this.sunJitX, this.sunJitY, this.sunJitZ)
			: CpuShadowMap.NEEDS_4X;
		boolean faceSmooth = faceShadow != CpuShadowMap.NEEDS_4X;
		boolean faceShadowed = faceShadow == CpuShadowMap.SMOOTH_SHADOWED;
		boolean aoUniform = ao00 == ao10 && ao00 == ao01 && ao00 == ao11;
		boolean skyUniform = skyOcc == 0.0F || (sky00 == sky10 && sky00 == sky01 && sky00 == sky11);

		// Precompute constant color when face is top, smooth shadow state, uniform AO & sky!
		boolean constColor = top && faceSmooth && aoUniform && skyUniform;
		float constR = 0, constG = 0, constB = 0;
		if (constColor) {
			float ao = ao00;
			float aoSun = Math.max(0.0F, 1.0F - cornerOcc * (1.0F - ao));
			float aoSky = Math.min(ao, aoSun);
			float direct = faceShadowed ? 0.0F : sunStr * aoSun;
			float amb = ambBase * aoSky;
			if (skyOcc > 0.0F) {
				amb *= 1.0F - skyOcc * (1.0F - (0.15F + 0.85F * sky00));
			}
			float lr = (amb * shTR + direct * sunTR) * topHeightMul;
			float lg = (amb * shTG + direct * sunTG) * topHeightMul;
			float lb = (amb * shTB + direct * sunTB) * topHeightMul;
			if (glow > 0.0F) {
				if (glow > lr) lr = glow;
				if (glow > lg) lg = glow;
				if (glow > lb) lb = glow;
			}
			constR = arF * lr;
			constG = agF * lg;
			constB = abF * lb;
		}

		this.fArF = arF;
		this.fAgF = agF;
		this.fAbF = abF;
		this.fAlbedoLum = albedoLum;
		this.fGlow = glow;
		this.fTopHeightMul = topHeightMul;
		this.fAo00 = ao00;
		this.fAo10 = ao10;
		this.fAo01 = ao01;
		this.fAo11 = ao11;
		this.fSky00 = sky00;
		this.fSky10 = sky10;
		this.fSky01 = sky01;
		this.fSky11 = sky11;
		this.fConstColor = constColor;
		this.fConstR = constR;
		this.fConstG = constG;
		this.fConstB = constB;
		this.fFaceSmooth = faceSmooth;
		this.fFaceShadowed = faceShadowed;
		this.fSouthCenterLambert = top ? 1.0F : (float) (Math.max(0.0, this.sunZ) / this.sunY);
		this.fBlockLight = faceBlockLight;
		this.fOvBase = faceOvBase;
		this.fOvSpawn = faceOvSpawn;
		this.fOvWest = ovCheckWest;
		this.fOvNorth = ovCheckNorth;

		if (four && faceSmooth) {
			this.rasterSmoothFace(kind, x, y, z, top, firstR, lastR, vBase, dv, sampleX, wantInfo, wantBlockLight, wantGround);
		} else {
			this.rasterEdgeFace(kind, x, y, z, top, firstR, lastR, vBase, dv, four, sampleX, wantInfo, wantBlockLight, wantGround);
		}
	}

	/**
	 * Smooth-shadowed / smooth-lit face rasterizer: batches all active sub-rows of each pixel row
	 * (1, 2, 3, or 4 sub-rows, including top/bottom face boundary rows!) into a single analytic
	 * centroid evaluation per lane when mask/over/water are uniform.
	 */
	private void rasterSmoothFace(
		byte kind, int x, int y, int z, boolean top, int firstR, int lastR,
		double vBase, double dv, double[] sampleX,
		boolean wantInfo, boolean wantBlockLight, boolean wantGround
	) {
		long[] active = this.active;
		byte[] laneMask = this.laneMask;
		long[] waterBits = this.waterBits;
		long[] overBits = this.overBits;
		float[] accR = this.accR, accG = this.accG, accB = this.accB, accD = this.accD, accW = this.accW;
		byte[] accKnown = this.accKnown;
		int[] accLight = this.accLight;
		byte[] accOverlay = this.accOverlay;
		int[] accGround = this.accGround;

		double sin = this.sin, cos = this.cos, invSin = this.invSin, invCos = this.invCos;
		double y0 = this.startY;
		boolean constColor = this.fConstColor;
		float constR = this.fConstR, constG = this.fConstG, constB = this.fConstB;
		float arF = this.fArF, agF = this.fAgF, abF = this.fAbF;
		float glow = this.fGlow, topHeightMul = this.fTopHeightMul;
		float ao00 = this.fAo00, ao10 = this.fAo10, ao01 = this.fAo01, ao11 = this.fAo11;
		float sky00 = this.fSky00, sky10 = this.fSky10, sky01 = this.fSky01, sky11 = this.fSky11;
		float ambBase = this.ambient, skyOcc = this.skyOcclusion, cornerOcc = this.cornerOcclusion, hShade = this.heightShade;
		float sunTermC = this.fFaceShadowed ? 0.0F : (this.sunStrength * this.fSouthCenterLambert);
		float sunTR = this.sunTintR, sunTG = this.sunTintG, sunTB = this.sunTintB;
		float shTR = this.shadowTintR, shTG = this.shadowTintG, shTB = this.shadowTintB;
		int faceBlockLight = this.fBlockLight;
		double northThresh = 1.0 / (Projection.PIXELS_PER_UNIT * sin);

		int pyStart = firstR >> 2;
		int pyEnd = lastR >> 2;
		for (int py = pyStart; py <= pyEnd; py++) {
			int r0 = py << 2;
			int loOff = firstR > r0 ? (firstR - r0) : 0;
			int hiOff = lastR < r0 + 3 ? (lastR - r0) : 3;
			int spanMask = ((1 << (hiOff - loOff + 1)) - 1) << loOff;
			int wIdx = r0 >> 6;
			int sub = (int) ((active[wIdx] >>> r0) & spanMask);
			if (sub == 0) {
				continue;
			}
			int cnt = SUB_CNT[sub];
			int firstOff = Integer.numberOfTrailingZeros(sub);
			int m0 = laneMask[r0 + firstOff] & 0xFF;
			boolean batchOk = m0 != 0 && (((overBits[wIdx] >>> r0) & sub) == 0L);
			int wSub = (int) ((waterBits[wIdx] >>> r0) & sub);
			if (batchOk && wSub != 0 && wSub != sub) {
				batchOk = false;
			}
			if (batchOk && cnt > 1) {
				for (int sb = sub & (sub - 1); sb != 0; sb &= sb - 1) {
					if ((laneMask[r0 + Integer.numberOfTrailingZeros(sb)] & 0xFF) != m0) {
						batchOk = false;
						break;
					}
				}
			}
			int uniWid = -1, uniWby = 0, uniWbz = 0;
			double tEntryC = 0;
			if (batchOk && wSub != 0) {
				int firstLane = Integer.numberOfTrailingZeros(m0);
				int s0 = ((r0 + firstOff) << 2) | firstLane;
				uniWid = this.waterId[s0];
				uniWby = this.waterBy[s0];
				uniWbz = this.waterBz[s0];
				batchOk = uniWid >= 0;
				double tSum = 0;
				for (int sb = sub; sb != 0 && batchOk; sb &= sb - 1) {
					int rk = r0 + Integer.numberOfTrailingZeros(sb);
					int bSlot = rk << 2;
					tSum += this.waterT[bSlot | firstLane];
					for (int mm = m0; mm != 0; mm &= mm - 1) {
						int sl = bSlot | Integer.numberOfTrailingZeros(mm);
						if (this.waterId[sl] != uniWid || this.waterBy[sl] != uniWby || this.waterBz[sl] != uniWbz) {
							batchOk = false;
							break;
						}
					}
				}
				tEntryC = tSum / cnt;
			}
			if (!batchOk) {
				this.rasterEdgeFace(kind, x, y, z, top, r0 + loOff, r0 + hiOff, vBase, dv, true, sampleX, wantInfo, wantBlockLight, wantGround);
				continue;
			}

			active[wIdx] &= ~((long) sub << r0);
			if (sub == 15) {
				laneMask[r0] = 0;
				laneMask[r0 + 1] = 0;
				laneMask[r0 + 2] = 0;
				laneMask[r0 + 3] = 0;
			} else {
				for (int sb = sub; sb != 0; sb &= sb - 1) {
					laneMask[r0 + Integer.numberOfTrailingZeros(sb)] = 0;
				}
			}

			double vrC = vBase + (r0 + AVG_R_OFF[sub]) * dv;
			double hitYC, hitZC, fvC, tHitC;
			float heightMulC;
			if (top) {
				hitYC = y + 1;
				hitZC = (vrC + hitYC * cos) * invSin;
				fvC = hitZC - z;
				tHitC = (y0 - hitYC) * invSin;
				heightMulC = topHeightMul;
			} else {
				hitZC = z + 1;
				hitYC = (hitZC * sin - vrC) * invCos;
				fvC = 1.0 - (hitYC - y);
				tHitC = ((vrC + y0 * cos) * invSin - hitZC) * invCos;
				heightMulC = hShade != 0.0F
					? (1.0F + hShade * Math.max(-1.0F, Math.min(1.0F, ((float) hitYC - 64.0F) * (1.0F / 64.0F))))
					: 1.0F;
			}
			float cntF = cnt;
			float depthN = cntF * (float) (-(sin * hitYC + cos * hitZC) - this.depthOrigin);
			int pixBase = py << 2;
			boolean hasS0 = (sub & 1) != 0;

			if (constColor && m0 == 15 && wSub == 0 && (!hasS0 || (!wantInfo && !wantGround))) {
				float rN = constR * cntF, gN = constG * cntF, bN = constB * cntF;
				int blN = faceBlockLight * cnt;
				for (int lane = 0; lane < 4; lane++) {
					int pixSlot = pixBase | lane;
					accR[pixSlot] += rN;
					accG[pixSlot] += gN;
					accB[pixSlot] += bN;
					accD[pixSlot] += depthN;
					if (wantBlockLight) {
						accLight[pixSlot] += blN;
					}
					accKnown[pixSlot] += cnt;
				}
				continue;
			}

			float fvfC = (float) fvC;
			float aoLC = ao00 + (ao01 - ao00) * fvfC;
			float aoDC = (ao10 + (ao11 - ao10) * fvfC) - aoLC;
			float skyLC = sky00 + (sky01 - sky00) * fvfC;
			float skyDC = (sky10 + (sky11 - sky10) * fvfC) - skyLC;
			double avgX = AVG_X_OFF[sub];
			double z0C = wSub != 0 ? (vrC + y0 * cos) * invSin : 0;
			double fv0 = 0;
			if (hasS0 && wantInfo && kind == BlockLooks.SOLID && top) {
				fv0 = ((vBase + r0 * dv) + (y + 1) * cos) * invSin - z;
			}
			int blN = faceBlockLight * cnt;
			for (int mm = m0; mm != 0; mm &= mm - 1) {
				int lane = Integer.numberOfTrailingZeros(mm);
				float rr, gg, bb;
				if (constColor) {
					rr = constR;
					gg = constG;
					bb = constB;
				} else {
					float fxf = (float) ((lane + avgX) * 0.25);
					float ao = aoLC + aoDC * fxf;
					float aoSun = 1.0F - cornerOcc * (1.0F - ao);
					if (aoSun < 0.0F) aoSun = 0.0F;
					float aoSky = ao < aoSun ? ao : aoSun;
					float direct = sunTermC * aoSun;
					float amb = ambBase * aoSky;
					if (skyOcc > 0.0F) {
						float sky = skyLC + skyDC * fxf;
						amb *= 1.0F - skyOcc * (1.0F - (0.15F + 0.85F * sky));
					}
					float lr = (amb * shTR + direct * sunTR) * heightMulC;
					float lg = (amb * shTG + direct * sunTG) * heightMulC;
					float lb = (amb * shTB + direct * sunTB) * heightMulC;
					if (glow > 0.0F) {
						if (glow > lr) lr = glow;
						if (glow > lg) lg = glow;
						if (glow > lb) lb = glow;
					}
					rr = arF * lr;
					gg = agF * lg;
					bb = abF * lb;
				}
				float wd = 0;
				if (wSub != 0) {
					this.mixWater(uniWid, x, uniWby, uniWbz, x + (lane + avgX) * 0.25, y0, z0C, tEntryC, tHitC, 0, rr, gg, bb);
					rr = this.mwR;
					gg = this.mwG;
					bb = this.mwB;
					wd = this.mwDepth;
				}
				int pixSlot = pixBase | lane;
				accR[pixSlot] += rr * cntF;
				accG[pixSlot] += gg * cntF;
				accB[pixSlot] += bb * cntF;
				accD[pixSlot] += depthN;
				accW[pixSlot] += wd * cntF;
				if (wantBlockLight) {
					accLight[pixSlot] += blN;
				}
				accKnown[pixSlot] += cnt;
				if (hasS0) {
					if (wantGround) {
						accGround[pixSlot] = wSub != 0 ? uniWbz : z;
					}
					if (wantInfo && kind == BlockLooks.SOLID) {
						double fx0 = (lane + sampleX[0]) * 0.25;
						int bits = this.fOvBase;
						if (this.fOvWest && fx0 < 0.25) bits |= Overlays.CHUNK_WEST;
						if (this.fOvNorth && fv0 < northThresh) bits |= Overlays.CHUNK_NORTH;
						if (this.fOvSpawn != 0 && fx0 >= 0.3 && fx0 < 0.7 && fv0 >= 0.3 && fv0 < 0.7) bits |= this.fOvSpawn;
						accOverlay[pixSlot] = (byte) bits;
					}
				}
			}
		}
	}

	/** Per-sub-row rasterizer for shadow-edge faces, fast mode, and mixed over/water boundary rows. */
	private void rasterEdgeFace(
		byte kind, int x, int y, int z, boolean top, int firstR, int lastR,
		double vBase, double dv, boolean four, double[] sampleX,
		boolean wantInfo, boolean wantBlockLight, boolean wantGround
	) {
		long[] active = this.active;
		byte[] laneMask = this.laneMask;
		long[] waterBits = this.waterBits;
		long[] overBits = this.overBits;
		float[] accR = this.accR, accG = this.accG, accB = this.accB, accD = this.accD, accW = this.accW;
		byte[] accKnown = this.accKnown;
		int[] accLight = this.accLight;
		byte[] accOverlay = this.accOverlay;
		int[] accGround = this.accGround;

		double sin = this.sin, cos = this.cos, invSin = this.invSin, invCos = this.invCos;
		double y0 = this.startY;
		boolean constColor = this.fConstColor;
		float constR = this.fConstR, constG = this.fConstG, constB = this.fConstB;
		float arF = this.fArF, agF = this.fAgF, abF = this.fAbF;
		float albedoLum = this.fAlbedoLum, glow = this.fGlow, topHeightMul = this.fTopHeightMul;
		float ao00 = this.fAo00, ao10 = this.fAo10, ao01 = this.fAo01, ao11 = this.fAo11;
		float sky00 = this.fSky00, sky10 = this.fSky10, sky01 = this.fSky01, sky11 = this.fSky11;
		float ambBase = this.ambient, sunStr = this.sunStrength, skyOcc = this.skyOcclusion;
		float cornerOcc = this.cornerOcclusion, hShade = this.heightShade;
		float sunTR = this.sunTintR, sunTG = this.sunTintG, sunTB = this.sunTintB;
		float shTR = this.shadowTintR, shTG = this.shadowTintG, shTB = this.shadowTintB;
		boolean faceSmooth = this.fFaceSmooth, faceShadowed = this.fFaceShadowed;
		int faceBlockLight = this.fBlockLight;
		double northThresh = 1.0 / (Projection.PIXELS_PER_UNIT * sin);
		CpuShadowMap sm = this.shadowMap;

		for (int r = nextBit(active, firstR, lastR); r >= 0; r = nextBit(active, r + 1, lastR)) {
			int mask = laneMask[r] & 0xFF;
			active[r >> 6] &= ~(1L << r);
			laneMask[r] = 0;

			int py = four ? (r >> 2) : r;
			int s = four ? (r & 3) : 0;
			double vr = vBase + r * dv;
			double hitY, hitZ, fv, tHit;
			float heightMul;
			if (top) {
				hitY = y + 1;
				hitZ = (vr + hitY * cos) * invSin;
				fv = hitZ - z;
				tHit = (y0 - hitY) * invSin;
				heightMul = topHeightMul;
			} else {
				hitZ = z + 1;
				hitY = (hitZ * sin - vr) * invCos;
				fv = 1.0 - (hitY - y);
				tHit = ((vr + y0 * cos) * invSin - hitZ) * invCos;
				heightMul = hShade != 0.0F
					? (1.0F + hShade * Math.max(-1.0F, Math.min(1.0F, ((float) hitY - 64.0F) * (1.0F / 64.0F))))
					: 1.0F;
			}
			float depth = (float) (-(sin * hitY + cos * hitZ) - this.depthOrigin);

			long rBit = 1L << r;
			boolean hasOver = (overBits[r >> 6] & rBit) != 0L;
			boolean hasWater = (waterBits[r >> 6] & rBit) != 0L;
			int pixBase = py << 2;

			if (constColor && mask == 15 && !hasOver && !hasWater && (s != 0 || (!wantInfo && !wantGround))) {
				for (int lane = 0; lane < 4; lane++) {
					int pixSlot = pixBase | lane;
					accR[pixSlot] += constR;
					accG[pixSlot] += constG;
					accB[pixSlot] += constB;
					accD[pixSlot] += depth;
					if (wantBlockLight) {
						accLight[pixSlot] += faceBlockLight;
					}
					accKnown[pixSlot]++;
				}
				continue;
			}

			float fvf = (float) fv;
			float aoL = ao00 + (ao01 - ao00) * fvf;
			float aoD = (ao10 + (ao11 - ao10) * fvf) - aoL;
			float skyL = sky00 + (sky01 - sky00) * fvf;
			float skyD = (sky10 + (sky11 - sky10) * fvf) - skyL;

			double lambert = top ? 1.0 : this.southLambert[s];
			float sunTerm = (float) (sunStr * lambert);
			double sx = this.sunJitX[s];
			double sy = this.sunJitY[s];
			double sz = this.sunJitZ[s];
			double rayOy = top ? (y + 1 + 1e-4) : hitY;
			double rayOz = top ? hitZ : (z + 1 + 1e-4);

			double z0 = hasWater ? (vr + y0 * cos) * invSin : 0;
			int baseSlot = r << 2;
			double sxOff = sampleX[s];

			for (int m = mask; m != 0; m &= m - 1) {
				int lane = Integer.numberOfTrailingZeros(m);
				double fx = (lane + sxOff) * 0.25;
				float rr, gg, bb;
				if (constColor) {
					rr = constR;
					gg = constG;
					bb = constB;
				} else {
					float fxf = (float) fx;
					float ao = aoL + aoD * fxf;
					float aoSun = 1.0F - cornerOcc * (1.0F - ao);
					if (aoSun < 0.0F) aoSun = 0.0F;
					float aoSky = ao < aoSun ? ao : aoSun;
					boolean shadowed = faceShadowed;
					if (!faceSmooth && lambert > 0) {
						shadowed = sm != null
							? sm.isShadowed(this, x + fx, hitY, hitZ, top, s, true, sx, sy, sz)
							: this.blockedFast(x + fx, rayOy, rayOz, sx, sy, sz);
					}
					float direct = (!shadowed && lambert > 0) ? sunTerm * aoSun : 0.0F;
					float amb = ambBase * aoSky;
					if (skyOcc > 0.0F) {
						float sky = skyL + skyD * fxf;
						amb *= 1.0F - skyOcc * (1.0F - (0.15F + 0.85F * sky));
					}
					float lr = (amb * shTR + direct * sunTR) * heightMul;
					float lg = (amb * shTG + direct * sunTG) * heightMul;
					float lb = (amb * shTB + direct * sunTB) * heightMul;
					if (glow > 0.0F) {
						if (glow > lr) lr = glow;
						if (glow > lg) lg = glow;
						if (glow > lb) lb = glow;
					}
					rr = arF * lr;
					gg = agF * lg;
					bb = abF * lb;
				}

				int slot = baseSlot | lane;
				if (hasOver) {
					float thr = this.through[slot];
					if (thr < 1.0F) {
						float l = (0.2126F * rr + 0.7152F * gg + 0.0722F * bb) / albedoLum;
						rr = rr * thr + this.overR[slot] * l;
						gg = gg * thr + this.overG[slot] * l;
						bb = bb * thr + this.overB[slot] * l;
					}
				}
				float wd = 0;
				int wid = hasWater ? this.waterId[slot] : -1;
				if (wid >= 0) {
					this.mixWater(wid, x, this.waterBy[slot], this.waterBz[slot], x + fx, y0, z0, this.waterT[slot], tHit, s, rr, gg, bb);
					rr = this.mwR;
					gg = this.mwG;
					bb = this.mwB;
					wd = this.mwDepth;
				}
				int pixSlot = pixBase | lane;
				accR[pixSlot] += rr;
				accG[pixSlot] += gg;
				accB[pixSlot] += bb;
				accD[pixSlot] += depth;
				accW[pixSlot] += wd;
				if (wantBlockLight) {
					accLight[pixSlot] += faceBlockLight;
				}
				accKnown[pixSlot]++;

				if (s == 0) {
					if (wantGround) {
						accGround[pixSlot] = wid >= 0 ? this.waterBz[slot] : z;
					}
					if (wantInfo && kind == BlockLooks.SOLID) {
						int bits = this.fOvBase;
						if (this.fOvWest && fx < 0.25) bits |= Overlays.CHUNK_WEST;
						if (this.fOvNorth && fv < northThresh) bits |= Overlays.CHUNK_NORTH;
						if (this.fOvSpawn != 0 && fx >= 0.3 && fx < 0.7 && fv >= 0.3 && fv < 0.7) bits |= this.fOvSpawn;
						accOverlay[pixSlot] = (byte) bits;
					}
				}
			}
		}
	}

	private void handlePartial(
		int id, byte kind, int shape, int x, int y, int z, int firstR, int rHi,
		double vBase, double dv, boolean four, double[] sampleX, double vCorner,
		boolean wantInfo, boolean wantBlockLight, boolean wantGround
	) {
		float[] boxes = this.looks.shapes[shape];
		int wet = this.looks.wetShape[id];
		long[] active = this.active;
		byte[] laneMask = this.laneMask;
		long[] waterBits = this.waterBits;
		long[] waterFullBits = this.waterFullBits;
		long[] overBits = this.overBits;
		double sin = this.sin;
		double cos = this.cos;
		double invSin = this.invSin;
		double invCos = this.invCos;
		double y0 = this.startY;
		double tTopCell = (y0 - (y + 1)) * invSin;
		double tBotCell = (y0 - y) * invSin;

		for (int r = firstR; r >= 0; r = nextBit(active, r + 1, rHi)) {
			int mask = laneMask[r] & 0xFF;
			int py = four ? (r >> 2) : r;
			int s = four ? (r & 3) : 0;
			double vr = vBase + r * dv;
			double z0 = (vr + y0 * cos) * invSin;
			double tSouthCell = (z0 - (z + 1)) * invCos;
			double tNorthCell = (z0 - z) * invCos;
			boolean enteredTop = vr < vCorner;
			double tIn = enteredTop ? tTopCell : tSouthCell;
			double tOut = Math.min(tBotCell, tNorthCell);
			double sxOff = sampleX[s];
			int baseSlot = r << 2;
			int pixBase = py << 2;
			long rBit = 1L << r;

			for (int m = mask; m != 0; m &= m - 1) {
				int lane = Integer.numberOfTrailingZeros(m);
				double fx = (lane + sxOff) * 0.25;
				double best = Double.MAX_VALUE;
				boolean shapeTop = enteredTop;
				for (int i = 0; i < boxes.length; i += 6) {
					if (fx < boxes[i] || fx >= boxes[i + 3]) {
						continue;
					}
					double tTop = (y0 - y - boxes[i + 4]) * invSin;
					double tSouth = (z0 - z - boxes[i + 5]) * invCos;
					double enter = Math.max(tIn, Math.max(tTop, tSouth));
					double exit = Math.min(tOut, Math.min((y0 - y - boxes[i + 1]) * invSin, (z0 - z - boxes[i + 2]) * invCos));
					if (enter < exit && enter < best) {
						best = enter;
						shapeTop = enter == tIn ? enteredTop : tTop >= tSouth;
					}
				}
				boolean hit = best != Double.MAX_VALUE;
				int slot = baseSlot | lane;
				if (wet >= 0 && (!hit || best > tIn)) {
					if ((waterBits[r >> 6] & rBit) == 0L) {
						waterBits[r >> 6] |= rBit;
						for (int k = 0; k < 4; k++) this.waterId[baseSlot | k] = -1;
					}
					if (this.waterId[slot] < 0) {
						this.waterId[slot] = wet;
						this.waterT[slot] = tIn;
						this.waterBy[slot] = y;
						this.waterBz[slot] = z;
					}
				}
				if (!hit) {
					continue;
				}
				if (kind == BlockLooks.GLASS) {
					if ((overBits[r >> 6] & rBit) == 0L) {
						overBits[r >> 6] |= rBit;
						for (int k = 0; k < 4; k++) {
							int sl = baseSlot | k;
							this.overR[sl] = 0;
							this.overG[sl] = 0;
							this.overB[sl] = 0;
							this.through[sl] = 1.0F;
						}
					}
					this.baker.albedo(id, x, z, true);
					float thr = this.through[slot];
					this.overR[slot] += thr * 0.25F * this.baker.albedoR;
					this.overG[slot] += thr * 0.25F * this.baker.albedoG;
					this.overB[slot] += thr * 0.25F * this.baker.albedoB;
					this.through[slot] = thr * 0.75F;
					continue;
				}

				mask &= ~(1 << lane);
				double hitY = y0 - best * sin;
				double hitZ = z0 - best * cos;
				float depth = (float) (-(sin * hitY + cos * hitZ) - this.depthOrigin);

				this.baker.albedo(id, x, z, shapeTop);
				float ar = this.baker.albedoR;
				float ag = this.baker.albedoG;
				float ab = this.baker.albedoB;
				if (this.blockVariation > 0) {
					float nudge = 1 + this.blockVariation * TileBaker.blockNoise(x, y, z);
					ar *= nudge;
					ag *= nudge;
					ab *= nudge;
				}
				int frontY = shapeTop ? y + 1 : y;
				int frontZ = shapeTop ? z : z + 1;
				float ao = shapeTop
					? this.ambientOcclusionTop(x, y + 1, z, fx, hitZ - z)
					: this.ambientOcclusionSouth(x, y, z + 1, fx, hitY - y);
				float sky = this.skyOcclusion > 0
					? (shapeTop ? this.skyTop(x, y + 1, z, fx, hitZ - z) : this.skySouth(x, y, z + 1, fx, hitY - y))
					: 1.0F;
				double lambert = shapeTop ? 1.0 : this.southLambert[s];
				boolean shadowed = false;
				if (lambert > 0) {
					CpuShadowMap sm = this.shadowMap;
					shadowed = sm != null
						? sm.isShadowed(this, x + fx, hitY, hitZ, shapeTop, s, true, this.sunJitX[s], this.sunJitY[s], this.sunJitZ[s])
						: this.blockedFast(x + fx, shapeTop ? hitY + 1e-4 : hitY, shapeTop ? hitZ : hitZ + 1e-4, this.sunJitX[s], this.sunJitY[s], this.sunJitZ[s]);
				}
				int emissionByte = this.looks.emission[id];
				this.lighting.surface(lambert, shadowed, ao, sky, emissionByte / 15.0F, shapeTop ? 1.0F : TileBaker.SIDE, hitY, this.light);
				float rr = ar * this.light[0];
				float gg = ag * this.light[1];
				float bb = ab * this.light[2];

				if ((overBits[r >> 6] & rBit) != 0L) {
					float thr = this.through[slot];
					if (thr < 1.0F) {
						float l = (0.2126F * rr + 0.7152F * gg + 0.0722F * bb) / Math.max(0.05F, 0.2126F * ar + 0.7152F * ag + 0.0722F * ab);
						rr = rr * thr + this.overR[slot] * l;
						gg = gg * thr + this.overG[slot] * l;
						bb = bb * thr + this.overB[slot] * l;
					}
				}
				float wd = 0;
				int wid = (waterBits[r >> 6] & rBit) != 0L ? this.waterId[slot] : -1;
				if (wid >= 0) {
					this.mixWater(wid, x, this.waterBy[slot], this.waterBz[slot], x + fx, y0, z0, this.waterT[slot], best, s, rr, gg, bb);
					rr = this.mwR;
					gg = this.mwG;
					bb = this.mwB;
					wd = this.mwDepth;
				}
				int pixSlot = pixBase | lane;
				this.accR[pixSlot] += rr;
				this.accG[pixSlot] += gg;
				this.accB[pixSlot] += bb;
				this.accD[pixSlot] += depth;
				this.accW[pixSlot] += wd;
				if (wantBlockLight) {
					this.accLight[pixSlot] += Math.max(this.reader.blockLight(x, frontY, frontZ), emissionByte);
				}
				this.accKnown[pixSlot]++;

				if (s == 0) {
					if (wantGround) {
						this.accGround[pixSlot] = wid >= 0 ? this.waterBz[slot] : z;
					}
					if (wantInfo) {
						this.accOverlay[pixSlot] = (byte) this.overlayBitsSingle(id, x, y, z, shapeTop, fx, hitZ - z);
					}
				}
			}
			laneMask[r] = (byte) mask;
			if (mask == 0) {
				active[r >> 6] &= ~rBit;
			}
		}
	}

	private int overlayBitsSingle(int id, int x, int y, int z, boolean top, double fx, double fz) {
		int bits = 0;
		if ((x & 15) == 0 && fx < 0.25) {
			bits |= Overlays.CHUNK_WEST;
		}
		if (top && (z & 15) == 0 && fz < 1.0 / (Projection.PIXELS_PER_UNIT * this.sin)) {
			bits |= Overlays.CHUNK_NORTH;
		}
		Overlays ov = this.baker.overlays;
		Long seed = ov.slimeSeed();
		if (seed != null && this.baker.isSlimeChunk(x >> 4, z >> 4, seed)) {
			bits |= Overlays.SLIME;
		}
		if (ov.spawnSpots() && top && this.looks.spawnOn[id] && fx >= 0.3 && fx < 0.7 && fz >= 0.3 && fz < 0.7) {
			int feet = this.reader.state(x, y + 1, z);
			int head = this.reader.state(x, y + 2, z);
			if (feet != VoxelReader.UNKNOWN && head != VoxelReader.UNKNOWN && this.looks.spawnIn[feet] && this.looks.spawnIn[head]
				&& this.reader.blockLight(x, y + 1, z) == 0) {
				int sky = this.reader.skyLight(x, y + 1, z);
				bits |= sky <= Overlays.DAYLIGHT_SPAWN_LIMIT ? Overlays.SPAWN_ANY_TIME : Overlays.SPAWN_AT_NIGHT;
			}
		}
		return bits;
	}

	private float ambientOcclusionTop(int x, int y, int z, double fx, double fz) {
		boolean n = this.occludesFast(x, y, z - 1);
		boolean s = this.occludesFast(x, y, z + 1);
		boolean w = this.occludesFast(x - 1, y, z);
		boolean e = this.occludesFast(x + 1, y, z);
		float a = TileBaker.corner(w, n, this.occludesFast(x - 1, y, z - 1));
		float b = TileBaker.corner(e, n, this.occludesFast(x + 1, y, z - 1));
		float c = TileBaker.corner(w, s, this.occludesFast(x - 1, y, z + 1));
		float d = TileBaker.corner(e, s, this.occludesFast(x + 1, y, z + 1));
		float top = (float) (a + (b - a) * fx);
		float bot = (float) (c + (d - c) * fx);
		return (float) (top + (bot - top) * fz);
	}

	private float ambientOcclusionSouth(int x, int y, int z, double fx, double fy) {
		boolean up = this.occludesFast(x, y + 1, z);
		boolean down = this.occludesFast(x, y - 1, z);
		boolean w = this.occludesFast(x - 1, y, z);
		boolean e = this.occludesFast(x + 1, y, z);
		float a = TileBaker.corner(w, up, this.occludesFast(x - 1, y + 1, z));
		float b = TileBaker.corner(e, up, this.occludesFast(x + 1, y + 1, z));
		float c = TileBaker.corner(w, down, this.occludesFast(x - 1, y - 1, z));
		float d = TileBaker.corner(e, down, this.occludesFast(x + 1, y - 1, z));
		float top = (float) (a + (b - a) * fx);
		float bot = (float) (c + (d - c) * fx);
		return (float) (top + (bot - top) * (1 - fy));
	}

	private float skyTop(int x, int y, int z, double fx, double fz) {
		float a = this.skyAt(x, y, z), b = this.skyAt(x + 1, y, z), c = this.skyAt(x, y, z + 1), d = this.skyAt(x + 1, y, z + 1);
		float top = (float) (a + (b - a) * fx);
		float bot = (float) (c + (d - c) * fx);
		return (float) (top + (bot - top) * fz);
	}

	private float skySouth(int x, int y, int z, double fx, double fy) {
		float a = this.skyAt(x, y + 1, z), b = this.skyAt(x + 1, y + 1, z), c = this.skyAt(x, y, z), d = this.skyAt(x + 1, y, z);
		float top = (float) (a + (b - a) * fx);
		float bot = (float) (c + (d - c) * fx);
		return (float) (top + (bot - top) * (1 - fy));
	}

	private float mwR, mwG, mwB, mwDepth;

	private void mixWater(int waterId, int x, int by, int bz, double u, double y0, double z0, double tEntry, double tHit, int sample, float inR, float inG, float inB) {
		if (x != this.cachedWaterX || by != this.cachedWaterBy || bz != this.cachedWaterBz || waterId != this.cachedWaterId) {
			this.cachedWaterX = x;
			this.cachedWaterBy = by;
			this.cachedWaterBz = bz;
			this.cachedWaterId = waterId;
			this.baker.albedo(waterId, x, bz, true);
			float wr = this.baker.albedoR;
			float wg = this.baker.albedoG;
			float wb = this.baker.albedoB;
			this.cwr = wr;
			this.cwg = wg;
			this.cwb = wb;
			if (this.clearWater) {
				float peak = Math.max(1e-4F, Math.max(wr, Math.max(wg, wb)));
				this.ckr = 0.45F * (1.0F - wr / peak) + 0.16F;
				this.ckg = 0.45F * (1.0F - wg / peak) + 0.16F;
				this.ckb = 0.45F * (1.0F - wb / peak) + 0.16F;
				float l = 0.2126F * wr + 0.7152F * wg + 0.0722F * wb;
				this.cDeepR = Math.max(0.0F, l + (wr - l) * 1.2F);
				this.cDeepG = Math.max(0.0F, l + (wg - l) * 1.2F);
				this.cDeepB = Math.max(0.0F, l + (wb - l) * 1.2F);
			}
			this.cWaterHeightFactor = this.heightShade != 0
				? 1.0F + this.heightShade * (float) Math.max(-1.0, Math.min(1.0, (by + 1 - 64) / 64.0))
				: 1.0F;
			if (this.skyOcclusion > 0) {
				this.cwSky00 = this.skyAt(x, by + 1, bz);
				this.cwSky10 = this.skyAt(x + 1, by + 1, bz);
				this.cwSky01 = this.skyAt(x, by + 1, bz + 1);
				this.cwSky11 = this.skyAt(x + 1, by + 1, bz + 1);
			}
		}

		double sy = this.sunY + TileBaker.SUN_JITTER[sample][1];
		double wy = y0 - tEntry * this.sin;
		double oz = z0 - tEntry * this.cos;
		CpuShadowMap sm = this.shadowMap;
		boolean shadow = sm != null
			? sm.isShadowed(this, u, wy, oz, true, sample, false, this.sunX, sy, this.sunZ)
			: this.blockedFast(u, wy + 1e-4, oz, this.sunX, sy, this.sunZ);
		float amb = this.ambient;
		if (this.skyOcclusion > 0) {
			float fx = (float) (u - x);
			float fz = (float) (oz - bz);
			float sTop = this.cwSky00 + (this.cwSky10 - this.cwSky00) * fx;
			float sBot = this.cwSky01 + (this.cwSky11 - this.cwSky01) * fx;
			float sky = sTop + (sBot - sTop) * fz;
			amb *= 1.0F - this.skyOcclusion * (1.0F - (0.15F + 0.85F * sky));
		}
		float lt = (amb + (shadow ? 0.0F : this.sunStrength)) * this.cWaterHeightFactor;
		float depth = (float) Math.max(0.0, tHit - tEntry);
		this.mwDepth = depth;
		if (this.clearWater) {
			float tr = fastExpNeg(depth * this.ckr);
			float tg = fastExpNeg(depth * this.ckg);
			float tb = fastExpNeg(depth * this.ckb);
			float deep = lt * (0.3F + 0.7F * fastExpNeg(depth * (1.0F / 18.0F)));
			this.mwR = inR * tr + this.cDeepR * deep * (1.0F - tr);
			this.mwG = inG * tg + this.cDeepG * deep * (1.0F - tg);
			this.mwB = inB * tb + this.cDeepB * deep * (1.0F - tb);
			return;
		}
		float a = Math.max(0.5F, Math.min(0.94F, 1.0F - fastExpNeg(0.2F * depth)));
		float invA = 1.0F - a;
		float wla = lt * a;
		this.mwR = inR * invA + this.cwr * wla;
		this.mwG = inG * invA + this.cwg * wla;
		this.mwB = inB * invA + this.cwb * wla;
	}

	private static void setBits(long[] bits, int from, int to) {
		int w = from >> 6;
		int last = to >> 6;
		long first = -1L << (from & 63);
		long end = -1L >>> (63 - (to & 63));
		if (w == last) {
			bits[w] |= first & end;
			return;
		}
		bits[w] |= first;
		for (int k = w + 1; k < last; k++) {
			bits[k] = -1L;
		}
		bits[last] |= end;
	}

	private static int nextDryBit(long[] active, long[] waterFull, int from, int to) {
		if (from > to) {
			return -1;
		}
		int w = from >> 6;
		int last = to >> 6;
		long word = (active[w] & ~waterFull[w]) & (-1L << (from & 63));
		while (true) {
			if (w == last) {
				word &= -1L >>> (63 - (to & 63));
			}
			if (word != 0) {
				return (w << 6) + Long.numberOfTrailingZeros(word);
			}
			if (w == last) {
				return -1;
			}
			w++;
			word = active[w] & ~waterFull[w];
		}
	}

	private static int nextBit(long[] bits, int from, int to) {
		if (from > to) {
			return -1;
		}
		int w = from >> 6;
		int last = to >> 6;
		long word = bits[w] & (-1L << (from & 63));
		while (true) {
			if (w == last) {
				word &= -1L >>> (63 - (to & 63));
			}
			if (word != 0) {
				return (w << 6) + Long.numberOfTrailingZeros(word);
			}
			if (w == last) {
				return -1;
			}
			w++;
			word = bits[w];
		}
	}

	private static int prevBit(long[] bits, int from, int to) {
		if (to < from) {
			return -1;
		}
		int w = to >> 6;
		int first = from >> 6;
		long word = bits[w] & (-1L >>> (63 - (to & 63)));
		while (true) {
			if (w == first) {
				word &= -1L << (from & 63);
			}
			if (word != 0) {
				return (w << 6) + 63 - Long.numberOfLeadingZeros(word);
			}
			if (w == first) {
				return -1;
			}
			w--;
			word = bits[w];
		}
	}
}
