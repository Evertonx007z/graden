package com.graden.editor

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * The second pass of the Lens Lab lenses: what the glass does to the light. One shader draws the focus blur (round, oval,
 * hexagonal or swirled bokeh, with bright rims, gathered so that a sharp foreground does not smear into the background
 * when a depth map is present), then glow, halation, veiling glare, horizontal streaks and diffusion, then the tone
 * changes (lost contrast and micro-contrast, highlight roll-off, sharpening, miniature colour). Only the parts a lens
 * asks for are run, and the sample counts shrink on weaker phones and while things move.
 *
 * The frame comes from the geometry pass ([LensGl]) with the depth map in its alpha channel when the clip has one, or straight
 * from the clip when the lens has no geometry to change. The output is drawn the same way up as the input.
 */
class LensOpticsGl(private val context: Context) {
    private var prog = 0
    private var failed = false
    private var outTex = 0; private var outFbo = 0; private var outW = 0; private var outH = 0; private var outDeep = false
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private val light get() = com.graden.editor.cinema.Tier.light(context)

    /** True once the shader has failed to build on this phone; the lenses then draw their geometry only. */
    val unavailable: Boolean get() = failed

    fun render(src: Int, w: Int, h: Int, top: Boolean, o: LensOptics, aspect: Float, depthInAlpha: Boolean, export: Boolean, deep: Boolean, moving: Boolean, bars: Float = 1f): Int {
        val p = program()
        if (failed) return src
        val lite = light
        val fb = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, it, 0) }[0]
        val vp = IntArray(4).also { GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, it, 0) }
        val blend = GLES20.glIsEnabled(GLES20.GL_BLEND); val scissor = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)
        val was = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, it, 0) }[0]
        val sbox = IntArray(4).also { GLES20.glGetIntegerv(GLES20.GL_SCISSOR_BOX, it, 0) }
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

        val wantDeep = deep && export
        if (w != outW || h != outH || wantDeep != outDeep || outTex == 0) {
            if (outTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(outTex), 0); GLES20.glDeleteFramebuffers(1, intArrayOf(outFbo), 0) }
            outTex = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, if (wantDeep) GLES30.GL_RGBA16F else GLES30.GL_RGBA8, w, h)
            outFbo = IntArray(1).also { GLES20.glGenFramebuffers(1, it, 0) }[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, outTex, 0)
            outW = w; outH = h; outDeep = wantDeep
        }

        val streakTex = if (o.streak > 0f) streaks(src, w, h, o) else 0

        GLES20.glUseProgram(p)
        fun u(n: String) = GLES20.glGetUniformLocation(p, n)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, src); GLES20.glUniform1i(u("uImage"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (streakTex != 0) streakTex else src); GLES20.glUniform1i(u("uStreak"), 1)
        GLES20.glUniform1i(u("uTop"), if (top) 1 else 0)
        GLES20.glUniform1i(u("uDepthA"), if (depthInAlpha) 1 else 0)
        GLES20.glUniform2f(u("uSize"), w.toFloat(), h.toFloat())
        GLES20.glUniform1f(u("uAspect"), aspect)
        GLES20.glUniform1i(u("uMode"), o.mode)
        GLES20.glUniform4f(u("uFA"), o.fd, o.fb, o.ff, 0f)
        GLES20.glUniform4f(u("uFB"), o.fd2, o.fb2, o.ff2, 0f)
        GLES20.glUniform4f(u("uK"), o.kNear, o.kFar, o.kNear2, o.kFar2)
        GLES20.glUniform4f(u("uPl"), o.plx, o.ply, o.pnx, o.pny)
        GLES20.glUniform4f(u("uPl2"), o.pBand, o.pFall, o.pFeather, o.seam)
        GLES20.glUniform4f(u("uRa"), o.rcx, o.rcy, o.rrx, o.rry)
        GLES20.glUniform4f(u("uRa2"), o.rFall, o.rScale, 0f, 0f)
        GLES20.glUniform4f(u("uGate"), if (o.gate) 1f else 0f, o.gateD, o.gateBand, o.gateFall)
        GLES20.glUniform4f(u("uBl"), o.blurMax, o.curve, o.stretch, o.rim)
        GLES20.glUniform4f(u("uBl2"), o.boost, if (o.hex) 1f else 0f, o.bubble, o.edgeBlur)
        GLES20.glUniform4f(u("uEd"), o.decenter, 0f, 0f, 0f)
        GLES20.glUniform4f(u("uSw"), o.swirl, o.swcx, o.swcy, o.swTan)
        GLES20.glUniform4f(u("uSw2"), o.swRadial, 0f, 0f, 0f)
        GLES20.glUniform4f(u("uGl"), o.glow, o.glowR, o.glowThr, o.glowKnee)
        GLES20.glUniform3f(u("uGlT"), o.glowR3, o.glowG3, o.glowB3)
        GLES20.glUniform4f(u("uHa"), o.halo, o.haloR, o.haloThr, o.veil)
        GLES20.glUniform3f(u("uHaT"), o.haloR3, o.haloG3, o.haloB3)
        GLES20.glUniform4f(u("uSt"), o.streak, o.streakLen, o.streakThr, o.streakFall)
        GLES20.glUniform3f(u("uStT"), o.streakR3, o.streakG3, o.streakB3)
        GLES20.glUniform4f(u("uSo"), o.softAmt, o.softR, o.softDetail, o.softHi)
        GLES20.glUniform4f(u("uTn"), o.contrast, o.micro, o.roll, o.sharp)
        GLES20.glUniform2f(u("uMini"), o.miniSat, o.miniCon)
        // Sample counts: fewer on a weak phone and while things move; the export always gets all of them.
        val taps = if (export) 24 else if (lite || moving) 14 else 20
        GLES20.glUniform1i(u("uTaps"), taps)
        GLES20.glUniform1f(u("uBars"), bars)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(0)
        // A light phone's GPU gets big frames in strips, so a long draw cannot run past the driver's time limit.
        val bands = if (lite) max(1, Math.ceil(w.toDouble() * h / 600_000.0).toInt()) else 1
        if (bands > 1) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        for (b in 0 until bands) {
            if (bands > 1) { val y0 = h * b / bands; val y1 = h * (b + 1) / bands; GLES20.glScissor(0, y0, w, y1 - y0) }
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (bands > 1) GLES20.glFlush()
        }
        if (bands > 1) { GLES20.glDisable(GLES20.GL_SCISSOR_TEST); GLES20.glScissor(sbox[0], sbox[1], sbox[2], sbox[3]) }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUseProgram(was)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
        if (blend) GLES20.glEnable(GLES20.GL_BLEND)
        if (scissor) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        return outTex
    }

    // ---- streak pre-pass: the bright parts, smeared sideways, at quarter size (two small textures) ------------------

    private var streakProg = 0
    private val sTex = IntArray(2); private val sFbo = IntArray(2); private var sW = 0; private var sH = 0

    /** Two passes of 17 samples: the first fills the gaps of the second, so even a tiny light makes an unbroken streak. */
    private fun streaks(src: Int, w: Int, h: Int, o: LensOptics): Int {
        if (streakProg == 0) streakProg = build(VERT, STREAK)
        if (streakProg == 0) return 0
        val qw = max(w / 4, 8); val qh = max(h / 4, 8)
        if (qw != sW || qh != sH) {
            releaseStreaks()
            for (i in 0..1) {
                val t = IntArray(1); GLES20.glGenTextures(1, t, 0); sTex[i] = t[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sTex[i])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, qw, qh)
                val f = IntArray(1); GLES20.glGenFramebuffers(1, f, 0); sFbo[i] = f[0]
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, sFbo[i])
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, sTex[i], 0)
            }
            sW = qw; sH = qh
        }
        GLES20.glUseProgram(streakProg)
        fun u(n: String) = GLES20.glGetUniformLocation(streakProg, n)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(0)
        for (i in 0..1) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (i == 0) src else sTex[0]); GLES20.glUniform1i(u("uImage"), 0)
            GLES20.glUniform1f(u("uStep"), o.streakLen / (if (i == 0) 64f else 8f))
            GLES20.glUniform1f(u("uThr"), o.streakThr)
            GLES20.glUniform1f(u("uFall"), if (i == 0) 0.3f else o.streakFall)
            GLES20.glUniform1i(u("uBright"), if (i == 0) 1 else 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, sFbo[i])
            GLES20.glViewport(0, 0, qw, qh)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        return sTex[1]
    }

    private fun releaseStreaks() {
        if (sW != 0) { GLES20.glDeleteTextures(2, sTex, 0); GLES20.glDeleteFramebuffers(2, sFbo, 0) }
        sW = 0; sH = 0
    }

    private fun build(vert: String, frag: String): Int {
        fun compile(type: Int, src: String): Int {
            val sh = GLES20.glCreateShader(type); GLES20.glShaderSource(sh, src); GLES20.glCompileShader(sh)
            val ok = IntArray(1); GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) { android.util.Log.w("LensOpticsGl", GLES20.glGetShaderInfoLog(sh)); GLES20.glDeleteShader(sh); return 0 }
            return sh
        }
        val vs = compile(GLES20.GL_VERTEX_SHADER, vert)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, frag)
        if (vs == 0 || fs == 0) return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs); GLES20.glAttachShader(p, fs)
        GLES20.glBindAttribLocation(p, 0, "aPosition")
        GLES20.glLinkProgram(p)
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) { android.util.Log.w("LensOpticsGl", GLES20.glGetProgramInfoLog(p)); GLES20.glDeleteProgram(p); return 0 }
        return p
    }

    private fun program(): Int {
        if (prog != 0 || failed) return prog
        prog = build(VERT, FRAG)
        if (prog == 0) failed = true
        return prog
    }

    fun release() {
        if (outTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(outTex), 0); GLES20.glDeleteFramebuffers(1, intArrayOf(outFbo), 0) }
        outTex = 0; outFbo = 0; outW = 0; outH = 0
        releaseStreaks()
        if (streakProg != 0) { GLES20.glDeleteProgram(streakProg); streakProg = 0 }
        if (prog != 0) { GLES20.glDeleteProgram(prog); prog = 0 }
    }

    companion object {
        private const val VERT = "#version 300 es\nin vec2 aPosition;out vec2 vPos;void main(){vPos=aPosition*.5+.5;gl_Position=vec4(aPosition,0.,1.);}"

        private const val STREAK = """#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 vPos;
out vec4 frag;
uniform sampler2D uImage;
uniform float uStep;
uniform float uThr;
uniform float uFall;
uniform int uBright;
void main() {
    vec3 acc = vec3(0.0);
    float ws = 0.0;
    for (int k = -8; k <= 8; k++) {
        float wgt = exp(-abs(float(k)) / 8.0 * uFall);
        vec3 c = texture(uImage, vPos + vec2(float(k) * uStep, 0.0)).rgb;
        if (uBright == 1) c *= clamp((dot(c, vec3(0.299, 0.587, 0.114)) - uThr) / 0.2, 0.0, 1.0);
        acc += c * wgt;
        ws += wgt;
    }
    frag = vec4(acc / ws, 1.0);
}
"""

        // Picture coordinates (pp) run 0..1 with y down; "height units" (hv) have the picture's height as 1 and the origin at the centre.
        internal const val FRAG = """#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 vPos;
out vec4 frag;
uniform sampler2D uImage;
uniform sampler2D uStreak;
uniform int uTop;
uniform int uDepthA;
uniform vec2 uSize;
uniform float uAspect;
uniform int uMode;
uniform vec4 uFA;
uniform vec4 uFB;
uniform vec4 uK;
uniform vec4 uPl;
uniform vec4 uPl2;
uniform vec4 uRa;
uniform vec4 uRa2;
uniform vec4 uGate;
uniform vec4 uBl;
uniform vec4 uBl2;
uniform vec4 uEd;
uniform vec4 uSw;
uniform vec4 uSw2;
uniform vec4 uGl;
uniform vec3 uGlT;
uniform vec4 uHa;
uniform vec3 uHaT;
uniform vec4 uSt;
uniform vec3 uStT;
uniform vec4 uSo;
uniform vec4 uTn;
uniform vec2 uMini;
uniform int uTaps;
uniform float uBars;

const vec3 LW = vec3(0.299, 0.587, 0.114);

vec2 toTex(vec2 p) { return vec2(p.x, uTop == 1 ? p.y : 1.0 - p.y); }
vec4 tap(vec2 p) { return texture(uImage, toTex(clamp(p, 0.0, 1.0))); }
vec4 tapAt(vec2 p, float lod) { return textureLod(uImage, toTex(clamp(p, 0.0, 1.0)), lod); }
vec2 hv(vec2 p) { return (p - 0.5) * vec2(uAspect, 1.0); }
float bright(float l, float thr, float knee) { return clamp((l - thr) / max(knee, 1e-3), 0.0, 1.0); }

float depthCoc(float d, vec4 f, float kNear, float kFar) {
    float x = d - f.x;
    float c = smoothstep(f.y, f.y + max(f.z, 1e-3), abs(x));
    return c * (x > 0.0 ? kNear : kFar);
}

float radialCoc(vec2 pp) {
    vec2 r = (hv(pp) - hv(uRa.xy)) / max(uRa.zw, vec2(1e-3));
    return smoothstep(1.0, 1.0 + max(uRa2.x, 1e-3), length(r)) * uRa2.y;
}

float planeCoc(vec2 pp) {
    float dist = abs(dot(hv(pp) - hv(uPl.xy), uPl.zw));
    return smoothstep(uPl2.x, uPl2.x + max(uPl2.y, 1e-3), dist) * uRa2.y;
}

float cocAt(vec2 pp, float d, bool hasD) {
    float c = 0.0;
    if (uMode == 1) {
        c = hasD ? depthCoc(d, uFA, uK.x, uK.y) : radialCoc(pp);
    } else if (uMode == 2) {
        c = planeCoc(pp);
    } else if (uMode == 3) {
        c = radialCoc(pp);
        if (uGate.x > 0.5 && hasD) c *= smoothstep(uGate.z, uGate.z + max(uGate.w, 1e-3), abs(d - uGate.y));
    } else if (uMode == 4) {
        float m = smoothstep(-max(uPl2.z, 1e-3), max(uPl2.z, 1e-3), dot(hv(pp) - hv(uPl.xy), uPl.zw));
        if (hasD) c = mix(depthCoc(d, uFA, uK.x, uK.y), depthCoc(d, uFB, uK.z, uK.w), m);
        else c = (1.0 - abs(2.0 * m - 1.0)) * uPl2.w;
    }
    return clamp(c, 0.0, 1.0);
}

void main() {
    vec2 pp = vec2(vPos.x, uTop == 1 ? vPos.y : 1.0 - vPos.y);
    vec4 c0 = tap(pp);
    bool hasD = uDepthA == 1;
    vec3 rgb = c0.rgb;
    vec2 dv = pp - 0.5;
    float re = length(dv * vec2(uAspect, 1.0)) / (0.5 * length(vec2(uAspect, 1.0)));

    // ---- focus blur
    float c = cocAt(pp, c0.a, hasD);
    float ce = uBl2.w * smoothstep(0.3, 1.05, re) * max(1.0 + uEd.x * clamp(dv.x * 2.0, -1.0, 1.0), 0.0);
    c = max(c, ce);
    float R = pow(clamp(c, 0.0, 1.0), uBl.y) * uBl.x;
    if (R > 0.0004) {
        int n = uTaps;
        vec2 rad = hv(pp) - hv(uSw.yz);
        float rl = length(rad);
        rad = rl > 1e-4 ? rad / rl : vec2(1.0, 0.0);
        vec2 tg = vec2(-rad.y, rad.x);
        float ang = uSw.x * 0.9 * smoothstep(0.0, 0.6, rl);
        float ca = cos(ang);
        float sa = sin(ang);
        // The mip level matches the gap between samples.
        float lod = max(log2(R * uSize.y * 1.8 / sqrt(float(n))), 0.0);
        // A per-pixel turn of the sample pattern hides what structure is left.
        float jit = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) * 6.2831853;
        vec3 acc = tapAt(pp, lod).rgb * 0.35;
        float ws = 0.35;
        for (int i = 0; i < 24; i++) {
            if (i >= n) break;
            float fi = float(i) + 0.5;
            float th = fi * 2.39996323 + jit * 0.35;
            float rr = sqrt(fi / float(n));
            vec2 disc = vec2(cos(th), sin(th)) * rr;
            if (uBl2.y > 0.5) {
                float a = atan(disc.y, disc.x);
                float m = a - 1.0471976 * floor(a / 1.0471976);
                disc *= cos(0.5235988) / cos(m - 0.5235988);
            }
            vec2 off;
            if (uSw.x > 0.0) {
                off = (tg * disc.x * uSw.w + rad * disc.y * (1.0 + uSw2.x * 2.0)) * R;
                off = vec2(ca * off.x - sa * off.y, sa * off.x + ca * off.y);
            } else {
                off = vec2(disc.x * uBl.z, disc.y) * R;
            }
            vec4 s = tapAt(pp + off / vec2(uAspect, 1.0), lod);
            float w = 1.0 + uBl2.x * 8.0 * pow(max(dot(s.rgb, LW), 0.0), 4.0);
            if (uBl2.z > 0.0) w *= mix(1.0, 0.25 + 1.6 * smoothstep(0.5, 1.0, rr), uBl2.z);
            if (uBl.w > 0.0) w *= mix(1.0, 0.4 + 1.2 * smoothstep(0.5, 1.0, rr), uBl.w);
            if (hasD && (uMode == 1 || uMode == 4)) {
                float cs = cocAt(pp + off / vec2(uAspect, 1.0), s.a, true);
                w *= clamp(cs * R / max(length(off), 1e-4), 0.0, 1.0);
            }
            acc += s.rgb * w;
            ws += w;
        }
        rgb = acc / ws;
    }

    // ---- glow, halation and veiling glare
    if (uGl.x > 0.0 || uHa.x > 0.0 || uHa.w > 0.0) {
        float rg = max(uGl.y, uHa.y);
        vec3 gAcc = vec3(0.0);
        vec3 hAcc = vec3(0.0);
        float lAcc = 0.0;
        for (int i = 0; i < 12; i++) {
            float a = 6.2831853 * float(i) / 12.0 + (i % 2 == 0 ? 0.0 : 0.26);
            int ring = i % 3;
            float rr = ring == 0 ? 0.45 : (ring == 1 ? 0.8 : 1.0);
            vec3 t = tap(pp + vec2(cos(a), sin(a)) * rr * rg / vec2(uAspect, 1.0)).rgb;
            float l = dot(t, LW);
            gAcc += t * bright(l, uGl.z, uGl.w);
            hAcc += t * bright(l, uHa.z, 0.25) * (1.15 - rr);
            lAcc += l;
        }
        rgb += gAcc / 12.0 * uGl.x * uGlT * 2.0;
        rgb += hAcc / 12.0 * uHa.x * uHaT * 2.6;
        rgb = mix(rgb, vec3(lAcc / 12.0), uHa.w * 0.25) + uHa.w * 0.03;
    }

    // ---- horizontal streaks, from the small pre-blurred bright-pass
    if (uSt.x > 0.0) rgb += texture(uStreak, toTex(pp)).rgb * uSt.x * uStT * 5.0;

    // ---- diffusion that keeps the fine detail, and the small blur the tone steps use
    vec3 small = c0.rgb;
    if (uSo.x > 0.0 || uTn.y > 0.0 || uTn.w > 0.0) {
        vec2 px = 1.6 / uSize;
        small = (tap(pp + vec2(px.x, 0.0)).rgb + tap(pp - vec2(px.x, 0.0)).rgb + tap(pp + vec2(0.0, px.y)).rgb + tap(pp - vec2(0.0, px.y)).rgb) * 0.25;
    }
    if (uSo.x > 0.0) {
        vec3 big = vec3(0.0);
        for (int i = 0; i < 12; i++) {
            float a = 6.2831853 * float(i) / 12.0 + (i % 2 == 0 ? 0.0 : 0.26);
            float rr = (i % 3 == 0) ? 0.5 : ((i % 3 == 1) ? 0.85 : 1.0);
            big += tap(pp + vec2(cos(a), sin(a)) * rr * uSo.y / vec2(uAspect, 1.0)).rgb;
        }
        big /= 12.0;
        float l0 = dot(rgb, LW);
        float amt = uSo.x * (1.0 - uSo.w * smoothstep(0.55, 1.0, l0));
        vec3 diffused = big + uSo.z * (c0.rgb - small);
        rgb = mix(rgb, diffused, amt);
    }

    // ---- tone
    rgb = mix(rgb, small, uTn.y);
    rgb += uTn.w * (c0.rgb - small);
    rgb = vec3(0.45) + (rgb - vec3(0.45)) * (1.0 - 0.5 * uTn.x) + uTn.x * 0.03;
    vec3 over = max(rgb - 0.6, 0.0);
    rgb = min(rgb, vec3(0.6)) + over / (1.0 + over * uTn.z * 4.0);
    if (uMini.x != 1.0 || uMini.y != 1.0) {
        float l = dot(rgb, LW);
        rgb = mix(vec3(l), rgb, uMini.x);
        rgb = (rgb - 0.5) * uMini.y + 0.5;
    }
    if (abs(pp.y - 0.5) > 0.5 * uBars) rgb = vec3(0.0);
    frag = vec4(max(rgb, 0.0), 1.0);
}
"""
    }
}
