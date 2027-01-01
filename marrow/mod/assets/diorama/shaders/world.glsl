// The world as the card holds it, and how rays move through it. Included by the shaders that trace.
//
// The map's window is 32 by 32 chunks. A chunk's place goes by the low bits of its coordinates, so
// nothing moves as the player does. Positions are kept relative to the tile, where floats are exact enough.

layout(std430, binding = 0) readonly buffer Chunks { ivec4 chunks[]; };     // per place: x, z, top, solid top
layout(std430, binding = 1) readonly buffer Sections { ivec2 sections[]; }; // per section: its one block or -1, where its blocks are
layout(std430, binding = 2) readonly buffer Columns { int columns[]; };     // per column: open height, then surface, 16 bits each
layout(std430, binding = 3) readonly buffer Ids { uint ids[]; };
layout(std430, binding = 4) readonly buffer Solid { uint solid[]; };        // per section 128 words: solid, then per section smaller than a cube
layout(std430, binding = 5) readonly buffer Tints { uint tints[]; };
layout(std430, binding = 6) readonly buffer Looks { uint looks[]; };
layout(std430, binding = 7) readonly buffer Boxes { uint boxes[]; };

layout(std140, binding = 28) uniform View {
	ivec4 tile;      // west edge, base z, first row's height, lowest height
	ivec4 world;     // lowest section, sections, highest height, west chunk of the window
	ivec4 window;    // north chunk of the window, partial words' offset, cave ceiling or none, flags
	vec4 camera;     // sin, cos, the tile's north edge past the base z at y 0, start of depth
	vec4 sun;        // direction, height it's stretched by
	vec4 grade;      // saturation, exposure, outline, sky occlusion
	vec4 light;      // ambient, sun strength, height shade, corner
	vec4 sun_tint;
	vec4 sky_tint;
	ivec4 target;    // layer, slot of the work area
};

const int AIR = 0, SOLID = 1, WATER = 2, LAVA = 3, GLASS = 4, PLANT = 5;
const int NONE = -1;
const float SIDE = 0.82;
const float SHADOW_DISTANCE = 40.0;
const int LOOK = 12;

int look_kind(int id) { return int(looks[id * LOOK] & 0xFFu); }
int look_shape(int id) { return int(looks[id * LOOK + 1]); }
int look_wet(int id) { return int(looks[id * LOOK + 2]); }
float look_emission(int id) { return float((looks[id * LOOK] >> 16) & 0xFFu); }

int place(int cx, int cz) { return ((cz & 31) << 5) | (cx & 31); }

bool in_window(int cx, int cz) { return uint(cx - world.w) < 32u && uint(cz - window.x) < 32u; }

/// The place of the chunk at these chunk coordinates, or -1.
int chunk_at(int cx, int cz) {
	if (!in_window(cx, cz)) return NONE;
	int c = place(cx, cz);
	return chunks[c].x == cx && chunks[c].y == cz ? c : NONE;
}

int state(ivec3 p) {
	if (p.y < tile.w || p.y >= world.z) return 0;
	int c = chunk_at(p.x >> 4, p.z >> 4);
	if (c < 0) return NONE;
	ivec2 s = sections[c * world.y + (p.y >> 4) - world.x];
	if (s.x >= 0) return s.x;
	int i = s.y + (((p.y & 15) << 8) | ((p.z & 15) << 4) | (p.x & 15));
	return int((ids[i >> 1] >> ((i & 1) << 4)) & 0xFFFFu);
}

/// Whether the block is solid. No chunk counts as open.
bool is_solid(ivec3 p) {
	if (p.y < tile.w || p.y >= world.z || !in_window(p.x >> 4, p.z >> 4)) return false;
	int s = place(p.x >> 4, p.z >> 4) * world.y + (p.y >> 4) - world.x;
	return ((solid[(s << 7) + ((p.y & 15) << 3) + ((p.z & 15) >> 1)] >> (((p.z & 1) << 4) | (p.x & 15))) & 1u) != 0u;
}

bool is_partial(ivec3 p) {
	int s = place(p.x >> 4, p.z >> 4) * world.y + (p.y >> 4) - world.x;
	return ((solid[window.y + (s << 7) + ((p.y & 15) << 3) + ((p.z & 15) >> 1)] >> (((p.z & 1) << 4) | (p.x & 15))) & 1u) != 0u;
}

/// Whether a ray meets one of the boxes of the smaller block in this cell, `p` from its corner.
bool meets_shape(ivec3 cell, vec3 p, vec3 d) {
	int id = state(cell);
	if (id < 0) return true;
	int shape = look_shape(id);
	if (shape == 0) return true;
	vec3 inv = 1.0 / d;
	uint i = boxes[shape], end = boxes[shape + 1];
	for (; i < end; i += 6u) {
		vec3 lo = uintBitsToFloat(uvec3(boxes[i], boxes[i + 1u], boxes[i + 2u]));
		vec3 hi = uintBitsToFloat(uvec3(boxes[i + 3u], boxes[i + 4u], boxes[i + 5u]));
		vec3 a = (lo - p) * inv, b = (hi - p) * inv;
		vec3 n = min(a, b), f = max(a, b);
		if (max(max(n.x, n.y), max(n.z, 0.0)) <= min(f.x, min(f.y, f.z))) return true;
	}
	return false;
}
