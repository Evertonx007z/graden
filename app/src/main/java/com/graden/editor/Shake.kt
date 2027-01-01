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
