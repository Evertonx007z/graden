package com.graden.editor

import org.json.JSONArray
import org.json.JSONObject

/**
 * A saved Transform: place, scale, turn, pivot, keyframes with their curves, and Motion Blur. Keyframe times are
 * kept as a share of the clip (0..[SPAN]), so the movement stretches to fit a clip of any length. Crop and mirroring
 * stay as each clip has them.
 */
data class TransformPreset(val name: String, val tf: Tf, val keys: List<Key>, val blur: MotionBlur) {

    fun applyTo(c: Clip): Clip {
        val len = (c.outUs - c.inUs).toDouble()
        return c.copy(
            tf = c.tf.copy(x = tf.x, y = tf.y, scale = tf.scale, rot = tf.rot, pivotX = tf.pivotX, pivotY = tf.pivotY),
            // Num clip bem mais curto, dois keyframes próximos podem arredondar para o mesmo tempo:
            // fica só o último de cada tempo, senão viram um ponto só para curva e remoção.
            keys = keys.map { it.copy(srcUs = c.inUs + Math.round(it.srcUs / SPAN * len)) }
                .associateBy { it.srcUs }.values.sortedBy { it.srcUs },
            motionBlur = blur,
        )
    }

    fun toJson(): JSONObject = JSONObject().put("n", name)
        .put("x", tf.x.toDouble()).put("y", tf.y.toDouble()).put("s", tf.scale.toDouble()).put("r", tf.rot.toDouble())
        .put("px", tf.pivotX.toDouble()).put("py", tf.pivotY.toDouble())
        .put("k", JSONArray().apply { keys.forEach { put(it.toJson()) } })
        .put("bt", blur.tune.toDouble()).put("bp", blur.position).put("bs", blur.scale).put("br", blur.rotation)

    companion object {
        private const val SPAN = 1_000_000.0

        fun of(name: String, c: Clip): TransformPreset {
            val len = (c.outUs - c.inUs).coerceAtLeast(1L).toDouble()
            return TransformPreset(name, c.tf, c.keys.map { it.copy(srcUs = Math.round((it.srcUs - c.inUs) / len * SPAN)) }, c.motionBlur)
        }

        fun fromJson(o: JSONObject): TransformPreset {
            fun f(key: String, default: Double) = o.optDouble(key, default).toFloat()
            val k = o.optJSONArray("k") ?: JSONArray()
            return TransformPreset(
                o.getString("n"),
                Tf(x = f("x", 0.0), y = f("y", 0.0), scale = f("s", 1.0), rot = f("r", 0.0), pivotX = f("px", 0.5), pivotY = f("py", 0.5)),
                (0 until k.length()).map { Key.fromJson(k.getJSONArray(it)) },
                MotionBlur(f("bt", 0.0), o.optBoolean("bp", true), o.optBoolean("bs", true), o.optBoolean("br", true)),
            )
        }
    }
}
