package com.graden.editor

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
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
) {
    val active: Boolean get() = on && amp > 0f && (x > 0f || y > 0f || zoom > 0f || tilt > 0f)

    /** The shake at [us] on the timeline, as a look (so a cut inside a shaken clip does not restart it). */
    fun look(us: Long): Look {
        val t = us / 1_000_000.0 * speed
        val l = Look()
        l.tx = wave(t, 1) * x * amp
        l.ty = wave(t, 2) * y * amp
        l.rot = wave(t, 4) * tilt * amp
        var s = 1f + (wave(t, 3) * 0.5f + 0.5f) * zoom * amp
        if (hideEdges) {
            val a = (abs(tilt * amp) * PI / 180.0).toFloat().coerceAtMost(1.5f)
            s *= cos(a) + 1.78f * sin(a) + 2f * maxOf(abs(x), abs(y)) * amp
        }
        l.scale = s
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

    companion object {
        fun fromJson(j: JSONObject?): Shake {
            if (j == null) return Shake()
            fun f(k: String, d: Float) = j.optDouble(k, d.toDouble()).toFloat()
            return Shake(
                j.optBoolean("on", false), f("a", 1f), f("s", 8f), f("x", 0.03f), f("y", 0.02f), f("z", 0f), f("t", 0f),
                j.optInt("m", 0).coerceIn(0, 2), j.optBoolean("h", true),
            )
        }
    }
}

/**
 * [look] with the shake at [us] over it: [clip]'s own, and that of the adjustment clips on the lanes
 * above lane [laneIndex]. Returns [look] untouched when nothing shakes.
 */
fun List<Track>.shaken(laneIndex: Int, clip: Clip?, us: Long, hidden: Set<Int>, look: Look?): Look? {
    var out = look
    fun add(s: Shake) {
        if (!s.active) return
        val l = s.look(us)
        out = out?.stackedWith(l) ?: l
    }
    if (clip != null && !clip.isAdjustment) add(clip.efx.shake)
    if (laneIndex >= 0) for (j in laneIndex + 1 until size) {
        val t = this[j]
        if (t.id in hidden) continue
        val a = t.clipAt(us)?.takeIf { it.isAdjustment } ?: continue
        add(a.efx.shake)
    }
    return out
}
