package com.graden.editor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * A saved or imported Transform preset.
 *
 * Older graden presets only carried place, scale, turn, pivot, keyframes and Motion Blur, with
 * keyframe times kept as a share of the clip. Imported Premiere presets can also carry opacity and
 * crop, Mirror effects, a real duration, and Premiere's keyframe anchoring: scale to the clip, anchor
 * to its start, or anchor to its end. The [hasTransform], [hasOpacity], [hasCrop], [hasBlur] and
 * [hasMirror] flags say which
 * parts applying the preset should touch, so a Crop-only or Opacity-only preset does not reset the
 * rest of the clip.
 */
data class TransformPreset(
    val name: String,
    val tf: Tf,
    val keys: List<Key>,
    val blur: MotionBlur,
    /** Static opacity when [hasOpacity] and the preset has no opacity keyframes; null for old presets. */
    val opacity: Float? = null,
    val hasTransform: Boolean = true,
    val hasOpacity: Boolean = false,
    val hasCrop: Boolean = false,
    val hasBlur: Boolean = true,
    /** Premiere Mirror effects, in order; only touched when [hasMirror]. */
    val mirrors: List<Mirror> = emptyList(),
    val hasMirror: Boolean = false,
    /** Premiere preset duration in microseconds; 0 is an old graden preset stretched to the clip. */
    val durationUs: Long = 0L,
    val anchorMode: Int = ANCHOR_SCALE,
    /** Short human summary for the preset list, e.g. "Motion · Opacity". */
    val summary: String = "",
    /** Effects or parameters that were present but this build could not reproduce. */
    val ignored: List<String> = emptyList(),
    val imported: Boolean = false,
    /** Animação em JSON ([JsonAnim]): as keyframes são geradas na hora de aplicar, para a duração do clipe. */
    val anim: String? = null,
    /** The Effects page settings (Deep Glow, RGB Split, Chromatic Zoom Blur, Shake); null in older or imported presets, which leave them alone. */
    val efx: Efx? = null,
    /** The Opacity blend mode; null likewise. */
    val blend: Int? = null,
) {
    fun applyTo(c: Clip): Clip {
        anim?.let { return JsonAnim.apply(it, c) }
        val presetLocal = localKeys(c)
        var outKeys: List<Key>
        var outOpacity = c.opacity

        when {
            hasTransform && hasOpacity -> {
                outKeys = presetLocal.map { (local, key) -> key.copy(srcUs = localToSrc(c, local)) }
                outOpacity = if (outKeys.isEmpty()) (opacity ?: 1f).coerceIn(0f, 1f) else 1f
            }
            hasTransform && imported && c.keys.isNotEmpty() -> {
                // A Premiere Motion/Transform preset without Opacity must not erase opacity
                // keyframes the clip already had. Merge on the union of both sets of times.
                val clipLocal = c.keys.map { c.localOf(it) to it }
                val locals = (presetLocal.map { it.first } + clipLocal.map { it.first }).distinct().sorted()
                outKeys = locals.mapIndexed { i, local ->
                    val next = locals.getOrNull(i + 1)
                    val t = sampleKeys(presetLocal, local, tf)
                    val clipKey = sampleKeys(clipLocal, local, c.tf)
                    Key(
                        srcUs = localToSrc(c, local),
                        x = t.x, y = t.y, scale = t.scale, rot = t.rot,
                        opacity = clipKey.opacity,
                        ease = t.ease,
                        skew = t.skew,
                        skewAxis = t.skewAxis,
                        skewCurve = curveBetween(presetLocal.map { it.first to it.second.copy(posCurve = it.second.skewCurve) }, local, next, CurveProp.POSITION),
                        axisCurve = curveBetween(presetLocal.map { it.first to it.second.copy(posCurve = it.second.axisCurve) }, local, next, CurveProp.POSITION),
                        posCurve = curveBetween(presetLocal, local, next, CurveProp.POSITION),
                        scaleCurve = curveBetween(presetLocal, local, next, CurveProp.SCALE),
                        rotCurve = curveBetween(presetLocal, local, next, CurveProp.ROTATION),
                        opacityCurve = curveBetween(clipLocal, local, next, CurveProp.OPACITY),
                    )
                }
            }
            hasTransform -> {
                outKeys = presetLocal.map { (local, key) -> key.copy(srcUs = localToSrc(c, local)) }
                if (imported && outKeys.isNotEmpty()) outKeys = outKeys.map { it.copy(opacity = 1f) }
            }
            hasOpacity && presetLocal.isNotEmpty() -> {
                // Opacity-only animation over whatever transform the clip already has.
                val clipLocal = c.keys.map { c.localOf(it) to it }
                val locals = (presetLocal.map { it.first } + clipLocal.map { it.first }).distinct().sorted()
                outKeys = locals.mapIndexed { i, local ->
                    val next = locals.getOrNull(i + 1)
                    val shown = c.tfAt(local.coerceIn(0L, (c.durationUs - 1).coerceAtLeast(0L)))
                    val o = sampleKeys(presetLocal, local, tf)
                    Key(
                        srcUs = localToSrc(c, local),
                        x = shown.x, y = shown.y, scale = shown.scale, rot = shown.rot,
                        opacity = o.opacity,
                        ease = Ease.LINEAR,
                        skew = shown.skew,
                        skewAxis = shown.skewAxis,
                        skewCurve = curveBetween(clipLocal.map { it.first to it.second.copy(posCurve = it.second.skewCurve) }, local, next, CurveProp.POSITION),
                        axisCurve = curveBetween(clipLocal.map { it.first to it.second.copy(posCurve = it.second.axisCurve) }, local, next, CurveProp.POSITION),
                        posCurve = curveBetween(clipLocal, local, next, CurveProp.POSITION),
                        scaleCurve = curveBetween(clipLocal, local, next, CurveProp.SCALE),
                        rotCurve = curveBetween(clipLocal, local, next, CurveProp.ROTATION),
                        opacityCurve = curveBetween(presetLocal, local, next, CurveProp.OPACITY),
                    )
                }
                outOpacity = 1f
            }
            hasOpacity -> {
                outKeys = c.keys.map { it.copy(opacity = 1f) }
                outOpacity = (opacity ?: 1f).coerceIn(0f, 1f)
            }
            else -> outKeys = c.keys
        }

        // Two preset times can round onto the same source time on a much shorter clip: keep the last.
        outKeys = outKeys.associateBy { it.srcUs }.values.sortedBy { it.srcUs }

        val outTf = c.tf.copy(
            x = if (hasTransform) tf.x else c.tf.x,
            y = if (hasTransform) tf.y else c.tf.y,
            scale = if (hasTransform) tf.scale else c.tf.scale,
            rot = if (hasTransform) tf.rot else c.tf.rot,
            skew = if (hasTransform) tf.skew else c.tf.skew,
            skewAxis = if (hasTransform) tf.skewAxis else c.tf.skewAxis,
            cropL = if (hasCrop) tf.cropL else c.tf.cropL,
            cropT = if (hasCrop) tf.cropT else c.tf.cropT,
            cropR = if (hasCrop) tf.cropR else c.tf.cropR,
            cropB = if (hasCrop) tf.cropB else c.tf.cropB,
            pivotX = if (hasTransform) tf.pivotX else c.tf.pivotX,
            pivotY = if (hasTransform) tf.pivotY else c.tf.pivotY,
        )
        return c.copy(
            tf = outTf,
            keys = outKeys,
            opacity = outOpacity,
            motionBlur = if (hasBlur) blur else c.motionBlur,
            mirrors = if (hasMirror) mirrors else c.mirrors,
            efx = efx ?: c.efx,
            blend = blend ?: c.blend,
        )
    }

    /** Preset keyframes as clip-local timeline times, before they become source times. */
    private fun localKeys(c: Clip): List<Pair<Long, Key>> {
        if (keys.isEmpty()) return emptyList()
        if (durationUs <= 0L) {
            // Old graden preset: keyframe times are a share of the clip, stored over [SPAN].
            return keys.map { key ->
                val local = (key.srcUs / SPAN * c.durationUs).roundToLong()
                local to key
            }
        }
        return keys.map { key ->
            val local = when (anchorMode) {
                ANCHOR_IN -> key.srcUs
                ANCHOR_OUT -> c.durationUs - durationUs + key.srcUs
                else -> (key.srcUs.toDouble() / durationUs * c.durationUs).roundToLong()
            }
            local to key
        }
    }

    private fun localToSrc(c: Clip, local: Long): Long = when {
        local < 0L -> c.inUs + (local * c.speed).roundToLong()
        local > c.durationUs -> c.outUs + ((local - c.durationUs) * c.speed).roundToLong()
        else -> c.srcAt(local)
    }

    fun toJson(): JSONObject = JSONObject().put("n", name)
        .put("x", tf.x.toDouble()).put("y", tf.y.toDouble()).put("s", tf.scale.toDouble()).put("r", tf.rot.toDouble())
        .put("px", tf.pivotX.toDouble()).put("py", tf.pivotY.toDouble())
        .put("sk", tf.skew.toDouble()).put("sa", tf.skewAxis.toDouble())
        .put("k", JSONArray().apply { keys.forEach { put(it.toJson()) } })
        .put("bt", blur.tune.toDouble()).put("bp", blur.position).put("bs", blur.scale).put("br", blur.rotation)
        .apply {
            opacity?.let { put("op", it.toDouble()) }
            put("ht", hasTransform).put("ho", hasOpacity).put("hc", hasCrop).put("hb", hasBlur)
            if (hasMirror) {
                put("hm", true)
                put("mir", JSONArray().apply {
                    mirrors.forEach { m -> put(JSONArray().put(m.cx.toDouble()).put(m.cy.toDouble()).put(m.angle.toDouble()).put(if (m.imageSpace) 1 else 0)) }
                })
            }
            if (hasCrop) {
                put("cl", tf.cropL.toDouble()).put("ct", tf.cropT.toDouble())
                    .put("cr", tf.cropR.toDouble()).put("cb", tf.cropB.toDouble())
            }
            if (durationUs > 0L) put("dur", durationUs)
            if (anchorMode != ANCHOR_SCALE) put("am", anchorMode)
            if (summary.isNotEmpty()) put("sum", summary)
            if (ignored.isNotEmpty()) put("ign", JSONArray(ignored))
            if (imported) put("imp", true)
            anim?.let { put("anim", it) }
            efx?.let { put("efx", it.toJson()) }
            blend?.let { put("bl", it) }
        }

    companion object {
        const val ANCHOR_SCALE = 0
        const val ANCHOR_IN = 1
        const val ANCHOR_OUT = 2

        private const val SPAN = 1_000_000.0

        /**
         * A saved preset carries effects and blend only when they differ from the default, so a
         * plain transform preset leaves the target clip's effects alone, like an imported one.
         * Copy style passes [wholeStyle]: pasting a clean clip's style clears the target's.
         */
        fun of(name: String, c: Clip, wholeStyle: Boolean = false): TransformPreset {
            val len = (c.outUs - c.inUs).coerceAtLeast(1L).toDouble()
            val keys = c.keys.map {
                it.copy(
                    srcUs = ((it.srcUs - c.inUs) / len * SPAN).roundToLong(),
                    opacity = (it.opacity * c.opacity).coerceIn(0f, 1f),
                )
            }
            return TransformPreset(
                name = name,
                tf = c.tf,
                keys = keys,
                blur = c.motionBlur,
                opacity = if (keys.isEmpty()) c.opacity else 1f,
                hasTransform = true,
                hasOpacity = true,
                hasCrop = true,
                hasBlur = true,
                mirrors = c.mirrors,
                hasMirror = true,
                summary = listOfNotNull(
                    "Transform", "Crop", "Opacity",
                    "Mirror".takeIf { c.mirrors.isNotEmpty() },
                    "Effects".takeIf { c.efx != Efx() },
                    "Blend".takeIf { c.blend != Blend.NORMAL },
                ).joinToString(" · "),
                efx = c.efx.takeIf { wholeStyle || it != Efx() },
                blend = c.blend.takeIf { wholeStyle || it != Blend.NORMAL },
            )
        }

        fun fromJson(o: JSONObject): TransformPreset {
            fun f(key: String, default: Double) = o.optDouble(key, default).toFloat()
            val k = o.optJSONArray("k") ?: JSONArray()
            val ign = o.optJSONArray("ign")
            return TransformPreset(
                name = o.getString("n"),
                tf = Tf(
                    x = f("x", 0.0), y = f("y", 0.0), scale = f("s", 1.0), rot = f("r", 0.0),
                    cropL = f("cl", 0.0), cropT = f("ct", 0.0), cropR = f("cr", 0.0), cropB = f("cb", 0.0),
                    pivotX = f("px", 0.5), pivotY = f("py", 0.5),
                    skew = f("sk", 0.0), skewAxis = f("sa", 0.0),
                ),
                keys = (0 until k.length()).map { Key.fromJson(k.getJSONArray(it)) },
                blur = MotionBlur(f("bt", 0.0), o.optBoolean("bp", true), o.optBoolean("bs", true), o.optBoolean("br", true)),
                opacity = if (o.has("op")) f("op", 1.0) else null,
                hasTransform = o.optBoolean("ht", true),
                hasOpacity = o.optBoolean("ho", false),
                hasCrop = o.optBoolean("hc", false),
                hasBlur = o.optBoolean("hb", true),
                mirrors = o.optJSONArray("mir")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        a.optJSONArray(i)?.takeIf { it.length() >= 3 }?.let { m ->
                            Mirror(m.optDouble(0).toFloat(), m.optDouble(1).toFloat(), m.optDouble(2).toFloat(), m.optInt(3) == 1)
                        }
                    }
                } ?: emptyList(),
                hasMirror = o.optBoolean("hm", false),
                durationUs = o.optLong("dur", 0L),
                anchorMode = o.optInt("am", ANCHOR_SCALE),
                summary = o.optString("sum", ""),
                ignored = if (ign == null) emptyList() else (0 until ign.length()).map { ign.optString(it) }.filter { it.isNotEmpty() },
                imported = o.optBoolean("imp", false),
                anim = o.optString("anim", "").ifEmpty { null },
                efx = o.optJSONObject("efx")?.let { Efx.fromJson(it) },
                blend = if (o.has("bl")) o.optInt("bl", Blend.NORMAL) else null,
            )
        }
    }
}

/** The values of a local keyframe list at [local], holding the ends. */
private fun sampleKeys(keys: List<Pair<Long, Key>>, local: Long, fallback: Tf): Key {
    if (keys.isEmpty()) return Key(local, fallback.x, fallback.y, fallback.scale, fallback.rot, 1f, skew = fallback.skew, skewAxis = fallback.skewAxis)
    if (local <= keys.first().first) return keys.first().second.copy(srcUs = local)
    if (local >= keys.last().first) return keys.last().second.copy(srcUs = local)
    val i = keys.indexOfLast { it.first <= local }.coerceIn(0, keys.size - 2)
    val (ta, a) = keys[i]
    val (tb, b) = keys[i + 1]
    val p = (local - ta).toFloat() / (tb - ta).coerceAtLeast(1L)
    fun tFor(prop: CurveProp) = (a.effectiveCurve(prop)?.at(p) ?: Ease.apply(a.ease, p)).coerceIn(0f, 1f)
    fun l(x: Float, y: Float, t: Float) = x + (y - x) * t
    val tp = tFor(CurveProp.POSITION)
    return Key(
        local,
        l(a.x, b.x, tp), l(a.y, b.y, tp),
        l(a.scale, b.scale, tFor(CurveProp.SCALE)),
        l(a.rot, b.rot, tFor(CurveProp.ROTATION)),
        l(a.opacity, b.opacity, tFor(CurveProp.OPACITY)).coerceIn(0f, 1f),
        a.ease, a.curve, a.posCurve, a.scaleCurve, a.rotCurve, a.opacityCurve,
        l(a.skew, b.skew, (a.skewCurve ?: a.curve)?.at(p)?.coerceIn(0f, 1f) ?: Ease.apply(a.ease, p)),
        l(a.skewAxis, b.skewAxis, (a.axisCurve ?: a.curve)?.at(p)?.coerceIn(0f, 1f) ?: Ease.apply(a.ease, p)),
        a.skewCurve, a.axisCurve,
    )
}

/**
 * [prop]'s curve over the sub-stretch [from]..[to] of a local keyframe list. When the union of two
 * keyframe sets cuts an original stretch in pieces, each piece keeps the shape of the whole curve
 * over that piece instead of flattening to a straight line.
 */
private fun curveBetween(keys: List<Pair<Long, Key>>, from: Long, to: Long?, prop: CurveProp): KCurve? {
    if (to == null || to <= from || keys.size < 2) return null
    if (from >= keys.last().first || to <= keys.first().first) return null
    val i = keys.indexOfLast { it.first <= from }.coerceIn(0, keys.size - 2)
    val (ta, a) = keys[i]
    val (tb, _) = keys[i + 1]
    if (tb <= ta) return null
    val curve = a.effectiveCurve(prop) ?: when (a.ease) {
        Ease.LINEAR -> return null
        Ease.HOLD -> return KCurve(listOf(0f to 0f, 0.98f to 0f, 1f to 1f))
        else -> KeyCurves.of(a)
    }
    val u0 = ((from - ta).toDouble() / (tb - ta)).coerceIn(0.0, 1.0)
    val u1 = ((to - ta).toDouble() / (tb - ta)).coerceIn(0.0, 1.0)
    if (u1 <= u0) return null
    val bez = curve.bezier
    if (bez != null && bez.size == 4) {
        val sub = subBezier(bez[0].toDouble(), bez[1].toDouble(), bez[2].toDouble(), bez[3].toDouble(), u0, u1)
        if (sub != null) return KeyCurves.fromBezier(sub[0], sub[1], sub[2], sub[3])
    }
    val y0 = curve.at(u0.toFloat())
    val y1 = curve.at(u1.toFloat())
    if (abs(y1 - y0) < 1e-5f) return null
    val pts = (0..4).map { step ->
        val u = step / 4f
        val y = curve.at((u0 + (u1 - u0) * u).toFloat())
        u to ((y - y0) / (y1 - y0)).coerceIn(0f, 1f)
    }
    return KCurve(pts)
}

/** The cubic bezier (0,0)-(x1,y1)-(x2,y2)-(1,1) cut between x=[u0] and x=[u1], renormalised. */
private fun subBezier(x1: Double, y1: Double, x2: Double, y2: Double, u0: Double, u1: Double): FloatArray? {
    fun axis(p1: Double, p2: Double, s: Double): Double {
        val u = 1.0 - s
        return 3.0 * u * u * s * p1 + 3.0 * u * s * s * p2 + s * s * s
    }
    fun solve(u: Double): Double {
        var lo = 0.0
        var hi = 1.0
        repeat(40) {
            val mid = (lo + hi) / 2.0
            if (axis(x1, x2, mid) < u) lo = mid else hi = mid
        }
        return (lo + hi) / 2.0
    }
    fun split(s: Double): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
        val p0 = 0.0 to 0.0
        val p1 = x1 to y1
        val p2 = x2 to y2
        val p3 = 1.0 to 1.0
        fun lerp(a: Pair<Double, Double>, b: Pair<Double, Double>) =
            (a.first + (b.first - a.first) * s) to (a.second + (b.second - a.second) * s)
        val q0 = lerp(p0, p1)
        val q1 = lerp(p1, p2)
        val q2 = lerp(p2, p3)
        val r0 = lerp(q0, q1)
        val r1 = lerp(q1, q2)
        val m = lerp(r0, r1)
        return listOf(p0, q0, r0, m) to listOf(m, r1, q2, p3)
    }
    val s0 = solve(u0)
    val s1 = solve(u1)
    if (s1 <= s0) return null
    val right = split(s0).second
    // Split the right piece again, at the parameter that lands on s1 within it.
    val local = if (s0 >= 1.0) 1.0 else (s1 - s0) / (1.0 - s0)
    fun lerp(a: Pair<Double, Double>, b: Pair<Double, Double>, s: Double) =
        (a.first + (b.first - a.first) * s) to (a.second + (b.second - a.second) * s)
    val q0 = lerp(right[0], right[1], local)
    val q1 = lerp(right[1], right[2], local)
    val q2 = lerp(right[2], right[3], local)
    val r0 = lerp(q0, q1, local)
    val r1 = lerp(q1, q2, local)
    val m = lerp(r0, r1, local)
    val a = right[0]
    val dx = m.first - a.first
    val dy = m.second - a.second
    if (dx < 1e-9 || abs(dy) < 1e-9) return null
    return floatArrayOf(
        ((q0.first - a.first) / dx).toFloat().coerceIn(0f, 1f),
        ((q0.second - a.second) / dy).toFloat().coerceIn(0f, 1f),
        ((r0.first - a.first) / dx).toFloat().coerceIn(0f, 1f),
        ((r0.second - a.second) / dy).toFloat().coerceIn(0f, 1f),
    )
}
