package com.graden.editor

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin

/**
 * Camera shake over a picture clip, or over everything under an adjustment clip.
 * [x] and [y] are fractions of the frame, [zoom] a fraction of the size, [tilt] degrees; [amp] scales all four.
 * [speed] is in changes per second. [mode]: 0 Normal, 1 Twitchy, 2 Jumpy.
 */
data class Shake(
    val on: Boolean = false,
    val amp: Float = 1f,
    val speed: Float = 8f,
    val x: Float = 0.03f,
    val y: Float = 0.02f,
    val zoom: Float = 0f,
    val tilt: Float = 0f,
    val mode: Int = 0,
    /** Zooms in just enough to keep the edges out of the frame. */
    val hideEdges: Boolean = true,
    /** Blur along the shake: how long the shutter stays open, in frames. */
    val blur: Float = 0f,
    /** How far red and blue jump apart, as a fraction of the canvas. */
    val rgb: Float = 0f,
) {
    /** Where red and blue are pushed to at [us]. */
    fun channels(us: Long): Pair<Float, Float> {
        val t = us / 1_000_000.0 * speed
        return wave(t, 5) * rgb * amp to wave(t, 6) * rgb * amp
    }

    val active: Boolean get() = on && amp > 0f && (x > 0f || y > 0f || zoom > 0f || tilt > 0f)

    /**
     * The shake at [us] on the timeline, as a look (so a cut inside a shaken clip does not restart it).
     * [amount] fades the whole movement in or out, for an adjustment layer's opacity and transitions.
     */
    fun look(us: Long, amount: Float = 1f): Look {
        val t = us / 1_000_000.0 * speed
        val l = Look()
        l.tx = wave(t, 1) * x * amp * amount
        l.ty = wave(t, 2) * y * amp * amount
        l.rot = wave(t, 4) * tilt * amp * amount
        var s = 1f + (wave(t, 3) * 0.5f + 0.5f) * zoom * amp
        if (hideEdges) {
            val a = (abs(tilt * amp) * PI / 180.0).toFloat().coerceAtMost(1.5f)
            s *= cos(a) + 1.78f * sin(a) + 2f * maxOf(abs(x), abs(y)) * amp
        }
        l.scale = 1f + (s - 1f) * amount
        return l
    }

    private fun wave(t: Double, seed: Int): Float = when (mode) {
        // Twitchy: still most of the time, with short bursts.
        1 -> if (hash(floor(t / 4.0), 9) > 0.4f) noise(t, seed) else 0f
        // Jumpy: a sudden new place, then a slow drift.
        2 -> hash(floor(t / 3.0), seed) * 0.85f + noise(t / 6.0, seed + 10) * 0.15f
        else -> noise(t, seed)
    }

    /** Smooth random movement, -1..1, the same every time for the same [t]. */
    private fun noise(t: Double, seed: Int): Float {
        val i = floor(t)
        val f = (t - i).toFloat()
        val a = hash(i, seed)
        val b = hash(i + 1.0, seed)
        return a + (b - a) * f * f * (3f - 2f * f)
    }

    private fun hash(i: Double, seed: Int): Float {
        val v = sin(i * 12.9898 + seed * 78.233) * 43758.5453
        return ((v - floor(v)) * 2.0 - 1.0).toFloat()
    }

    fun toJson(): JSONObject = JSONObject().put("on", on).put("a", amp.toDouble()).put("s", speed.toDouble())
        .put("x", x.toDouble()).put("y", y.toDouble()).put("z", zoom.toDouble()).put("t", tilt.toDouble())
        .put("m", mode).put("h", hideEdges)
        .put("b", blur.toDouble()).put("c", rgb.toDouble())

    companion object {
        fun fromJson(j: JSONObject?): Shake {
            if (j == null) return Shake()
            fun f(k: String, d: Float) = j.optDouble(k, d.toDouble()).toFloat()
            return Shake(
                j.optBoolean("on", false), f("a", 1f), f("s", 8f), f("x", 0.03f), f("y", 0.02f), f("z", 0f), f("t", 0f),
                j.optInt("m", 0).coerceIn(0, 2), j.optBoolean("h", true), f("b", 0f), f("c", 0f),
            )
        }
    }
}

/**
 * [look] with [clip]'s own shake at [us] over it. An adjustment clip's shake is not here: it moves
 * the whole composition under the layer, effected result and all, after the layer has run (the
 * preview's AdjustmentGroup and the export's drawAdjustment), so the effect shakes with the picture
 * instead of staying still over it. Returns [look] untouched when the clip does not shake.
 */
fun shaken(clip: Clip?, us: Long, look: Look?): Look? {
    if (clip == null || clip.isAdjustment || !clip.efx.shake.active) return look
    val l = clip.efx.shake.look(us)
    return look?.stackedWith(l) ?: l
}

/** This clip with the shake's channel separation at [us] added to its RGB Split. */
fun Clip.withShakeRgb(us: Long): Clip {
    val s = efx.shake
    if (!s.on || s.rgb <= 0f || s.amp <= 0f) return this
    val (dx, dy) = s.channels(us)
    val base = if (efx.splitOn) efx.split else 0f
    val a = Math.toRadians(efx.angle.toDouble())
    val x = base * cos(a).toFloat() + dx
    val y = base * sin(a).toFloat() + dy
    return copy(efx = efx.copy(splitOn = true, split = hypot(x, y), angle = Math.toDegrees(atan2(y, x).toDouble()).toFloat()))
}

/**
 * [own] (the clip's Motion Blur uniforms, or null) with the blur of every shake that moves [clip] added:
 * its own and that of the adjustment clips above lane [laneIndex], an adjustment layer's at the strength
 * its opacity and transition give its shake, as the movement itself is. Same layout as motionBlurUniforms.
 */
fun List<Track>.shakeBlur(
    laneIndex: Int, clip: Clip, us: Long, frameUs: Long, hidden: Set<Int>, own: FloatArray?,
    canvasAspect: Float, pictureAspect: Float, fill: Boolean, centreScale: Float,
): FloatArray? {
    val shakes = mutableListOf(clip.efx.shake to 1f)
    if (laneIndex >= 0) for (j in laneIndex + 1 until size) {
        val t = this[j]
        if (t.id in hidden) continue
        // Both sides of a junction transition shake the pictures below, each at its transition alpha.
        val junction = t.adjustmentTransitionAt(us)
        val sides = if (junction != null) listOf(
            junction.first to junction.third.first, junction.second to junction.third.second,
        ) else t.clipAt(us)?.takeIf { it.isAdjustment }?.let { a ->
            listOf(a to a.adjustmentLookAt((us - a.startUs).coerceIn(0L, (a.durationUs - 1).coerceAtLeast(0L))))
        }.orEmpty()
        for ((a, look) in sides) {
            val local = (us - a.startUs).coerceIn(0L, (a.durationUs - 1).coerceAtLeast(0L))
            val amount = (a.opacityAt(local) * (look?.alpha ?: 1f)).coerceIn(0f, 1f)
            if (amount > 0.001f) shakes.add(a.efx.shake to amount)
        }
    }
    val tf = clip.tfAt((us - clip.startUs).coerceIn(0L, (clip.durationUs - 1).coerceAtLeast(0L)))
    var dx = 0f
    var dy = 0f
    var zoom = 0f
    var turn = 0f
    var scale = centreScale * tf.scale
    var rot = tf.rot
    var shutter = 0f
    for ((s, amount) in shakes) {
        if (!s.active) continue
        val now = s.look(us, amount)
        scale *= now.sx
        rot += now.rot
        if (s.blur <= 0f) continue
        val half = (frameUs * s.blur / 2f).toLong().coerceAtLeast(1L)
        val a = s.look(us - half, amount)
        val b = s.look(us + half, amount)
        dx += (b.tx - a.tx) * canvasAspect
        dy += b.ty - a.ty
        zoom += ln(b.sx / a.sx)
        turn += Math.toRadians((b.rot - a.rot).toDouble()).toFloat()
        shutter = maxOf(shutter, s.blur)
    }
    if (shutter <= 0f) return own
    val (bw, bh) = CanvasGeoMath.base(canvasAspect, 1f, pictureAspect, fill)
    val r = Math.toRadians(rot.toDouble())
    val c = cos(r).toFloat()
    val n = sin(r).toFloat()
    val size = scale.coerceAtLeast(0.01f)
    var x = (dx * c + dy * n) / (size * bw) * if (tf.flipH) -1f else 1f
    var y = (-dx * n + dy * c) / (size * bh) * if (tf.flipV) -1f else 1f
    var samples = (8f * shutter).toInt().coerceIn(8, 16).toFloat()
    if (own != null) {
        x += own[0]
        y += own[1]
        zoom += own[2]
        turn += own[3]
        samples = maxOf(samples, own[6])
    }
    if (abs(x) < 0.0005f && abs(y) < 0.0005f && abs(zoom) < 0.0005f && abs(turn) < 0.0005f) return null
    return floatArrayOf(x, y, zoom, turn, tf.pivotX, tf.pivotY, samples, 1f)
}
