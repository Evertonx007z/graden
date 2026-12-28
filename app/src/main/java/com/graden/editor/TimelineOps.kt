package com.graden.editor

/** Cuts at the playhead that reach more than one clip. Plain list work: the view model commits the result. */
object TimelineOps {

    /** Whether a cut at [at] would leave two usable pieces of [c]. An adjustment clip can be a few frames long, so its pieces may be shorter. */
    fun crosses(c: Clip, at: Long): Boolean {
        val min = if (c.isAdjustment) 4_000L else MIN_CLIP_US
        return at - c.startUs >= min && c.endUs - at >= min
    }

    /** The timeline after the cut, and for each clip that was cut (by its id) the id of its right-hand piece. */
    class Split(val tracks: List<Track>, val rights: Map<Long, Long>)

    /**
     * Cuts every clip [at] goes through, on every lane not in [locked]. Linked clips that are cut together get a
     * group of their own for their right-hand pieces.
     */
    fun splitAll(
        tracks: List<Track>, at: Long, locked: Set<Int>,
        halves: (Clip, Long) -> Pair<Clip, Clip>, newLink: () -> Long,
    ): Split {
        val cut = tracks.filter { it.id !in locked }.flatMap { it.clips }.filter { crosses(it, at) }
        val links = cut.filter { it.link != 0L }.groupBy { it.link }.filterValues { it.size >= 2 }.mapValues { newLink() }
        val rights = LinkedHashMap<Long, Long>()
        val ids = cut.map { it.id }.toSet()
        val out = tracks.map { t ->
            if (t.id in locked) t else t.copy(clips = t.clips.flatMap { c ->
                if (c.id !in ids) listOf(c) else {
                    val (left, right0) = halves(c, at - c.startUs)
                    val right = links[c.link]?.let { right0.copy(link = it) } ?: right0
                    rights[c.id] = right.id
                    listOf(left, right)
                }
            })
        }
        return Split(out, rights)
    }

    /**
     * Cuts away what is before [at] ([before] true) or after it, in the clips [ids] that [at] goes through. The kept
     * pieces stay where they are and keep their ids; closing the space is the caller's ripple. A kept piece also keeps
     * how the clip arrived (when its start was cut) or left (when its end was).
     */
    fun trimAt(tracks: List<Track>, ids: Set<Long>, at: Long, before: Boolean, halves: (Clip, Long) -> Pair<Clip, Clip>): List<Track> =
        tracks.map { t ->
            if (t.clips.none { it.id in ids }) t else t.copy(clips = t.clips.map { c ->
                if (c.id !in ids || !crosses(c, at)) c else {
                    val (left, right) = halves(c, at - c.startUs)
                    if (before) right.copy(id = c.id, transition = c.transition, animIn = c.animIn, snd = right.snd.copy(fadeInUs = c.snd.fadeInUs))
                    else left.copy(animOut = c.animOut, snd = left.snd.copy(fadeOutUs = c.snd.fadeOutUs))
                }
            })
        }
}
