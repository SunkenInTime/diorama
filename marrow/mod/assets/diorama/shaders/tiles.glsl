// Finds the tile under a spot of the map and reads its picture. Included by the shaders that draw a view.

// Per size of tile (each covers twice the last), the 64 by 64 around the view: which tile, and its layer or -1.
layout(std430, binding = 0) readonly buffer Table { ivec4 table[]; };
layout(binding = 20) uniform sampler2DArray pictures;
layout(binding = 21) uniform sampler2DArray spots;
layout(binding = 22) uniform sampler2DArray extra;

layout(std140, binding = 28) uniform View {
	ivec4 size;     // canvas pixels, layer of the canvas, tile size to draw from
	vec4 place;     // the canvas's centre in map units past the base tile's corner, units a pixel, how opaque
	ivec4 base;     // the base tile, mask layer, flags
	vec4 turn;      // cos, sin, night, corner radius (-1 round)
	vec4 air;       // seconds, fog's scale, noise origin
	vec4 mask;      // mask's corner in map units past the base tile, units across, blur
	ivec4 chunk;    // the base tile's west block, slime table's corner
	vec4 lines;     // chunk grid, slime, spawn spots, screen pixels a texel of a tile
};

const int ROUND = 1, SMOKE = 2, CAVE = 4, FAST = 8, NO_FOG = 16;
const float SIN = 0.7660444431, COS = 0.6427876097;

int layer_of(ivec2 t, int lod) {
	ivec4 e = table[(lod << 12) | ((t.y & 63) << 6) | (t.x & 63)];
	return e.xy == t ? e.z : -1;
}

/// The layer holding map point `p` at the wanted tile size or the nearest there is, and where on it.
int find(vec2 p, int lod, out vec2 uv, out int got) {
	for (int k = 0; k < 4; k++) {
		for (int side = -1; side <= 1; side += 2) {
			int l = lod + (k == 0 ? 0 : side * k);
			if (l < 0 || l > 6 || k == 0 && side == 1) continue;
			// The base tile's own corner first, whole: far from it a float couldn't hold the tile's number.
			ivec2 b = base.xy >> l;
			vec2 q = (vec2(base.xy - (b << l)) + p / 128.0) / float(1 << l);
			vec2 f = floor(q);
			int layer = layer_of(b + ivec2(f), l);
			if (layer >= 0) { uv = q - f; got = l; return layer; }
		}
	}
	uv = vec2(0.0);
	got = lod;
	return -1;
}
