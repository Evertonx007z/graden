package com.graden.editor

/**
 * Glow and RGB split on an adjustment clip. [radius] and [split] are fractions of the canvas height, so the preview
 * and the export match. The clip's opacity (keyframed or not) scales their strength.
 */
data class Efx(
    val glow: Float = 0f,
    val radius: Float = 0.03f,
    val threshold: Float = 0.6f,
    val split: Float = 0f,
    val angle: Float = 0f,
) {
    val active: Boolean get() = glow > 0f || split > 0f
}

/** The export's effect pass (GLSL), over a copy of the composition. */
const val EFX_GLSL = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uSrc;
uniform vec4 uRect;
uniform float uAspect;
uniform vec2 uSplit;
uniform vec3 uGlow;

vec3 at(vec2 uv) {
    vec2 o = uRect.xy + clamp(uv, 0.0, 1.0) * uRect.zw;
    return texture2D(uSrc, vec2(o.x, 1.0 - o.y)).rgb;
}
void main() {
    vec4 orig = texture2D(uSrc, vUv);
    vec2 uv = (vec2(vUv.x, 1.0 - vUv.y) - uRect.xy) / uRect.zw;
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) { gl_FragColor = orig; return; }
    vec2 toUv = vec2(1.0 / uAspect, 1.0);
    vec2 d = uSplit * toUv;
    vec3 c = vec3(at(uv + d).r, at(uv).g, at(uv - d).b);
    if (uGlow.x > 0.0) {
        vec3 sum = vec3(0.0);
        float total = 0.0;
        for (int i = 0; i < 48; i++) {
            float k = (float(i) + 0.5) / 48.0;
            float a = float(i) * 2.39996;
            vec3 s = at(uv + vec2(cos(a), sin(a)) * sqrt(k) * uGlow.y * toUv);
            float l = dot(s, vec3(0.2126, 0.7152, 0.0722));
            float w = 1.0 - k * 0.7;
            sum += s * smoothstep(uGlow.z, uGlow.z + 0.2, l) * w;
            total += w;
        }
        vec3 g = clamp(sum / total * uGlow.x, 0.0, 1.0);
        c = 1.0 - (1.0 - clamp(c, 0.0, 1.0)) * (1.0 - g);
    }
    gl_FragColor = vec4(c, 1.0);
}
"""

/** The same pass for the live preview (AGSL, Android 13+): the content is the canvas itself. */
const val EFX_AGSL = """
uniform shader content;
uniform float2 uSize;
uniform float2 uSplit;
uniform float3 uGlow;

half4 at(float2 p) {
    return content.eval(clamp(p, float2(0.5), uSize - float2(0.5)));
}
half4 main(float2 coord) {
    float2 d = uSplit * uSize.y;
    half4 mid = at(coord);
    float3 c = float3(at(coord + d).r, mid.g, at(coord - d).b);
    if (uGlow.x > 0.0) {
        float3 sum = float3(0.0);
        float total = 0.0;
        for (int i = 0; i < 48; i++) {
            float k = (float(i) + 0.5) / 48.0;
            float a = float(i) * 2.39996;
            float3 s = float3(at(coord + float2(cos(a), sin(a)) * sqrt(k) * uGlow.y * uSize.y).rgb);
            float l = dot(s, float3(0.2126, 0.7152, 0.0722));
            float w = 1.0 - k * 0.7;
            sum += s * smoothstep(uGlow.z, uGlow.z + 0.2, l) * w;
            total += w;
        }
        float3 g = clamp(sum / total * uGlow.x, 0.0, 1.0);
        c = 1.0 - (1.0 - clamp(c, 0.0, 1.0)) * (1.0 - g);
    }
    return half4(half3(c), mid.a);
}
"""
