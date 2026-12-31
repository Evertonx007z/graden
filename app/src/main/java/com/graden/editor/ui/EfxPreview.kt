package com.graden.editor.ui

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import com.graden.editor.Efx
import com.graden.editor.Look
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/*
 * The preview's Deep Glow, RGB Split and Chromatic Zoom Blur (the export does the same in GL).
 * Based on AbsentMotion by the AbsentMotion authors (Apache 2.0).
 */
@RequiresApi(33)
internal class EfxPreview {
    private val glow = RuntimeShader(GLOW)
    private val split = RuntimeShader(SPLIT)
    private val chromatic = RuntimeShader(CHROMATIC)

    private fun run(s: RuntimeShader) = RenderEffect.createRuntimeShaderEffect(s, "content")
    private fun then(first: RenderEffect?, next: RenderEffect) =
        if (first == null) next else RenderEffect.createChainEffect(next, first)

    /**
     * [base] is what the effects go over (an adjustment clip's transform), or null for a picture clip, whose own
     * picture is the content. [opacity] fades the effects themselves (an adjustment clip's opacity; a picture clip
     * passes 1, its opacity fading the whole layer instead). [unitScale] is how much the layer is scaled on screen
     * after this effect: the glow's reach and the split are divided by it, so they keep their canvas size, as in
     * the export, instead of shrinking with a scaled-down clip. The chromatic zoom is a ratio and needs no such
     * correction. Order: Glow, then RGB Split, then Chromatic Zoom Blur, as in the export.
     */
    fun apply(
        base: RenderEffect?, e: Efx, opacity: Float, width: Float, height: Float,
        reveal: Look? = null, aspect: Float = 16f / 9f, unitScale: Float = 1f,
    ): RenderEffect? {
        val unit = if (unitScale > 0.01f) unitScale else 1f
        var out = base
        if (e.glow) {
            // One shader, not a chain of blend effects: the chain's blur/blend stages came back
            // empty on device (RGB split, a single shader, worked). Bright light is gathered in a
            // spiral at three widths and screened back over the picture here.
            glow.setFloatUniform("uSize", width, height)
            glow.setReveal(reveal, aspect)
            glow.setFloatUniform("uThreshold", e.threshold)
            glow.setFloatUniform("uKnee", e.softness)
            glow.setFloatUniform("uRadius", e.radius * height / unit)
            glow.setFloatUniform("uFalloff", e.falloff)
            glow.setFloatUniform("uGain", e.glowOpacity * opacity * 2f.pow(e.exposure) * 5f)
            glow.setFloatUniform("uOriginal", (1f - (1f - e.original) * opacity).coerceIn(0f, 1f))
            glow.setFloatUniform("uOutside", e.outside)
            glow.setFloatUniform("uSat", e.saturation)
            glow.setFloatUniform("uVib", e.vibrance)
            glow.setFloatUniform("uHue", Math.toRadians(e.hue.toDouble()).toFloat())
            val t = e.tintColor
            glow.setFloatUniform("uTint", (t shr 16 and 255) / 255f, (t shr 8 and 255) / 255f, (t and 255) / 255f, e.tint)
            out = then(base, run(glow))
        }
        // Off: the split draws nothing, but its amount is kept for when it is switched back on.
        val s = (if (e.splitOn) e.split else 0f) * opacity
        if (s != 0f) {
            val a = Math.toRadians(e.angle.toDouble())
            split.setFloatUniform("uSize", width, height)
            split.setReveal(reveal, aspect)
            split.setFloatUniform("uSplit", (cos(a) * s / unit).toFloat(), (sin(a) * s / unit).toFloat())
            out = then(out, run(split))
        }
        if (e.czOn && e.czStrength > 0f) {
            chromatic.setFloatUniform("uSize", width, height)
            chromatic.setReveal(reveal, aspect)
            chromatic.setFloatUniform("uCenter", e.czCenterX, e.czCenterY)
            chromatic.setFloatUniform("uStrength", e.czStrength * opacity)
            chromatic.setFloatUniform("uSampling", e.czSampling.toFloat())
            chromatic.setFloatUniform("uStyle", e.czStyle.toFloat())
            out = then(out, run(chromatic))
        }
        return out
    }

    private companion object {
        const val GLOW = REVEAL_AGSL + """
uniform shader content;
uniform float2 uSize;
uniform float uThreshold;
uniform float uKnee;
uniform float uRadius;
uniform float uFalloff;
uniform float uGain;
uniform float uOriginal;
uniform float uOutside;
uniform float uSat;
uniform float uVib;
uniform float uHue;
uniform float4 uTint;
float luma(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }
float3 light(float2 p) {
    float3 s = clamp(float3(content.eval(clamp(p, float2(0.5), uSize - float2(0.5))).rgb), 0.0, 1.0);
    float l = luma(s);
    float k = max(uKnee, 0.0001);
    float x = clamp(l - uThreshold + k, 0.0, 2.0 * k);
    float w = clamp(max(x * x / (4.0 * k), l - uThreshold) / max(l, 0.0001), 0.0, 1.0);
    return s * s * w;
}
half4 main(float2 p) {
    half4 orig = content.eval(p);
    float3 sum = float3(0.0);
    float total = 0.0;
    for (int i = 0; i < 64; i++) {
        float k = (float(i) + 0.5) / 64.0;
        float a = float(i) * 2.39996;
        float d = sqrt(k);
        float w = pow(1.0 - k, 1.0 + uFalloff * 2.0);
        sum += light(p + float2(cos(a), sin(a)) * d * uRadius) * w;
        total += w;
    }
    float3 g = sum / max(total, 0.0001);
    float3 axis = float3(0.57735);
    g = max(g * cos(uHue) + cross(axis, g) * sin(uHue) + axis * dot(axis, g) * (1.0 - cos(uHue)), 0.0);
    float top = max(g.r, max(g.g, g.b));
    float chroma = top > 0.0 ? (top - min(g.r, min(g.g, g.b))) / top : 0.0;
    float y = luma(g);
    g = max(float3(y) + (g - float3(y)) * (1.0 + uSat) * (1.0 + uVib * (1.0 - chroma)), 0.0);
    g = mix(g, luma(g) * uTint.rgb, uTint.a);
    float here = clamp(luma(light(p)) * 4.0, 0.0, 1.0);
    g *= uGain * mix(uOutside, 1.0, here);
    float3 base = clamp(float3(orig.rgb), 0.0, 1.0) * uOriginal;
    float3 c = 1.0 - (1.0 - base) * (1.0 - clamp(g, 0.0, 1.0));
    // The glow spills past the picture's edge: where there was no picture, the glow's own strength is the alpha,
    // and the colour is premultiplied by it, as the export does. On a full frame orig.a is 1 and nothing changes.
    float a = max(float(orig.a), clamp(max(g.r, max(g.g, g.b)), 0.0, 1.0));
    return mix(orig, half4(half3(c * a), half(a)), revealCover(p, uSize));
}
"""
        // AbsentMotion's Chromatic Zoom Blur shader, as sent: Standard bands red outwards and blue inwards;
        // Classic zooms each channel by its own weight, sampled Linear or along Rays.
        const val CHROMATIC = REVEAL_AGSL + """
uniform shader content;
uniform float2 uSize;
uniform float2 uCenter;
uniform float uStrength;
uniform float uSampling;
uniform float uStyle;
float2 band(float2 c, float2 d, float lo, float hi, float slope, int ch) {
    float sum = 0.0;
    float alpha = 0.0;
    float total = 0.0;
    for (int i = 0; i < 24; ++i) {
        float u = (float(i) + 0.5) / 24.0;
        float w = max(1.0 + slope * (u - 0.5), 0.0);
        half4 v = content.eval(clamp(c + d * (1.0 + lo + (hi - lo) * u), float2(0.5), uSize - float2(0.5)));
        sum += (ch == 0 ? float(v.r) : ch == 1 ? float(v.g) : float(v.b)) * w;
        alpha += float(v.a) * w;
        total += w;
    }
    return float2(sum, alpha) / total;
}
half4 effected(float2 coord) {
    if (uStyle > 0.5) {
        float2 c = uCenter * uSize;
        float2 d = coord - c;
        float s = clamp(uStrength, 0.0, 1.9);
        float2 r = band(c, d, 0.10 * s, 0.42 * s, -1.0, 0);
        float2 g = band(c, d, -0.12 * s, 0.22 * s, 0.0, 1);
        float2 b = band(c, d, -0.46 * s, 0.0, 1.5, 2);
        float a = max(r.y, max(g.y, b.y));
        float k = min(s / 0.1, 1.0);
        return half4(half3(min(float3(r.x * (1.0 - 0.09 * k), g.x, b.x * (1.0 + 0.087 * k)), float3(a))), half(a));
    }
    if (uSampling > 0.5) {
        float2 c = uCenter * uSize;
        float2 d = coord - c;
        float s = clamp(uStrength, 0.0, 1.9) * 4.54;
        float3 shift = float3(0.38, 0.11, -0.215);
        float3 zoom = exp(s * shift);
        float3 sum = float3(0);
        float coverage = 0.0;
        for (int i = 0; i < 32; ++i) {
            float t = float(i) / 31.0 - 0.5365;
            float3 factor = zoom * (1.0 + s * (float3(t) + shift));
            half4 r = content.eval(c + d * factor.r);
            half4 g = content.eval(c + d * factor.g);
            half4 b = content.eval(c + d * factor.b);
            sum += float3(r.r, g.g, b.b);
            coverage += (float(r.a) + float(g.a) + float(b.a)) / 3.0;
        }
        float a = coverage / 32.0;
        return half4(half3(min(sum / 32.0, float3(a))), half(a));
    }
    float2 c = uCenter * uSize;
    float2 d = coord - c;
    float s = clamp(uStrength, 0.0, 1.9);
    float4 sum = float4(0);
    float4 weight = float4(0);
    for (int i = 0; i < 48; ++i) {
        float t = float(i) / 47.0;
        float4 w = float4(t, 1.0 - abs(2.0 * t - 1.0), 1.0 - t, 1.0);
        sum += float4(content.eval(c + d * (1.0 + s * (t - 0.5)))) * w;
        weight += w;
    }
    float4 result = sum / weight;
    return half4(half3(min(result.rgb, float3(result.a))), half(result.a));
}
half4 main(float2 p) {
    return mix(content.eval(p), effected(p), revealCover(p, uSize));
}
"""
        const val SPLIT = REVEAL_AGSL + """
uniform shader content;
uniform float2 uSize;
uniform float2 uSplit;
half4 at(float2 p) {
    return content.eval(clamp(p, float2(0.5), uSize - float2(0.5)));
}
half4 main(float2 p) {
    float2 d = uSplit * uSize;
    half4 mid = at(p);
    return mix(mid, half4(at(p - d).r, mid.g, at(p + d).b, mid.a), revealCover(p, uSize));
}
"""
    }
}

/**
 * The reveal mask of a transition on an adjustment layer: where, inside the frame, the layer's
 * result shows over the picture below it (a rectangle, and optionally a circle). Shared by the
 * adjustment shader, Glow and RGB Split, so the mask covers the whole effect.
 * [coord] is in pixels, [size] the layer size in pixels.
 */
internal const val REVEAL_AGSL = """
uniform float4 uBox;
uniform float uCircle;
uniform float uRevealAspect;
float revealCover(float2 coord, float2 size) {
    float2 uv = coord / size;
    float aa = 1.0 / size.y;
    float d = min(min(uv.x - uBox.x, uBox.z - uv.x), min(uv.y - uBox.y, uBox.w - uv.y));
    float cover = clamp(d / aa + 0.5, 0.0, 1.0);
    if (uCircle >= 0.0) {
        float2 k = float2(uRevealAspect, 1.0);
        float rad = uCircle * 0.5 * length(k);
        cover *= clamp((rad - length((uv - float2(0.5)) * k)) / aa + 0.5, 0.0, 1.0);
    }
    return cover;
}
"""

/** Sets [REVEAL_AGSL]'s uniforms: [look]'s rectangle and circle, or no mask at all when it has none. */
@RequiresApi(33)
internal fun RuntimeShader.setReveal(look: Look?, aspect: Float) {
    val m = look?.takeIf { it.clipped }
    // An edge at the frame's own edge is moved out of it, so the frame's border pixels stay whole.
    setFloatUniform(
        "uBox",
        if (m == null || m.left <= 0f) -1f else m.left,
        if (m == null || m.top <= 0f) -1f else m.top,
        if (m == null || m.right >= 1f) 2f else m.right,
        if (m == null || m.bottom >= 1f) 2f else m.bottom,
    )
    setFloatUniform("uCircle", m?.circle ?: -1f)
    setFloatUniform("uRevealAspect", aspect)
}
