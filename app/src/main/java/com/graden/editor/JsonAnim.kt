package com.graden.editor

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.TreeSet
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Animações definidas em JSON (formato descrito em ANIMACOES_JSON.md).
 *
 * Um JSON importado vira um [TransformPreset] que guarda o próprio texto em [TransformPreset.anim]. Ao aplicar, as
 * keyframes são geradas para a duração do clipe e passam a ser keyframes comuns ([Key]): prévia, exportação, edição de
 * curvas, desfazer e salvar o projeto funcionam sem nada a mais.
 *
 * O motor do app guarda um só conjunto de keyframes por clipe e suas curvas não passam do valor das pontas. Por isso o
 * gerador junta os tempos de todas as propriedades, cria uma keyframe em cada pico de curvas como "back" e "elastic",
 * e divide um trecho ao meio sempre que uma única curva não o reproduz dentro da tolerância.
 */
object JsonAnim {
    const val MAX_BYTES = 1024 * 1024
    private const val MAX_ANIMS = 200
    private const val MAX_KEYS = 500
    private const val MAX_CYCLES = 200
    private const val MAX_POINTS = 2000
    private const val MAX_SECONDS = 36_000.0

    /** Trechos gerados não são divididos abaixo de um quadro a 30 fps. */
    private const val MIN_SEG_US = 33_000L
    private const val NEAR_US = 20_000L
    private const val SAMPLES = 24
    private const val FOLDER = "JSON"

    private enum class P(val key: String, val label: String) {
        X("x", "Position"), Y("y", "Position"), SCALE("scale", "Scale"), ROTATION("rotation", "Rotation"),
        OPACITY("opacity", "Opacity"), SKEW("skew", "Skew"), SKEW_AXIS("skewAxis", "Skew")
    }

    /** Uma curva de aceleração: [f] leva o tempo 0..1 ao progresso (pode passar de 0..1). */
    private class Easing(val f: (Double) -> Double, val bezier: FloatArray? = null, val hold: Boolean = false)

    /** Um valor de uma propriedade em [t] segundos; [ease] é como ele vai até o próximo. */
    private class Pt(val t: Double, val v: Float, val ease: Easing)

    /** O mesmo, já posicionado no clipe (microssegundos na timeline). */
    private class Timed(val t: Long, val v: Float, val ease: Easing)

    private class Section(val duration: Double, val delay: Double, val tracks: Map<P, List<Pt>>) {
        val total: Double get() = delay + duration
    }

    private class Anim(
        val relative: Boolean,
        val replace: Boolean,
        val enter: Section?,
        val exit: Section?,
        val main: Section?,
        val fit: String,
        val loop: String,
        val pivotX: Float?,
        val pivotY: Float?,
        val blur: MotionBlur?,
        val ignored: List<String>,
    )

    private class Units(val time: String, val fps: Double, val xDiv: Double, val yDiv: Double) {
        fun seconds(v: Double): Double = when (time) {
            "ms" -> v / 1000.0
            "frames" -> v / fps
            else -> v
        }
    }

    private class Channel(
        val times: List<Long>,
        val turns: List<Long>,
        val exact: (Long, Long) -> KCurve?,
        val at: (Long) -> Float,
    )

    // ---- importação ------------------------------------------------------------------------------------------------

    /** Um `.prfpset` é XML ou gzip; isto reconhece o que só pode ser JSON. */
    fun looksLikeJson(bytes: ByteArray): Boolean {
        val head = String(bytes, 0, min(bytes.size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        return head.startsWith("{") || head.startsWith("[") || head.startsWith("```")
    }

    fun parse(bytes: ByteArray): PrFpsetImportResult {
        require(bytes.isNotEmpty()) { "empty file" }
        require(bytes.size <= MAX_BYTES) { "JSON file is too large" }
        return parse(String(bytes, Charsets.UTF_8))
    }

    /** Lê uma animação, uma lista delas, ou um pacote {"animations": [...]}. */
    fun parse(text: String): PrFpsetImportResult {
        require(text.length <= MAX_BYTES) { "JSON is too large" }
        val root = JSONTokener(extract(text)).nextValue()
        var pack: String? = null
        val items = ArrayList<JSONObject>()
        when {
            root is JSONArray -> for (i in 0 until root.length()) items += root.optJSONObject(i)
                ?: fail("item ${i + 1} is not an animation")
            root is JSONObject && root.has("animations") -> {
                val list = root.optJSONArray("animations") ?: fail("\"animations\" must be a list")
                pack = cleanName(root.optString("name")).ifEmpty { null }
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: fail("animation ${i + 1} is not an object")
                    // As configurações da raiz valem para as animações que não definem as suas.
                    val child = JSONObject(item.toString())
                    for (key in root.keys().asSequence()) {
                        if (key != "animations" && key != "name" && !child.has(key)) child.put(key, root.get(key))
                    }
                    items += child
                }
            }
            root is JSONObject -> items += root
            else -> fail("not a JSON object")
        }
        require(items.size in 1..MAX_ANIMS) { "expected 1 to $MAX_ANIMS animations" }

        val presets = ArrayList<TransformPreset>()
        val skipped = ArrayList<String>()
        val used = HashSet<String>()
        var firstError: Throwable? = null
        items.forEachIndexed { i, o ->
            try {
                val anim = read(o)
                val base = cleanName(o.optString("name"))
                    .ifEmpty { "Animation %04x".format(o.toString().hashCode() and 0xFFFF) }
                var name = base
                var n = 2
                while (!used.add(name)) name = "$base ${n++}"
                presets += TransformPreset(
                    name = listOfNotNull(FOLDER, pack, name).joinToString(" ▸ "),
                    tf = Tf(),
                    keys = emptyList(),
                    blur = anim.blur ?: MotionBlur(),
                    hasTransform = false,
                    hasBlur = false,
                    summary = summary(anim),
                    ignored = anim.ignored,
                    imported = true,
                    anim = o.toString(),
                )
            } catch (e: Exception) {
                if (firstError == null) firstError = e
                skipped += "Animation ${i + 1}: ${e.message}"
            }
        }
        if (presets.isEmpty()) throw firstError ?: IllegalArgumentException("no animations found")
        return PrFpsetImportResult(presets, skipped, emptyList())
    }

    /** O JSON dentro de um texto colado, mesmo cercado por ``` ou por frases de um chat. */
    private fun extract(text: String): String {
        var s = text.trim().removePrefix("\uFEFF")
        Regex("```[a-zA-Z0-9]*\\s*([\\s\\S]*?)```").find(s)?.let { s = it.groupValues[1] }
        val start = s.indexOfFirst { it == '{' || it == '[' }
        val end = s.indexOfLast { it == '}' || it == ']' }
        require(start >= 0 && end > start) { "no JSON found" }
        return s.substring(start, end + 1)
    }

    private fun cleanName(s: String): String = s.replace("▸", ">").trim()

    private fun summary(a: Anim): String {
        val props = listOfNotNull(a.enter, a.main, a.exit).flatMap { it.tracks.keys }
            .sortedBy { it.ordinal }.map { it.label }.distinct()
        fun s(v: Double) = "%.2fs".format(v)
        val main = a.main
        val timing = when {
            main == null -> listOfNotNull(a.enter?.let { "In ${s(it.duration)}" }, a.exit?.let { "Out ${s(it.duration)}" })
                .joinToString(" + ")
            a.loop != "none" -> "Loop ${s(main.duration)}"
            a.fit == "stretch" -> "Stretch"
            a.fit == "end" -> "End ${s(main.duration)}"
            else -> "Start ${s(main.duration)}"
        }
        return (props + timing).joinToString(" · ")
    }

    // ---- leitura do formato ----------------------------------------------------------------------------------------

    private val ROOT_KEYS = setOf(
        "format", "version", "name", "description", "mode", "timeUnit", "fps", "positionUnit", "canvas", "easing",
        "anchor", "motionBlur", "replace", "in", "out", "duration", "delay", "fit", "loop", "keyframes",
    )
    private val SECTION_KEYS = setOf("duration", "delay", "easing", "keyframes")
    private val KEY_KEYS = setOf("time", "x", "y", "position", "scale", "rotation", "rot", "opacity", "skew", "skewAxis", "easing")

    private fun fail(message: String): Nothing = throw IllegalArgumentException(message)

    private fun word(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    private fun num(o: JSONObject, key: String, where: String = ""): Double? {
        if (!o.has(key) || o.isNull(key)) return null
        val d = o.optDouble(key)
        if (d.isNaN() || d.isInfinite()) fail("$where \"$key\" must be a number".trim())
        return d
    }

    private fun num(a: JSONArray, i: Int): Double {
        val d = a.optDouble(i)
        if (d.isNaN() || d.isInfinite()) fail("expected a number in a list")
        return d
    }

    private fun unknown(o: JSONObject, known: Set<String>, where: String, out: MutableSet<String>) {
        for (key in o.keys().asSequence()) if (key !in known) out += "$where\"$key\""
    }

    private fun read(o: JSONObject): Anim {
        val ignored = LinkedHashSet<String>()
        unknown(o, ROOT_KEYS, "", ignored)

        val mode = word(o.optString("mode", "relative"))
        require(mode == "relative" || mode == "absolute") { "\"mode\" must be relative or absolute" }

        val rawUnit = o.optString("timeUnit", "s").trim()
        val timeUnit = if (rawUnit == "%") "percent" else when (word(rawUnit)) {
            "s", "sec", "seconds", "segundos" -> "s"
            "ms", "milliseconds" -> "ms"
            "percent", "percentage" -> "percent"
            "frames", "frame" -> "frames"
            else -> fail("\"timeUnit\" must be s, ms, frames or percent")
        }
        val fps = num(o, "fps") ?: 30.0
        require(fps > 0) { "\"fps\" must be above zero" }

        var xDiv = 1.0
        var yDiv = 1.0
        when (word(o.optString("positionUnit", "fraction"))) {
            "fraction" -> {}
            "percent" -> { xDiv = 100.0; yDiv = 100.0 }
            "px", "pixels" -> {
                val canvas = o.optJSONObject("canvas") ?: fail("\"canvas\" {width, height} is needed for px")
                xDiv = num(canvas, "width") ?: fail("\"canvas\" needs a width")
                yDiv = num(canvas, "height") ?: fail("\"canvas\" needs a height")
                require(xDiv > 0 && yDiv > 0) { "\"canvas\" size must be above zero" }
            }
            else -> fail("\"positionUnit\" must be fraction, percent or px")
        }
        val units = Units(timeUnit, fps, xDiv, yDiv)

        val fit = word(o.optString("fit", "start"))
        require(fit == "start" || fit == "end" || fit == "stretch") { "\"fit\" must be start, end or stretch" }
        val loop = word(o.optString("loop", "none"))
        require(loop == "none" || loop == "repeat" || loop == "pingpong") { "\"loop\" must be none, repeat or pingpong" }

        val inObj = o.optJSONObject("in")
        val outObj = o.optJSONObject("out")
        val hasMain = o.has("keyframes")
        require(hasMain || inObj != null || outObj != null) { "nothing to animate: add \"keyframes\", \"in\" or \"out\"" }
        require(!hasMain || (inObj == null && outObj == null)) { "use either \"keyframes\" or \"in\"/\"out\", not both" }

        var enter: Section? = null
        var exit: Section? = null
        var main: Section? = null
        if (hasMain) {
            main = section(o, o, units, fit == "stretch", "animation:", ignored, checkUnknown = false)
            if (loop != "none") {
                require(fit != "stretch") { "\"loop\" cannot be used with \"fit\": \"stretch\"" }
                require(fit != "end") { "\"loop\" cannot be used with \"fit\": \"end\"" }
                require(main.duration >= 0.1) { "a looping animation needs at least 0.1 s" }
            }
        } else {
            enter = inObj?.let { section(it, o, units, false, "in:", ignored, checkUnknown = true) }
            exit = outObj?.let { section(it, o, units, false, "out:", ignored, checkUnknown = true) }
        }

        val anchor = o.optJSONObject("anchor")
        val blur = when (val mb = o.opt("motionBlur")) {
            null, JSONObject.NULL -> null
            is Number -> MotionBlur(mb.toFloat().coerceIn(0f, 4f))
            is JSONObject -> MotionBlur(
                (num(mb, "tune") ?: 1.0).toFloat().coerceIn(0f, 4f),
                mb.optBoolean("position", true), mb.optBoolean("scale", true), mb.optBoolean("rotation", true),
            )
            else -> fail("\"motionBlur\" must be a number or an object")
        }

        return Anim(
            relative = mode == "relative",
            replace = o.optBoolean("replace", false),
            enter = enter, exit = exit, main = main,
            fit = fit, loop = loop,
            pivotX = anchor?.let { num(it, "x") }?.toFloat()?.coerceIn(0f, 1f),
            pivotY = anchor?.let { num(it, "y") }?.toFloat()?.coerceIn(0f, 1f),
            blur = blur,
            ignored = ignored.toList(),
        )
    }

    private fun section(
        o: JSONObject, root: JSONObject, u: Units, stretch: Boolean, where: String,
        ignored: MutableSet<String>, checkUnknown: Boolean,
    ): Section {
        if (checkUnknown) unknown(o, SECTION_KEYS, "$where ", ignored)
        val list = o.optJSONArray("keyframes") ?: fail("$where \"keyframes\" must be a list")
        require(list.length() in 1..MAX_KEYS) { "$where 1 to $MAX_KEYS keyframes are allowed" }
        val keys = (0 until list.length()).map { list.optJSONObject(it) ?: fail("$where keyframe ${it + 1} is not an object") }
        val raw = keys.mapIndexed { i, k ->
            val t = num(k, "time", "$where keyframe ${i + 1}") ?: fail("$where keyframe ${i + 1} has no \"time\"")
            require(t >= 0) { "$where keyframe ${i + 1}: \"time\" cannot be negative" }
            t
        }

        val given = num(o, "duration", where)
        val duration: Double
        val times: List<Double>
        if (u.time == "percent") {
            require(raw.all { it <= 100.0 }) { "$where percent times go from 0 to 100" }
            duration = given ?: if (stretch) 1.0 else fail("$where \"duration\" (in seconds) is needed with percent times")
            times = raw.map { it / 100.0 * duration }
        } else {
            times = raw.map { u.seconds(it) }
            duration = given?.let { u.seconds(it) } ?: times.fold(0.0) { a, b -> max(a, b) }
            require(times.all { it <= duration + 1e-6 }) { "$where a keyframe comes after the \"duration\"" }
        }
        require(duration > 0 && duration <= MAX_SECONDS) { "$where \"duration\" must be above zero" }
        val delay = num(o, "delay", where)?.let { if (u.time == "percent") it else u.seconds(it) } ?: 0.0
        require(delay >= 0 && delay <= MAX_SECONDS) { "$where \"delay\" cannot be negative" }

        val tracks = LinkedHashMap<P, MutableList<Pt>>()
        for (i in keys.indices.sortedBy { times[it] }) {
            val k = keys[i]
            unknown(k, KEY_KEYS, "$where keyframe ", ignored)
            val pos = k.optJSONArray("position")
            if (pos != null) require(pos.length() == 2) { "$where \"position\" must be [x, y]" }
            for (p in P.values()) {
                val value: Double? = when (p) {
                    P.X -> (num(k, "x", where) ?: pos?.let { num(it, 0) })?.let { it / u.xDiv }
                    P.Y -> (num(k, "y", where) ?: pos?.let { num(it, 1) })?.let { it / u.yDiv }
                    P.SCALE -> num(k, "scale", where)?.also { require(it >= 0) { "$where \"scale\" cannot be negative" } }
                    P.ROTATION -> num(k, "rotation", where) ?: num(k, "rot", where)
                    P.OPACITY -> num(k, "opacity", where)?.coerceIn(0.0, 1.0)
                    P.SKEW -> num(k, "skew", where)
                    P.SKEW_AXIS -> num(k, "skewAxis", where)
                }
                if (value == null) continue
                val ease = easingFor(k.opt("easing"), p)
                    ?: easingFor(o.opt("easing"), p)
                    ?: easingFor(root.opt("easing"), p)
                    ?: named("easeinoutsine")
                val track = tracks.getOrPut(p) { ArrayList() }
                // Duas keyframes no mesmo instante: vale a última.
                if (track.isNotEmpty() && track.last().t == times[i]) track.removeAt(track.lastIndex)
                track.add(Pt(times[i], value.toFloat(), ease))
            }
        }
        require(tracks.isNotEmpty()) { "$where the keyframes have no values to animate" }
        return Section(duration, delay, tracks)
    }

    // ---- curvas de aceleração --------------------------------------------------------------------------------------

    /** Uma curva para todas as propriedades, ou um objeto com uma curva por propriedade. */
    private fun easingFor(spec: Any?, p: P): Easing? {
        if (spec == null || spec === JSONObject.NULL) return null
        if (spec is JSONObject && !spec.has("type")) {
            val own = spec.opt(p.key)
                ?: (if (p == P.X || p == P.Y) spec.opt("position") else null)
                ?: (if (p == P.SKEW_AXIS) spec.opt("skew") else null)
                ?: spec.opt("default")
            return own?.let { easing(it) }
        }
        return easing(spec)
    }

    private fun easing(spec: Any): Easing = when (spec) {
        is String -> named(spec)
        is JSONArray -> {
            require(spec.length() == 4) { "a bezier easing is [x1, y1, x2, y2]" }
            bezier(num(spec, 0), num(spec, 1), num(spec, 2), num(spec, 3))
        }
        is JSONObject -> when (word(spec.optString("type"))) {
            "cubicbezier", "bezier" -> easing(spec.optJSONArray("points") ?: fail("a bezier easing needs \"points\""))
            "spring" -> spring((num(spec, "bounces") ?: 2.0).coerceIn(0.0, 10.0), (num(spec, "decay") ?: 6.0).coerceIn(1.0, 20.0))
            else -> named(spec.optString("type"))
        }
        else -> fail("unknown easing")
    }

    private fun named(text: String): Easing {
        if (text.trim().lowercase().startsWith("cubic-bezier(") || text.trim().lowercase().startsWith("cubicbezier(")) {
            val v = text.substringAfter('(').substringBefore(')').split(',').map { it.trim().toDoubleOrNull() ?: fail("bad easing \"$text\"") }
            require(v.size == 4) { "bad easing \"$text\"" }
            return bezier(v[0], v[1], v[2], v[3])
        }
        val name = word(text)
        when (name) {
            "linear" -> return Easing({ it }, floatArrayOf(1f / 3f, 1f / 3f, 2f / 3f, 2f / 3f))
            "hold", "step" -> return Easing({ if (it < 1.0) 0.0 else 1.0 }, hold = true)
            "ease" -> return bezier(0.25, 0.1, 0.25, 1.0)
            "easein" -> return bezier(0.42, 0.0, 1.0, 1.0)
            "easeout" -> return bezier(0.0, 0.0, 0.58, 1.0)
            "easeinout" -> return bezier(0.42, 0.0, 0.58, 1.0)
            "spring" -> return spring(2.0, 6.0)
        }
        val direction = listOf("easeinout", "easein", "easeout").firstOrNull { name.startsWith(it) }
            ?: fail("unknown easing \"$text\"")
        val base: (Double) -> Double = when (name.removePrefix(direction)) {
            "sine" -> { t -> 1.0 - cos(t * PI / 2) }
            "quad" -> { t -> t * t }
            "cubic" -> { t -> t * t * t }
            "quart" -> { t -> t.pow(4) }
            "quint" -> { t -> t.pow(5) }
            "expo" -> { t -> if (t <= 0.0) 0.0 else 2.0.pow(10 * t - 10) }
            "circ" -> { t -> 1.0 - sqrt(max(0.0, 1.0 - t * t)) }
            "back" -> { t -> 2.70158 * t * t * t - 1.70158 * t * t }
            "elastic" -> { t ->
                if (t <= 0.0) 0.0 else if (t >= 1.0) 1.0
                else -(2.0.pow(10 * t - 10)) * sin((t * 10 - 10.75) * (2 * PI / 3))
            }
            "bounce" -> { t -> 1.0 - bounceOut(1.0 - t) }
            else -> fail("unknown easing \"$text\"")
        }
        val f: (Double) -> Double = when (direction) {
            "easein" -> base
            "easeout" -> { t -> 1.0 - base(1.0 - t) }
            else -> { t -> if (t < 0.5) base(t * 2) / 2 else 1.0 - base(2.0 - t * 2) / 2 }
        }
        return Easing(f)
    }

    private fun bounceOut(t: Double): Double {
        val n = 7.5625
        val d = 2.75
        return when {
            t < 1 / d -> n * t * t
            t < 2 / d -> { val u = t - 1.5 / d; n * u * u + 0.75 }
            t < 2.5 / d -> { val u = t - 2.25 / d; n * u * u + 0.9375 }
            else -> { val u = t - 2.625 / d; n * u * u + 0.984375 }
        }
    }

    /** Uma mola que passa do alvo [bounces] vezes e assenta; [decay] maior amortece mais cedo. */
    private fun spring(bounces: Double, decay: Double): Easing {
        val w = (bounces + 0.25) * 2 * PI
        return Easing({ t -> if (t <= 0.0) 0.0 else if (t >= 1.0) 1.0 else 1.0 - exp(-decay * t) * cos(w * t) })
    }

    private fun bezier(x1: Double, y1: Double, x2: Double, y2: Double): Easing {
        require(x1 in 0.0..1.0 && x2 in 0.0..1.0) { "bezier x1 and x2 must be within 0..1" }
        fun axis(p1: Double, p2: Double, s: Double): Double {
            val u = 1.0 - s
            return 3 * u * u * s * p1 + 3 * u * s * s * p2 + s * s * s
        }
        val f = { t: Double ->
            if (t <= 0.0) 0.0 else if (t >= 1.0) 1.0 else {
                var lo = 0.0
                var hi = 1.0
                repeat(40) {
                    val mid = (lo + hi) / 2
                    if (axis(x1, x2, mid) < t) lo = mid else hi = mid
                }
                axis(y1, y2, (lo + hi) / 2)
            }
        }
        return Easing(f, floatArrayOf(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat()))
    }

    /** A mesma curva tocada de trás para frente (volta do pingpong). */
    private fun mirrored(e: Easing): Easing {
        if (e.hold) return Easing({ if (it > 0.0) 1.0 else 0.0 })
        val b = e.bezier
        if (b != null) return bezier(1.0 - b[2], 1.0 - b[3], 1.0 - b[0], 1.0 - b[1])
        return Easing({ 1.0 - e.f(1.0 - it) })
    }

    // ---- aplicação no clipe ----------------------------------------------------------------------------------------

    /** O clipe com a animação [json]. Um JSON que não possa ser lido deixa o clipe como está. */
    fun apply(json: String, c: Clip): Clip = runCatching { build(read(JSONObject(json)), c) }.getOrDefault(c)

    /** Os pontos ordenados, um por instante. */
    private fun tidy(points: List<Timed>): List<Timed> = points.associateBy { it.t }.values.sortedBy { it.t }

    /** Onde cada propriedade fica num clipe de [len] µs. Clipes curtos demais comprimem a animação. */
    private fun placed(a: Anim, len: Long): Map<P, List<Timed>> {
        val out = LinkedHashMap<P, List<Timed>>()
        val main = a.main
        if (main != null) {
            val total = main.total * 1e6
            val squeeze = if (a.fit == "stretch") len / total else min(1.0, len / total)
            val shift = if (a.fit == "end") len - total * squeeze else 0.0
            // O delay é espera antes da animação também no "end": ela termina junto com o clipe.
            val offset = main.delay * 1e6
            for ((p, pts) in main.tracks) {
                out[p] = if (a.loop != "none") looped(pts, main, a.loop == "pingpong", len)
                else tidy(pts.map { Timed((shift + (offset + it.t * 1e6) * squeeze).roundToLong(), it.v, it.ease) })
            }
            return out
        }
        val enter = a.enter
        val exit = a.exit
        val total = ((enter?.total ?: 0.0) + (exit?.total ?: 0.0)) * 1e6
        val squeeze = if (total > len) len / total else 1.0
        for (p in P.values()) {
            var first = emptyList<Timed>()
            var second = emptyList<Timed>()
            val inTrack = enter?.tracks?.get(p)
            if (enter != null && inTrack != null) {
                first = inTrack.map { Timed(((enter.delay + it.t) * 1e6 * squeeze).roundToLong(), it.v, it.ease) }
            }
            val outTrack = exit?.tracks?.get(p)
            if (exit != null && outTrack != null) {
                val start = len - exit.total * 1e6 * squeeze
                second = outTrack.map { Timed((start + (exit.delay + it.t) * 1e6 * squeeze).roundToLong(), it.v, it.ease) }
            }
            // Entre o fim da entrada e o começo da saída o caminho é reto (parado, se os valores forem iguais).
            if (first.isNotEmpty() && second.isNotEmpty()) {
                val last = first.last()
                first = first.dropLast(1) + Timed(last.t, last.v, named("linear"))
            }
            if (first.isNotEmpty() || second.isNotEmpty()) out[p] = tidy(first + second)
        }
        return out
    }

    private fun looped(points: List<Pt>, s: Section, pingPong: Boolean, len: Long): List<Timed> {
        val duration = s.duration
        val linear = named("linear")
        val full = ArrayList(points)
        // Todo ciclo tem um ponto no começo e outro no fim.
        if (full.first().t > 1e-6) full.add(0, Pt(0.0, full.first().v, linear))
        if (full.last().t < duration - 1e-6) full.add(Pt(duration, full.last().v, linear))
        val back = if (!pingPong) full else full.indices.reversed().map { i ->
            Pt(duration - full[i].t, full[i].v, if (i > 0) mirrored(full[i - 1].ease) else linear)
        }
        val out = ArrayList<Timed>()
        val start = s.delay * 1e6
        val span = duration * 1e6
        val hold = named("hold")
        var n = 0
        while (start + n * span < len && n < MAX_CYCLES && out.size + full.size <= MAX_POINTS) {
            val cycle = if (pingPong && n % 2 == 1) back else full
            val base = start + n * span
            val pts = cycle.map { Timed((base + it.t * 1e6).roundToLong(), it.v, it.ease) }
            if (out.isNotEmpty()) {
                val end = out.removeAt(out.lastIndex)
                // Um salto na emenda (giro de 0 a 360, por exemplo): o valor final espera um quadro antes e pula.
                if (abs(end.v - pts.first().v) > 1e-4f) {
                    val previous = out.lastOrNull()?.t ?: 0L
                    val t = max(end.t - MIN_SEG_US, previous + 1000L)
                    if (t < end.t) out.add(Timed(t, end.v, hold))
                }
            }
            out.addAll(pts)
            n++
        }
        return tidy(out)
    }

    private fun sample(pts: List<Timed>, t: Long): Float {
        if (t <= pts.first().t) return pts.first().v
        if (t >= pts.last().t) return pts.last().v
        var lo = 0
        var hi = pts.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (pts[mid].t <= t) lo = mid else hi = mid
        }
        val a = pts[lo]
        val b = pts[hi]
        if (a.ease.hold) return a.v
        val u = (t - a.t).toDouble() / (b.t - a.t)
        return (a.v + (b.v - a.v) * a.ease.f(u)).toFloat()
    }

    /** Os picos e vales de cada curva, onde é preciso uma keyframe. */
    private fun turns(pts: List<Timed>): List<Long> {
        val out = ArrayList<Long>()
        val n = 240
        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            if (a.ease.hold || a.v == b.v) continue
            var previous = a.ease.f(0.0)
            var current = a.ease.f(1.0 / n)
            for (j in 1 until n) {
                val next = a.ease.f((j + 1.0) / n)
                if ((current - previous) * (next - current) < 0) out += a.t + ((b.t - a.t) * (j.toDouble() / n)).toLong()
                previous = current
                current = next
            }
        }
        return out
    }

    private fun exactCurve(pts: List<Timed>, from: Long, to: Long): KCurve? {
        for (i in 0 until pts.size - 1) {
            if (pts[i].t != from || pts[i + 1].t != to) continue
            val b = pts[i].ease.bezier ?: return null
            if (b[1] !in 0f..1f || b[3] !in 0f..1f) return null
            return KeyCurves.fromBezier(b[0], b[1], b[2], b[3])
        }
        return null
    }

    private fun valueOf(k: Key, p: P): Float = when (p) {
        P.X -> k.x
        P.Y -> k.y
        P.SCALE -> k.scale
        P.ROTATION -> k.rot
        P.OPACITY -> k.opacity
        P.SKEW -> k.skew
        P.SKEW_AXIS -> k.skewAxis
    }

    private fun staticOf(tf: Tf, p: P): Float = when (p) {
        P.X -> tf.x
        P.Y -> tf.y
        P.SCALE -> tf.scale
        P.ROTATION -> tf.rot
        P.OPACITY -> 1f
        P.SKEW -> tf.skew
        P.SKEW_AXIS -> tf.skewAxis
    }

    /** Em modo relativo o JSON soma à posição e ao giro do clipe, e multiplica a escala. */
    private fun combine(p: P, relative: Boolean, base: Float, v: Float): Float {
        val value = if (!relative) v else when (p) {
            P.SCALE -> base * v
            P.OPACITY -> v
            else -> base + v
        }
        return when (p) {
            P.SCALE -> value.coerceAtLeast(0.001f)
            P.OPACITY -> value.coerceIn(0f, 1f)
            else -> value
        }
    }

    /**
     * A curva de um grupo de propriedades no trecho [a]..[b] (timeline); null quando uma curva só não o reproduz.
     * A amostragem é uniforme no tempo de origem, que é como o app lê as curvas, inclusive com rampa de velocidade.
     */
    private fun curveFor(c: Clip, group: List<Channel>, tol: Float, a: Long, b: Long, force: Boolean): KCurve? {
        val n = group.size
        val v0 = FloatArray(n) { group[it].at(a) }
        val v1 = FloatArray(n) { group[it].at(b) }
        val sa = c.srcAt(a)
        val sb = c.srcAt(b)
        val values = Array(SAMPLES - 1) { i ->
            val src = sa + ((sb - sa) * ((i + 1.0) / SAMPLES)).toLong()
            val t = c.localOfSrc(src).coerceIn(a, b)
            FloatArray(n) { group[it].at(t) }
        }
        var main = 0
        for (i in 1 until n) if (abs(v1[i] - v0[i]) > abs(v1[main] - v0[main])) main = i
        val delta = v1[main] - v0[main]
        val curve: KCurve = if (abs(delta) <= tol) KeyCurves.LINEAR else {
            val s = FloatArray(SAMPLES - 1) { ((values[it][main] - v0[main]) / delta).coerceIn(0f, 1f) }
            when {
                s.indices.all { abs(s[it] - (it + 1f) / SAMPLES) < 0.004f } -> KeyCurves.LINEAR
                s.all { it < 0.001f } -> KCurve(listOf(0f to 0f, 0.999f to 0f, 1f to 1f))
                s.all { it > 0.999f } -> KCurve(listOf(0f to 0f, 0.001f to 1f, 1f to 1f))
                else -> (if (c.ramp.isEmpty()) group[main].exact(a, b) else null)
                    ?: KCurve(listOf(0f to 0f) + (2 until SAMPLES step 2).map { it.toFloat() / SAMPLES to s[it - 1] } + (1f to 1f))
            }
        }
        if (force) return curve
        for (i in values.indices) {
            val k = curve.at((i + 1f) / SAMPLES)
            for (j in 0 until n) if (abs(v0[j] + (v1[j] - v0[j]) * k - values[i][j]) > tol) return null
        }
        return curve
    }

    private fun build(a: Anim, c: Clip): Clip {
        val len = c.durationUs
        if (len <= 1L) return c
        val last = len - 1
        val placed = placed(a, len)
        val keep = !a.replace && c.keys.isNotEmpty()
        val keptTimes = if (keep) c.keys.map { c.localOf(it) } else emptyList()

        val channels = P.values().map { p ->
            val track = placed[p]
            val base = staticOf(c.tf, p)
            when {
                track != null -> Channel(
                    times = track.map { it.t },
                    turns = turns(track),
                    exact = { from, to -> exactCurve(track, from, to) },
                    at = { t -> combine(p, a.relative, base, sample(track, t)) },
                )
                // Propriedade fora do JSON: mantém o que o clipe já animava.
                keep -> Channel(keptTimes, emptyList(), { _, _ -> null }) { t -> valueOf(c.keyAt(c.srcAt(t)), p) }
                else -> Channel(emptyList(), emptyList(), { _, _ -> null }) { base }
            }
        }

        val cuts = TreeSet<Long>()
        for (t in channels.flatMap { it.times }.map { it.coerceIn(0L, last) }.sorted()) {
            val below: Long? = cuts.floor(t)
            if (below == null || t - below >= 1000L) cuts.add(t)
        }
        if (cuts.isEmpty()) cuts.add(0L)
        for (t in channels.flatMap { it.turns }.sorted()) {
            if (t <= 0L || t >= last) continue
            val below: Long? = cuts.floor(t)
            val above: Long? = cuts.ceiling(t)
            if ((below == null || t - below >= NEAR_US) && (above == null || above - t >= NEAR_US)) cuts.add(t)
        }

        fun group(vararg p: P) = p.map { channels[it.ordinal] }
        val groups = listOf(
            group(P.X, P.Y) to 0.0015f,
            group(P.SCALE) to 0.004f,
            group(P.ROTATION) to 0.3f,
            group(P.OPACITY) to 0.008f,
            group(P.SKEW) to 0.3f,
            group(P.SKEW_AXIS) to 0.3f,
        )
        val segments = ArrayList<Pair<Long, List<KCurve?>>>()
        fun fitSegment(from: Long, to: Long) {
            val canSplit = to - from >= 2 * MIN_SEG_US && segments.size < MAX_POINTS
            val curves = ArrayList<KCurve?>()
            for ((members, tol) in groups) {
                val curve = curveFor(c, members, tol, from, to, force = !canSplit)
                if (curve == null) {
                    val mid = (from + to) / 2
                    fitSegment(from, mid)
                    fitSegment(mid, to)
                    return
                }
                curves.add(if (curve === KeyCurves.LINEAR) null else curve)
            }
            segments.add(from to curves)
        }
        for ((from, to) in cuts.toList().zipWithNext()) fitSegment(from, to)

        fun key(t: Long, curves: List<KCurve?>?): Key {
            fun v(p: P) = channels[p.ordinal].at(t)
            return Key(
                srcUs = c.srcAt(t),
                x = v(P.X), y = v(P.Y), scale = v(P.SCALE), rot = v(P.ROTATION), opacity = v(P.OPACITY),
                ease = Ease.LINEAR,
                posCurve = curves?.get(0), scaleCurve = curves?.get(1), rotCurve = curves?.get(2),
                opacityCurve = curves?.get(3),
                skew = v(P.SKEW), skewAxis = v(P.SKEW_AXIS),
                skewCurve = curves?.get(4), axisCurve = curves?.get(5),
            )
        }
        val keys = (segments.map { key(it.first, it.second) } + key(cuts.last(), null))
            .associateBy { it.srcUs }.values.sortedBy { it.srcUs }

        return c.copy(
            tf = c.tf.copy(pivotX = a.pivotX ?: c.tf.pivotX, pivotY = a.pivotY ?: c.tf.pivotY),
            keys = keys,
            opacity = if (!a.relative && P.OPACITY in placed) 1f else c.opacity,
            motionBlur = a.blur ?: c.motionBlur,
        )
    }
}
