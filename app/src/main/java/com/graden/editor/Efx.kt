package com.graden.editor

import org.json.JSONObject
import kotlin.math.log2

/*
 * Deep Glow and RGB Split on adjustment clips.
 * Based on AbsentMotion by the AbsentMotion authors, https://github.com/Comett1225/AbsentMotion
 * (Apache License 2.0, see third_party/absentmotion). Adapted for Graden.
 */

/**
 * Deep Glow (AbsentMotion's controls, same ranges) and RGB Split. [radius] is the glow's reach as a fraction of the
 * canvas height; [split] is how far red and blue move, as a fraction of the canvas. The clip's opacity (keyframed or
 * not) fades the whole effect.
 */
data class Efx(
    val glow: Boolean = false,
    val exposure: Float = 0f,
    val radius: Float = 0.055f,
    val falloff: Float = 0.5f,
    val threshold: Float = 0.4f,
    val softness: Float = 0.3f,
    val glowOpacity: Float = 1f,
    val original: Float = 1f,
    /** How much of the glow reaches what is not itself a light. */
    val outside: Float = 1f,
    val saturation: Float = 0f,
    val vibrance: Float = 0f,
    val hue: Float = 0f,
    val tintColor: Int = 0xFFFF8A3D.toInt(),
    val tint: Float = 0f,
    val split: Float = 0f,
    val angle: Float = 0f,
    /** Whether RGB Split is switched on; [split] keeps its amount while it is off. */
    val splitOn: Boolean = true,
) {
    val active: Boolean get() = glow || (splitOn && split != 0f)

    fun toJson(): JSONObject = JSONObject().put("on", glow).put("e", exposure.toDouble()).put("r", radius.toDouble())
        .put("f", falloff.toDouble()).put("t", threshold.toDouble()).put("k", softness.toDouble()).put("go", glowOpacity.toDouble())
        .put("o", original.toDouble()).put("out", outside.toDouble()).put("sat", saturation.toDouble()).put("vib", vibrance.toDouble())
        .put("h", hue.toDouble()).put("tc", tintColor).put("ti", tint.toDouble()).put("s", split.toDouble()).put("a", angle.toDouble())
        .put("so", splitOn)

    companion object {
        fun fromJson(j: JSONObject?): Efx {
            if (j == null) return Efx()
            fun f(k: String, d: Float) = j.optDouble(k, d.toDouble()).toFloat()
            // Projects from the first version kept the strength as a factor in "g".
            val old = f("g", 0f)
            return Efx(
                j.optBoolean("on", old > 0f), f("e", if (old > 0f) log2(old) else 0f), f("r", 0.055f), f("f", 0.5f), f("t", 0.4f),
                f("k", 0.3f), f("go", 1f), f("o", 1f), f("out", 1f), f("sat", 0f), f("vib", 0f), f("h", 0f),
                j.optInt("tc", 0xFFFF8A3D.toInt()), f("ti", 0f), f("s", 0f), f("a", 0f),
                // Projects saved before the split had a switch read as switched on, as they were drawn then.
                splitOn = j.optBoolean("so", true),
            )
        }
    }
}
