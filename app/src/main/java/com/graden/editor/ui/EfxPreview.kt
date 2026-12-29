package com.graden.editor.ui

import android.graphics.BlendMode
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi
import com.graden.editor.Efx
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/*
 * The preview's Deep Glow and RGB Split, on the system's own Gaussian blur (the export does the same in GL).
 * Based on AbsentMotion by the AbsentMotion authors (Apache 2.0).
 */
@RequiresApi(33)
internal class EfxPreview {
    private val light = RuntimeShader(LIGHT)
    private val weights = List(3) { RuntimeShader(WEIGHT) }
    private val tone = RuntimeShader(TONE)
    private val dim = RuntimeShader(DIM)
    private val keep = RuntimeShader(OUTSIDE)
    private val split = RuntimeShader(SPLIT)

    private fun run(s: RuntimeShader) = RenderEffect.createRuntimeShaderEffect(s, "content")
    private fun then(first: RenderEffect, next: RenderEffect) = RenderEffect.createChainEffect(next, first)

    fun apply(base: RenderEffect, e: Efx, opacity: Float, width: Float, height: Float): RenderEffect {
        var out = base
        if (e.glow) {
            light.setFloatUniform("uThreshold", e.threshold)
            light.setFloatUniform("uKnee", e.softness)
            val bright = then(base, run(light))
            val r = e.radius * height
            val sigmas = floatArrayOf(r / 10f, r / 3f, r)
            val levels = floatArrayOf(1f, 2f.pow(-1.5f * (1f - e.falloff)), 2f.pow(-3f * (1f - e.falloff)))
            val parts = List(3) { i ->
                // The system takes a radius, not a sigma.
                val radius = ((sigmas[i] - 0.5f) / 0.57735f).coerceAtLeast(0.1f)
                weights[i].setFloatUniform("uWeight", levels[i] / 3f)
                then(then(bright, RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)), run(weights[i]))
            }
            val sum = RenderEffect.createBlendModeEffect(
                RenderEffect.createBlendModeEffect(parts[0], parts[1], BlendMode.PLUS), parts[2], BlendMode.PLUS,
            )
            tone.setFloatUniform("uGain", e.glowOpacity * opacity * 2f.pow(e.exposure) * 4f)
            tone.setFloatUniform("uSat", e.saturation)
            tone.setFloatUniform("uVib", e.vibrance)
            tone.setFloatUniform("uHue", Math.toRadians(e.hue.toDouble()).toFloat())
            val t = e.tintColor
            tone.setFloatUniform("uTint", (t shr 16 and 255) / 255f, (t shr 8 and 255) / 255f, (t and 255) / 255f, e.tint)
            var light2 = then(sum, run(tone))
            if (e.outside < 1f) {
                // Kept in full on the lights themselves, scaled by Outside Glow elsewhere.
                keep.setFloatUniform("uKeep", e.outside)
                val elsewhere = then(light2, run(keep))
                val onLights = RenderEffect.createBlendModeEffect(bright, light2, BlendMode.MODULATE)
                light2 = RenderEffect.createBlendModeEffect(elsewhere, onLights, BlendMode.LIGHTEN)
            }
            dim.setFloatUniform("uMul", (1f - (1f - e.original) * opacity).coerceIn(0f, 1f).pow(1f / 2.2f))
            out = RenderEffect.createBlendModeEffect(then(base, run(dim)), light2, BlendMode.SCREEN)
        }
        val s = e.split * opacity
        if (s != 0f) {
            val a = Math.toRadians(e.angle.toDouble())
            split.setFloatUniform("uSize", width, height)
            split.setFloatUniform("uSplit", (cos(a) * s).toFloat(), (sin(a) * s).toFloat())
            out = then(out, run(split))
        }
        return out
    }

    private companion object {
        const val LIGHT = """
uniform shader content;
uniform float uThreshold;
uniform float uKnee;
half4 main(float2 p) {
    float3 s = clamp(float3(content.eval(p).rgb), 0.0, 1.0);
    float l = dot(s, float3(0.2126, 0.7152, 0.0722));
    float k = max(uKnee, 0.0001);
    float x = clamp(l - uThreshold + k, 0.0, 2.0 * k);
    float w = clamp(max(x * x / (4.0 * k), l - uThreshold) / max(l, 0.0001), 0.0, 1.0);
    return half4(half3(sqrt(s * s * (s * 0.2 + 0.8) * w)), 1.0);
}
"""
        const val WEIGHT = """
uniform shader content;
uniform float uWeight;
half4 main(float2 p) {
    float3 c = float3(content.eval(p).rgb);
    return half4(half3(c * c * uWeight), 1.0);
}
"""
        const val TONE = """
uniform shader content;
uniform float uGain;
uniform float uSat;
uniform float uVib;
uniform float uHue;
uniform float4 uTint;
float luma(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }
half4 main(float2 p) {
    float3 g = float3(content.eval(p).rgb) * 3.0;
    float3 k = float3(0.57735);
    g = max(g * cos(uHue) + cross(k, g) * sin(uHue) + k * dot(k, g) * (1.0 - cos(uHue)), 0.0);
    float top = max(g.r, max(g.g, g.b));
    float chroma = top > 0.0 ? (top - min(g.r, min(g.g, g.b))) / top : 0.0;
    float y = luma(g);
    g = max(float3(y) + (g - float3(y)) * (1.0 + uSat) * (1.0 + uVib * (1.0 - chroma)), 0.0);
    g = mix(g, luma(g) * uTint.rgb, uTint.a) * uGain;
    return half4(half3(pow(1.0 - exp(-g), float3(1.0 / 2.2))), 1.0);
}
"""
        const val DIM = """
uniform shader content;
uniform float uMul;
half4 main(float2 p) {
    half4 c = content.eval(p);
    return half4(c.rgb * uMul, c.a);
}
"""
        const val OUTSIDE = """
uniform shader content;
uniform float uKeep;
half4 main(float2 p) {
    return half4(content.eval(p).rgb * uKeep, 1.0);
}
"""
        const val SPLIT = """
uniform shader content;
uniform float2 uSize;
uniform float2 uSplit;
half4 at(float2 p) {
    return content.eval(clamp(p, float2(0.5), uSize - float2(0.5)));
}
half4 main(float2 p) {
    float2 d = uSplit * uSize;
    half4 mid = at(p);
    return half4(at(p - d).r, mid.g, at(p + d).b, mid.a);
}
"""
    }
}
