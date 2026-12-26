package com.graden.editor

import android.content.Context
import android.provider.DocumentsContract
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Settings fixed when a project is created, as in a desktop editor's project settings: the canvas
 * shape (which also names the platform it suits), the timeline resolution, frame rate and colour
 * space. The canvas shapes the preview now; resolution and colour space are what export will use.
 */
data class ProjectMeta(
    val name: String,
    val created: Long,
    val preset: String = "YouTube",
    val aspectW: Int = 16,
    val aspectH: Int = 9,
    val shortSide: Int = 1080,
    val fps: Float = 30f,
    /** Output colour space: what export writes and the viewer aims to show. */
    val colorSpace: String = "Rec.709 Gamma 2.4",
    /** Timeline colour space: the space grading and compositing are done in. */
    val workingSpace: String = "Rec.709 Gamma 2.4",
    /** Peak brightness the picture is mastered for, in nits; only used when the output is HDR. */
    val masterNits: Int = 1000,
    /** How light beyond the output's range is brought into it, and colours outside its gamut (see ColorSpaces). */
    val toneMap: String = "DaVinci",
    val gamutMap: String = "Saturation Compression",
    /** A size typed in by hand; when set it overrides the preset shape and [shortSide]. */
    val customW: Int = 0,
    val customH: Int = 0,
    /** How a clip whose shape differs from the canvas starts out: "Fit", "Fill" or "Centre" (no scaling). Each clip can then be placed by hand. */
    val scaling: String = "Fit",
    val bitDepth: Int = 8,
    val sampleRate: Int = 48_000,
    /** Integrated loudness to aim for on export, in LUFS; null leaves the level as it is. */
    val loudness: Float? = -14f,
    /** The timecode the timeline starts at, in seconds (3600 = 01:00:00:00). */
    val startTcSec: Int = 0,
) {
    val aspect: Float get() = aspectW.toFloat() / aspectH
    val width: Int get() = if (customW > 0) customW else if (aspectW >= aspectH) even(shortSide * aspectW / aspectH) else shortSide
    val height: Int get() = if (customH > 0) customH else if (aspectW >= aspectH) shortSide else even(shortSide * aspectH / aspectW)
    /** "16:9" for familiar shapes; a typed size that reduces to large numbers (2048×858 is 1024:429) reads as "2.39:1". */
    val ratioLabel: String
        get() = if (aspectW <= 32 && aspectH <= 32) "$aspectW:$aspectH"
        else if (aspectW >= aspectH) "%.2f:1".format(aspectW.toFloat() / aspectH) else "1:%.2f".format(aspectH.toFloat() / aspectW)
    val fpsLabel: String get() = if (fps % 1f == 0f) "${fps.toInt()}" else "%.3f".format(fps).trimEnd('0')

    fun toJson(): JSONObject = JSONObject().put("name", name).put("created", created).put("preset", preset)
        .put("aspectW", aspectW).put("aspectH", aspectH).put("shortSide", shortSide).put("fps", fps.toDouble()).put("colorSpace", colorSpace)
        .put("workingSpace", workingSpace).put("masterNits", masterNits).put("toneMap", toneMap).put("gamutMap", gamutMap)
        .put("customW", customW).put("customH", customH).put("scaling", scaling).put("bitDepth", bitDepth)
        .put("sampleRate", sampleRate).put("loudness", loudness?.toDouble() ?: JSONObject.NULL).put("startTcSec", startTcSec)

    companion object {
        private fun even(v: Int) = v / 2 * 2

        fun fromJson(o: JSONObject?, fallbackName: String, fallbackTime: Long): ProjectMeta =
            if (o == null) ProjectMeta(fallbackName, fallbackTime) else ProjectMeta(
                o.optString("name", fallbackName), o.optLong("created", fallbackTime), o.optString("preset", "YouTube"),
                o.optInt("aspectW", 16), o.optInt("aspectH", 9), o.optInt("shortSide", 1080),
                o.optDouble("fps", 30.0).toFloat(), legacySpace(o.optString("colorSpace", "Rec.709 Gamma 2.4")),
                legacySpace(o.optString("workingSpace", o.optString("colorSpace", "Rec.709 Gamma 2.4"))), o.optInt("masterNits", 1000),
                o.optString("toneMap", "DaVinci"), o.optString("gamutMap", "Saturation Compression"),
                o.optInt("customW", 0), o.optInt("customH", 0), o.optString("scaling", "Fit").let { if (it == "Stretch") "Fit" else it }, o.optInt("bitDepth", 8),
                o.optInt("sampleRate", 48_000), if (o.isNull("loudness")) null else o.optDouble("loudness", -14.0).toFloat(), o.optInt("startTcSec", 0),
            )

        /** Names used before the colour space list was extended. */
        private fun legacySpace(n: String) = when (n) {
            "Rec.709 · SDR" -> "Rec.709 Gamma 2.4"
            "Rec.2020 · HLG" -> "Rec.2100 HLG"
            "Rec.2020 · PQ (HDR10)" -> "Rec.2100 ST2084 (PQ)"
            "Display P3" -> "P3-D65"
            else -> n
        }

        /** HDR outputs: they need 10-bit and a mastering brightness. */
        fun isHdr(space: String) = "HLG" in space || "ST2084" in space

        /** A typed-in size, with its shape reduced to the simplest ratio (1920×1080 → 16:9). */
        fun custom(base: ProjectMeta, w: Int, h: Int): ProjectMeta {
            tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
            val g = gcd(w, h).coerceAtLeast(1)
            return base.copy(preset = "Custom", aspectW = w / g, aspectH = h / g, customW = w, customH = h)
        }

        /** The name a project gets when none is typed, e.g. "2:34PM_Oct_2026_UTC". */
        fun defaultName(at: Long = System.currentTimeMillis()): String {
            val stamp = SimpleDateFormat("h:mma_MMM_yyyy", Locale.ENGLISH).format(Date(at))
            // Short zone names are often just "GMT+05:30"; the initials of the full name ("India Standard Time") read better.
            val zone = java.util.TimeZone.getDefault()
            val long = zone.getDisplayName(zone.inDaylightTime(Date(at)), java.util.TimeZone.LONG, Locale.ENGLISH)
            val initials = long.split(' ').filter { it.firstOrNull()?.isLetter() == true }.joinToString("") { it.first().uppercase() }
            val tz = if (initials.length in 2..5) initials else zone.getDisplayName(false, java.util.TimeZone.SHORT, Locale.ENGLISH)
            return "${stamp}_$tz".take(MAX_NAME)
        }

        const val MAX_NAME = 20
    }
}

/** What the dashboard shows for a project, read from its file without opening it. */
class ProjectSummary(
    val id: String,
    val meta: ProjectMeta,
    val modified: Long,
    val durationUs: Long,
    val clips: Int,
    /** The first picture on the base layer, for the card. */
    val cover: MediaAsset?,
)

/** All projects, one folder each under files/projects. Proxies and waveforms are shared between them. */
class Projects(private val context: Context) {
    private val root = File(context.filesDir, "projects").apply { mkdirs() }

    fun store(id: String) = ProjectStore(File(root, id))

    fun create(meta: ProjectMeta): String {
        val id = UUID.randomUUID().toString().take(8)
        store(id).save(emptyList(), listOf(Track(0, true, emptyList())), UiState(), meta)
        return id
    }

    fun delete(id: String) {
        File(root, id).deleteRecursively()
    }

    private fun prefixOf(a: MediaAsset) = "${a.uri.hashCode().toUInt()}_${a.durationUs}"

    /** O quadro preto interno (files/black.png), criado se ainda não existir. */
    private fun ensureBlack(): String {
        val f = File(context.filesDir, "black.png")
        if (!f.exists()) {
            val b = android.graphics.Bitmap.createBitmap(320, 180, android.graphics.Bitmap.Config.ARGB_8888)
            b.eraseColor(android.graphics.Color.BLACK)
            f.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        return android.net.Uri.fromFile(f).toString()
    }

    /** Asset gerado pelo próprio app (o "Black"): é recriado em vez de copiado. */
    private fun isBlackLike(a: MediaAsset): Boolean =
        android.net.Uri.parse(a.uri).path?.endsWith("/files/black.png") == true ||
            (a.name == "Black" && a.mime == "image/png" && a.width == 320 && a.height == 180 && a.bytes in 0..4000)

    /** O arquivo desse uri abre neste aparelho? (vale no mesmo aparelho; em outro, dá false) */
    private fun canOpen(uri: String): Boolean = runCatching {
        val u = android.net.Uri.parse(uri)
        if (u.scheme == "file") File(u.path!!).exists()
        else context.contentResolver.openAssetFileDescriptor(u, "r")?.use { true } ?: false
    }.getOrDefault(false)

    /**
     * Writes project [id] as a .graden file: a zip, stored without compression, holding the project folder, every
     * original media file it uses, and the caches made from them (proxies, waveforms, stabilisation, reversed copies),
     * so it opens on another phone ready to edit. [progress] gets 0..1.
     */
    fun exportBundle(id: String, out: java.io.OutputStream, includeMedia: Boolean = true, progress: (Float) -> Unit = {}) {
        val dir = File(root, id)
        val loaded = store(id).load() ?: error("Project can't be read")
        val zip = java.util.zip.ZipOutputStream(out.buffered(1 shl 16))
        val buf = ByteArray(1 shl 16)
        fun put(name: String, size: Long, crcOf: () -> java.io.InputStream, open: () -> java.io.InputStream) {
            // Stored entries need their size and CRC up front.
            val crc = java.util.zip.CRC32()
            crcOf().use { i -> while (true) { val n = i.read(buf); if (n < 0) break; crc.update(buf, 0, n) } }
            val e = java.util.zip.ZipEntry(name).apply { method = java.util.zip.ZipEntry.STORED; this.size = size; compressedSize = size; this.crc = crc.value }
            zip.putNextEntry(e)
            open().use { it.copyTo(zip, 1 shl 16) }
            zip.closeEntry()
        }
        fun putFile(name: String, f: File) = put(name, f.length(), { f.inputStream() }, { f.inputStream() })
        if (includeMedia) {
            dir.walkTopDown().filter { it.isFile }.forEach { putFile("project/" + it.relativeTo(dir).path, it) }
        } else {
            // Leve: só a edição. Sem history.json, .bak e summary.json (o import regera o summary).
            val pj = File(dir, "project.json").takeIf { it.exists() } ?: File(dir, "project.json.bak")
            putFile("project/project.json", pj)
        }
        val manifest = org.json.JSONArray()
        val assets = loaded.assets.values.toList()
        assets.forEachIndexed { i, a ->
            val ext = a.name.substringAfterLast('.', "").takeIf { it.length in 1..5 } ?: "bin"
            val name = "media/${a.id}.$ext"
            val uri = android.net.Uri.parse(a.uri)
            val ok = includeMedia && runCatching {
                val size = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it >= 0 }
                    ?: context.contentResolver.openInputStream(uri)!!.use { s -> var t = 0L; while (true) { val n = s.read(buf); if (n < 0) break; t += n }; t }
                put(name, size, { context.contentResolver.openInputStream(uri)!! }, { context.contentResolver.openInputStream(uri)!! })
            }.isSuccess
            manifest.put(
                org.json.JSONObject().put("id", a.id).put("uri", a.uri).put("prefix", prefixOf(a))
                    .put("name", a.name).put("durationUs", a.durationUs).put("width", a.width).put("height", a.height)
                    .put("fps", a.fps.toDouble()).put("hasAudio", a.hasAudio).put("hdr", a.hdr).put("mime", a.mime)
                    .put("bytes", a.bytes).put("date", a.dateMs).putOpt("folder", a.folderId)
                    .put("media", if (ok) name else org.json.JSONObject.NULL)
            )
            progress(0.9f * (i + 1) / assets.size.coerceAtLeast(1))
        }
        if (includeMedia) {
            // Everything made from these files, from every cache folder.
            val prefixes = assets.map { prefixOf(it) }
            context.filesDir.listFiles()?.filter { it.isDirectory && it.name != "projects" }?.forEach { cd ->
                cd.listFiles()?.filter { f -> f.isFile && prefixes.any { f.name.startsWith(it) } }?.forEach { putFile("cache/${cd.name}/${it.name}", it) }
            }
        }
        val m = org.json.JSONObject().put("graden", 1).put("name", loaded.meta.name).put("light", !includeMedia).put("assets", manifest).toString().toByteArray()
        put("manifest.json", m.size.toLong(), { m.inputStream() }, { m.inputStream() })
        zip.finish(); zip.flush()
        progress(1f)
    }

    /** Opens a .graden file as a new project (its media kept inside Graden) and returns its id. */
    fun importBundle(input: java.io.InputStream): String {
        val nid = UUID.randomUUID().toString().take(8)
        val pdir = File(root, nid).apply { mkdirs() }
        val media = File(context.filesDir, "imported/$nid").apply { mkdirs() }
        val stage = File(context.cacheDir, "import_$nid").apply { mkdirs() }
        var manifest: org.json.JSONObject? = null
        java.util.zip.ZipInputStream(input.buffered(1 shl 16)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val n = e.name
                if (e.isDirectory || n.contains("..")) continue
                when {
                    n == "manifest.json" -> manifest = org.json.JSONObject(z.readBytes().decodeToString())
                    n.startsWith("project/") -> File(pdir, n.removePrefix("project/")).apply { parentFile?.mkdirs() }.outputStream().use { z.copyTo(it) }
                    n.startsWith("media/") -> File(media, n.removePrefix("media/")).outputStream().use { z.copyTo(it) }
                    n.startsWith("cache/") -> File(stage, n.removePrefix("cache/")).apply { parentFile?.mkdirs() }.outputStream().use { z.copyTo(it) }
                }
            }
        }
        val st = store(nid)
        val l = st.load() ?: run { pdir.deleteRecursively(); media.deleteRecursively(); stage.deleteRecursively(); error("Not a Graden project") }
        val byId = HashMap<Int, org.json.JSONObject>()
        manifest?.optJSONArray("assets")?.let { arr -> for (i in 0 until arr.length()) arr.getJSONObject(i).let { byId[it.getInt("id")] = it } }
        val renames = HashMap<String, String>()
        val assets = l.assets.mapValues { (aid, a) ->
            val m = byId[aid]?.optString("media")?.takeIf { it.isNotEmpty() && it != "null" }
            val f = m?.let { File(media, it.removePrefix("media/")) }?.takeIf { it.exists() }
            when {
                // 1) A mídia veio no pacote: igual a antes.
                f != null -> {
                    val na = a.copy(uri = android.net.Uri.fromFile(f).toString(), offline = false)
                    renames[prefixOf(a)] = prefixOf(na)
                    na
                }
                // 2) Asset interno (Black): recriado neste aparelho.
                isBlackLike(a) -> a.copy(uri = ensureBlack(), offline = false)
                // 3) Sem mídia no pacote: se o arquivo ainda abre aqui (mesmo aparelho), segue normal; senão, offline.
                else -> a.copy(offline = !canOpen(a.uri))
            }
        }
        // Caches back in place, renamed for the media's new home.
        stage.listFiles()?.forEach { cd ->
            val to = File(context.filesDir, cd.name).apply { mkdirs() }
            cd.listFiles()?.forEach { f ->
                val old = renames.keys.firstOrNull { f.name.startsWith(it) }
                f.copyTo(File(to, if (old != null) renames[old] + f.name.removePrefix(old) else f.name), overwrite = true)
            }
        }
        stage.deleteRecursively()
        if (media.list().isNullOrEmpty()) media.delete()
        val meta = l.meta.copy(created = System.currentTimeMillis())
        st.save(assets.values, l.tracks, l.ui, meta, l.folders)
        st.writeSummary(meta, l.tracks, assets)
        return nid
    }

    /** Gives project [id] a new name, keeping everything else. */
    fun rename(id: String, name: String) {
        val st = store(id)
        val l = st.load() ?: return
        st.save(l.assets.values, l.tracks, l.ui, l.meta.copy(name = name), l.folders)
        st.writeSummary(l.meta.copy(name = name), l.tracks, l.assets)
    }

    /** A full copy of project [id] (its edit, grades and history) named [name]; returns the copy's id. */
    fun duplicate(id: String, name: String): String? {
        val from = File(root, id)
        if (!from.isDirectory) return null
        val nid = UUID.randomUUID().toString().take(8)
        val to = File(root, nid)
        if (!from.copyRecursively(to)) return null
        val st = store(nid)
        val l = st.load() ?: return nid
        val m = l.meta.copy(name = name, created = System.currentTimeMillis())
        st.save(l.assets.values, l.tracks, l.ui, m, l.folders)
        st.writeSummary(m, l.tracks, l.assets)
        return nid
    }

    fun list(): List<ProjectSummary> {
        migrate()
        return (root.listFiles() ?: emptyArray()).filter { it.isDirectory }.mapNotNull { dir ->
            val store = ProjectStore(dir)
            store.summary(dir.name)?.let { return@mapNotNull it }
            val loaded = store.load() ?: return@mapNotNull null
            store.writeSummary(loaded.meta, loaded.tracks, loaded.assets)
            val base = loaded.tracks.firstOrNull { it.id == 0 }
            ProjectSummary(
                dir.name, loaded.meta, File(dir, "project.json").lastModified(),
                loaded.tracks.maxOfOrNull { it.endUs } ?: 0L, loaded.tracks.sumOf { it.clips.size },
                base?.clips?.firstNotNullOfOrNull { loaded.assets[it.assetId]?.takeIf { a -> !a.isAudio } },
            )
        }.sortedByDescending { it.modified }
    }

    /**
     * Deletes proxies and waveforms of media that no project uses any more. Both are named after the file
     * they were made from ("<hash>_<duration>…"), so anything not starting with an in-use name can go.
     */
    fun cleanCaches() {
        val inUse = HashSet<String>()
        val uris = HashSet<String>()
        for (dir in root.listFiles() ?: emptyArray()) {
            val loaded = ProjectStore(dir).load() ?: continue
            loaded.assets.values.forEach {
                inUse += "${it.uri.hashCode().toUInt()}_${it.durationUs}"
                uris += it.uri
            }
        }
        // Reversed copies no project points at any more, and half-made ones left by a closed app.
        File(context.filesDir, "reversed").listFiles()?.forEach { f ->
            if (android.net.Uri.fromFile(f).toString() !in uris) f.deleteRecursively()
        }
        for (name in listOf("proxies", "waves")) {
            File(context.filesDir, name).listFiles()?.forEach { f ->
                if (inUse.none { f.name.startsWith(it) }) f.delete()
            }
        }
    }

    /** The app used to keep a single project at files/project.json; it becomes the first project in the list. */
    private fun migrate() {
        val old = File(context.filesDir, "project.json")
        if (!old.exists()) return
        val dir = File(root, UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        old.copyTo(File(dir, "project.json"), overwrite = true)
        File(context.filesDir, "project.json.bak").takeIf { it.exists() }?.copyTo(File(dir, "project.json.bak"), overwrite = true)
        old.delete()
        File(context.filesDir, "project.json.bak").delete()
    }
}


/** The size of a picture's base rectangle (fitted to, or covering, a [w] × [h] canvas), as (width, height). */
object CanvasGeoMath {
    fun base(w: Float, h: Float, pictureAspect: Float, fill: Boolean): Pair<Float, Float> {
        val wide = pictureAspect > w / h
        val bw = if (wide != fill) w else h * pictureAspect
        return bw to bw / pictureAspect
    }

    /** Where [tf]'s pivot sits from the picture's centre, in the same units as the [w] × [h] canvas. */
    fun pivotOffset(w: Float, h: Float, pictureAspect: Float, fill: Boolean, tf: Tf): Pair<Float, Float> {
        val (bw, bh) = base(w, h, pictureAspect, fill)
        return (tf.pivotX - 0.5f) * bw to (tf.pivotY - 0.5f) * bh
    }
}

/** Arquivo escolhido pelo usuário para religar: nome, tamanho e duração lidos do próprio arquivo. */
class RelinkCandidate(val uri: android.net.Uri, val name: String, val bytes: Long, val durationUs: Long)

object Relink {
    private const val TOL_US = 100_000L

    /** Lê nome, tamanho e duração de cada arquivo. Rodar fora da thread principal. */
    fun read(context: Context, uris: List<android.net.Uri>): List<RelinkCandidate> = uris.mapNotNull { u ->
        runCatching {
            var name = u.lastPathSegment ?: "file"
            var size = 0L
            context.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    size = if (c.isNull(1)) 0L else c.getLong(1)
                }
            }
            var dur = 0L
            runCatching {
                val r = android.media.MediaMetadataRetriever()
                try {
                    r.setDataSource(context, u)
                    dur = (r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
                } finally { r.release() }
            }
            RelinkCandidate(u, name, size, dur)
        }.getOrNull()
    }

    /** Qual arquivo combina com cada asset offline (id do asset -> arquivo). Cada arquivo é usado uma vez. */
    fun match(offline: Collection<MediaAsset>, files: List<RelinkCandidate>): Map<Int, RelinkCandidate> {
        val free = files.toMutableList()
        val out = HashMap<Int, RelinkCandidate>()
        fun sameName(a: MediaAsset, f: RelinkCandidate) = a.name.equals(f.name, ignoreCase = true)
        fun sameBytes(a: MediaAsset, f: RelinkCandidate) = a.bytes > 0 && a.bytes == f.bytes
        fun sameLen(a: MediaAsset, f: RelinkCandidate) = a.isImage || f.durationUs == 0L || kotlin.math.abs(a.durationUs - f.durationUs) <= TOL_US
        // Da regra mais forte para a mais fraca.
        val rules = listOf<(MediaAsset, RelinkCandidate) -> Boolean>(
            { a, f -> sameName(a, f) && sameBytes(a, f) },
            { a, f -> sameBytes(a, f) && sameLen(a, f) },
            { a, f -> sameName(a, f) && sameLen(a, f) },
        )
        for (rule in rules) for (a in offline) {
            if (a.id in out) continue
            free.firstOrNull { rule(a, it) }?.let { out[a.id] = it; free.remove(it) }
        }
        return out
    }

    /** Mídias idênticas (mesmo nome, duração, tamanho...) formam um grupo; a de menor id lidera. */
    fun dupKey(a: MediaAsset): List<Any> =
        if (a.bytes > 0) listOf(a.name, a.durationUs, a.bytes, a.width, a.height, a.mime, a.fps)
        else listOf(a.name, a.durationUs, a.width, a.height, a.mime, a.fps, a.uri)

    fun groups(list: Collection<MediaAsset>): List<List<MediaAsset>> =
        list.sortedBy { it.id }.groupBy { dupKey(it) }.values.toList()

    class Found(val uri: android.net.Uri, val name: String, val bytes: Long)

    /** Lista os arquivos de uma pasta escolhida e suas subpastas (até 6 níveis e 20 mil arquivos). */
    fun listTree(context: Context, tree: android.net.Uri, maxFiles: Int = 20_000): List<Found> {
        val out = ArrayList<Found>()
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
        )
        fun walk(docId: String, depth: Int) {
            if (depth > 6 || out.size >= maxFiles) return
            val dirs = ArrayList<String>()
            runCatching {
                context.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId), cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) dirs += id
                        else out += Found(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, if (c.isNull(3)) 0L else c.getLong(3))
                    }
                }
            }
            dirs.forEach { walk(it, depth + 1) }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), 0)
        return out
    }

    /** Nome, tamanho e duração de um arquivo. */
    fun probe(context: Context, uri: android.net.Uri, name: String, bytes: Long): RelinkCandidate {
        var dur = 0L
        runCatching {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(context, uri)
                dur = (r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
            } finally { r.release() }
        }
        return RelinkCandidate(uri, name, bytes, dur)
    }

    /**
     * Procura na pasta os arquivos que podem ser dos [wanted]. A duração (lenta de ler) só é lida
     * para os que já batem por nome ou por tamanho, então pastas grandes não pesam.
     */
    fun scan(context: Context, tree: android.net.Uri, wanted: List<MediaAsset>): List<RelinkCandidate> {
        val names = wanted.map { it.name.lowercase() }.toSet()
        val sizes = wanted.map { it.bytes }.filter { it > 0 }.toSet()
        return listTree(context, tree)
            .filter { it.name.lowercase() in names || it.bytes in sizes }
            .map { probe(context, it.uri, it.name, it.bytes) }
    }

    /** Copia o arquivo para files/imported/<projeto>/<id>.<ext> (como o import faz) e devolve o uri novo. */
    fun copyIn(context: Context, projectId: String, a: MediaAsset, from: android.net.Uri): String {
        val ext = a.name.substringAfterLast('.', "").takeIf { it.length in 1..5 } ?: "bin"
        val dest = File(context.filesDir, "imported/$projectId/${a.id}.$ext").apply { parentFile?.mkdirs() }
        context.contentResolver.openInputStream(from)!!.use { i -> dest.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        return android.net.Uri.fromFile(dest).toString()
    }
}

/** Um casamento encontrado: o asset (e suas cópias idênticas, [twins]) e o arquivo que combinou. */
class RelinkMatch(val asset: MediaAsset, val twins: List<MediaAsset>, val file: RelinkCandidate)

/** O resultado de uma busca por pasta: o que achou, o que não achou e quantas mídias distintas eram. */
class RelinkPlan(val matches: List<RelinkMatch>, val missing: List<MediaAsset>, val total: Int)
