package com.graden.editor.export

import android.opengl.GLES20
import android.opengl.GLES30
import com.graden.editor.Efx
import com.graden.editor.Look
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/*
 * The export's Deep Glow, RGB Split and Chromatic Zoom Blur: the bright light is taken out, halved down step by
 * step, blurred at three widths (radius/10, radius/3, radius) and added back in linear light; then the split, then
 * the chromatic zoom, as in the preview.
 * Based on AbsentMotion by the AbsentMotion authors (Apache 2.0).
 */
internal class EfxPass(
    private val link: (String, String) -> Int,
    private val drawQuad: (Int) -> Unit,
    private val tenBit: Boolean,
) {
    private class Target(val tex: Int, val fbo: Int, val w: Int, val h: Int)

    private val targets = HashMap<String, Target>()
    private var light = 0
    private var copy = 0
    private var blur = 0
    private var mix = 0
    private var chromatic = 0

    private fun target(name: String, w: Int, h: Int): Target {
        targets[name]?.let {
            if (it.w == w && it.h == h) return it
            GLES20.glDeleteTextures(1, intArrayOf(it.tex), 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(it.fbo), 0)
        }
        val ids = IntArray(2)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, if (tenBit) GLES30.GL_RGBA16F else GLES30.GL_RGBA8, w, h)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES30.glGenFramebuffers(1, ids, 1)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ids[1])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, ids[0], 0)
        return Target(ids[0], ids[1], w, h).also { targets[name] = it }
    }

    private fun loc(p: Int, n: String) = GLES20.glGetUniformLocation(p, n)

    private fun bind(unit: Int, tex: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
    }

    private fun into(t: Target) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, t.fbo)
        GLES20.glViewport(0, 0, t.w, t.h)
    }

    /** One Gaussian blur of [sigma] output pixels, on the smallest copy that still holds it. */
    private fun blurred(slot: Int, levels: MutableList<Target>, sigma: Float, outW: Int, outH: Int): Int {
        var level = 0
        while (level < 7 && sigma / (2 shl level) > 6f) level++
        while (levels.size <= level) {
            val from = levels.last()
            val n = levels.size
            val to = target("level$n", max(1, outW / (2 shl n)), max(1, outH / (2 shl n)))
            into(to)
            GLES20.glUseProgram(copy)
            bind(0, from.tex)
            GLES20.glUniform1i(loc(copy, "uSrc"), 0)
            drawQuad(copy)
            levels += to
        }
        val src = levels[level]
        val a = target("a$slot", src.w, src.h)
        val b = target("b$slot", src.w, src.h)
        val s = min(sigma / (2 shl level), 6f).coerceAtLeast(0.5f)
        GLES20.glUseProgram(blur)
        GLES20.glUniform1i(loc(blur, "uSrc"), 0)
        GLES20.glUniform1f(loc(blur, "uSigma"), s)
        into(a)
        bind(0, src.tex)
        GLES20.glUniform2f(loc(blur, "uStep"), 1f / src.w, 0f)
        drawQuad(blur)
        into(b)
        bind(0, a.tex)
        GLES20.glUniform2f(loc(blur, "uStep"), 0f, 1f / src.h)
        drawQuad(blur)
        return b.tex
    }

    /**
     * Draws [srcTex] with the effects into [main]. Blending and the scissor must be off. [srcTex] is the whole
     * composition for an adjustment clip, or the picture alone (premultiplied, transparent around it) for a picture
     * clip; either way the result keeps its alpha, the glow spilling past the picture's edge with its own.
     */
    fun draw(e: Efx, opacity: Float, srcTex: Int, main: Int, canvas: IntArray, outW: Int, outH: Int, reveal: Look? = null) {
        if (mix == 0) {
            light = link(Compositor.COPY_VERTEX, LIGHT)
            copy = link(Compositor.COPY_VERTEX, COPY)
            blur = link(Compositor.COPY_VERTEX, BLUR)
            mix = link(Compositor.COPY_VERTEX, MIX)
            chromatic = link(Compositor.COPY_VERTEX, CHROMATIC)
        }
        val gain = if (e.glow) e.glowOpacity * opacity else 0f
        var glows = intArrayOf(srcTex, srcTex, srcTex)
        if (e.glow) {
            val first = target("level0", max(1, outW / 2), max(1, outH / 2))
            into(first)
            GLES20.glUseProgram(light)
            bind(0, srcTex)
            GLES20.glUniform1i(loc(light, "uSrc"), 0)
            GLES20.glUniform1f(loc(light, "uThreshold"), e.threshold)
            GLES20.glUniform1f(loc(light, "uKnee"), e.softness)
            drawQuad(light)
            val levels = mutableListOf(first)
            val r = e.radius * canvas[3]
            glows = intArrayOf(
                blurred(0, levels, r / 10f, outW, outH),
                blurred(1, levels, r / 3f, outW, outH),
                blurred(2, levels, r, outW, outH),
            )
        }
        val cz = e.czOn && e.czStrength > 0f
        val splitAmt = (if (e.splitOn) e.split else 0f) * opacity
        val needMix = e.glow || splitAmt != 0f || !cz
        val mixOut = if (cz && needMix) target("czIn", outW, outH) else null
        if (needMix) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mixOut?.fbo ?: main)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(mix)
        setRevealUniforms(mix, reveal, canvas)
        bind(0, srcTex)
        bind(1, glows[0])
        bind(2, glows[1])
        bind(3, glows[2])
        listOf("uSrc", "uCore", "uWide", "uWider").forEachIndexed { i, n -> GLES20.glUniform1i(loc(mix, n), i) }
        GLES20.glUniform4f(loc(mix, "uRect"), canvas[0].toFloat() / outW, canvas[1].toFloat() / outH,
            canvas[2].toFloat() / outW, canvas[3].toFloat() / outH)
        val a = Math.toRadians(e.angle.toDouble())
        GLES20.glUniform2f(loc(mix, "uSplit"), (cos(a) * splitAmt).toFloat(), (sin(a) * splitAmt).toFloat())
        fun f(n: String, v: Float) = GLES20.glUniform1f(loc(mix, n), v)
        f("uOn", if (e.glow) 1f else 0f)
        f("uGain", gain * 2f.pow(e.exposure) * 4f)
        f("uOriginal", if (e.glow) 1f - (1f - e.original) * opacity else 1f)
        f("uOutside", e.outside)
        f("uThreshold", e.threshold)
        f("uKnee", e.softness)
        f("uFalloff", e.falloff)
        f("uSat", e.saturation)
        f("uVib", e.vibrance)
        f("uHue", Math.toRadians(e.hue.toDouble()).toFloat())
        val t = e.tintColor
        GLES20.glUniform4f(loc(mix, "uTint"), (t shr 16 and 255) / 255f, (t shr 8 and 255) / 255f, (t and 255) / 255f, e.tint)
        drawQuad(mix)
        }
        if (cz) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, main)
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glUseProgram(chromatic)
            setRevealUniforms(chromatic, reveal, canvas)
            bind(0, mixOut?.tex ?: srcTex)
            GLES20.glUniform1i(loc(chromatic, "uSrc"), 0)
            GLES20.glUniform4f(loc(chromatic, "uRect"), canvas[0].toFloat() / outW, canvas[1].toFloat() / outH,
                canvas[2].toFloat() / outW, canvas[3].toFloat() / outH)
            GLES20.glUniform2f(loc(chromatic, "uCenter"), e.czCenterX, e.czCenterY)
            GLES20.glUniform1f(loc(chromatic, "uStrength"), e.czStrength * opacity)
            GLES20.glUniform1f(loc(chromatic, "uSampling"), e.czSampling.toFloat())
            GLES20.glUniform1f(loc(chromatic, "uStyle"), e.czStyle.toFloat())
            GLES20.glUniform1f(loc(chromatic, "uAspect"), canvas[2].toFloat() / canvas[3].coerceAtLeast(1))
            drawQuad(chromatic)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private companion object {
        const val LIGHT = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uSrc;
uniform float uThreshold;
uniform float uKnee;
void main() {
    vec3 s = clamp(texture2D(uSrc, vUv).rgb, 0.0, 1.0);
    float l = dot(s, vec3(0.2126, 0.7152, 0.0722));
    float k = max(uKnee, 0.0001);
    float x = clamp(l - uThreshold + k, 0.0, 2.0 * k);
    float w = clamp(max(x * x / (4.0 * k), l - uThreshold) / max(l, 0.0001), 0.0, 1.0);
    gl_FragColor = vec4(sqrt(s * s * (s * 0.2 + 0.8) * w), 1.0);
}
"""
        const val COPY = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uSrc;
void main() { gl_FragColor = texture2D(uSrc, vUv); }
"""
        const val BLUR = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uSrc;
uniform vec2 uStep;
uniform float uSigma;
void main() {
    vec3 sum = vec3(0.0);
    float total = 0.0;
    for (int i = -18; i <= 18; i++) {
        float x = float(i);
        float w = exp(-0.5 * x * x / (uSigma * uSigma));
        sum += w * texture2D(uSrc, vUv + uStep * x).rgb;
        total += w;
    }
    gl_FragColor = vec4(sum / total, 1.0);
}
"""
        // AbsentMotion's Chromatic Zoom Blur shader in canvas coordinates: Standard bands red outwards and blue
        // inwards; Classic zooms each channel by its own weight, sampled Linear or along Rays. Positions are
        // aspect-corrected (x times the canvas aspect), as the preview's pixel coordinates are.
        const val CHROMATIC = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uSrc;
uniform vec4 uRect;
uniform vec2 uCenter;
uniform float uStrength;
uniform float uSampling;
uniform float uStyle;
uniform float uAspect;
""" + REVEAL_GLSL + """
vec4 sampleUv(vec2 uv) {
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) return vec4(0.0);
    vec2 o = uRect.xy + uv * uRect.zw;
    return texture2D(uSrc, vec2(o.x, 1.0 - o.y));
}
vec4 sampleP(vec2 p) { return sampleUv(vec2(p.x / uAspect, p.y)); }
vec2 band(vec2 c, vec2 d, float lo, float hi, float slope, int ch) {
    float sum = 0.0;
    float alpha = 0.0;
    float total = 0.0;
    for (int i = 0; i < 24; ++i) {
        float u = (float(i) + 0.5) / 24.0;
        float w = max(1.0 + slope * (u - 0.5), 0.0);
        vec2 q = c + d * (1.0 + lo + (hi - lo) * u);
        vec4 v = sampleUv(clamp(vec2(q.x / uAspect, q.y), vec2(0.0005), vec2(0.9995)));
        sum += (ch == 0 ? v.r : ch == 1 ? v.g : v.b) * w;
        alpha += v.a * w;
        total += w;
    }
    return vec2(sum, alpha) / total;
}
vec4 effected(vec2 uv) {
    vec2 c = vec2(uCenter.x * uAspect, uCenter.y);
    vec2 d = vec2(uv.x * uAspect, uv.y) - c;
    if (uStyle > 0.5) {
        float s = clamp(uStrength, 0.0, 1.9);
        vec2 r = band(c, d, 0.10 * s, 0.42 * s, -1.0, 0);
        vec2 g = band(c, d, -0.12 * s, 0.22 * s, 0.0, 1);
        vec2 b = band(c, d, -0.46 * s, 0.0, 1.5, 2);
        float a = max(r.y, max(g.y, b.y));
        float k = min(s / 0.1, 1.0);
        return vec4(min(vec3(r.x * (1.0 - 0.09 * k), g.x, b.x * (1.0 + 0.087 * k)), vec3(a)), a);
    }
    if (uSampling > 0.5) {
        float s = clamp(uStrength, 0.0, 1.9) * 4.54;
        vec3 shift = vec3(0.38, 0.11, -0.215);
        vec3 zoom = exp(s * shift);
        vec3 sum = vec3(0.0);
        float coverage = 0.0;
        for (int i = 0; i < 32; ++i) {
            float t = float(i) / 31.0 - 0.5365;
            vec3 factor = zoom * (1.0 + s * (vec3(t) + shift));
            vec4 r = sampleP(c + d * factor.r);
            vec4 g = sampleP(c + d * factor.g);
            vec4 b = sampleP(c + d * factor.b);
            sum += vec3(r.r, g.g, b.b);
            coverage += (r.a + g.a + b.a) / 3.0;
        }
        float a = coverage / 32.0;
        return vec4(min(sum / 32.0, vec3(a)), a);
    }
    float s = clamp(uStrength, 0.0, 1.9);
    vec4 sum = vec4(0.0);
    vec4 weight = vec4(0.0);
    for (int i = 0; i < 48; ++i) {
        float t = float(i) / 47.0;
        vec4 w = vec4(t, 1.0 - abs(2.0 * t - 1.0), 1.0 - t, 1.0);
        sum += sampleP(c + d * (1.0 + s * (t - 0.5))) * w;
        weight += w;
    }
    vec4 result = sum / weight;
    return vec4(min(result.rgb, vec3(result.a)), result.a);
}
void main() {
    vec2 uv = (vec2(vUv.x, 1.0 - vUv.y) - uRect.xy) / uRect.zw;
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) { gl_FragColor = texture2D(uSrc, vUv); return; }
    gl_FragColor = mix(sampleUv(uv), effected(uv), revealCover(uv));
}
"""
        const val MIX = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uSrc;
uniform sampler2D uCore;
uniform sampler2D uWide;
uniform sampler2D uWider;
uniform vec4 uRect;
uniform vec2 uSplit;
uniform float uOn;
uniform float uGain;
uniform float uOriginal;
uniform float uOutside;
uniform float uThreshold;
uniform float uKnee;
uniform float uFalloff;
uniform float uSat;
uniform float uVib;
uniform float uHue;
uniform vec4 uTint;
""" + REVEAL_GLSL + """
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec3 grade(vec3 g) {
    vec3 k = vec3(0.57735);
    g = max(g * cos(uHue) + cross(k, g) * sin(uHue) + k * dot(k, g) * (1.0 - cos(uHue)), 0.0);
    float top = max(g.r, max(g.g, g.b));
    float chroma = top > 0.0 ? (top - min(g.r, min(g.g, g.b))) / top : 0.0;
    float y = luma(g);
    g = max(vec3(y) + (g - vec3(y)) * (1.0 + uSat) * (1.0 + uVib * (1.0 - chroma)), 0.0);
    return mix(g, luma(g) * uTint.rgb, uTint.a);
}
vec4 at(vec2 uv) {
    vec2 o = uRect.xy + clamp(uv, 0.0, 1.0) * uRect.zw;
    vec2 t = vec2(o.x, 1.0 - o.y);
    vec4 src = texture2D(uSrc, t);
    vec3 c = src.rgb;
    if (uOn < 0.5) return src;
    vec3 a = texture2D(uCore, t).rgb;
    vec3 b = texture2D(uWide, t).rgb;
    vec3 d = texture2D(uWider, t).rgb;
    float w1 = exp2(-1.5 * (1.0 - uFalloff));
    float w2 = exp2(-3.0 * (1.0 - uFalloff));
    vec3 g = grade(a * a + w1 * b * b + w2 * d * d) * uGain;
    c = clamp(c, 0.0, 1.0);
    float own = smoothstep(uThreshold - uKnee, uThreshold + uKnee + 0.0001, luma(c));
    g *= mix(uOutside, 1.0, own);
    vec3 base = c * c * (c * 0.2 + 0.8) * uOriginal;
    vec3 room = max(1.0 - base, 0.0001);
    vec3 y = base + room * (1.0 - exp(-g / room));
    vec3 rgb = pow(max(y, 0.0), vec3(1.0 / 2.2));
    // The glow spills past the picture's edge: where there was no picture, the glow's own strength is the
    // alpha and the colour is premultiplied by it, as in the preview. On a full frame src.a is 1 throughout.
    float alpha = max(src.a, clamp(max(g.r, max(g.g, g.b)), 0.0, 1.0));
    return vec4(rgb * alpha, alpha);
}
void main() {
    vec2 uv = (vec2(vUv.x, 1.0 - vUv.y) - uRect.xy) / uRect.zw;
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) { gl_FragColor = texture2D(uSrc, vUv); return; }
    vec4 orig = texture2D(uSrc, vUv);
    vec4 mid = at(uv);
    vec3 fx = vec3(at(uv - uSplit).r, mid.g, at(uv + uSplit).b);
    gl_FragColor = mix(orig, vec4(fx, mid.a), revealCover(uv));
}
"""
    }
}

/**
 * The reveal mask of a transition on an adjustment layer: where, inside the canvas, the layer's
 * result shows over the picture below it (a rectangle, and optionally a circle). [uv] is the
 * position in the canvas, 0..1, from the top left. Shared by the adjustment shader and the
 * Glow / RGB Split pass, so the mask covers the whole effect.
 */
internal const val REVEAL_GLSL = """
uniform vec4 uBox;
uniform float uCircle;
uniform float uRevealAspect;
uniform float uRevealPx;
float revealCover(vec2 uv) {
    float d = min(min(uv.x - uBox.x, uBox.z - uv.x), min(uv.y - uBox.y, uBox.w - uv.y));
    float cover = clamp(d / uRevealPx + 0.5, 0.0, 1.0);
    if (uCircle >= 0.0) {
        vec2 k = vec2(uRevealAspect, 1.0);
        float rad = uCircle * 0.5 * length(k);
        cover *= clamp((rad - length((uv - vec2(0.5)) * k)) / uRevealPx + 0.5, 0.0, 1.0);
    }
    return cover;
}
"""

/** Sets [REVEAL_GLSL]'s uniforms on the program in use: [look]'s rectangle and circle, or no mask when it has none. */
internal fun setRevealUniforms(prog: Int, look: Look?, canvas: IntArray) {
    val m = look?.takeIf { it.clipped }
    fun loc(n: String) = GLES20.glGetUniformLocation(prog, n)
    // An edge at the frame's own edge is moved out of it, so the frame's border pixels stay whole.
    GLES20.glUniform4f(
        loc("uBox"),
        if (m == null || m.left <= 0f) -1f else m.left,
        if (m == null || m.top <= 0f) -1f else m.top,
        if (m == null || m.right >= 1f) 2f else m.right,
        if (m == null || m.bottom >= 1f) 2f else m.bottom,
    )
    GLES20.glUniform1f(loc("uCircle"), m?.circle ?: -1f)
    GLES20.glUniform1f(loc("uRevealAspect"), canvas[2].toFloat() / canvas[3].coerceAtLeast(1))
    GLES20.glUniform1f(loc("uRevealPx"), 1f / canvas[3].coerceAtLeast(1))
}
