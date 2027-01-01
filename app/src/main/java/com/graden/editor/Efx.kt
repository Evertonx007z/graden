package com.graden.editor

import org.json.JSONObject
import kotlin.math.log2

/*
 * Deep Glow, RGB Split and Chromatic Zoom Blur, on picture clips and adjustment clips alike.
 * Based on AbsentMotion by the AbsentMotion authors, https://github.com/Comett1225/AbsentMotion
 * (Apache License 2.0, see third_party/absentmotion). Adapted for Graden.
 */

/**
 * Deep Glow (AbsentMotion's controls, same ranges), RGB Split and Chromatic Zoom Blur (AbsentMotion's Center,
 * Strength 0–1.9, Sampling Linear/Rays and Style Classic/Standard). [radius] is the glow's reach as a fraction of
 * the canvas height; [split] is how far red and blue move, as a fraction of the canvas; the chromatic centre is a
 * point of the canvas. On an adjustment clip the clip's opacity (keyframed or not) fades the whole effect; on a
 * picture clip the effect is on the picture and the opacity fades the picture, effect and all.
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
    /** Chromatic Zoom Blur: switched on, its centre in the canvas, strength, sampling (0 Linear, 1 Rays) and
     * style (0 Classic, 1 Standard, AbsentMotion's default). The values are kept while it is off. */
    val czOn: Boolean = false,
    val czCenterX: Float = 0.5f,
    val czCenterY: Float = 0.5f,
    val czStrength: Float = 0.15f,
    val czSampling: Int = 0,
    val czStyle: Int = 1,
    /** Camera shake; moves the picture, so it is not part of [active] (the pixel effects). */
    val shake: Shake = Shake(),
) {
    val active: Boolean get() = glow || (splitOn && split != 0f) || (czOn && czStrength > 0f)

    fun toJson(): JSONObject = JSONObject().put("on", glow).put("e", exposure.toDouble()).put("r", radius.toDouble())
        .put("f", falloff.toDouble()).put("t", threshold.toDouble()).put("k", softness.toDouble()).put("go", glowOpacity.toDouble())
        .put("o", original.toDouble()).put("out", outside.toDouble()).put("sat", saturation.toDouble()).put("vib", vibrance.toDouble())
        .put("h", hue.toDouble()).put("tc", tintColor).put("ti", tint.toDouble()).put("s", split.toDouble()).put("a", angle.toDouble())
        .put("so", splitOn)
        .put("cz", czOn).put("czx", czCenterX.toDouble()).put("czy", czCenterY.toDouble())
        .put("czs", czStrength.toDouble()).put("czm", czSampling).put("czt", czStyle)
        .put("sh", shake.toJson())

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
                czOn = j.optBoolean("cz", false), czCenterX = f("czx", 0.5f), czCenterY = f("czy", 0.5f),
                czStrength = f("czs", 0.15f), czSampling = j.optInt("czm", 0).coerceIn(0, 1),
                czStyle = j.optInt("czt", 1).coerceIn(0, 1),
                shake = Shake.fromJson(j.optJSONObject("sh")),
            )
        }
    }
}
