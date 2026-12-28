package com.graden.editor

import kotlin.math.abs

/** Telling whether two media records are the same file, for relinking by itself and for pasting between projects. */
object MediaMatch {
    private const val TOL_US = 100_000L

    /** The file the user knows: the recording for a RAW asset, otherwise the file itself. */
    fun fileOf(a: MediaAsset): String = a.raw ?: a.uri

    /**
     * Same media: the same file, or (the file having moved or been renamed) the same size in bytes and length, with
     * the same name or picture size. Name and length alone are not enough: two "video.mp4" are easily different.
     */
    fun same(a: MediaAsset, b: MediaAsset): Boolean {
        // A reversed copy is made by the app: only the very same file will do.
        if (a.isReversed || b.isReversed) return a.uri == b.uri
        if (a.isAudio != b.isAudio || a.isImage != b.isImage) return false
        if (!a.isImage && abs(a.durationUs - b.durationUs) > TOL_US) return false
        if (fileOf(a) == fileOf(b)) return true
        val name = a.name.equals(b.name, ignoreCase = true)
        val bytes = a.bytes > 0 && a.bytes == b.bytes
        val size = a.width == b.width && a.height == b.height
        val unknown = a.bytes <= 0L || b.bytes <= 0L
        return (name && bytes) || (bytes && size && !a.isImage) || (name && size && unknown)
    }

    /** [lost] back online with [found]'s file. It keeps its id, so every clip finds it again, and how it was filed. */
    fun revive(lost: MediaAsset, found: MediaAsset): MediaAsset =
        // The very same file: the record already describes it (and a RAW keeps how it was developed).
        if (fileOf(lost) == fileOf(found)) lost.copy(offline = false)
        else found.copy(
            id = lost.id, name = lost.name, folderId = lost.folderId, tags = lost.tags, offline = false,
            reverseOf = lost.reverseOf, revInUs = lost.revInUs, revOutUs = lost.revOutUs,
        )

    /**
     * How pasted media lands in a project: its [pool] afterwards, each copied asset's id there ([ids]), and the
     * assets that are new or back online ([fresh]) and need their proxies and waveforms.
     */
    class Plan(val pool: Map<Int, MediaAsset>, val ids: Map<Int, Int>, val fresh: List<MediaAsset>)

    /** Fits the [copied] media into [pool]. A file that [canRead] says is not there comes in offline. */
    fun plan(copied: Collection<MediaAsset>, pool: Map<Int, MediaAsset>, canRead: (MediaAsset) -> Boolean): Plan {
        val out = LinkedHashMap(pool)
        val ids = HashMap<Int, Int>()
        val fresh = ArrayList<MediaAsset>()
        // Originals first, so a reversed copy can point at its original's new id.
        for (src in copied.sortedWith(compareBy<MediaAsset>({ it.isReversed }, { it.id }))) {
            val here = out.values.filter { same(it, src) }
                .minByOrNull { (if (it.offline) 2 else 0) + (if (fileOf(it) != fileOf(src)) 1 else 0) }
            if (here != null) {
                ids[src.id] = here.id
                // A placeholder pasted earlier, and now another copy of the file is at hand. The very same file means the
                // user took it out of this project on purpose: that stays offline.
                if (here.offline && !src.offline && fileOf(here) != fileOf(src) && canRead(src)) {
                    val back = revive(here, src)
                    out[here.id] = back
                    fresh += back
                }
                continue
            }
            val id = (out.keys.maxOrNull() ?: 0) + 1
            val added = src.copy(
                id = id, folderId = null, offline = src.offline || !canRead(src),
                reverseOf = if (src.isReversed) ids[src.reverseOf] ?: src.reverseOf else -1,
            )
            out[id] = added
            ids[src.id] = id
            if (!added.offline) fresh += added
        }
        return Plan(out, ids, fresh)
    }
}
