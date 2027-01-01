package com.graden.editor

import android.content.Context
import com.graden.editor.cinema.FocusEdits
import kotlin.concurrent.thread

/** What the scan knows about one frame: the depth map, and the tracked subject's place and depth. */
class LensFrame(val depth: LensDepth, val x: Float, val y: Float, val d: Float)

/**
 * The lenses' view into Cinema's analysis of a clip (depth map and AI subject tracking), read without switching Cinema
 * DOF on. The clip must have been scanned once; tracking is resolved once per file and picked subject, then reused.
 */
object LensScan {
    private val runs = HashMap<String, CinemaRun>()
    private val building = HashSet<String>()

    /** True when [uri] has been scanned. */
    fun scanned(context: Context, uri: String): Boolean = runCatching { CinemaRun.cache(context, uri).ready() }.getOrDefault(false)

    /**
     * The scan of the frame at source time [us], or null (not scanned, or still loading). With [wait] false (preview) the
     * tracking is prepared in the background and [ready] is called when done.
     */
    fun frame(context: Context, uri: String?, lens: Lens, us: Long, wait: Boolean, ready: () -> Unit): LensFrame? {
        if (uri == null) return null
        // A subject picked on one of the lenses (Focus X/Y away from the middle); otherwise the AI chooses.
        val pick = lens.fx.firstOrNull { it.on && it.param("focusMode").base.toInt() == FOCUS_SUBJECT && (it.param("fx").base != 0.5f || it.param("fy").base != 0.5f) }
        val px = pick?.param("fx")?.base; val py = pick?.param("fy")?.base
        val at = pick?.let { (it.param("pickAt").base * 1e6).toLong() } ?: 0L
        val key = "$uri|$px|$py|$at"
        var run = synchronized(this) { runs[key] }
        if (run == null) {
            val app = context.applicationContext
            val build = {
                runCatching {
                    if (scanned(app, uri)) {
                        var cinema = Cinema(on = false)
                        if (px != null && py != null) {
                            val plain = CinemaRun.build(app, uri, cinema)
                            if (plain != null) {
                                val i = plain.index(at)
                                val depth = plain.maps(i).at(px, py)
                                cinema = cinema.copy(keys = listOf(CinemaKey(plain.cache.times[i], FocusEdits.TRACK, px, py, depth, 0f, true)))
                            }
                        }
                        CinemaRun.build(app, uri, cinema)?.let { synchronized(this) { if (runs.size > 4) runs.clear(); runs[key] = it } }
                    }
                }.onFailure { android.util.Log.w("LensScan", "scan not read", it) }
                Unit
            }
            if (wait) { build(); run = synchronized(this) { runs[key] } }
            else {
                if (scanned(app, uri) && synchronized(this) { building.add(key) }) thread {
                    build()
                    synchronized(this) { building.remove(key) }
                    ready()
                }
                return null
            }
        }
        val r = run ?: return null
        return runCatching {
            val i = r.index(us)
            val m = r.maps(i)
            LensFrame(LensDepth(m.values, m.width, m.height), r.track.x[i], r.track.y[i], r.track.focus[i])
        }.getOrNull()
    }

    /** Forget loaded scans (after a clip has been scanned again). */
    fun clear() = synchronized(this) { runs.clear() }

    const val FOCUS_MANUAL = 0; const val FOCUS_NEAR = 1; const val FOCUS_FAR = 2; const val FOCUS_SUBJECT = 3; const val FOCUS_OFF = 4
}
