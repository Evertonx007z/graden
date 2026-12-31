package com.graden.editor

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** What one `.prfpset` file yielded: presets that can apply, and what had to be left out. */
class PrFpsetImportResult(
    val presets: List<TransformPreset>,
    val skipped: List<String>,
    val warnings: List<String>,
)

/**
 * Reader for Premiere Pro effect presets (`.prfpset`), MVP slice: Motion, Transform, Opacity and
 * Crop, with keyframes, temporal interpolation and Premiere's anchor modes. Anything else in the
 * file is reported as ignored instead of failing the whole import.
 *
 * A `.prfpset` is an XML `<PremiereData>` object graph: a bin tree whose leaves are
 * `FilterPresetItem`s, each holding `FilterPreset`s that name an effect (`FilterMatchName`) and
 * point at a component carrying parameter values and keyframes. Some packs gzip the XML.
 */
object PrFpset {
    const val MAX_BYTES = 64 * 1024 * 1024
    private const val TICKS_PER_US = 254_016.0
    private const val MAX_PRESETS = 2_000
    private const val MAX_EFFECTS = 100
    private const val MAX_KEYS_PER_PARAM = 10_000
    private const val MAX_TOTAL_KEYS = 100_000
    private const val ASPECT = 16.0 / 9.0
    private const val BAKE_STEPS = 4

    /** Sapphire's Shift is in pixels; the frame size is assumed, like parsePoint does for pixel positions. */
    private const val FRAME_W = 1920.0
    private const val FRAME_H = 1080.0

    fun parse(bytes: ByteArray): PrFpsetImportResult {
        require(bytes.isNotEmpty()) { "empty file" }
        require(bytes.size <= MAX_BYTES) { "preset file is too large" }
        val xml = if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) gunzip(bytes) else bytes
        val doc = parseXml(xml)
        require(doc.documentElement.tagName == "PremiereData") { "not a Premiere Pro preset file" }
        return Parser(doc).parse()
    }

    private fun gunzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                require(out.size() <= MAX_BYTES) { "preset file is too large" }
            }
        }
        return out.toByteArray()
    }

    private fun parseXml(bytes: ByteArray): Document {
        val factory = DocumentBuilderFactory.newInstance()
        // Android's factory throws UnsupportedOperationException from setXIncludeAware even
        // for false, so every optional switch is best-effort; the defaults are already safe.
        runCatching { factory.isNamespaceAware = false }
        runCatching { factory.isXIncludeAware = false }
        runCatching { factory.isExpandEntityReferences = false }
        // The file is untrusted input: no DOCTYPE, no external entities, no DTD fetching.
        for ((feature, value) in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
        )) runCatching { factory.setFeature(feature, value) }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }

    // ------------------------------------------------------------------ model

    private data class RawParam(
        val id: Int,
        val name: String,
        val index: Int,
        val current: String?,
        val start: String?,
        val keyframes: String?,
    ) {
        fun staticText(): String? =
            start?.split(',')?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                ?: current?.trim()?.takeIf { it.isNotEmpty() }
    }

    private data class TrackKey<T>(
        val timeUs: Long,
        val value: T,
        val interp: Int,
        val inInfluence: Double,
        val outInfluence: Double,
    )

    private class Track<T>(val staticValue: T, val keys: List<TrackKey<T>>) {
        val animated: Boolean get() = keys.isNotEmpty()

        fun at(timeUs: Long, lerp: (T, T, Double) -> T): T {
            if (keys.isEmpty()) return staticValue
            if (timeUs <= keys.first().timeUs) return keys.first().value
            if (timeUs >= keys.last().timeUs) return keys.last().value
            val i = keys.indexOfLast { it.timeUs <= timeUs }.coerceIn(0, keys.size - 2)
            val a = keys[i]
            val b = keys[i + 1]
            val u = (timeUs - a.timeUs).toDouble() / (b.timeUs - a.timeUs).coerceAtLeast(1L)
            return lerp(a.value, b.value, progress(a, b, u))
        }

        /** This track's timing curve over [from]..[to], or null when it travels straight. */
        fun curveBetween(from: Long, to: Long?): KCurve? {
            if (to == null || to <= from || keys.size < 2) return null
            if (from >= keys.last().timeUs || to <= keys.first().timeUs) return null
            val i = keys.indexOfLast { it.timeUs <= from }.coerceIn(0, keys.size - 2)
            val a = keys[i]
            val b = keys[i + 1]
            if (b.timeUs <= a.timeUs) return null
            if (a.interp == INTERP_HOLD) return KCurve(listOf(0f to 0f, 0.98f to 0f, 1f to 1f))
            val handles = handles(a, b) ?: return null
            val u0 = ((from - a.timeUs).toDouble() / (b.timeUs - a.timeUs)).coerceIn(0.0, 1.0)
            val u1 = ((to - a.timeUs).toDouble() / (b.timeUs - a.timeUs)).coerceIn(0.0, 1.0)
            if (u1 <= u0) return null
            if (u0 == 0.0 && u1 == 1.0) {
                return KeyCurves.fromBezier(handles[0].toFloat(), handles[1].toFloat(), handles[2].toFloat(), handles[3].toFloat())
            }
            val y0 = progress(a, b, u0)
            val y1 = progress(a, b, u1)
            if (abs(y1 - y0) < 1e-5) return null
            val pts = (0..4).map { step ->
                val u = step / 4.0
                val y = progress(a, b, u0 + (u1 - u0) * u)
                u.toFloat() to ((y - y0) / (y1 - y0)).toFloat().coerceIn(0f, 1f)
            }
            return KCurve(pts)
        }

        private fun handles(a: TrackKey<T>, b: TrackKey<T>): DoubleArray? {
            val outEase = a.interp == INTERP_CONTINUOUS || a.interp == INTERP_BEZIER || a.interp == INTERP_AUTO
            val inEase = b.interp == INTERP_CONTINUOUS || b.interp == INTERP_BEZIER || b.interp == INTERP_AUTO ||
                a.interp == INTERP_CONTINUOUS || a.interp == INTERP_BEZIER
            if (!outEase && !inEase) return null
            return doubleArrayOf(
                if (outEase) a.outInfluence.coerceIn(0.01, 1.0) else 1.0 / 3.0,
                if (outEase) 0.0 else 1.0 / 3.0,
                if (inEase) 1.0 - b.inInfluence.coerceIn(0.01, 1.0) else 2.0 / 3.0,
                if (inEase) 1.0 else 2.0 / 3.0,
            )
        }

        private fun progress(a: TrackKey<T>, b: TrackKey<T>, u: Double): Double {
            if (a.interp == INTERP_HOLD) return 0.0
            val h = handles(a, b) ?: return u
            fun axis(p1: Double, p2: Double, s: Double): Double {
                val v = 1.0 - s
                return 3.0 * v * v * s * p1 + 3.0 * v * s * s * p2 + s * s * s
            }
            var lo = 0.0
            var hi = 1.0
            repeat(40) {
                val mid = (lo + hi) / 2.0
                if (axis(h[0], h[2], mid) < u) lo = mid else hi = mid
            }
            return axis(h[1], h[3], (lo + hi) / 2.0).coerceIn(0.0, 1.0)
        }
    }

    private enum class Kind { MOTION, TRANSFORM, OPACITY, CROP, OFFSET, MIRROR, SAPPHIRE_SHIFT }

    private class TransformData(
        val position: Track<Pair<Double, Double>>,
        val scale: Track<Double>,
        val rotation: Track<Double>,
        val anchor: Track<Pair<Double, Double>>,
        val skew: Track<Double>,
        val skewAxis: Track<Double>,
        val opacity: Track<Double>?,
        val shutterTune: Double?,
    )

    private class CropData(val l: Double, val t: Double, val r: Double, val b: Double)

    // ------------------------------------------------------------------ parser

    private class Parser(private val doc: Document) {
        private val objects = HashMap<String, Element>()
        private var totalKeys = 0

        init {
            for (el in allElements(doc.documentElement)) {
                val id = el.getAttribute("ObjectID")
                if (id.isNotEmpty()) objects[id] = el
            }
        }

        fun parse(): PrFpsetImportResult {
            require(objects.isNotEmpty()) { "the Premiere preset file has no objects" }
            val entries = collectEntries()
            require(entries.isNotEmpty()) { "no presets found in the Premiere preset file" }
            val presets = ArrayList<TransformPreset>()
            val skipped = ArrayList<String>()
            val warnings = ArrayList<String>()
            val seenItems = HashSet<String>()
            val usedNames = HashSet<String>()
            for ((name, itemRef) in entries) {
                if (presets.size + skipped.size >= MAX_PRESETS) break
                if (!seenItems.add(itemRef)) continue
                val item = objects[itemRef] ?: continue
                if (item.tagName != "FilterPresetItem") continue
                val (preset, skipReason) = parseItem(name, item)
                if (preset == null) {
                    skipped += "$name: $skipReason"
                    continue
                }
                var unique = preset.name
                if (!usedNames.add(unique)) {
                    var n = 2
                    while (!usedNames.add("$unique ($n)")) n++
                    unique = "$unique ($n)"
                }
                val named = if (unique == preset.name) preset else preset.copy(name = unique)
                presets += named
                if (named.ignored.isNotEmpty()) {
                    warnings += "${named.name}: ignored ${named.ignored.take(6).joinToString(", ")}" +
                        if (named.ignored.size > 6) " and ${named.ignored.size - 6} more" else ""
                }
            }
            require(presets.isNotEmpty() || skipped.isNotEmpty()) { "no presets found in the Premiere preset file" }
            return PrFpsetImportResult(presets, skipped, warnings)
        }

        // -------------------------------------------------------------- bin tree

        private fun collectEntries(): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            val tree = allElements(doc.documentElement).firstOrNull { it.tagName == "Tree" && it.getAttribute("ObjectID").isNotEmpty() }
            val rootRef = tree?.child("RootBin")?.getAttribute("ObjectRef")
            val root = rootRef?.let { objects[it] }
            if (root != null) walkTree(root, ArrayList(), HashSet(), 0, out)
            if (out.isNotEmpty()) return out

            // Older or hand-written files may have no usable Tree: recover the names from the
            // TreeItems that point at the FilterPresetItems.
            val byItem = HashMap<String, String>()
            for (item in allElements(doc.documentElement)) {
                if (item.tagName != "TreeItem") continue
                val data = dataRef(item) ?: continue
                val name = treeItemName(item) ?: continue
                byItem.putIfAbsent(data, name)
            }
            for ((id, node) in objects) {
                if (node.tagName != "FilterPresetItem") continue
                out += sanitize(byItem[id] ?: "Preset $id") to id
            }
            return out.sortedWith(compareBy({ it.first }, { it.second }))
        }

        private fun walkTree(
            node: Element,
            path: MutableList<String>,
            seen: MutableSet<String>,
            depth: Int,
            out: MutableList<Pair<String, String>>,
        ) {
            if (depth > 64) return
            when (node.tagName) {
                "BinTreeItem" -> {
                    val id = node.getAttribute("ObjectID")
                    if (id.isEmpty() || !seen.add(id)) return
                    val name = treeItemName(node).orEmpty()
                    val scaffold = name.equals("Root", true) ||
                        (path.isEmpty() && (compact(name) in PRESETS_BINS ||
                            allElements(node).any { it.tagName == "HandlerEffects.EffectItemTree.PresetsBin" }))
                    val push = name.isNotEmpty() && !scaffold
                    if (push) path += sanitize(name)
                    val items = node.child("Items")
                    if (items != null) for (item in items.children("Item")) {
                        val child = objects[item.getAttribute("ObjectRef")] ?: continue
                        walkTree(child, path, seen, depth + 1, out)
                    }
                    if (push) path.removeAt(path.lastIndex)
                }
                "TreeItem" -> {
                    val id = node.getAttribute("ObjectID")
                    if (id.isEmpty() || !seen.add(id)) return
                    val itemRef = dataRef(node) ?: return
                    val item = objects[itemRef] ?: return
                    if (item.tagName != "FilterPresetItem") return
                    val leaf = sanitize(treeItemName(node) ?: "Preset")
                    out += (if (path.isEmpty()) leaf else (path + leaf).joinToString(" ▸ ")) to itemRef
                }
            }
        }

        private fun treeItemName(node: Element): String? =
            node.child("TreeItemBase")?.childText("Name") ?: node.childText("Name")

        private fun dataRef(node: Element): String? =
            (node.child("TreeItemBase")?.child("Data") ?: node.child("Data"))
                ?.getAttribute("ObjectRef")?.takeIf { it.isNotEmpty() }

        // -------------------------------------------------------------- one preset

        private fun parseItem(name: String, item: Element): Pair<TransformPreset?, String> {
            val list = item.child("FilterPresets")
            val nodes = if (list != null) list.children("FilterPreset") else item.children("FilterPreset")
            if (nodes.isEmpty()) return null to "no effects in this preset"

            var mode = TransformPreset.ANCHOR_SCALE
            var anchorIn = 0L
            var anchorOut: Long? = null
            var anchorsSeen = false
            var first = true

            val motions = ArrayList<TransformData>()
            val transforms = ArrayList<TransformData>()
            val opacityTracks = ArrayList<Track<Double>>()
            val crops = ArrayList<CropData>()
            val mirrors = ArrayList<Mirror>()
            val labels = ArrayList<String>()
            val ignored = LinkedHashSet<String>()
            var shutterTune: Double? = null
            var supported = 0
            // Transforms already seen in the chain, for converting a Mirror's line into image
            // space: a static scale/move before the Mirror means the fold belongs on the
            // picture's own edges, not on the output frame.
            val tfSoFar = ArrayList<TransformData>()
            var tfAnimatedSoFar = false

            for (elem in nodes.take(MAX_EFFECTS)) {
                val fp = objects[elem.getAttribute("ObjectRef")]
                    ?: elem.takeIf { it.getAttribute("ObjectID").isNotEmpty() }
                    ?: continue
                val matchName = fp.childText("FilterMatchName").orEmpty().trim()
                val component = fp.child("Component")?.getAttribute("ObjectRef")?.let { objects[it] }
                val display = component?.let { displayName(it) }.orEmpty()

                if (first) {
                    mode = when (fp.childText("Type")?.trim()?.toLongOrNull()) {
                        1L -> TransformPreset.ANCHOR_IN
                        2L -> TransformPreset.ANCHOR_OUT
                        else -> TransformPreset.ANCHOR_SCALE
                    }
                    first = false
                }
                val inPoint = fp.childText("AnchorInPoint")?.trim()?.toLongOrNull()
                val outPoint = fp.childText("AnchorOutPoint")?.trim()?.toLongOrNull()
                if (!anchorsSeen && (inPoint != null || outPoint != null)) {
                    anchorIn = inPoint ?: 0L
                    anchorOut = outPoint
                    anchorsSeen = true
                }

                if (matchName.isEmpty() && display.isEmpty()) continue
                val kind = resolveKind(matchName, display)
                if (kind == null || component == null) {
                    ignored += unsupportedName(matchName, display)
                    continue
                }
                if (isBypassed(component)) continue
                val raws = rawParams(component)
                val label = when (kind) {
                    Kind.MOTION -> "Motion"
                    Kind.TRANSFORM -> "Transform"
                    Kind.OPACITY -> "Opacity"
                    Kind.CROP -> "Crop"
                    Kind.OFFSET -> "Offset"
                    Kind.MIRROR -> "Mirror"
                    Kind.SAPPHIRE_SHIFT -> "S_BlurMoCurves"
                }
                when (kind) {
                    Kind.MOTION, Kind.TRANSFORM -> {
                        val (data, notes) = transformData(kind, raws, anchorIn)
                        ignored += notes
                        if (kind == Kind.MOTION) motions += data else transforms += data
                        // Motion is not part of the chain: Premiere applies it after the standard
                        // effects, so it neither converts a Mirror's line nor blocks converting.
                        if (kind == Kind.TRANSFORM) {
                            if (data.isStaticScaleMove()) tfSoFar += data else tfAnimatedSoFar = true
                        }
                        data.opacity?.let { opacityTracks += it }
                        data.shutterTune?.let { shutterTune = it }
                    }
                    Kind.OPACITY -> {
                        val (track, notes) = opacityData(raws, anchorIn)
                        ignored += notes
                        opacityTracks += track
                    }
                    Kind.CROP -> {
                        val (crop, notes) = cropData(raws, anchorIn)
                        ignored += notes
                        crops += crop
                    }
                    Kind.OFFSET -> {
                        val (data, notes) = offsetData(raws, anchorIn)
                        ignored += notes
                        transforms += data
                        if (data.isStaticScaleMove()) tfSoFar += data else tfAnimatedSoFar = true
                    }
                    Kind.SAPPHIRE_SHIFT -> {
                        val (data, notes) = sapphireShiftData(raws, anchorIn)
                        ignored += notes
                        transforms += data
                        if (data.isStaticScaleMove()) tfSoFar += data else tfAnimatedSoFar = true
                        data.shutterTune?.let { shutterTune = it }
                    }
                    Kind.MIRROR -> {
                        val (mirror, notes) = mirrorData(raws, anchorIn)
                        ignored += notes
                        mirrors += if (tfAnimatedSoFar) mirror else mirrorToImageSpace(mirror, tfSoFar)
                    }
                }
                labels += label
                supported++
            }

            if (supported == 0) {
                return null to if (ignored.isEmpty()) "the preset has no effect data"
                else "none of its effects are supported yet (${ignored.joinToString(", ")})"
            }

            // Premiere's fixed Motion applies after standard effects, so Transform composes first.
            val orderedTransforms = transforms + motions
            val times = sortedSetOf<Long>()
            for (td in orderedTransforms) {
                td.position.keys.forEach { times += it.timeUs }
                td.scale.keys.forEach { times += it.timeUs }
                td.rotation.keys.forEach { times += it.timeUs }
                td.skew.keys.forEach { times += it.timeUs }
                td.skewAxis.keys.forEach { times += it.timeUs }
            }
            for (track in opacityTracks) track.keys.forEach { times += it.timeUs }
            val anchorEndUs = orderedTransforms.maxOfOrNull { it.anchor.keys.lastOrNull()?.timeUs ?: 0L } ?: 0L

            val anchorDurationUs = anchorOut?.let { ticksToUs(it - anchorIn) } ?: 0L
            val durationUs = maxOf(anchorDurationUs, times.maxOrNull() ?: 0L, anchorEndUs)

            // An animated Anchor Point moves the picture as much as Position does (Finzar's shakes
            // are made of it). Graden's pivot is fixed, so the movement is baked into x/y.
            val anchorAnimated = orderedTransforms.any { td ->
                td.anchor.keys.map { it.value }.distinct().size > 1
            }
            fun staticAnchor(td: TransformData) = td.anchor.keys.firstOrNull()?.value ?: td.anchor.staticValue
            // A single fixed anchor stays as the clip's pivot; anything else uses the centre.
            val pivot = orderedTransforms.singleOrNull()?.takeIf { !anchorAnimated }
                ?.let { staticAnchor(it) }
                ?.let { it.first.coerceIn(0.0, 1.0) to it.second.coerceIn(0.0, 1.0) }
                ?: (0.5 to 0.5)

            fun sample(timeUs: Long): Key {
                // Where the picture's centre lands after every transform.
                var pos = 0.5 to 0.5
                var scale = 1.0
                var rot = 0.0
                var skew = 0.0
                var axis = 0.0
                for (td in orderedTransforms) {
                    val p = td.position.at(timeUs, ::lerpPoint)
                    val s = td.scale.at(timeUs, ::lerpDouble)
                    val r = td.rotation.at(timeUs, ::lerpDouble)
                    val anchor = td.anchor.at(timeUs, ::lerpPoint)
                    val k = td.skew.at(timeUs, ::lerpDouble)
                    val ax = td.skewAxis.at(timeUs, ::lerpDouble)
                    val (dx, dy) = shear(
                        (pos.first - anchor.first) * ASPECT * s,
                        (pos.second - anchor.second) * s,
                        k, ax,
                    )
                    if (k != 0.0) {
                        skew += k
                        axis = ax
                    } else if (skew == 0.0) {
                        axis = ax
                    }
                    val rad = Math.toRadians(r)
                    val rx = dx * cos(rad) - dy * sin(rad)
                    val ry = dx * sin(rad) + dy * cos(rad)
                    pos = (p.first + rx / ASPECT) to (p.second + ry)
                    scale *= s
                    rot += r
                }
                // x/y place the pivot, not the centre: move from one to the other.
                val (px, py) = shear(
                    (pivot.first - 0.5) * ASPECT * scale,
                    (pivot.second - 0.5) * scale,
                    skew, axis,
                )
                val turn = Math.toRadians(rot)
                val x = pos.first + (px * cos(turn) - py * sin(turn)) / ASPECT
                val y = pos.second + px * sin(turn) + py * cos(turn)
                var opacity = 1.0
                for (track in opacityTracks) opacity *= track.at(timeUs, ::lerpDouble)
                return Key(
                    srcUs = timeUs,
                    x = (x - 0.5).toFloat(),
                    y = (y - 0.5).toFloat(),
                    scale = scale.toFloat().coerceIn(0.01f, 20f),
                    rot = rot.toFloat(),
                    opacity = opacity.toFloat().coerceIn(0f, 1f),
                    ease = Ease.LINEAR,
                    skew = skew.toFloat(),
                    skewAxis = axis.toFloat(),
                )
            }

            if (anchorAnimated) {
                for (td in orderedTransforms) td.anchor.keys.forEach { times += it.timeUs }
            }
            // The anchor's movement has no curve of its own in graden: sample in between the
            // keyframes and join the samples with straight lines.
            if (anchorAnimated) {
                val base = times.toList()
                for (i in 0 until base.size - 1) {
                    for (step in 1 until BAKE_STEPS) {
                        times += base[i] + (base[i + 1] - base[i]) * step / BAKE_STEPS
                    }
                }
            }

            val atZero = sample(0L)
            val crop = combineCrops(crops)
            val single = orderedTransforms.singleOrNull()?.takeIf { !anchorAnimated }
            val keys = if (times.isEmpty()) emptyList() else {
                val sorted = times.toList()
                sorted.mapIndexed { i, time ->
                    val next = sorted.getOrNull(i + 1)
                    val base = sample(time)
                    base.copy(
                        posCurve = single?.position?.curveBetween(time, next),
                        scaleCurve = single?.scale?.curveBetween(time, next),
                        rotCurve = single?.rotation?.curveBetween(time, next),
                        skewCurve = single?.skew?.curveBetween(time, next),
                        axisCurve = single?.skewAxis?.curveBetween(time, next),
                        opacityCurve = if (opacityTracks.size == 1 && !anchorAnimated) {
                            opacityTracks[0].curveBetween(time, next)
                        } else null,
                    )
                }
            }

            val preset = TransformPreset(
                name = name,
                tf = Tf(
                    x = atZero.x, y = atZero.y, scale = atZero.scale, rot = atZero.rot,
                    skew = atZero.skew, skewAxis = atZero.skewAxis,
                    cropL = crop.l.toFloat(), cropT = crop.t.toFloat(), cropR = crop.r.toFloat(), cropB = crop.b.toFloat(),
                    pivotX = pivot.first.toFloat(),
                    pivotY = pivot.second.toFloat(),
                ),
                keys = keys,
                blur = MotionBlur(tune = (shutterTune ?: 0.0).toFloat().coerceIn(0f, 4f)),
                opacity = if (opacityTracks.isNotEmpty()) atZero.opacity else null,
                hasTransform = orderedTransforms.isNotEmpty(),
                hasOpacity = opacityTracks.isNotEmpty(),
                hasCrop = crops.isNotEmpty(),
                hasBlur = shutterTune != null,
                mirrors = mirrors,
                hasMirror = mirrors.isNotEmpty(),
                durationUs = durationUs,
                anchorMode = mode,
                summary = labels.distinct().joinToString(" · ") { l ->
                    if (l == "Mirror" && mirrors.size > 1) "Mirror ×${mirrors.size}" else l
                },
                ignored = ignored.toList(),
                imported = true,
            )
            return preset to ""
        }

        /** A transform that only scales and moves, the same at every time: safe to fold a Mirror through. */
        private fun TransformData.isStaticScaleMove() =
            position.keys.isEmpty() && scale.keys.isEmpty() && rotation.keys.isEmpty() &&
                skew.keys.isEmpty() && skewAxis.keys.isEmpty() && anchor.keys.isEmpty() &&
                rotation.at(0L, ::lerpDouble) == 0.0 && skew.at(0L, ::lerpDouble) == 0.0

        /**
         * The Mirror's line in the picture's own coordinates, undoing the static transforms
         * before it in the chain. The shaders then fold after undoing the combined transform,
         * which is where Premiere's chain puts the fold.
         */
        private fun mirrorToImageSpace(m: Mirror, before: List<TransformData>): Mirror {
            var cx = m.cx.toDouble(); var cy = m.cy.toDouble()
            for (td in before.asReversed()) {
                val s = td.scale.at(0L, ::lerpDouble)
                if (s == 0.0) return m
                val a = td.anchor.at(0L, ::lerpPoint)
                val p = td.position.at(0L, ::lerpPoint)
                cx = a.first + (cx - p.first) / s
                cy = a.second + (cy - p.second) / s
            }
            return m.copy(cx = cx.toFloat(), cy = cy.toFloat(), imageSpace = true)
        }

        /** Skews a vector along the axis, the same way the adjustment shaders undo it. */
        private fun shear(x: Double, y: Double, skew: Double, axis: Double): Pair<Double, Double> {
            if (skew == 0.0) return x to y
            val a = Math.toRadians(axis)
            val u = x * cos(a) + y * sin(a)
            val v = -x * sin(a) + y * cos(a)
            val su = u + skewFactor(skew.toFloat()) * v
            return (su * cos(a) - v * sin(a)) to (su * sin(a) + v * cos(a))
        }

        private fun combineCrops(crops: List<CropData>): CropData {
            var out = CropData(0.0, 0.0, 0.0, 0.0)
            for (c in crops) {
                val w = (1.0 - out.l - out.r).coerceAtLeast(0.0)
                val h = (1.0 - out.t - out.b).coerceAtLeast(0.0)
                out = CropData(
                    l = out.l + w * c.l,
                    t = out.t + h * c.t,
                    r = out.r + w * c.r,
                    b = out.b + h * c.b,
                )
            }
            fun clampPair(a: Double, b: Double): Pair<Double, Double> {
                val x = a.coerceIn(0.0, 0.95)
                val y = b.coerceIn(0.0, 0.95)
                val sum = x + y
                return if (sum <= 0.98) x to y else (x * 0.98 / sum) to (y * 0.98 / sum)
            }
            val (l, r) = clampPair(out.l, out.r)
            val (t, b) = clampPair(out.t, out.b)
            return CropData(l, t, r, b)
        }

        // -------------------------------------------------------------- effects

        private data class Spec(val key: String, val ids: Set<Int>, val names: Set<String>, val index: Int)

        private class Finder(private val raws: List<RawParam>) {
            private val used = HashSet<Int>()
            fun find(spec: Spec): RawParam? {
                val byId = raws.indices.firstOrNull { it !in used && raws[it].id in spec.ids }
                val byName = byId ?: raws.indices.firstOrNull { it !in used && compact(raws[it].name) in spec.names }
                val byIndex = byName ?: raws.indices.firstOrNull {
                    it !in used && raws[it].index == spec.index && raws[it].name.isBlank()
                }
                if (byIndex != null) used += byIndex
                return byIndex?.let { raws[it] }
            }
            fun unused(): List<RawParam> = raws.indices.filter { it !in used }.map { raws[it] }
        }

        private fun transformData(kind: Kind, raws: List<RawParam>, anchorIn: Long): Pair<TransformData, List<String>> {
            val notes = LinkedHashSet<String>()
            val finder = Finder(raws)
            val isTransform = kind == Kind.TRANSFORM
            val label = if (isTransform) "Transform" else "Motion"

            val anchorRaw = finder.find(Spec("anchor", if (isTransform) setOf(1) else emptySet(),
                setOf("anchorpoint", "pontodeancoragem", "ancora", "anchor"), if (isTransform) 0 else 5))
            val positionRaw = finder.find(Spec("position", if (isTransform) setOf(2) else emptySet(),
                setOf("position", "posicao"), if (isTransform) 1 else 0))
            val scaleHeightRaw = finder.find(Spec("scaleHeight", if (isTransform) setOf(3) else emptySet(),
                setOf("scaleheight", "alturadaescala", "escalaaltura", "scale", "escala"), if (isTransform) 2 else 1))
            val scaleWidthRaw = finder.find(Spec("scaleWidth", if (isTransform) setOf(4) else emptySet(),
                setOf("scalewidth", "larguradaescala", "escalalargura"), if (isTransform) 3 else 2))
            val uniformRaw = finder.find(Spec("uniform", if (isTransform) setOf(11) else emptySet(),
                setOf("uniformscale", "escalauniforme"), if (isTransform) 10 else 3))
            val rotationRaw = finder.find(Spec("rotation", if (isTransform) setOf(7) else emptySet(),
                setOf("rotation", "rotacao"), if (isTransform) 6 else 4))

            var opacity: Track<Double>? = null
            var skew = Track(0.0, emptyList<TrackKey<Double>>())
            var skewAxis = Track(0.0, emptyList<TrackKey<Double>>())
            var shutterTune: Double? = null
            if (isTransform) {
                val skewRaw = finder.find(Spec("skew", setOf(5), setOf("skew", "inclinacao"), 4))
                val axisRaw = finder.find(Spec("skewAxis", setOf(6), setOf("skewaxis", "eixodeinclinacao"), 5))
                skew = floatTrack(skewRaw, 0.0, anchorIn) { it }
                skewAxis = floatTrack(axisRaw, 0.0, anchorIn) { it }
                val opacityRaw = finder.find(Spec("opacity", setOf(8), setOf("opacity", "opacidade"), 7))
                if (opacityRaw != null) opacity = floatTrack(opacityRaw, 100.0, anchorIn) { it / 100.0 }
                val shutterFlagRaw = finder.find(Spec("shutterFlag", setOf(9),
                    setOf("usecompositionsshutterangle", "usarangulodoobturadordacomposicao", "shutteroverride"), 8))
                val shutterAngleRaw = finder.find(Spec("shutterAngle", setOf(10),
                    setOf("shutterangle", "angulodoobturador"), 9))
                // Sampling (nearest/bilinear) has no graden equivalent and changes nothing here.
                finder.find(Spec("sampling", setOf(12), setOf("sampling", "amostragem"), 11))
                if (shutterFlagRaw != null) {
                    val value = parseBool(shutterFlagRaw.staticText())
                    // Premiere stores "Use Composition's Shutter Angle": true means no override.
                    val override = if (compact(shutterFlagRaw.name) == "shutteroverride") value else !value
                    if (override) {
                        val angleTrack = floatTrack(shutterAngleRaw, 180.0, anchorIn) { it }
                        if (angleTrack.animated) notes += "Transform: Shutter Angle animado"
                        // Graden's shutter is one tune for the clip: an animated angle
                        // (359° through the move, 0° at the end in transition packs)
                        // becomes its widest opening.
                        val angle = if (angleTrack.animated) {
                            angleTrack.keys.maxOfOrNull { it.value } ?: angleTrack.staticValue
                        } else angleTrack.staticValue
                        shutterTune = angle / 360.0
                    }
                }
            } else {
                val antiRaw = finder.find(Spec("antiFlicker", emptySet(),
                    setOf("antiflickerfilter", "filtroanticintilacao", "antiflicker"), 6))
                if (antiRaw != null && (antiRaw.keyframes != null || abs(parseDouble(antiRaw.staticText()) ?: 0.0) > 0.001)) {
                    notes += "Motion: Anti-flicker Filter"
                }
            }
            for (raw in finder.unused()) if (raw.name.isNotBlank()) notes += "$label: ${raw.name.trim()}"

            val uniform = uniformRaw?.let { parseBool(it.staticText()) } ?: true
            val scale = scaleTrack(scaleHeightRaw, scaleWidthRaw, uniform, anchorIn, label, notes)
            val anchorTrack = pointTrack(anchorRaw, 0.5 to 0.5, anchorIn)
            return TransformData(
                position = pointTrack(positionRaw, 0.5 to 0.5, anchorIn),
                scale = scale,
                rotation = floatTrack(rotationRaw, 0.0, anchorIn) { it },
                anchor = anchorTrack,
                skew = skew,
                skewAxis = skewAxis,
                opacity = opacity,
                shutterTune = shutterTune,
            ) to notes.toList()
        }

        private fun scaleTrack(
            mainRaw: RawParam?,
            widthRaw: RawParam?,
            uniform: Boolean,
            anchorIn: Long,
            label: String,
            notes: MutableSet<String>,
        ): Track<Double> {
            val main = mainRaw?.let { floatTrack(it, 100.0, anchorIn) { v -> v / 100.0 } }
            val width = widthRaw?.let { floatTrack(it, 100.0, anchorIn) { v -> v / 100.0 } }
            if (uniform || width == null) return main ?: width ?: Track(1.0, emptyList())
            if (main == null) return width
            val same = abs(main.staticValue - width.staticValue) < 0.0001 &&
                main.keys.map { it.timeUs to it.value } == width.keys.map { it.timeUs to it.value }
            if (same) return main
            notes += "$label: Scale Width/Height separado"
            val times = (main.keys.map { it.timeUs } + width.keys.map { it.timeUs }).distinct().sorted()
            fun mean(time: Long) = sqrt(
                main.at(time, ::lerpDouble).coerceAtLeast(0.0) * width.at(time, ::lerpDouble).coerceAtLeast(0.0)
            )
            return Track(
                staticValue = mean(0L),
                keys = times.map { TrackKey(it, mean(it), INTERP_LINEAR, 1.0 / 3.0, 1.0 / 3.0) },
            )
        }

        private fun opacityData(raws: List<RawParam>, anchorIn: Long): Pair<Track<Double>, List<String>> {
            val notes = LinkedHashSet<String>()
            val finder = Finder(raws)
            val opacityRaw = finder.find(Spec("opacity", setOf(1), setOf("opacity", "opacidade"), 0))
            val blendRaw = finder.find(Spec("blend", setOf(2), setOf("blendmode", "mododemesclagem", "blend"), 1))
            if (blendRaw != null) {
                val value = parseDouble(blendRaw.staticText())
                if (blendRaw.keyframes != null || (value != null && value != 18.0 && value != 0.0)) {
                    notes += "Opacity: Blend Mode"
                }
            }
            finder.find(Spec("ignore", setOf(3), emptySet(), 2))
            for (raw in finder.unused()) if (raw.name.isNotBlank()) notes += "Opacity: ${raw.name.trim()}"
            return floatTrack(opacityRaw, 100.0, anchorIn) { it / 100.0 } to notes.toList()
        }

        private fun cropData(raws: List<RawParam>, anchorIn: Long): Pair<CropData, List<String>> {
            val notes = LinkedHashSet<String>()
            val finder = Finder(raws)
            fun side(key: String, id: Int, names: Set<String>, index: Int): Double {
                val raw = finder.find(Spec(key, setOf(id), names, index)) ?: return 0.0
                val track = floatTrack(raw, 0.0, anchorIn) { it / 100.0 }
                if (track.animated) notes += "Crop animado"
                val value = track.keys.firstOrNull()?.value ?: track.staticValue
                return value.coerceIn(0.0, 0.95)
            }
            val crop = CropData(
                l = side("left", 1, setOf("left", "esquerda"), 0),
                t = side("top", 2, setOf("top", "superior", "topo"), 1),
                r = side("right", 3, setOf("right", "direita"), 2),
                b = side("bottom", 4, setOf("bottom", "inferior"), 3),
            )
            val zoomRaw = finder.find(Spec("zoom", setOf(5), setOf("zoom"), 4))
            if (zoomRaw != null && parseBool(zoomRaw.staticText())) notes += "Crop: Zoom"
            val featherRaw = finder.find(Spec("feather", setOf(6), setOf("edgefeather", "suavizacaodaborda", "feather"), 5))
            if (featherRaw != null && (featherRaw.keyframes != null || abs(parseDouble(featherRaw.staticText()) ?: 0.0) > 0.001)) {
                notes += "Crop: Edge Feather"
            }
            for (raw in finder.unused()) if (raw.name.isNotBlank()) notes += "Crop: ${raw.name.trim()}"
            return crop to notes.toList()
        }

        /**
         * Premiere's Offset shifts the picture's centre and wraps what leaves the frame.
         * Graden has no wrap, but the movement itself is a position track: a centre
         * shifted to (1.5, 0.5) is the picture sliding one frame to the left, so the
         * point is mirrored through the centre. The missing wrap is reported.
         */
        private fun offsetData(raws: List<RawParam>, anchorIn: Long): Pair<TransformData, List<String>> {
            val notes = LinkedHashSet<String>()
            notes += "Offset: wrap"
            val finder = Finder(raws)
            val shiftRaw = finder.find(Spec("shift", setOf(1),
                setOf("shiftcenterto", "deslocarcentropara", "shiftcentreto"), 0))
            val blendRaw = finder.find(Spec("blend", setOf(2),
                setOf("blendwithoriginal", "misturarcomoriginal"), 1))
            if (blendRaw != null &&
                (blendRaw.keyframes != null || abs(parseDouble(blendRaw.staticText()) ?: 0.0) > 0.001)
            ) notes += "Offset: Blend With Original"
            for (raw in finder.unused()) if (raw.name.isNotBlank()) notes += "Offset: ${raw.name.trim()}"
            val shift = pointTrack(shiftRaw, 0.5 to 0.5, anchorIn)
            fun mirror(point: Pair<Double, Double>) = (1.0 - point.first) to (1.0 - point.second)
            val position = Track(mirror(shift.staticValue), shift.keys.map { it.copy(value = mirror(it.value)) })
            return TransformData(
                position = position,
                scale = Track(1.0, emptyList()),
                rotation = Track(0.0, emptyList()),
                anchor = Track(0.5 to 0.5, emptyList()),
                skew = Track(0.0, emptyList()),
                skewAxis = Track(0.0, emptyList()),
                opacity = null,
                shutterTune = null,
            ) to notes.toList()
        }

        /**
         * Boris FX Sapphire S_BlurMoCurves (the "S_TRANZ" transition packs): the picture is shifted
         * by Shift X / Shift Y, in pixels, and the shutter turns that movement into motion blur.
         * Positive X moves the picture right and positive Y moves it down, like Premiere's Position.
         * Shutter Duration is a share of one frame, so 1.0 is the same as a 360 degree shutter.
         * Mocha, mask and crop controls are not reproduced; only values that differ from
         * Sapphire's defaults are reported.
         */
        private fun sapphireShiftData(raws: List<RawParam>, anchorIn: Long): Pair<TransformData, List<String>> {
            val notes = LinkedHashSet<String>()
            val finder = Finder(raws)
            val xRaw = finder.find(Spec("shiftX", setOf(53), setOf("shiftx"), -1))
            val yRaw = finder.find(Spec("shiftY", setOf(54), setOf("shifty"), -1))
            val shutterRaw = finder.find(Spec("shutterDuration", emptySet(), setOf("shutterduration"), -1))
            val x = floatTrack(xRaw, 0.0, anchorIn) { it }
            val y = floatTrack(yRaw, 0.0, anchorIn) { it }

            val defaults = listOf(
                "shuttershift" to 0.0, "rotate" to 0.0, "zdist" to 1.0, "wrapx" to 0.0,
                "wrapy" to 0.0, "opacity" to 1.0, "brightness" to 1.0, "exposurebias" to 0.5,
            )
            for ((key, default) in defaults) {
                val raw = finder.find(Spec(key, emptySet(), setOf(key), -1)) ?: continue
                val changed = raw.keyframes != null ||
                    abs((parseDouble(raw.staticText()) ?: default) - default) > 0.001
                if (changed) notes += "S_BlurMoCurves: ${raw.name.trim()}"
            }

            val tune = shutterRaw?.let {
                val track = floatTrack(it, 1.0, anchorIn) { v -> v }
                if (track.animated) track.keys.maxOf { k -> k.value } else track.staticValue
            }

            fun point(timeUs: Long) =
                (0.5 + x.at(timeUs, ::lerpDouble) / FRAME_W) to (0.5 + y.at(timeUs, ::lerpDouble) / FRAME_H)
            val times = (x.keys.map { it.timeUs } + y.keys.map { it.timeUs }).distinct().sorted()
            val keys = times.map { time ->
                val source = y.keys.firstOrNull { it.timeUs == time } ?: x.keys.firstOrNull { it.timeUs == time }
                TrackKey(
                    time, point(time),
                    source?.interp ?: INTERP_LINEAR,
                    source?.inInfluence ?: (1.0 / 3.0),
                    source?.outInfluence ?: (1.0 / 3.0),
                )
            }
            val position = Track((0.5 + x.staticValue / FRAME_W) to (0.5 + y.staticValue / FRAME_H), keys)
            return TransformData(
                position = position,
                scale = Track(1.0, emptyList()),
                rotation = Track(0.0, emptyList()),
                anchor = Track(0.5 to 0.5, emptyList()),
                skew = Track(0.0, emptyList()),
                skewAxis = Track(0.0, emptyList()),
                opacity = null,
                shutterTune = tune,
            ) to notes.toList()
        }

        /**
         * Premiere's Mirror: fold the picture across the line through Reflection Center whose
         * outward normal is Reflection Angle. On an adjustment layer this is what fills the frame
         * around a shrunken picture (the Finzar Main Preset's four mirrors).
         */
        private fun mirrorData(raws: List<RawParam>, anchorIn: Long): Pair<Mirror, List<String>> {
            val notes = LinkedHashSet<String>()
            val finder = Finder(raws)
            val centerRaw = finder.find(Spec("center", setOf(1),
                setOf("reflectioncenter", "reflectioncentre", "centrodereflexao"), 0))
            val angleRaw = finder.find(Spec("angle", setOf(2),
                setOf("reflectionangle", "angulodereflexao"), 1))
            val center = pointTrack(centerRaw, 0.5 to 0.5, anchorIn)
            val angle = floatTrack(angleRaw, 0.0, anchorIn) { it }
            if (center.animated || angle.animated) notes += "Mirror animado"
            for (raw in finder.unused()) if (raw.name.isNotBlank()) notes += "Mirror: ${raw.name.trim()}"
            val c = center.keys.firstOrNull()?.value ?: center.staticValue
            val a = angle.keys.firstOrNull()?.value ?: angle.staticValue
            return Mirror(c.first.toFloat(), c.second.toFloat(), a.toFloat()) to notes.toList()
        }

        // -------------------------------------------------------------- parameters

        private fun rawParams(component: Element): List<RawParam> {
            val params = allElements(component).firstOrNull { it.tagName == "Params" } ?: return emptyList()
            val out = ArrayList<RawParam>()
            for (param in params.children("Param")) {
                val node = objects[param.getAttribute("ObjectRef")] ?: continue
                out += RawParam(
                    id = node.childText("ParameterID")?.trim()?.toIntOrNull() ?: -1,
                    name = node.childText("Name").orEmpty(),
                    index = param.getAttribute("Index").toIntOrNull() ?: out.size,
                    current = node.childText("CurrentValue"),
                    start = node.childText("StartKeyframe"),
                    keyframes = node.childText("Keyframes"),
                )
            }
            return out
        }

        private fun floatTrack(
            raw: RawParam?,
            default: Double,
            anchorIn: Long,
            convert: (Double) -> Double,
        ): Track<Double> {
            if (raw == null) return Track(convert(default), emptyList())
            val static = convert(parseDouble(raw.staticText()) ?: default)
            val keys = rawKeys(raw, point = false).mapNotNull { key ->
                val value = parseDouble(key.value) ?: return@mapNotNull null
                TrackKey(ticksToUs(key.time - anchorIn), convert(value), key.interp, key.inInfluence, key.outInfluence)
            }
            return Track(static, dedupeKeys(keys))
        }

        private fun pointTrack(
            raw: RawParam?,
            default: Pair<Double, Double>,
            anchorIn: Long,
        ): Track<Pair<Double, Double>> {
            if (raw == null) return Track(default, emptyList())
            val static = parsePoint(raw.staticText()) ?: default
            val keys = rawKeys(raw, point = true).mapNotNull { key ->
                val value = parsePoint(key.value) ?: return@mapNotNull null
                TrackKey(ticksToUs(key.time - anchorIn), value, key.interp, key.inInfluence, key.outInfluence)
            }
            return Track(static, dedupeKeys(keys))
        }

        private fun <T> dedupeKeys(keys: List<TrackKey<T>>): List<TrackKey<T>> {
            totalKeys += keys.size
            require(totalKeys <= MAX_TOTAL_KEYS) { "preset file has too many keyframes" }
            return keys.associateBy { it.timeUs }.values.sortedBy { it.timeUs }
        }

        private class RawKey(
            val time: Long,
            val value: String,
            val interp: Int,
            val inInfluence: Double,
            val outInfluence: Double,
        )

        private fun rawKeys(raw: RawParam, point: Boolean): List<RawKey> {
            val text = raw.keyframes ?: return emptyList()
            val out = ArrayList<RawKey>()
            for (entry in text.split(';')) {
                if (out.size >= MAX_KEYS_PER_PARAM) break
                val parts = entry.trim().split(',')
                if (parts.size < 2) continue
                val time = parts[0].trim().toLongOrNull() ?: continue
                // Point values are "x:y"; a comma form would shift every field after it by one.
                val shift = if (point && !parts[1].contains(':') && parts.size > 2) 1 else 0
                val value = if (shift == 1) "${parts[1].trim()},${parts[2].trim()}" else parts[1].trim()
                out += RawKey(
                    time = time,
                    value = value,
                    interp = parts.getOrNull(2 + shift)?.trim()?.toIntOrNull() ?: INTERP_LINEAR,
                    inInfluence = parts.getOrNull(5 + shift)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: (1.0 / 3.0),
                    outInfluence = parts.getOrNull(7 + shift)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: (1.0 / 3.0),
                )
            }
            return out
        }

        // -------------------------------------------------------------- helpers

        private fun resolveKind(matchName: String, display: String): Kind? {
            val match = matchName.trim().lowercase()
            when (match) {
                "ae.adbe motion" -> return Kind.MOTION
                "ae.adbe opacity" -> return Kind.OPACITY
                "ae.adbe geometry2", "ae.adbe geometry" -> return Kind.TRANSFORM
                "ae.adbe aecrop" -> return Kind.CROP
                "ae.adbe offset" -> return Kind.OFFSET
                "ae.adbe mirror" -> return Kind.MIRROR
                "ae.s_blurmocurves" -> return Kind.SAPPHIRE_SHIFT
            }
            if (match.contains("geometry")) return Kind.TRANSFORM
            if (match.endsWith("aecrop")) return Kind.CROP
            return when (compact(display)) {
                "motion", "movimento" -> Kind.MOTION
                "opacity", "opacidade" -> Kind.OPACITY
                "transform", "transformar" -> Kind.TRANSFORM
                "crop", "cortar", "recortar" -> Kind.CROP
                "offset", "deslocamento" -> Kind.OFFSET
                "mirror", "espelho" -> Kind.MIRROR
                "sblurmocurves" -> Kind.SAPPHIRE_SHIFT
                else -> null
            }
        }

        private fun displayName(component: Element): String =
            allElements(component).firstOrNull { it.tagName == "DisplayName" }
                ?.textContent?.trim().orEmpty()

        private fun isBypassed(component: Element): Boolean =
            allElements(component).firstOrNull { it.tagName == "Bypass" }
                ?.textContent?.let { parseBool(it) } == true

        private fun unsupportedName(matchName: String, display: String): String = when {
            display.isNotEmpty() -> display
            matchName.isNotEmpty() -> matchName
            else -> "Unknown effect"
        }

        private fun ticksToUs(ticks: Long): Long = (ticks / TICKS_PER_US).roundToLong()

        private fun lerpDouble(a: Double, b: Double, t: Double): Double = a + (b - a) * t

        private fun lerpPoint(
            a: Pair<Double, Double>,
            b: Pair<Double, Double>,
            t: Double,
        ): Pair<Double, Double> = lerpDouble(a.first, b.first, t) to lerpDouble(a.second, b.second, t)
    }

    private const val INTERP_LINEAR = 0
    private const val INTERP_HOLD = 1
    private const val INTERP_CONTINUOUS = 4
    private const val INTERP_BEZIER = 5
    private const val INTERP_AUTO = 7

    private val PRESETS_BINS = setOf(
        "presets", "ajustespreestablecidos", "preconfigurations", "vorgaben", "predefiniti",
        "predefinicoes", "шаблонынастроек", "プリセット", "预设", "預設", "사전설정",
    )

    private fun allElements(root: Element): List<Element> {
        val out = ArrayList<Element>()
        val stack = ArrayDeque<Element>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val el = stack.removeLast()
            out += el
            val children = el.childNodes
            for (i in children.length - 1 downTo 0) {
                (children.item(i) as? Element)?.let { stack.addLast(it) }
            }
        }
        return out
    }

    private fun Element.children(tag: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (el.tagName == tag) out += el
        }
        return out
    }

    private fun Element.child(tag: String): Element? = children(tag).firstOrNull()

    private fun Element.childText(tag: String): String? = child(tag)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private fun sanitize(name: String): String =
        name.replace(Regex("\\s+"), " ").trim().take(160).ifEmpty { "Preset" }

    /** Lower-case alphanumeric key, accents removed, for matching localized parameter names. */
    private fun compact(text: String): String {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase()
        return normalized.filter { it.isLetterOrDigit() }
    }

    private fun parseDouble(text: String?): Double? {
        val t = text?.trim()?.trimEnd('.') ?: return null
        if (t.isEmpty()) return null
        val normalized = if (t.contains(',') && !t.contains('.')) t.replace(',', '.') else t
        return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun parsePoint(text: String?): Pair<Double, Double>? {
        val raw = text?.trim() ?: return null
        if (raw.isEmpty()) return null
        val parts = if (raw.contains(':')) raw.split(':') else raw.split(',')
        if (parts.size < 2) return null
        val x = parseDouble(parts[0]) ?: return null
        val y = parseDouble(parts[1]) ?: return null
        // Premiere stores geometry normalised 0..1, and moves well outside the frame are normal
        // (Shake UP goes to 2.09). Only very large numbers can be pixels.
        return if (abs(x) <= 100.0 && abs(y) <= 100.0) x to y else (x / 1920.0) to (y / 1080.0)
    }

    private fun parseBool(text: String?): Boolean =
        text?.trim()?.lowercase() in setOf<String?>("true", "1", "yes", "sim")
}
