#version 330
//? if >=26.3 {
#extension GL_ARB_separate_shader_objects : require
//?}

// The radar's icons, their solid pieces and their pictures in one draw (IconBatch): a piece whose
// place on the texture is off it, at -1, is its colour alone, as the GUI's own shader for solid shapes
// draws it; any other is the texture there times its colour, as the GUI's shader for pictures does.
// So a pen of animals, each head a frame and a face, draws in one go and looks the same.

//? if >=26.3 {
layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    mat4 TextureMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
};
//?} else if >=1.21.11 {
/*layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
    mat4 TextureMat;
};
*///?} else if <1.21.6 {
/*uniform vec4 ColorModulator;
*///?} else {
/*layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
    mat4 TextureMat;
    float LineWidth;
};
*///?}

uniform sampler2D Sampler0;

//? if >=26.3 {
layout(location = 0) in vec2 maskUv;
layout(location = 1) in vec4 params;

layout(location = 0) out vec4 fragColor;
//?} else {
/*in vec2 maskUv;
in vec4 params;

out vec4 fragColor;
*///?}

void main() {
    // Read whether or not it's used, so every pixel of a draw reads the same way.
    vec4 texel = texture(Sampler0, maskUv);
    bool solid = maskUv.x < -0.5;
    vec4 color = solid ? params : texel * params;
    // Where each of the GUI's shaders leaves a pixel out: the solid one where it's clear, and
    // the picture one, before 1.21.2, where it's under a tenth opaque.
    //? if <1.21.2 {
    /*if (solid ? color.a == 0.0 : color.a < 0.1) {
    *///?} else {
    if (color.a == 0.0) {
    //?}
        discard;
    }
    fragColor = color * ColorModulator;
}
