package com.graden.editor

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * The camera and lens effects of a clip ([Lens]), drawn in one pass: the picture is looked up, pixel by pixel, through the
 * moves and distortions the effects describe (the shift and tilt of the camera, perspective, the fisheye or barrel of the
 * lens, rolling shutter, a dolly zoom that treats near and far differently), then smeared and fringed as asked.
 *
 * It takes the frame as a texture (as left by the Cinema pass, if the clip has one) and gives back a texture drawn the
 * same way up. The preview draws smaller while things move and settles at full size when they stop; the export always
 * draws at the size it is given. Both run exactly these numbers.
 */
class LensGl(private val context: Context) {
    private var prog = 0
    private var failed = false
    private var outTex = 0; private var outFbo = 0; private var outW = 0; private var outH = 0; private var outDeep = false; private var outMips = false
    private var lastUs = Long.MIN_VALUE
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    private val light get() = com.graden.editor.cinema.Tier.light(context)
    private val optics = LensOpticsGl(context)

    /**
     * Draws [lens] on [src] ([sw] by [sh]; [top]: its rows run top to bottom) for source time [us]. [depthTex] and [depth] are
     * the frame's depth map when the clip has been analysed in Cinema (0 / null: none). Returns the texture to use; the
     * frame itself when the effects change nothing here or cannot be drawn.
     */
    fun render(
        src: Int, sw: Int, sh: Int, top: Boolean, lens: Lens, us: Long,
        export: Boolean, deep: Boolean, frame: LensFrame?,
    ): Int {
        val p = program()
        if (failed) return src
        val lite = light
        val settled = export || us == lastUs
        lastUs = us
        val state = LensEval.state(lens, us, LensEnv(sw.toFloat() / sh.coerceAtLeast(1), frame?.depth, if (settled && !lite) 1f else 0.7f, frame?.x, frame?.y, frame?.d))
        if (state.identity) return src
        val k = if (settled) 1f else min(1f, (if (lite) 720f else 960f) / max(sw, sh))
        val w = max((sw * k).toInt(), 8); val h = max((sh * k).toInt(), 8)
        // The optics pass follows depth only when the clip has a depth map; this pass then carries it along in alpha.
        val opt = state.optics?.takeIf { !optics.unavailable }
        val depthTex = frame?.let { upload(it.depth) } ?: 0
        val depthAlpha = opt != null && opt.wantsDepth && depthTex != 0
        // A blur reads from the frame's mip chain, so this pass makes its own copy with one.
        val mips = opt != null && opt.blurMax > 0f
        if (state.geoIdentity && !depthAlpha && !mips && (opt != null || state.bars == 1f)) {
            if (opt == null) return src
            if (!settled) CinemaGl.settle?.invoke()
            return optics.render(src, w, h, top, opt, state.aspect, false, export, deep, !settled, state.bars)
        }

        val fb = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, it, 0) }[0]
        val vp = IntArray(4).also { GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, it, 0) }
        val blend = GLES20.glIsEnabled(GLES20.GL_BLEND); val scissor = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)
        val was = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, it, 0) }[0]
        val sbox = IntArray(4).also { GLES20.glGetIntegerv(GLES20.GL_SCISSOR_BOX, it, 0) }
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

        val wantDeep = deep && export
        if (w != outW || h != outH || wantDeep != outDeep || mips != outMips || outTex == 0) {
            if (outTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(outTex), 0); GLES20.glDeleteFramebuffers(1, intArrayOf(outFbo), 0) }
            outTex = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, if (mips) GLES20.GL_LINEAR_MIPMAP_LINEAR else GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, if (mips) 32 - Integer.numberOfLeadingZeros(max(w, h)) else 1, if (wantDeep) GLES30.GL_RGBA16F else GLES30.GL_RGBA8, w, h)
            outFbo = IntArray(1).also { GLES20.glGenFramebuffers(1, it, 0) }[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, outTex, 0)
            outW = w; outH = h; outDeep = wantDeep; outMips = mips
        }

        GLES20.glUseProgram(p)
        fun u(n: String) = GLES20.glGetUniformLocation(p, n)
        fun bind(unit: Int, t: Int, n: String) { GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t); GLES20.glUniform1i(u(n), unit) }
        bind(0, src, "uImage")
        val useDepth = (state.dolly == 2 || depthAlpha) && depthTex != 0
        bind(1, if (useDepth) depthTex else src, "uDepth")
        // Without a usable depth map the dolly zoom stays the two-dimensional approximation.
        val dolly = if (state.dolly == 2 && !useDepth) 1 else state.dolly
        GLES20.glUniform1i(u("uTop"), if (top) 1 else 0)
        GLES20.glUniform1i(u("uMirror"), if (state.mirror) 1 else 0)
        GLES20.glUniform1f(u("uSX"), state.sx)
        GLES20.glUniform1f(u("uBars"), if (opt == null) state.bars else 1f)
        GLES20.glUniform1i(u("uDepthOut"), if (depthAlpha) 1 else 0)
        GLES20.glUniform2f(u("uSize"), w.toFloat(), h.toFloat())
        GLES20.glUniform1f(u("uAspect"), state.aspect)
        GLES20.glUniform1f(u("uZoom"), state.zoom.coerceAtLeast(0.05f))
        GLES20.glUniform1f(u("uRoll"), state.roll)
        GLES20.glUniform2f(u("uTrans"), state.tx, state.ty)
        GLES20.glUniform2f(u("uPers"), state.persX, state.persY)
        GLES20.glUniform1f(u("uK1"), state.k1)
        GLES20.glUniform1f(u("uKFit"), state.kFit)
        GLES20.glUniform1i(u("uFish"), if (state.fish) 1 else 0)
        GLES20.glUniform1i(u("uFishMode"), state.fishMode)
        GLES20.glUniform1f(u("uFishTh"), state.fishTh)
        GLES20.glUniform2f(u("uFishC"), state.fishCx, state.fishCy)
        GLES20.glUniform2f(u("uFishHV"), state.fishH, state.fishV)
        GLES20.glUniform1f(u("uFishEdge"), state.fishEdge)
        GLES20.glUniform2f(u("uRS"), state.rsx, state.rsy)
        GLES20.glUniform1i(u("uRSAxis"), state.rsAxis)
        GLES20.glUniform1f(u("uWob"), state.wob)
        GLES20.glUniform1f(u("uWobPh"), state.wobPhase)
        GLES20.glUniform1i(u("uDolly"), dolly)
        GLES20.glUniform1f(u("uDu"), state.du)
        GLES20.glUniform1f(u("uDc"), state.dc)
        GLES20.glUniform1f(u("uDK"), state.dK)
        GLES20.glUniform1f(u("uDSub"), state.dSub)
        GLES20.glUniform1f(u("uDBgRel"), state.dBgRel)
        GLES20.glUniform1f(u("uDDist"), state.dDist)
        GLES20.glUniform1f(u("uDR"), state.dR)
        GLES20.glUniform2f(u("uDP"), state.dPx, state.dPy)
        GLES20.glUniform1f(u("uCA"), state.ca)
        GLES20.glUniform1i(u("uCALinear"), if (state.caLinear) 1 else 0)
        GLES20.glUniform2f(u("uCAV"), state.caAx, state.caAy)
        GLES20.glUniform4f(u("uVig"), state.vigA, state.vigSize, state.vigFeather, state.vigRound)
        GLES20.glUniform3f(u("uVigB"), state.vigCx, state.vigCy, if (state.vigNatural) 1f else 0f)
        GLES20.glUniform4f(u("uBlur"), state.blurR, state.blurBoost, state.blurEdge, if (state.blurHex) 1f else 0f)
        GLES20.glUniform2f(u("uMotion"), state.mx, state.my)
        GLES20.glUniform1f(u("uZBlur"), state.zblur)
        GLES20.glUniform2f(u("uZP"), state.zpx, state.zpy)
        GLES20.glUniform1i(u("uTaps"), state.taps)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(0)
        // A light phone's GPU gets big frames in strips, each handed over on its own, so one long draw cannot run past the driver's time limit.
        val bands = if (lite) max(1, Math.ceil(w.toDouble() * h / 900_000.0).toInt()) else 1
        if (bands > 1) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        for (b in 0 until bands) {
            if (bands > 1) { val y0 = h * b / bands; val y1 = h * (b + 1) / bands; GLES20.glScissor(0, y0, w, y1 - y0) }
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (bands > 1) GLES20.glFlush()
        }
        if (bands > 1) { GLES20.glDisable(GLES20.GL_SCISSOR_TEST); GLES20.glScissor(sbox[0], sbox[1], sbox[2], sbox[3]) }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        if (mips) { GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex); GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D) }
        GLES20.glUseProgram(was)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
        if (blend) GLES20.glEnable(GLES20.GL_BLEND)
        if (scissor) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        // A frame that stops moving is drawn again at full size.
        if (!settled) CinemaGl.settle?.invoke()
        return if (opt != null) optics.render(outTex, w, h, top, opt, state.aspect, depthAlpha, export, deep, !settled, state.bars) else outTex
    }

    private var depthOwn = 0

    /** The scan's depth map as a texture (rows top to bottom, like the picture). */
    private fun upload(d: LensDepth): Int {
        if (depthOwn == 0) {
            val t = IntArray(1); GLES20.glGenTextures(1, t, 0); depthOwn = t[0]
        }
        val bytes = ByteBuffer.allocateDirect(d.w * d.h * 4).order(ByteOrder.nativeOrder())
        for (j in 0 until d.w * d.h) { val v = (d.values[j] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte(); bytes.put(v).put(v).put(v).put(-1) }
        bytes.position(0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthOwn)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, d.w, d.h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return depthOwn
    }

    private fun program(): Int {
        if (prog != 0 || failed) return prog
        fun compile(type: Int, src: String): Int {
            val sh = GLES20.glCreateShader(type); GLES20.glShaderSource(sh, src); GLES20.glCompileShader(sh)
            val ok = IntArray(1); GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) { android.util.Log.w("LensGl", GLES20.glGetShaderInfoLog(sh)); GLES20.glDeleteShader(sh); return 0 }
            return sh
        }
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERT)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAG)
        if (vs == 0 || fs == 0) { failed = true; return 0 }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs); GLES20.glAttachShader(p, fs)
        GLES20.glBindAttribLocation(p, 0, "aPosition")
        GLES20.glLinkProgram(p)
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) { android.util.Log.w("LensGl", GLES20.glGetProgramInfoLog(p)); GLES20.glDeleteProgram(p); failed = true; return 0 }
        prog = p
        return p
    }

    fun release() {
        optics.release()
        if (depthOwn != 0) { GLES20.glDeleteTextures(1, intArrayOf(depthOwn), 0); depthOwn = 0 }
        if (outTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(outTex), 0); GLES20.glDeleteFramebuffers(1, intArrayOf(outFbo), 0) }
        outTex = 0; outFbo = 0; outW = 0; outH = 0
    }

    companion object {
        private const val VERT = "#version 300 es\nin vec2 aPosition;out vec2 vPos;void main(){vPos=aPosition*.5+.5;gl_Position=vec4(aPosition,0.,1.);}"

        // Coordinates inside: the picture's height is 1, the origin is its centre and y runs down. Each step below turns an
        // output position into the position it is taken from (the effects run in the opposite order, so they are undone
        // from the end): rolling shutter, lens, perspective, camera, dolly zoom.
        private const val FRAG = """#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 vPos;
out vec4 frag;
uniform sampler2D uImage;
uniform sampler2D uDepth;
uniform int uTop;
uniform int uMirror;
uniform float uSX;
uniform float uBars;
uniform int uDepthOut;
uniform vec2 uSize;
uniform float uAspect;
uniform float uZoom;
uniform float uRoll;
uniform vec2 uTrans;
uniform vec2 uPers;
uniform float uK1;
uniform float uKFit;
uniform int uFish;
uniform int uFishMode;
uniform float uFishTh;
uniform vec2 uFishC;
uniform vec2 uFishHV;
uniform float uFishEdge;
uniform vec2 uRS;
uniform int uRSAxis;
uniform float uWob;
uniform float uWobPh;
uniform int uDolly;
uniform float uDu;
uniform float uDc;
uniform float uDK;
uniform float uDSub;
uniform float uDBgRel;
uniform float uDDist;
uniform float uDR;
uniform vec2 uDP;
uniform float uCA;
uniform int uCALinear;
uniform vec2 uCAV;
uniform vec4 uVig;
uniform vec3 uVigB;
uniform vec4 uBlur;
uniform vec2 uMotion;
uniform float uZBlur;
uniform vec2 uZP;
uniform int uTaps;

float gMask = 1.0;

vec2 toTex(vec2 p) { return vec2(p.x, uTop == 1 ? p.y : 1.0 - p.y); }

vec2 wrapUv(vec2 p) {
    if (uMirror == 1) {
        vec2 m = mod(p, 2.0);
        return mix(m, 2.0 - m, step(vec2(1.0), m));
    }
    return clamp(p, 0.0, 1.0);
}

vec3 fetch(vec2 p) { return texture(uImage, toTex(wrapUv(p))).rgb; }

float depthAt(vec2 p) { return texture(uDepth, clamp(p, 0.0, 1.0)).r; }

float zOf(float v) { return 1.0 / (1.0 / uDK + v * (1.0 - 1.0 / uDK)); }

vec2 rollingMap(vec2 q, vec2 pp) {
    float row = uRSAxis == 0 ? (pp.y - 0.5) : (pp.x - 0.5);
    vec2 o = uRS * row;
    float w = uWob * sin(row * 14.0 + uWobPh);
    if (uRSAxis == 0) o.x += w; else o.y += w;
    return q + o;
}

vec2 fisheyeMap(vec2 q) {
    vec2 c = (uFishC - 0.5) * vec2(uAspect, 1.0);
    vec2 d = q - c;
    float R = (uFishMode == 0 || uFishMode == 4) ? 0.5 * min(uAspect, 1.0) : 0.5 * length(vec2(uAspect, 1.0));
    float rn = length(d) / R;
    if (uFishMode == 0 && rn > 1.0) gMask = 1.0 - smoothstep(1.0, 1.0 + 2.0 / (R * uSize.y), rn);
    float ang = min(rn * uFishTh, 1.52);
    float rho = tan(ang) / tan(uFishTh);
    // Mode 4 (Lens Lab wide-angle): a rectilinear re-projection, edges stretched, nearest edge held still.
    if (uFishMode == 4) rho = atan(rn * tan(uFishTh)) / uFishTh;
    rho *= 1.0 + uFishEdge * rn * rn;
    float f = rho / max(rn, 1e-5);
    vec2 fx = vec2(mix(1.0, f, uFishHV.x), mix(1.0, f, uFishHV.y));
    return c + d * fx;
}

vec2 radialMap(vec2 q) {
    vec2 c = (uFishC - 0.5) * vec2(uAspect, 1.0);
    vec2 d = q - c;
    float rc = 0.5 * length(vec2(uAspect, 1.0));
    float rn = length(d) / rc;
    // Fill: barrel keeps the corners where they are; pincushion keeps the middle of the nearest edge, so nothing is
    // ever taken from outside the picture.
    float re = 0.5 * min(uAspect, 1.0) / rc;
    float ref = uK1 > 0.0 ? 1.0 : re;
    float f = (1.0 + uK1 * rn * rn) / max(1.0 + uK1 * ref * ref * uKFit, 0.2);
    return c + d * f;
}

vec2 perspMap(vec2 q) {
    float d = 1.0 + uPers.x * q.x + uPers.y * q.y;
    return q / max(d, 0.25);
}

vec2 cameraMap(vec2 q) {
    vec2 t = (q - uTrans) / vec2(uZoom * uSX, uZoom);
    float c = cos(uRoll);
    float s = sin(uRoll);
    return vec2(c * t.x + s * t.y, -s * t.x + c * t.y);
}

vec2 dollyMap(vec2 q) {
    vec2 pv = (uDP - 0.5) * vec2(uAspect, 1.0);
    vec2 rel = q - pv;
    float grow = 1.0 + uDDist * 2.0 * dot(rel, rel);
    float gain = pow(1.0 + uDu, uDc);
    if (uDolly == 2) {
        float zs = zOf(uDSub);
        vec2 qs = q;
        for (int it = 0; it < 3; it++) {
            float v = depthAt(qs / vec2(uAspect, 1.0) + 0.5);
            float s = gain / (1.0 + uDu * zs / zOf(v));
            s = 1.0 + (s - 1.0) * grow;
            qs = pv + rel / max(s, 0.05);
        }
        return qs;
    }
    float w = smoothstep(uDR, uDR + 0.35, length(rel));
    float sB = gain / (1.0 + uDu / uDBgRel);
    float sS = gain / (1.0 + uDu);
    float s = mix(sS, sB, w);
    s = 1.0 + (s - 1.0) * grow;
    return pv + rel / max(s, 0.05);
}

void main() {
    vec2 pp = vec2(vPos.x, uTop == 1 ? vPos.y : 1.0 - vPos.y);
    vec2 q = (pp - 0.5) * vec2(uAspect, 1.0);
    if (uRS != vec2(0.0) || uWob > 0.0) q = rollingMap(q, pp);
    if (uFish == 1) q = fisheyeMap(q);
    if (uK1 != 0.0) q = radialMap(q);
    if (uPers != vec2(0.0)) q = perspMap(q);
    q = cameraMap(q);
    if (uDolly > 0) q = dollyMap(q);
    vec2 uvS = q / vec2(uAspect, 1.0) + 0.5;

    vec2 dv = pp - 0.5;
    vec2 caV = uCALinear == 1 ? uCAV * uCA : dv * (uCA * (0.35 + 2.2 * length(dv)));

    int n = uTaps;
    vec3 acc = vec3(0.0);
    float wsum = 0.0;
    for (int i = 0; i < 24; i++) {
        if (i >= n) break;
        float t = (float(i) + 0.5) / float(n) - 0.5;
        vec2 base = uvS;
        if (uZBlur != 0.0) base = uZP + (base - uZP) * (1.0 + uZBlur * t);
        base += uMotion * t;
        if (uBlur.x > 0.0) {
            float fi = float(i) + 0.5;
            float th = fi * 2.39996323;
            vec2 disc = vec2(cos(th), sin(th)) * sqrt(fi / float(n));
            if (uBlur.w > 0.5) {
                float a = atan(disc.y, disc.x);
                float m = a - 1.0471976 * floor(a / 1.0471976);
                disc *= cos(0.5235988) / cos(m - 0.5235988);
            }
            float rf = mix(1.0, smoothstep(0.15, 1.0, length(dv) * 2.0), uBlur.z);
            base += disc * uBlur.x * rf * vec2(1.0 / uAspect, 1.0);
        }
        vec3 col;
        if (uCA > 0.0) col = vec3(fetch(base + caV).r, fetch(base).g, fetch(base - caV).b);
        else col = fetch(base);
        float w = 1.0;
        if (uBlur.y > 0.0) w += uBlur.y * 8.0 * pow(max(dot(col, vec3(0.299, 0.587, 0.114)), 0.0), 4.0);
        acc += col * w;
        wsum += w;
    }
    vec3 rgb = acc / max(wsum, 1e-4);

    float vg = 1.0;
    if (uVig.x > 0.0) {
        vec2 d = (pp - uVigB.xy) * 2.0;
        float rx = mix(1.0, uAspect, uVig.w);
        float r = length(vec2(d.x * rx, d.y)) / length(vec2(rx, 1.0));
        if (uVigB.z > 0.5) {
            float k = r * 1.4;
            float nat = 1.0 / ((1.0 + k * k) * (1.0 + k * k));
            vg = mix(1.0, nat, uVig.x);
        } else {
            float m = smoothstep(uVig.y, uVig.y + max(uVig.z, 0.03) * 1.1, r);
            vg = 1.0 - uVig.x * m;
        }
    }
    if (abs(pp.y - 0.5) > 0.5 * uBars) vg = 0.0;
    frag = vec4(rgb * vg * gMask, uDepthOut == 1 ? depthAt(uvS) : 1.0);
}
"""
    }
}
