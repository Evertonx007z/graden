package com.graden.editor

import androidx.compose.ui.graphics.asAndroidBitmap

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import com.graden.editor.cinema.FocusEdits
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Track rules, so every edit has one predictable outcome:
 *  1. Lanes form one stack, drawn as listed. V0 is the base video layer and never moves. A video layer
 *     is always above V0; among themselves the video layers can be put in any order, and the highest
 *     one with a clip under the playhead is the picture you see. Audio lanes can sit anywhere in the
 *     stack, above or below V0: their position changes nothing, every lane's sound plays.
 *     A lane keeps its name (V1, A2…) wherever it is moved; the name is not its position.
 *  2. V0 behaves like any other lane: a clip sits wherever it is put, and gaps are allowed
 *     (they show as black). Nothing packs its clips together or closes the space a clip leaves.
 *  3. Pictures are clips like any other and go on any video layer. Having no length of their own,
 *     they can be stretched as long as needed.
 *  4. V0 always has a lane. Every other lane exists only while it holds clips. New video layers
 *     open on top of the existing ones (so by default V0, V1, V2 run bottom to top); new audio lanes at the bottom.
 *  5. There is never a V1 without a V0: video dropped on an empty timeline lands on V0, and when
 *     V0 loses its last clip the layer above it becomes V0, keeping its clips where they are.
 *  6. Clips on one lane never overlap: a clip dropped onto another goes to the first free spot after it.
 *  7. No edit moves clips on other lanes: insert, delete, duplicate and trim only touch their own
 *     lane. (Ripple delete is the one exception, and only when asked for.)
 *  8. A locked track is never changed by any of the above.
 */
class EditorViewModel(app: Application) : AndroidViewModel(app) {
    companion object {
        /** How many undo steps are kept with a saved project. */
        const val HISTORY_KEPT = 60

        /** Track id of the base video layer. */
        const val V0 = 0
        /** Drop targets that create a track. */
        const val NEW_VIDEO = -1
        const val NEW_AUDIO = -2
        const val NEW_ADJUSTMENT = -3
        /** The media box's folder views besides the folders themselves: every file, or the files in no folder. */
        const val FOLDER_ALL = "__all__"
        const val FOLDER_ROOT = "__root__"
        /** The media box's orders. */
        val MEDIA_SORTS = listOf("Newest", "Oldest", "Name A–Z", "Name Z–A", "Largest", "Longest")
    }

    data class Located(val trackId: Int, val clip: Clip, val startUs: Long)

    /** Um vão numa faixa: entre dois clips, ou entre o zero e o primeiro. */
    class Gap(val trackId: Int, val startUs: Long, val endUs: Long)

    /**
     * Where a dragged clip would land: at [startUs] on track [trackId] (or on a new one). On V0 it is
     * an insertion: [index] is the cut it goes into (counted without the clip itself, if it is already
     * on V0) and [startUs] is where that cut is right now.
     */
    class DropTarget(
        val trackId: Int, val startUs: Long, val durationUs: Long, val index: Int = -1,
        /** On a free lane: clips starting at or after [pushFromUs] move right by [pushUs] to make room. */
        val pushFromUs: Long = 0L, val pushUs: Long = 0L,
        /** Centro do clip segurado sobre um corte: entra no corte empurrando, em vez de sobrescrever. */
        val insertCut: Boolean = false,
    )

    var assets by mutableStateOf<Map<Int, MediaAsset>>(emptyMap())
        private set
    /** The lane stack from bottom to top. Order among video layers is their priority; audio can be anywhere. */
    var tracks by mutableStateOf(listOf(Track(V0, true, emptyList())))
        private set
    var playheadUs by mutableLongStateOf(0L)
        private set
    private var _pxPerSec by mutableFloatStateOf(0f)
    /** Timeline zoom. Changing it is remembered across restarts, like everything else on screen. */
    var pxPerSec: Float
        get() = _pxPerSec
        set(v) {
            _pxPerSec = v
            saveSoon()
        }
    var selectedClipId by mutableStateOf<Long?>(null)
        private set
    /** Clips marcados com o retângulo de seleção (marquee). Vazio: vale a seleção de um clip só. */
    var multiSel by mutableStateOf<Set<Long>>(emptySet())
        private set
    var movingClipId by mutableStateOf<Long?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set
    // Steps inside a sheet's visit (Transform, Curve, Blend), so undo takes them back one by one instead of
    // the whole visit at once. A drag or slider is one step: edits closer than a breath apart belong to it.
    // Declared here, above the init that applies the first tracks and reads them for canUndo/canRedo.
    private val visitUndo = ArrayDeque<List<Track>>()
    private val visitRedo = ArrayDeque<List<Track>>()
    private var visitMarkAt = 0L

    var mediaBoxOpen by mutableStateOf(false)
    /** O arquivo aberto na pré-visualização rápida da caixa de mídia (null: fechada). */
    var previewAsset by mutableStateOf<MediaAsset?>(null)
    fun openPreview(a: MediaAsset) { pause(); previewAsset = a }
    /** The Color page's top panel shows the timeline (true) or the chosen scope. */
    var colorShowTimeline by mutableStateOf(true)
    /** The export screen is open. While it is, the editor's players hold no decoders: the export needs them all. */
    var exportOpen: Boolean
        get() = _exportOpen
        set(v) {
            if (v && hasOfflineClips) { tell("Some media is offline. Relink it before exporting."); return }
            _exportOpen = v
            if (v) {
                pause()
                layers.values.forEach { it.releaseAll() }
                still.stop()
                stillLoaded = null
                restExec.execute { grabbers[0].close() }
                restExec2.execute { grabbers[1].close() }
                thumbs.paused = true
                // Nothing else may hold a hardware codec while exporting: the scrub decoder, the cut page's player and
                // proxies being made all let go, and proxies carry on afterwards.
                scrub.idle()
                if (trimSession == null && trimPlayerLazy.isInitialized()) runCatching { trimPlayer.stop() }
                proxyBuilder.held = true
            } else {
                thumbs.paused = false
                proxyBuilder.held = false
                syncLayers(true)
            }
        }
    private var _exportOpen by mutableStateOf(false)

    /** A frozen copy of the project for export, read from the original files. */
    fun exportProject(output: String = meta.colorSpace): com.graden.editor.export.ExportProject {
        val norm = HashMap<Long, Float>()
        for (t in tracks) for (c in t.clips) if (c.snd.normalize) norm[c.id] = normalizeGain(c)
        val app = getApplication<Application>()
        return com.graden.editor.export.ExportBuild.build(meta, tracks, assets, assets.mapValues { originalOf(it.value) }, mutedTracks, hiddenTracks, norm, output,
            raw = { a, layer -> rawBlock(a, layer) },
            stab = { c, a, st -> stabTracks[c.id]?.takeIf { it.sig == stabSig(c) }?.track ?: Stabilizer.track(app, a, c.inUs, c.outUs, st) },
            cinemaRun = { _, a, ci -> CinemaRun.build(app, a.uri, ci) }).also { p ->
            p.duck = tracks.flatMap { it.clips }.filter { it.snd.fx.duckOn }.associate { it.id to duckCurve(it) }
            p.duckRate = duckRate
        }
    }

    /** The clip details panel, opened from the top bar. */
    var infoOpen by mutableStateOf(false)
    /** How far the lanes are scrolled up, in pixels, and how far they can go; both kept by the timeline. */
    /**
     * The timeline in its compact form: set by the editor whenever its window is wider than tall (a phone on its side,
     * a tablet or open foldable in landscape). Slimmer lanes and ruler, and no filmstrip pictures, so more lanes fit.
     */
    var timelineCompact by mutableStateOf(false)

    /** Lane height multiplier, changed by pinching up and down on the timeline. */
    private var _laneScale by mutableFloatStateOf(1f)
    var laneScale: Float
        get() = _laneScale
        set(v) {
            _laneScale = v
            saveSoon()
        }
    var laneScroll by mutableFloatStateOf(0f)
    var laneScrollMax = 0f

    fun scrollLanesBy(px: Float) {
        laneScroll = (laneScroll + px).coerceIn(0f, laneScrollMax)
    }
    private var _snap by mutableStateOf(true)
    var snapEnabled: Boolean
        get() = _snap
        set(v) {
            _snap = v
            saveSoon()
        }
    /** Snap distance in pixels, set by the timeline from the screen density. */
    var snapPx = 24f
    /** Alcance do ímã ao mover ou aparar um clip, em pixels: de tão perto o clip é puxado e encaixa. */
    var pullPx = 12f
    /** Where the magnet has just pulled something (a clip edge being moved or trimmed, or the playhead): the timeline
     *  draws a guide line there, as other editors do, so it is clear what lined up with what. Null when nothing is held. */
    var snapGuideUs by mutableStateOf<Long?>(null)
        private set
    /** Outras bordas alinhadas no mesmo instante da guia principal (as duas pontas de um clip encostadas). */
    var snapGuideMore by mutableStateOf<List<Long>>(emptyList())
        private set
    private var lastGuide = -1L

    /** Shows the guide at [edge] (null hides it), with a tick each time it lands on a new edge. */
    private fun guide(edge: Long?) {
        if (edge != null && edge != lastGuide) hapticTick++
        lastGuide = edge ?: -1L
        snapGuideUs = edge
        snapGuideMore = emptyList()
    }

    /**
     * The nearest edge to [us] within the snap distance: the timeline's start and end, the playhead (unless
     * [withPlayhead] is false) and both ends of every clip, except clip [exceptId] and, if given, the clips of lane
     * [exceptLane] (they are moving with the edit). Null if none is near, or the magnet is off.
     */
    private fun nearEdge(us: Long, exceptId: Long?, exceptLane: Int? = null, withPlayhead: Boolean = true, playhead: Long = playheadUs, reachPx: Float = snapPx): Long? {
        if (!snapEnabled || pxPerSec <= 0f) return null
        var best: Long? = null
        var bestD = (reachPx / pxPerSec * 1e6f).toLong()
        fun consider(e: Long) { val d = abs(e - us); if (e >= 0 && d < bestD) { bestD = d; best = e } }
        consider(0L)
        if (withPlayhead) consider(playhead)
        for (t in tracks) if (t.id != exceptLane) for (c in t.clips) {
            if (c.id != exceptId) { consider(c.startUs); consider(c.endUs) }
            // Beats and flags catch too; a clip's own stay where they are while its edges are pulled, so they count as well.
            for (b in c.beatTimes) consider(b)
        }
        for (m in markers) consider(m)
        return best
    }
    var drop by mutableStateOf<DropTarget?>(null)
        private set
    /** O que vem de fora (caixa de mídia ou cenas), para a timeline desenhar no formato real do clip. */
    var dropClip by mutableStateOf<Clip?>(null)
        private set
    var dropMedia by mutableStateOf<MediaAsset?>(null)
        private set
    /** Onde o dedo pegou o clip segurado (0: início, 1: fim): o shape compacto fica embaixo do dedo. */
    var heldGrabFrac by mutableFloatStateOf(0.5f)
        private set
    /** O tempo sob o dedo ao arrastar de fora, para o shape ficar embaixo dele. */
    var dropFingerUs by mutableStateOf<Long?>(null)
        private set

    /** Bumped when a dragged clip clicks into a slot (snap, new lane): the UI answers with a light tick. */
    var hapticTick by mutableIntStateOf(0)
        private set
    /** Bumped when a drag is completed: the UI answers with a firmer confirmation. */
    var confirmTick by mutableIntStateOf(0)
        private set
    /** -1 or 1 while the left or right edge of the selected clip is being trimmed, else 0. */
    var trimSide by mutableIntStateOf(0)
        private set
    /** The clip whose beats are being marked; null when the panel is shut. */
    var beatsClipId by mutableStateOf<Long?>(null)
        private set
    /** How fast the timeline plays: 1, or half while marking beats by ear. */
    var playRate by mutableFloatStateOf(1f)
        private set
    private var lastDropLane = Int.MIN_VALUE
    private var lastDropSlot = -1L

    var mutedTracks by mutableStateOf<Set<Int>>(emptySet())
        private set
    var hiddenTracks by mutableStateOf<Set<Int>>(emptySet())
        private set
    var lockedTracks by mutableStateOf<Set<Int>>(emptySet())
        private set
    /** Lanes no modo colado/Ripple. As demais estão em Free. Guardado por projeto, neste aparelho. */
    var gluedTracks by mutableStateOf<Set<Int>>(emptySet())
        private set
    /** A V0 está colada (Ripple original). */
    val v0Ripple: Boolean get() = V0 in gluedTracks
    fun isGlued(trackId: Int) = trackId in gluedTracks

    private fun saveGlued() {
        val pid = projectId ?: return
        getApplication<Application>().getSharedPreferences("timeline", 0).edit()
            .putStringSet("glued_$pid", gluedTracks.map { it.toString() }.toSet()).apply()
    }

    private fun loadGlued(pid: String) {
        val p = getApplication<Application>().getSharedPreferences("timeline", 0)
        // Projeto sem registro: segue a escolha antiga da V0, se havia.
        gluedTracks = p.getStringSet("glued_$pid", null)?.mapNotNull { it.toIntOrNull() }?.toSet()
            ?: if (p.getBoolean("v0Ripple", false)) setOf(V0) else emptySet()
    }
    /** O espaço vazio selecionado (toque num vão da faixa). */
    var selectedGap by mutableStateOf<Gap?>(null)
        private set
    /** Video layers that currently have a clip under the playhead. */
    val trackVisible = mutableStateMapOf<Int, Boolean>()
    /** Which of a lane's two players is the one on screen. */
    val layerActive = mutableStateMapOf<Int, Int>()

    /** Scrub proxy file per asset id, once built. */
    var proxies by mutableStateOf<Map<Int, String>>(emptyMap())
        private set
    /** Playback proxy per asset id. Playback uses these; the original shows only while paused. */
    var playProxies by mutableStateOf<Map<Int, String>>(emptyMap())
        private set
    /** The proxy job running right now: asset id (-1 when idle), kind and percent. */
    var jobAssetId by mutableIntStateOf(-1)
        private set
    var jobKind by mutableStateOf<ProxyBuilder.Kind?>(null)
        private set
    var jobPercent by mutableIntStateOf(0)
        private set
    /** Proxy jobs being tried again, with the attempt number; they always finish in the end, nothing is given up. */
    private var retrying by mutableStateOf<Map<Pair<Int, ProxyBuilder.Kind>, Int>>(emptyMap())

    /** Files still being analysed, or that could not be read. */
    class ImportItem(val key: String, val name: String, val failed: Boolean)
    var importQueue by mutableStateOf<List<ImportItem>>(emptyList())
        private set

    /** True while the preview shows the proxy scrub frame instead of the full-quality players. */
    var showProxy by mutableStateOf(false)
        private set
    var overlayAspect by mutableFloatStateOf(16f / 9f)
        private set

    private val main = Handler(Looper.getMainLooper())
    val thumbs = ThumbnailCache(app)
    val waves = WaveformCache(app)
    val scrub = ScrubDecoder { path ->
        main.post {
            if (proxyActive) showProxy = true
        }
    }

    /** The clip whose frame the scrub picture is showing now (for its grade), set with its shape. */
    var scrubClip by mutableStateOf<Clip?>(null)
        private set

    /** Asks the scrub decoder for [path] at [sourceUs]; its shape and look follow once its frame is on screen. */
    /**
     * Asks the scrub decoder for [path] at [sourceUs], and gives the scrub picture that clip's shape, place and look. The
     * picture view itself holds a new shape back until that clip's first frame is on it (see GradedVideoView).
     */
    private fun scrubShow(path: String, sourceUs: Long, aspect: Float, tf: Tf, clip: Clip?) {
        overlayAspect = aspect
        scrubTf = tf
        scrubClip = clip
        scrub.show(path, sourceUs, aspect)
    }
    private val layers = HashMap<Int, LayerPlayer>()

    /**
     * Shows the original file's frame while paused. Playback runs from proxies, so when the playhead
     * comes to rest this player loads the full-resolution frame of the picture on top and covers them.
     */
    val still: ExoPlayer = ExoPlayer.Builder(app)
        // It only ever shows one frame of an original, which can run at hundreds of megabits a second: a short,
        // small read-ahead is all it needs, and the default (sized for streaming) would hold a huge amount of it.
        .setLoadControl(
            androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(500, 1_000, 100, 100)
                .setTargetBufferBytes(24 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
        )
        .build().apply {
        volume = 0f
        setSeekParameters(SeekParameters.EXACT)
        addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                // A file that cannot be seeked (some fragmented MP4s) would only ever show its first frame
                // here, so for those the proxy frame is left in place.
                if (stillWanted && isCurrentMediaItemSeekable) {
                    if (!stillVisible) android.util.Log.d("PlayProbe", "STILL shown after ${(System.nanoTime() - stillAskedAt) / 1_000_000}ms ${stillSource?.substringAfterLast('/')}")
                    stillVisible = true
                }
                // Found one: make it a seekable copy, so from now on the original can be shown here.
                if (!isCurrentMediaItemSeekable) assets.values.firstOrNull { it.uri == stillSource }?.let { proxyBuilder.makeSeekable(it) }
            }
        })
    }
    var stillVisible by mutableStateOf(false)
        private set

    /**
     * Lanes whose picture at rest is the original's frame instead of the proxy's: trackId to the frame it shows. Set
     * one lane at a time as the frames arrive; cleared the moment anything moves.
     */
    var restReady by mutableStateOf<Map<Int, String>>(emptyMap())
        private set
    private val restExec = Executors.newSingleThreadExecutor { r -> Thread(r, "rest-frames").apply { priority = Thread.NORM_PRIORITY - 1 } }
    @Volatile private var restGen = 0
    private var restKey: String? = null
    private val restLater = Runnable { refineRest() }
    private var restTries = 0
    /** Lanes whose native frame is already being fetched in this pause. */
    private val restQueued = HashSet<Int>()
    /** Decode the exact frames for [refineRest]: two at a time, each worker with its own decoder. */
    private val restExec2 = Executors.newSingleThreadExecutor { r -> Thread(r, "rest-frames-2").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val grabbers = listOf(ExactFrameGrabber(app), ExactFrameGrabber(app))
    private val REST_WORKERS = 1
    private var stillWanted = false
    private var stillSource: String? = null
    private var stillLoaded: String? = null
    private var stillAskedAt = 0L
    // A plain split leaves two clips that continue straight on in the same file. For playback they are
    // one piece, so there is nothing to hand over at the split. Cached per clip list.
    private val joined = HashMap<Int, Pair<List<Clip>, List<Clip>>>()

    private var playStamp: Pair<List<Track>, Set<Int>>? = null
    private var playList: List<Track> = emptyList()

    /**
     * The lanes as they play: picture cuts under an adjustment layer's junction transition carry that
     * transition (see [withInheritedTransitions]). Worked out again only when the timeline or the hidden lanes change.
     */
    private fun playTracks(): List<Track> {
        val st = playStamp
        if (st == null || st.first !== tracks || st.second !== hiddenTracks) {
            playList = tracks.withInheritedTransitions(hiddenTracks)
            playStamp = tracks to hiddenTracks
        }
        return playList
    }

    /** [t] as it plays: the same lane with its inherited transitions filled in. */
    private fun played(t: Track): Track = playTracks().firstOrNull { it.id == t.id } ?: t

    /** The transition this clip plays with but does not own (inherited from an adjustment junction). */
    fun inheritedTransition(c: Clip): Fx? =
        if (c.transition != null || c.isAdjustment) null
        else playTracks().firstNotNullOfOrNull { t -> t.clips.firstOrNull { it.id == c.id }?.transition }

    /** Tapping a cut marker edits the transition that plays there: an inherited one belongs to
     *  the adjustment clip starting at the cut, not to the picture clip under it. */
    fun junctionTarget(clipId: Long): Long {
        val l = locate(clipId) ?: return clipId
        if (l.clip.transition != null || l.clip.isAdjustment) return clipId
        if (inheritedTransition(l.clip) == null) return clipId
        return tracks.firstNotNullOfOrNull { t ->
            t.clips.firstOrNull { it.isAdjustment && it.startUs == l.clip.startUs && it.transition != null }?.id
        } ?: clipId
    }
    private val proxyBuilder = ProxyBuilder(app, { id, kind, path ->
        // A job queued for another project can finish after switching; its file must belong to this asset.
        val mine = assets[id]?.let { path.contains("${it.uri.hashCode().toUInt()}_${it.durationUs}") } == true
        if (!mine) Unit
        else if (kind == ProxyBuilder.Kind.SEEKABLE) {
            seekables = seekables + (id to path)
            stillLoaded = null
            updateStill()
        } else if (kind == ProxyBuilder.Kind.SCRUB) {
            retrying = retrying - (id to kind)
            proxies = proxies + (id to path)
            // A clip that was waiting for any proxy at all can play now.
            if (id !in playProxies) syncLayers(true)
        }
        else {
            retrying = retrying - (id to kind)
            playProxies = playProxies + (id to path)
            syncLayers(true)
        }
    }, { id, kind, percent ->
        val wasBusy = jobAssetId != -1
        jobAssetId = id
        jobKind = kind
        jobPercent = percent
        // When the last proxy is done, the parked players and the full-quality still come back.
        if (wasBusy && id == -1) syncLayers(true)
    }, { id, kind, attempt, _ -> retrying = retrying + ((id to kind) to attempt) }, { releaseIdleCodecs() })

    /**
     * The proxy builder could not get a hardware codec: the editor lets go of the ones it is not using at this moment
     * (players parked on clips that are not on screen, and the still of the original while it is hidden). They are
     * opened again when needed.
     */
    private fun releaseIdleCodecs() {
        layers.values.forEach { it.releaseIdle() }
        restExec.execute { grabbers[0].close() }
        restExec2.execute { grabbers[1].close() }
        if (!stillVisible) {
            still.stop()
            stillLoaded = null
        }
    }

    private val projects = Projects(app)
    private var store: ProjectStore? = null

    /** The open project, or null on the dashboard. */
    var projectId by mutableStateOf<String?>(null)
        private set
    var meta by mutableStateOf(ProjectMeta(ProjectMeta.defaultName(), System.currentTimeMillis()))
        private set
    var projectList by mutableStateOf<List<ProjectSummary>>(emptyList())
        private set
    private val saver = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val undo = ArrayDeque<List<Track>>()
    private val redo = ArrayDeque<List<Track>>()
    private var nextClipId = 1L
    private var nextTrackId = 1
    private var scrubbing = false
    private var proxyActive = false
    private var lastFrameNanos = 0L
    private var startHoldUntil = 0L

    private var trimOrig: Located? = null
    private var trimLeft = false
    private var trimOrigPlayhead = 0L
    private var trimBefore: List<Track>? = null
    private var trimLinkedOrig: List<Located> = emptyList()
    private var trimProxy: String? = null
    private var moveOrig: Located? = null

    val totalUs: Long get() = tracks.maxOfOrNull { it.endUs } ?: 0L
    /** The project's frame rate, chosen when it was created: timecodes and frame steps follow it. */
    val fps: Float get() = meta.fps
    /** The asset whose picture is on top at the playhead. */
    val currentAsset: MediaAsset? get() = topVideoAt(playheadUs)?.let { assets[it.clip.assetId] }

    fun layer(id: Int): LayerPlayer? = layers[id]

    /** The player showing the picture on top right now, for the frame-rate meter. */
    fun topPlayer(): ExoPlayer? = topVideoAt(playheadUs)?.let { layers[it.trackId]?.shownPlayer }

    fun labelOf(trackId: Int): String = tracks.firstOrNull { it.id == trackId }?.name ?: ""

    /** The name a newly created lane of this kind would get: one past the highest in use. */
    fun nextName(video: Boolean, among: List<Track> = tracks): String {
        val n = (among.filter { it.video == video }.mapNotNull { it.name.drop(1).toIntOrNull() }.maxOrNull() ?: 0) + 1
        return (if (video) "V" else "A") + n
    }

    /** The name a new adjustment lane would get: ADJ1, ADJ2… */
    fun nextAdjustmentName(among: List<Track> = tracks): String {
        val n = (among.filter { it.adjustment }.mapNotNull { it.name.removePrefix("ADJ").toIntOrNull() }.maxOrNull() ?: 0) + 1
        return "ADJ" + n
    }

    /** The project's frame grid: adjustment layers are made and trimmed on it. */
    fun frameGrid(): FrameGrid = FrameGrid(fps)

    /** How many project frames [c] lasts, rounded: an 8-frame adjustment layer reads 8. */
    fun framesOf(c: Clip): Long = frameGrid().frames(c.durationUs).coerceAtLeast(1L)

    fun locate(clipId: Long): Located? {
        for (t in tracks) t.clips.firstOrNull { it.id == clipId }?.let { return Located(t.id, it, it.startUs) }
        return null
    }

    /** Rule 1: the highest video layer that is not hidden and has a clip at [us]. */
    private fun topVideoAt(us: Long): Located? {
        for (t in tracks.asReversed()) {
            if (!t.video || t.id in hiddenTracks) continue
            t.clipAt(us)?.takeIf { it.assetId >= 0 }?.let { return Located(t.id, it, it.startUs) }
        }
        return null
    }

    /** The built-in Black picture, for filling a stretch of the frame with nothing. Created once on disk. */
    private fun blackUri(): String {
        val f = File(getApplication<Application>().filesDir, "black.png")
        if (!f.exists()) {
            val b = android.graphics.Bitmap.createBitmap(320, 180, android.graphics.Bitmap.Config.ARGB_8888)
            b.eraseColor(android.graphics.Color.BLACK)
            f.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        return Uri.fromFile(f).toString()
    }

    private fun withBlack(pool: Map<Int, MediaAsset>, uri: String): Map<Int, MediaAsset> {
        if (pool.values.any { it.uri == uri }) return pool
        val id = (pool.keys.maxOrNull() ?: 0) + 1
        return pool + (id to MediaAsset(id, uri, "Black", MediaProbe.PICTURE_US, 320, 180, 30f, false, false, "image/png"))
    }

    init {
        apply(tracks, save = false)
        refreshProjects()
    }

    // ---- projects ------------------------------------------------------------------

    init {
        // Once at start: reclaim proxies and waveforms of media no project uses any more.
        viewModelScope.launch(Dispatchers.IO) { runCatching { projects.cleanCaches() } }
    }

    fun refreshProjects() {
        viewModelScope.launch {
            projectList = withContext(Dispatchers.IO) { runCatching { projects.list() }.getOrDefault(emptyList()) }
            projectsLoaded = true
        }
    }

    private var projectsLoaded = false

    /**
     * False while the app gets ready at launch: the preview's shaders, the project list and the first covers. The
     * start-up screen shows meanwhile, so everything after it is smooth.
     */
    var startupReady by mutableStateOf(false)
        private set
    /** How far getting ready is, 0..1, for the start-up screen. */
    var startupProgress by mutableFloatStateOf(0f)
        private set

    init {
        viewModelScope.launch {
            val t0 = android.os.SystemClock.uptimeMillis()
            fun elapsed() = android.os.SystemClock.uptimeMillis() - t0
            while (!projectsLoaded && elapsed() < 6000) { startupProgress = 0.15f; kotlinx.coroutines.delay(16) }
            startupProgress = 0.35f
            // The covers the screen will show first.
            val covers = projectList.take(8).mapNotNull { it.cover }
            covers.forEach { thumbs.get(it, 0L) }
            while (elapsed() < 8000) {
                val got = covers.count { thumbs.has(it, 0L) }
                // The start never waits for the grade shaders: they are made in the background, and the preview shows
                // the plain picture until they are ready.
                startupProgress = 0.35f + 0.65f * (if (covers.isEmpty()) 1f else got / covers.size.toFloat())
                if (got == covers.size) break
                // Covers that cannot be read do not hold up the start for long.
                if (elapsed() > 1500) break
                kotlinx.coroutines.delay(30)
            }
            startupProgress = 1f
            kotlinx.coroutines.delay(120)
            startupReady = true
        }
    }

    /** Starts a project with the settings from the new-project sheet, and opens it. */
    fun createProject(settings: ProjectMeta) {
        viewModelScope.launch {
            val name = settings.name.trim().take(ProjectMeta.MAX_NAME).ifEmpty { ProjectMeta.defaultName() }
            val id = withContext(Dispatchers.IO) { projects.create(settings.copy(name = name, created = System.currentTimeMillis())) }
            openProject(id)
        }
    }

    /**
     * Media shared to Graden from a gallery or file manager: kept in the app's own storage (a share's permission ends
     * with it), then a new project in the shape of the first picture, with everything shared laid on the timeline.
     */
    fun openShared(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            while (!startupReady) kotlinx.coroutines.delay(50)
            tell(if (uris.size == 1) "Opening shared media…" else "Opening ${uris.size} shared files…")
            val files = withContext(Dispatchers.IO) {
                val dir = File(app.filesDir, "shared").apply { mkdirs() }
                uris.mapNotNull { u ->
                    runCatching {
                        val name = MediaProbe.displayName(app, u).replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "media" }
                        val f = File(dir, "${System.currentTimeMillis()}_$name")
                        app.contentResolver.openInputStream(u)!!.use { i -> f.outputStream().use { i.copyTo(it, 1 shl 20) } }
                        Uri.fromFile(f)
                    }.onFailure { android.util.Log.w("Graden", "shared file not read", it) }.getOrNull()
                }
            }
            if (files.isEmpty()) { tell("Couldn't read the shared media"); return@launch }
            val first = withContext(Dispatchers.IO) { files.firstNotNullOfOrNull { u -> MediaProbe.probe(app, u)?.takeIf { !it.isAudio && it.width > 0 } } }
            var meta = ProjectMeta(ProjectMeta.defaultName(), System.currentTimeMillis())
            if (first != null) {
                // The project takes the media's own shape and size (short side up to 4K's), and a video's frame rate.
                val w = first.width; val h = first.height
                val short = minOf(w, h).coerceAtMost(2160)
                val scale = short.toFloat() / minOf(w, h)
                meta = ProjectMeta.custom(meta.copy(shortSide = short), (w * scale).toInt() / 2 * 2, (h * scale).toInt() / 2 * 2)
                if (!first.isImage && first.fps in 1f..240f) meta = meta.copy(fps = first.fps)
            }
            val id = withContext(Dispatchers.IO) { projects.create(meta) }
            openProject(id)
            while (projectId != id) kotlinx.coroutines.delay(30)
            val before = assets.keys
            import(files)
            importJobs.lastOrNull()?.join()
            importOpen = false
            files.forEach { u -> assets.values.firstOrNull { it.uri == u.toString() && it.id !in before }?.let(::addAsset) }
            selectedClipId = null
        }
    }

    /** Opens a project: everything comes back as it was left, including zoom, lanes and playhead. */
    fun openProject(id: String) {
        if (projectId != null) closeProject()
        viewModelScope.launch {
            val st = projects.store(id)
            val black = withContext(Dispatchers.IO) { runCatching { blackUri() }.getOrNull() }
            val loaded = withContext(Dispatchers.IO) { st.load() } ?: return@launch
            if (copied == null) copied = withContext(Dispatchers.IO) { runCatching { ProjectStore(clipboardDir).load() }.getOrNull() }
            if (copiedStyle == null) copiedStyle = withContext(Dispatchers.IO) {
                runCatching { TransformPreset.fromJson(org.json.JSONObject(styleFile.readText())) }.getOrNull()
            }
            store = st
            meta = loaded.meta
            // Nothing carries over from the previous project.
            undo.clear()
            redo.clear()
            withContext(Dispatchers.IO) { runCatching { st.loadHistory() }.getOrNull() }?.let { (u, r) ->
                undo.addAll(u)
                redo.addAll(r)
            }
            selectedClipId = null
            importQueue = emptyList()
            importOpen = false
            importSession = emptyList()
            importRevived.clear()
            proxies = emptyMap()
            playProxies = emptyMap()
            proxyWanted = emptySet()
            DeviceProfiler.wantedProxies = emptySet()
            seekables = emptyMap()
            retrying = emptyMap()
            clearDrop()
            fxTarget = null
            transformClipId = null
            assets = if (black != null) withBlack(loaded.assets, black) else loaded.assets
            folders = loaded.folders
            stopSelecting()
            mediaFolder = FOLDER_ALL
            loadWanted(id)
            probeColours()
            assets.values.filter { !it.offline }.forEach {
                proxyBuilder.enqueue(it)
                waves.request(it)
            }
            fillFileInfo()
            nextClipId = (loaded.tracks.flatMap { it.clips }.maxOfOrNull { maxOf(it.id, it.link) } ?: 0L) + 1
            nextTrackId = (loaded.tracks.maxOfOrNull { it.id } ?: 0) + 1
            val ui = loaded.ui
            _pxPerSec = if (ui.pxPerSec > 0f) ui.pxPerSec else _pxPerSec
            _laneScale = ui.laneScale.coerceIn(0.5f, 2.2f)
            _snap = ui.snap
            mutedTracks = ui.muted
            hiddenTracks = ui.hidden
            lockedTracks = ui.locked
            loadGlued(id)
            laneScroll = 0f
            playheadUs = ui.playheadUs
            markers = ui.markers
            markerNames = ui.markerNames
            apply(loaded.tracks, save = false)
            projectId = id
            if (offlineAssets.isNotEmpty()) tell("${offlineAssets.size} media offline: relink them in the media box")
        }
    }

    /** Back to the dashboard. The project is written first. */
    fun closeProject() {
        pause()
        flush()
        main.removeCallbacks(saveHistoryLater)
        saveHistoryLater.run()
        store = null
        projectId = null
        mediaBoxOpen = false
        importJobs.forEach { it.cancel() }
        importJobs.clear()
        importOpen = false
        importSession = emptyList()
        notice = null
        closeColor()
        reverseJobs.values.forEach { it.cancel() }
        reverseJobs.clear()
        reversing = emptyMap()
        apply(listOf(Track(V0, true, emptyList())), save = false)
        refreshProjects()
    }

    /** Applies settings changed from the editor's project settings sheet. */
    fun updateMeta(m: ProjectMeta) {
        meta = m.copy(name = m.name.trim().take(ProjectMeta.MAX_NAME).ifEmpty { meta.name }, created = meta.created)
        save()
    }

    /**
     * For the "Centre" setting: how much to enlarge lane [t]'s picture beyond "fit" so the clip under the
     * playhead shows at its own pixel size against the timeline resolution. 1 for every other setting.
     */
    fun centreScale(t: Track): Float = t.clipAt(playheadUs)?.let(::centreScaleOf) ?: 1f

    fun centreScaleOf(c: Clip): Float {
        if (meta.scaling != "Centre") return 1f
        val a = assets[c.assetId] ?: return 1f
        if (a.width <= 0 || a.height <= 0) return 1f
        return maxOf(a.width.toFloat() / meta.width, a.height.toFloat() / meta.height)
    }

    /** A timeline time as timecode at the project's frame rate. */
    fun tc(us: Long): String = timecode(us, fps)

    fun renameProject(name: String) {
        val n = name.trim().take(ProjectMeta.MAX_NAME).ifEmpty { ProjectMeta.defaultName() }
        meta = meta.copy(name = n)
        save()
    }

    /** Set to open the new-project sheet once the projects screen shows (e.g. from the end of an export). */
    var askNewProject by mutableStateOf(false)

    /** Renames a project from the projects screen. */
    fun renameProjectById(id: String, name: String) {
        val n = name.trim().take(ProjectMeta.MAX_NAME).ifEmpty { return }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { projects.rename(id, n) } }
            refreshProjects()
        }
    }

    /** 0..1 while a project is being exported or imported as a .graden file; null otherwise. */
    var bundleProgress by mutableStateOf<Float?>(null)
    var bundleMessage by mutableStateOf<String?>(null)

    var bundleLight by mutableStateOf(false)

    /** Writes project [id] (the open one when null) to [uri] as a .graden file; [includeMedia] false = light bundle. */
    fun exportProjectBundle(id: String?, uri: android.net.Uri, includeMedia: Boolean = true) {
        val pid = id ?: projectId ?: return
        if (id == null) flush()
        viewModelScope.launch {
            bundleLight = !includeMedia
            bundleProgress = 0f
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "w")!!.use { o -> projects.exportBundle(pid, o, includeMedia) { p -> bundleProgress = p } }
                }.isSuccess
            }
            bundleProgress = null
            bundleMessage = if (ok) "Project exported" else "Couldn't export the project"
        }
    }

    var relinkBusy by mutableStateOf(false)
        private set

    /**
     * Religa mídia offline aos arquivos escolhidos. [only] = um asset específico (usa o primeiro arquivo, sem exigir
     * que bata); null = casa todos por nome + bytes + duração. O asset é atualizado (mesmo id), nunca recriado.
     */
    fun relink(uris: List<Uri>, only: Int? = null) {
        val pid = projectId ?: return
        if (uris.isEmpty() || relinkBusy) return
        val app = getApplication<Application>()
        val wanted = relinkable.filter { only == null || it.id == only }
        // Mídias idênticas contam como uma só; as gêmeas são mescladas depois.
        val leaders = if (only != null) wanted else Relink.groups(wanted).map { it.first() }
        viewModelScope.launch {
            relinkBusy = true
            val done: Map<Int, String> = withContext(Dispatchers.IO) {
                val files = Relink.read(app, uris)
                val pairs: Map<Int, RelinkCandidate> =
                    if (only != null) leaders.firstOrNull()?.let { a -> files.firstOrNull()?.let { mapOf(a.id to it) } } ?: emptyMap()
                    else Relink.match(leaders, files)
                pairs.mapNotNull { (id, f) ->
                    val a = assets[id] ?: return@mapNotNull null
                    runCatching { id to Relink.copyIn(app, pid, a, f.uri) }.getOrNull()
                }.toMap()
            }
            finishRelink(done, leaders.size)
        }
    }

    /** Resultado da busca por pasta, à espera de confirmação; e os que o usuário desmarcou. */
    var relinkPlan by mutableStateOf<RelinkPlan?>(null)
        private set
    var relinkSkip by mutableStateOf<Set<Int>>(emptySet())
        private set
    /** Grupos de mídias idênticas, à espera de "Merge" ou "Keep both". */
    var dupGroups by mutableStateOf<List<List<MediaAsset>>>(emptyList())
        private set

    fun toggleRelink(id: Int) { relinkSkip = if (id in relinkSkip) relinkSkip - id else relinkSkip + id }
    fun cancelRelinkPlan() { relinkPlan = null; relinkSkip = emptySet() }
    fun keepDuplicates() { dupGroups = emptyList() }

    /** Procura as mídias offline numa pasta (e subpastas) e mostra o que achou, sem religar nada ainda. */
    fun relinkFromFolder(tree: Uri) {
        if (relinkBusy) return
        val app = getApplication<Application>()
        val groups = Relink.groups(relinkable)
        if (groups.isEmpty()) return
        viewModelScope.launch {
            relinkBusy = true
            val plan = withContext(Dispatchers.IO) {
                val leaders = groups.map { it.first() }
                val found = Relink.match(leaders, Relink.scan(app, tree, leaders))
                RelinkPlan(
                    matches = groups.filter { it.first().id in found }.map { g -> RelinkMatch(g.first(), g.drop(1), found.getValue(g.first().id)) },
                    missing = leaders.filter { it.id !in found },
                    total = groups.size,
                )
            }
            relinkBusy = false
            relinkSkip = emptySet()
            relinkPlan = plan
        }
    }

    /** Religa os casamentos que continuam marcados. */
    fun applyRelink() {
        val pid = projectId ?: return
        val plan = relinkPlan ?: return
        val chosen = plan.matches.filter { it.asset.id !in relinkSkip }
        cancelRelinkPlan()
        if (chosen.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            relinkBusy = true
            val done: Map<Int, String> = withContext(Dispatchers.IO) {
                chosen.mapNotNull { m -> runCatching { m.asset.id to Relink.copyIn(app, pid, m.asset, m.file.uri) }.getOrNull() }.toMap()
            }
            finishRelink(done, plan.total)
        }
    }

    private fun finishRelink(done: Map<Int, String>, asked: Int) {
        if (done.isNotEmpty()) {
            assets = assets.mapValues { (id, a) -> done[id]?.let { a.copy(uri = it, offline = false) } ?: a }
            assets.values.filter { it.id in done }.forEach { proxyBuilder.enqueue(it); waves.request(it) }
            refreshPlayers()
            save()
        }
        relinkBusy = false
        val left = asked - done.size
        tell(if (done.isEmpty()) "No file matched" else "${done.size} relinked" + if (left > 0) ", $left still offline" else "")
        dupGroups = duplicateGroups(done.keys)
    }

    /** Grupos de mídias idênticas ligadas a este relink: tocadas por ele ([touched]) ou ainda offline. */
    private fun duplicateGroups(touched: Set<Int>): List<List<MediaAsset>> =
        assets.values.filter { !isBuiltIn(it) && !it.isReversed && !it.isRaw }
            .groupBy { Relink.dupKey(it) }.values
            .filter { g -> g.size > 1 && g.any { it.id in touched || it.offline } }

    /** Mescla cada grupo: fica a que já está online (ou a de menor id); os clipes das outras passam para ela. */
    fun mergeDuplicates() {
        val groups = dupGroups
        dupGroups = emptyList()
        val remap = HashMap<Int, Int>()
        for (g in groups) {
            val keep = g.sortedWith(compareBy<MediaAsset>({ it.offline }, { it.id })).first()
            g.filter { it.id != keep.id }.forEach { remap[it.id] = keep.id }
        }
        if (remap.isEmpty()) return
        fun fix(ts: List<Track>) = ts.map { t -> t.copy(clips = t.clips.map { c -> remap[c.assetId]?.let { c.copy(assetId = it) } ?: c }) }
        // Desfazer/refazer também apontam para os assets antigos: sem isso, um "undo" traria clipes sem mídia.
        val u = undo.map { fix(it) }; undo.clear(); undo.addAll(u)
        val r = redo.map { fix(it) }; redo.clear(); redo.addAll(r)
        assets = assets.filterKeys { it !in remap }.mapValues { (_, a) -> remap[a.reverseOf]?.let { a.copy(reverseOf = it) } ?: a }
        apply(fix(tracks), save = false)
        save()
        tell("${remap.size} duplicate media merged")
    }

    /** Opens a .graden file as a new project. */
    fun importProjectBundle(uri: android.net.Uri) {
        viewModelScope.launch {
            bundleProgress = 0f
            val id = withContext(Dispatchers.IO) { runCatching { getApplication<Application>().contentResolver.openInputStream(uri)!!.use { projects.importBundle(it) } }.getOrNull() }
            bundleProgress = null
            bundleMessage = if (id != null) "Project imported" else "That file isn't a Graden project"
            refreshProjects()
        }
    }

    /** Copies a project, as "<name> copy", next to it. */
    fun duplicateProject(id: String) {
        val src = projectList.firstOrNull { it.id == id } ?: return
        val n = (src.meta.name.take(ProjectMeta.MAX_NAME - 5) + " copy").take(ProjectMeta.MAX_NAME)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { projects.duplicate(id, n) } }
            refreshProjects()
        }
    }

    fun deleteProject(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                projects.delete(id)
                runCatching { projects.cleanCaches() }
            }
            refreshProjects()
        }
    }

    // ---- media pool ----------------------------------------------------------------

    class Status(val text: String, val percent: Int?, val ready: Boolean)

    /** Where [a] is in the import pipeline, for the media window. */
    fun statusOf(a: MediaAsset): Status {
        if (a.offline) return Status("Offline", null, true)
        if (a.isAudio) return Status("Ready · audio", null, true)
        if (a.isImage) return Status("Ready · picture", null, true)
        val side = DeviceProfiler.proxyShortSide(a.tier)
        if (jobAssetId == a.id) {
            val what = if (jobKind == ProxyBuilder.Kind.SCRUB) "Scrub proxy" else "Edit proxy ${side}p"
            return Status("$what $jobPercent%", jobPercent, false)
        }
        retrying[a.id to ProxyBuilder.Kind.PLAY]?.let { return Status("Edit proxy · retrying (try ${it + 1})", null, false) }
        retrying[a.id to ProxyBuilder.Kind.SCRUB]?.let { return Status("Scrub proxy · retrying (try ${it + 1})", null, false) }
        val scrubDone = a.id in proxies
        val playDone = !DeviceProfiler.needsPlayProxy(a) || a.id in playProxies
        return when {
            !scrubDone || !playDone -> Status("Queued", null, false)
                        else -> Status(if (DeviceProfiler.needsPlayProxy(a)) "Ready · edit proxy ${side}p" else "Ready · scrub proxy", null, true)
        }
    }

    /**
     * The import window: the files picked together, shown with their proxies being made until every one is ready to
     * edit. Closing it early cancels the files that are not finished.
     */
    var importOpen by mutableStateOf(false)
    var importSession by mutableStateOf<List<Int>>(emptyList())
    private val importJobs = mutableListOf<kotlinx.coroutines.Job>()

    /** Every file in the import window is read and has its proxies. */
    val importFinished: Boolean
        get() = importQueue.none { !it.failed } && importSession.all { id -> assets[id]?.let { statusOf(it).ready } ?: true }

    /** All done: the window closes and the media box opens, ready to drag the new files onto the timeline. */
    fun finishImport() {
        // The list stays while the window fades out; the next import starts a new one.
        importOpen = false
        importJobs.clear()
        if (importToTimeline && importSession.isNotEmpty()) {
            addAssets(importSession.filter { it !in importRevived }.mapNotNull { assets[it] })
            mediaBoxOpen = false
        } else mediaBoxOpen = true
    }

    /** Imported files go straight onto the timeline, in the order they were picked (remembered on this phone). */
    var importToTimeline by mutableStateOf(getApplication<Application>().getSharedPreferences("media", 0).getBoolean("toTimeline", false))
        private set
    fun chooseImportToTimeline(v: Boolean) { importToTimeline = v; getApplication<Application>().getSharedPreferences("media", 0).edit().putBoolean("toTimeline", v).apply() }

    /** How long a photo lasts when added (µs); its edges are dragged on the timeline to change that. */
    val photoUs = 3_000_000L

    /** Puts [list] one after another at the end of V0 (sounds on the first audio lane), as one undo step. */
    fun addAssets(all: List<MediaAsset>) {
        val list = all.filter { !it.offline }
        if (list.isEmpty() || V0 in lockedTracks) return
        var ts = tracks
        var last: Long? = null
        for (a in list) {
            val clip = Clip(nextClipId++, a.id, 0L, if (a.isImage) photoUs else a.durationUs)
            ts = if (a.isAudio) {
                val t = ts.filter { !it.video && it.id !in lockedTracks }.minByOrNull { it.id }
                val at = t?.endUs ?: 0L
                insert(ts, clip, t?.id ?: NEW_AUDIO, false, at)
            } else insert(ts, clip, V0, true, ts.first { it.id == V0 }.endUs)
            last = clip.id
        }
        commit(ts)
        selectedClipId = last
        tell("${list.size} added to the timeline")
    }

    /** Closing the import window early: files still being read or made into proxies are not imported. */
    fun cancelImport() {
        importJobs.forEach { it.cancel() }
        importJobs.clear()
        importQueue = importQueue.filter { it.failed }
        val unfinished = importSession.filter { id -> id !in importRevived && assets[id]?.let { !statusOf(it).ready } ?: false }.toSet()
        dropAssets(unfinished)
        importOpen = false
        importSession = emptyList()
        mediaBoxOpen = true
    }

    /** The built-in Black picture: part of every project, so it cannot be deleted. */
    // Asked for every tile on every frame: compare against the path, never touch the disk here.
    private val blackPath by lazy { Uri.fromFile(File(getApplication<Application>().filesDir, "black.png")).toString() }
    fun isBuiltIn(a: MediaAsset) = a.uri == blackPath

    /** Mídias deste projeto cujo arquivo não está no aparelho. */
    val offlineAssets: List<MediaAsset> get() = assets.values.filter { it.offline }
    /** As que o usuário pode religar (cópias reversas e RAW desenvolvido não são arquivos dele). */
    val relinkable: List<MediaAsset> get() = offlineAssets.filter { !it.isReversed && !it.isRaw }
    /** Há clipes de mídia (não texto) apontando para um arquivo offline. */
    val hasOfflineClips: Boolean
        get() = offlineAssets.isNotEmpty() && tracks.any { t -> t.clips.any { c -> !c.isCaption && assets[c.assetId]?.offline == true } }

    // ---- media folders -------------------------------------------------------------------------------------

    /** This project's media box folders, in the order they were made. */
    var folders by mutableStateOf<List<MediaFolder>>(emptyList())
        private set
    /** What the media box shows: [FOLDER_ALL], [FOLDER_ROOT] (files in no folder) or a folder's id. */
    var mediaFolder by mutableStateOf(FOLDER_ALL)

    /** The media box as a grid of tiles (false) or a list of rows (true); kept for next time. */
    var mediaList by mutableStateOf(app.getSharedPreferences("media", 0).getBoolean("list", false))
        private set
    fun chooseMediaList(v: Boolean) { mediaList = v; getApplication<Application>().getSharedPreferences("media", 0).edit().putBoolean("list", v).apply() }

    /** Selection mode: files ticked to be moved to a folder or removed together. */
    var selecting by mutableStateOf(false)
        private set
    private var mediaSelected by mutableStateOf<Set<Int>>(emptySet())
    /** The ticked files that still exist. */
    val picked: Set<Int> get() = mediaSelected.filterTo(HashSet()) { it in assets }
    fun startSelecting() { selecting = true; mediaSelected = emptySet() }
    fun stopSelecting() { selecting = false; mediaSelected = emptySet() }
    fun toggleSelected(id: Int) { mediaSelected = if (id in mediaSelected) mediaSelected - id else mediaSelected + id }
    fun selectOnly(ids: Set<Int>) { mediaSelected = ids }

    /** Removes the ticked files from the project, with their clips. */
    fun removeSelected() {
        val ids = picked.filter { id -> assets[id]?.let { !isBuiltIn(it) } == true }.toSet()
        stopSelecting()
        if (ids.isEmpty()) return
        val kept = removeMedia(ids)
        tell((if (ids.size == 1) "1 file removed" else "${ids.size} files removed") + if (kept > 0) " · clips kept offline" else "")
    }

    /** Whether [a] is in the folder the media box shows. */
    fun inMediaFolder(a: MediaAsset): Boolean = when (mediaFolder) {
        FOLDER_ALL -> true
        FOLDER_ROOT -> a.folderId == null
        else -> a.folderId == mediaFolder
    }

    fun createFolder(name: String) {
        val clean = name.trim().take(40)
        if (clean.isEmpty()) return
        folders.firstOrNull { it.name.equals(clean, ignoreCase = true) }?.let { mediaFolder = it.id; return }
        val f = MediaFolder(java.util.UUID.randomUUID().toString(), clean)
        folders = folders + f
        mediaFolder = f.id
        save()
        tell("Folder \"$clean\" created")
    }

    fun renameFolder(id: String, name: String) {
        val clean = name.trim().take(40)
        if (clean.isEmpty() || folders.none { it.id == id }) return
        folders = folders.map { if (it.id == id) it.copy(name = clean) else it }
        save()
    }

    /** Removes the folder only: its files stay in the project and go back to Root. */
    fun deleteFolder(id: String) {
        if (folders.none { it.id == id }) return
        assets = assets.mapValues { (_, a) -> if (a.folderId == id) a.copy(folderId = null) else a }
        folders = folders.filterNot { it.id == id }
        if (mediaFolder == id) mediaFolder = FOLDER_ALL
        save()
        tell("Folder removed · its files are in Root")
    }

    /** Files the given assets into [folderId] (null: Root). */
    fun moveToFolder(ids: Set<Int>, folderId: String?) {
        if (ids.isEmpty()) return
        val target = if (folderId == null) null else folders.firstOrNull { it.id == folderId } ?: return
        assets = assets.mapValues { (id, a) -> if (id in ids && !isBuiltIn(a)) a.copy(folderId = folderId) else a }
        save()
        tell(if (target == null) "Moved to Root" else "Moved to ${target.name}")
    }

    // ---- the media box: sections, order, and the media of other projects -----------------------------------

    /** The media box section shown: "All", "Video", "Text", "Images", "GIFs", "Audio" or "MCRAW". */
    var mediaTab by mutableStateOf("All")
    /** How the media box is ordered ([MEDIA_SORTS]); newest first unless changed (kept for next time). */
    var mediaSort by mutableIntStateOf(app.getSharedPreferences("media", 0).getInt("sort", 0))
        private set
    fun chooseMediaSort(i: Int) { mediaSort = i; getApplication<Application>().getSharedPreferences("media", 0).edit().putInt("sort", i).apply() }

    /** [items] in the media box's order. */
    fun <T> sortMedia(items: List<T>, asset: (T) -> MediaAsset): List<T> = when (mediaSort) {
        1 -> items.sortedWith(compareBy({ asset(it).dateMs }, { asset(it).id }))
        2 -> items.sortedBy { asset(it).name.lowercase() }
        3 -> items.sortedByDescending { asset(it).name.lowercase() }
        4 -> items.sortedByDescending { asset(it).bytes }
        5 -> items.sortedByDescending { asset(it).durationUs }
        else -> items.sortedWith(compareByDescending<T> { asset(it).dateMs }.thenByDescending { asset(it).id })
    }

    /** Whether [a] belongs in media box section [tab]. */
    fun inMediaTab(a: MediaAsset, tab: String) = when (tab) {
        "Video" -> !a.isAudio && !a.isImage && !a.isRaw
        "Images" -> a.isImage && !a.isGif
        "GIFs" -> a.isGif
        "Audio" -> a.isAudio
        "MCRAW" -> a.isRaw
        else -> true
    }

    /** Media of the other projects (their project's name, the file), for using here too; newest projects first. */
    var otherMedia by mutableStateOf<List<Pair<String, MediaAsset>>>(emptyList())
        private set

    /** Looks through the other projects for media this one hasn't got (each file once). */
    fun loadOtherMedia() {
        val here = projectId
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) {
                val black = runCatching { blackUri() }.getOrNull()
                val seen = HashSet<String>()
                projects.list().filter { it.id != here }.flatMap { p ->
                    val loaded = runCatching { projects.store(p.id).load() }.getOrNull() ?: return@flatMap emptyList()
                    loaded.assets.values.filter { !it.isReversed && !it.offline && it.uri != black && seen.add(it.raw ?: it.uri) }.map { p.meta.name to it }
                }
            }
            val mine = assets.values.filter { !it.offline }.map { it.raw ?: it.uri }.toSet()
            otherMedia = found.filter { (_, a) -> (a.raw ?: a.uri) !in mine }
        }
    }

    /** Brings [a] from another project into this one (its proxies are shared, so it is ready at once); this one's copy. */
    fun adopt(a: MediaAsset): MediaAsset {
        assets.values.firstOrNull { !it.offline && (it.raw ?: it.uri) == (a.raw ?: a.uri) }?.let { return it }
        reviveWith(a).firstOrNull()?.let { back ->
            otherMedia = otherMedia.filter { it.second.uri != a.uri }
            return back
        }
        val b = a.copy(id = (assets.keys.maxOrNull() ?: 0) + 1, folderId = null)
        assets = assets + (b.id to b)
        otherMedia = otherMedia.filter { it.second.uri != a.uri }
        proxyBuilder.enqueue(b)
        if (b.hdr) probeColours()
        waves.request(b)
        save()
        return b
    }

    /** Sizes and dates of media imported before they were kept, read now for sorting. */
    private fun fillFileInfo() {
        val app = getApplication<Application>()
        val missing = assets.values.filter { it.dateMs == 0L && !isBuiltIn(it) && !it.isReversed && !it.offline }
        if (missing.isEmpty()) return
        viewModelScope.launch {
            val info = withContext(Dispatchers.IO) { missing.associate { a -> a.id to MediaProbe.fileInfo(app, Uri.parse(a.raw ?: a.uri)) } }
            assets = assets.mapValues { (id, a) -> info[id]?.let { (b, d) -> a.copy(bytes = b, dateMs = d.takeIf { it > 0 } ?: 1L) } ?: a }
            save()
        }
    }

    /** How far [a] is through its import, 0 to 1: both proxies counted as one step. */
    fun importProgress(a: MediaAsset): Float {
        if (statusOf(a).ready) return 1f
        val needPlay = DeviceProfiler.needsPlayProxy(a)
        val running = if (jobAssetId == a.id) jobPercent / 100f else 0f
        return when {
            a.id !in proxies -> (if (jobKind == ProxyBuilder.Kind.SCRUB) running else 0f) * (if (needPlay) 0.2f else 1f)
            needPlay && a.id !in playProxies -> 0.2f + 0.8f * (if (jobKind == ProxyBuilder.Kind.PLAY) running else 0f)
            else -> 1f
        }.coerceIn(0f, 0.99f)
    }

    // ---- colour management --------------------------------------------------------------

    /** Bumped when HDR files have been read for their curve, so pictures redraw with the right input. */
    var colourProbes by mutableIntStateOf(0)
        private set

    /** Reads, in the background, whether each HDR file is PQ or HLG. */
    private fun probeColours() {
        val list = assets.values.filter { it.hdr }
        if (list.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            for (a in list) ColorSpaces.probe(app, a, originalOf(a))
            withContext(Dispatchers.Main) { colourProbes++ }
        }
    }

    /** Marks clip [clipId] as shot in [space] (null: read it from the file). One undo step. */
    fun setClipSpace(clipId: Long, space: String?) {
        val l = locate(clipId) ?: return
        if (l.clip.cs == space) return
        commit(tracks.map { t -> if (t.clips.none { it.id == clipId }) t else t.copy(clips = t.clips.map { if (it.id == clipId) it.copy(cs = space) else it }) })
    }

    /**
     * How a picture of [c] is colour managed in the preview. [native]: the view shows the original file; otherwise it
     * shows the scrub proxy ([scrub]) or the edit proxy. Proxies of HDR clips are HDR too where the phone could make them
     * so (their names end in "h"); otherwise they were tone-mapped to Rec.709 and come in as Rec.709.
     */
    /** How much of the Color page the controls take (the rest is scope or timeline), moved by the handle between them. */
    var controlsFraction by mutableFloatStateOf(0.8f)

    /** The Secondaries palette: which one is being worked on, whether it is shown (Highlight), picking a colour, and open. */
    var secondaryEdit by mutableIntStateOf(0)
    var secondaryHighlight by mutableStateOf(false)
    var pickingColour by mutableStateOf(false)
    var secondaryOverlay by mutableStateOf(false)

    /**
     * The colour at ([x], [y]) of the picture (0..1, y down) becomes what the secondary being worked on selects: its hue,
     * with saturation and luminance ranges round it.
     */
    fun pickColourAt(x: Float, y: Float) {
        pickingColour = false
        val rgb = scopes.sample(x, y) ?: return
        val l = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
        val cb = (rgb[2] - l) / 1.8556f; val cr = (rgb[0] - l) / 1.5748f
        val mx = maxOf(rgb[0], rgb[1], rgb[2]); val mn = minOf(rgb[0], rgb[1], rgb[2])
        val sat = if (mx > 1e-5f) ((mx - mn) / mx).coerceIn(0f, 1f) else 0f
        var hue = (kotlin.math.atan2(cr, cb + 1e-9f) / (2 * Math.PI.toFloat()) - Curves.HUE0 + 1f) % 1f
        if (hue < 0f) hue += 1f
        val i = secondaryEdit
        gradeOnce { g ->
            g.copy(secondaries = g.secondaries.mapIndexed { k, s ->
                if (k != i) s else s.copy(qualify = true, qualifier = s.qualifier.copy(
                    useHue = sat > 0.05f, hueCentre = hue, hueWidth = 0.05f, useSat = true, satLo = (sat - 0.25f).coerceAtLeast(0f), satHi = (sat + 0.35f).coerceAtMost(1f),
                    useLum = true, lumLo = (l - 0.3f).coerceAtLeast(0f), lumHi = (l + 0.3f).coerceAtMost(1f),
                ))
            })
        }
    }

    /** The HDR palette's zone view: the picture painted by zone. */
    var zoneView by mutableStateOf(false)

    /** Before/after wipe on the preview: where the split is (0..1 across), or -1 for none. */
    var wipe by mutableFloatStateOf(-1f)

    /** Switches a layer of the clip being graded on or off (a long press on its card). One undo step. */
    internal fun toggleLayer(l: com.graden.editor.ui.Layer) = gradeOnce { g ->
        when (l) {
            com.graden.editor.ui.Layer.RAW -> g.copy(raw = g.raw.copy(on = !g.raw.on))
            com.graden.editor.ui.Layer.NOISE -> g.copy(noise = g.noise.copy(on = !g.noise.on))
            com.graden.editor.ui.Layer.LENS -> g.copy(lens = g.lens.copy(on = !g.lens.on))
            com.graden.editor.ui.Layer.DEFLICKER -> g.copy(deflicker = g.deflicker.copy(on = !g.deflicker.on))
            com.graden.editor.ui.Layer.CST -> g.copy(cst = g.cst.copy(on = !g.cst.on))
            com.graden.editor.ui.Layer.CORRECTION -> g.copy(correctionOn = !g.correctionOn)
            com.graden.editor.ui.Layer.SECONDARIES -> g.copy(secondaries = g.secondaries.map { it.copy(on = !g.secondaries.any { s -> s.on }) })
            com.graden.editor.ui.Layer.LUTS -> g.copy(lutsOn = !g.lutsOn)
            com.graden.editor.ui.Layer.FILM -> g.copy(film = g.film.copy(on = !g.film.on))
            com.graden.editor.ui.Layer.OUTPUT -> g.copy(limiter = g.limiter.copy(on = !g.limiter.on))
        }
    }

    /** The layers of [c] packed for the preview's shader. */
    fun layersFor(c: Clip?): FloatArray? {
        if (c == null || colorBypass) return null
        val a = assets[c.assetId] ?: return null
        val input = if (a.isImage) ColorSpaces.REC709 else ColorSpaces.inputOf(c, a)
        return LayerPack.pack(c.grade, ColorPipe.workGamma(c, input, meta), yUp = true, wipe = if (colorOpen) wipe else -1f, zoneView = colorOpen && zoneView,
            highlight = if (colorOpen && secondaryOverlay && secondaryHighlight && !pickingColour) secondaryEdit + 1 else 0)
    }

    /** HDR preview chosen by hand; null follows the project (on when it has HDR clips or an HDR output). */
    var hdrChoice by mutableStateOf<Boolean?>(null)

    /** The preview is shown in HDR on this phone's screen right now. */
    val hdrPreview: Boolean
        get() = GradeGl.hdrSupported && (hdrChoice ?: (ColorSpaces.output(meta.colorSpace).hdr || assets.values.any { it.hdr }))

    /**
     * The colour path of a picture of [c] in the preview, as [ColorPipe] packs it. On an HDR screen the preview is
     * Rec.2100 PQ, its highlights rolled off to what the screen can show; otherwise Rec.709.
     */
    /** The width in pixels of the picture the players show for [c]: its playback proxy's, or the original's. */
    fun proxyWidthOf(c: Clip?): Int {
        val a = c?.let { assets[it.assetId] } ?: return 0
        if (a.width <= 0 || a.height <= 0) return 0
        if (a.isImage || !usesProxy(a) || a.id !in playProxies) return a.width
        val short = minOf(a.width, a.height)
        val ss = DeviceProfiler.proxyShortSide(a.tier)
        return if (short <= ss) a.width else a.width * ss / short
    }

    fun cmFor(c: Clip?, native: Boolean, scrub: Boolean = false): FloatArray? {
        colourProbes
        if (c == null) return null
        val a = assets[c.assetId] ?: return null
        val proxy = if (native) null else if (scrub) proxies[a.id] else if (!usesProxy(a)) null else playProxies[a.id]
        val sdrProxy = proxy != null && !proxy.endsWith("h.mp4")
        // An SDR proxy of an HDR clip was tone-mapped to Rec.709 when it was made.
        val input = if (a.isImage || (sdrProxy && a.hdr)) ColorSpaces.REC709 else ColorSpaces.inputOf(c, a)
        val hdr = hdrPreview
        GradeGl.masterNits = meta.masterNits.toFloat()
        syncScopes()
        val dest = if (hdr) ColorSpaces.PQ else ColorSpaces.REC709
        val b = ColorPipe.block(c, input, meta, dest, if (hdr) minOf(meta.masterNits.toFloat(), GradeGl.displayPeak) else 100f, bypass = colorBypass,
            raw = rawBlock(a, if (colorBypass) RawLayer() else c.grade.raw), fullRange = a.fullRange)
        return if (ColorPipe.isOff(b)) null else b
    }

    // ---- RAW ---------------------------------------------------------------------------------------------

    private val rawCals = HashMap<Int, RawCal>()
    private val rawBlocks = HashMap<Int, Pair<RawLayer, FloatArray>>()

    /** The colour calibration of RAW asset [a] (null for other files). */
    fun rawCal(a: MediaAsset): RawCal? {
        val j = a.rawCal ?: return null
        return rawCals.getOrPut(a.id) { RawCal(org.json.JSONObject(j)) }
    }

    /** The raw stage's uniforms for [a] developed as [layer]; null when [a] is not RAW. */
    fun rawBlock(a: MediaAsset, layer: RawLayer): FloatArray? {
        val cal = rawCal(a) ?: return null
        rawBlocks[a.id]?.let { (l, b) -> if (l == layer) return b }
        val b = RawColor.block(cal, layer)
        rawBlocks[a.id] = layer to b
        return b
    }

    // ---- LUTs -------------------------------------------------------------------------------------------

    /** The .cube LUTs imported on this phone, shared by every project. */
    var lutLibrary by mutableStateOf<List<File>>(emptyList())
        private set

    private val lutDir get() = File(getApplication<Application>().filesDir, "luts").apply { mkdirs() }

    fun refreshLuts() {
        lutLibrary = lutDir.listFiles()?.filter { it.extension.equals("cube", true) }?.sortedBy { it.name.lowercase() } ?: emptyList()
    }

    /** Copies a .cube into the library (after checking it reads) and puts it on the clip being graded. */
    fun importLut(uri: Uri) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val f = withContext(Dispatchers.IO) {
                runCatching {
                    val text = app.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                    CubeLut.parse(text)
                    val name = MediaProbe.displayName(app, uri).substringBeforeLast('.').replace(Regex("[^A-Za-z0-9 ._()-]"), "_").ifEmpty { "LUT" }
                    var out = File(lutDir, "$name.cube")
                    var n = 2
                    while (out.exists()) out = File(lutDir, "$name ($n).cube").also { n++ }
                    out.writeText(text)
                    out
                }.onFailure { android.util.Log.w("Graden", "LUT import failed", it) }.getOrNull()
            }
            if (f == null) {
                tell("That file isn't a 3D .cube LUT")
                return@launch
            }
            refreshLuts()
            applyLut(f)
        }
    }

    /** Puts LUT [f] on the clip being graded (null takes it off). Names with "log" are taken as camera LUTs. */
    /** Adds LUT [f] to the end of the clip's LUT layer, with what it converts to guessed from its name. */
    fun applyLut(f: File?) {
        if (f == null) return
        gradeOnce { g ->
            if (g.luts.size >= GradeTextures.MAX_LUTS) g
            else g.copy(luts = g.luts + LutLayer(f.path, f.nameWithoutExtension, 1f, true, LutLayer.guessTo(f.nameWithoutExtension)))
        }
    }

    fun deleteLut(f: File) {
        f.delete()
        refreshLuts()
    }

    /** How many clips on the timeline use [a]. */
    fun clipsUsing(a: MediaAsset): Int = tracks.sumOf { t -> t.clips.count { it.assetId == a.id } }

    /** Delete from the media box; see [removeMedia]. */
    fun removeAsset(a: MediaAsset) {
        if (!isBuiltIn(a)) removeMedia(setOf(a.id))
    }

    /**
     * A file the timeline uses is only marked offline: its clips stay where they are, and it relinks when imported
     * again. A file nothing uses, or one already offline, leaves the project (the latter with its clips).
     * Returns how many were kept offline.
     */
    private fun removeMedia(ids: Set<Int>): Int {
        val keep = ids.filter { id -> assets[id]?.let { !it.offline && clipsUsing(it) > 0 } == true }.toSet()
        dropAssets(ids - keep)
        if (keep.isEmpty()) return 0
        proxyBuilder.cancel(keep)
        assets = assets.mapValues { (id, a) -> if (id in keep) a.copy(offline = true) else a }
        proxies = proxies - keep
        playProxies = playProxies - keep
        seekables = seekables - keep
        retrying = retrying.filterKeys { it.first !in keep }
        refreshPlayers()
        save()
        return keep.size
    }

    /** Media went offline or came back while the timeline stayed the same: the players are told again what to show. */
    private fun refreshPlayers() {
        itemStamp = null
        itemCache.clear()
        restKey = null
        syncLayers(true)
    }

    /** Assets brought back by an import: they show in the import window but are not new (see [cancelImport]). */
    private val importRevived = HashSet<Int>()

    /** Offline media that [found] is the file of comes back online, under its own id; returns those. */
    private fun reviveWith(found: MediaAsset): List<MediaAsset> {
        val back = assets.values.filter { it.offline && MediaMatch.same(it, found) }.map { MediaMatch.revive(it, found) }
        if (back.isEmpty()) return back
        assets = assets + back.associateBy { it.id }
        for (a in back) {
            proxyBuilder.enqueue(a, clipByClip = true)
            waves.request(a)
        }
        if (back.any { it.hdr }) probeColours()
        refreshPlayers()
        save()
        return back
    }

    private fun dropAssets(ids: Set<Int>) {
        if (ids.isEmpty()) return
        proxyBuilder.cancel(ids)
        fun strip(ts: List<Track>) = ts.map { t -> t.copy(clips = t.clips.filter { it.assetId !in ids }) }
        // Undo steps lose those clips too, so no step can bring back a clip whose file is gone.
        val u = undo.map(::strip)
        val r = redo.map(::strip)
        undo.clear(); undo.addAll(u)
        redo.clear(); redo.addAll(r)
        assets = assets - ids
        proxies = proxies - ids
        playProxies = playProxies - ids
        seekables = seekables - ids
        retrying = retrying.filterKeys { it.first !in ids }
        apply(strip(tracks))
        saveHistorySoon()
        save()
    }

    /** Analyses each file into the media pool and makes its proxies, in the import window. Nothing goes on the timeline. */
    fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        if (!importOpen) { importSession = emptyList(); importRevived.clear() }
        importOpen = true
        mediaBoxOpen = false
        val fresh = uris.filter { u -> importQueue.none { it.key == u.toString() && !it.failed } }
        importQueue = importQueue.filterNot { q -> q.failed && fresh.any { it.toString() == q.key } } +
            fresh.map { ImportItem(it.toString(), "Importing…", false) }
        importJobs += viewModelScope.launch {
            for (uri in fresh) {
                val key = uri.toString()
                if (assets.values.any { !it.offline && (it.uri == key || it.raw == key) }) {
                    importQueue = importQueue.filterNot { it.key == key }
                    continue
                }
                var name = "Clip"
                val asset = withContext(Dispatchers.IO) {
                    runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    name = MediaProbe.displayName(app, uri)
                    if (McRaw.isMcRaw(app, uri, name)) importRaw(uri, key, name)
                    else MediaProbe.probe(app, uri)?.let { if (it.isAudio || it.isImage) it else it.copy(tier = DeviceProfiler.profile(app, uri, it).tier) }
                }
                if (asset == null) {
                    importQueue = importQueue.map { if (it.key == key) ImportItem(key, name, true) else it }
                    continue
                }
                val (bytes, date) = withContext(Dispatchers.IO) { MediaProbe.fileInfo(app, asset.raw?.let(Uri::parse) ?: uri) }
                // Imported now: when the phone doesn't say when it was made, now is when it arrived.
                val a = asset.copy(id = (assets.keys.maxOrNull() ?: 0) + 1, bytes = bytes, dateMs = date.takeIf { it > 0 } ?: System.currentTimeMillis())
                // The file of something offline: that comes back instead of a second copy being added.
                val back = reviveWith(a)
                if (back.isNotEmpty()) {
                    importRevived += back.map { it.id }
                    importSession = importSession + back.map { it.id }
                    importQueue = importQueue.filterNot { it.key == key }
                    tell("Media relinked")
                    continue
                }
                assets = assets + (a.id to a)
                importSession = importSession + a.id
                importQueue = importQueue.filterNot { it.key == key }
                proxyBuilder.enqueue(a, clipByClip = true)
                if (a.hdr) probeColours()
                waves.request(a)
                save()
            }
        }
    }

    /** RAW recordings being developed on import, by their key: how far along (0..1). */
    var rawProgress by mutableStateOf<Map<String, Float>>(emptyMap())
        private set

    /**
     * A MotionCam RAW recording: developed once into its master (see [RawDevelop]), which then stands in for it
     * everywhere; the recording and its colour calibration stay with the asset for the raw stage. Call off the main thread.
     */
    private suspend fun importRaw(uri: Uri, key: String, name: String): MediaAsset? {
        val app = getApplication<Application>()
        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        if (!McRaw.available) { tell("RAW isn't supported on this phone"); return null }
        val size = runCatching {
            app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
        }.getOrDefault(0L)
        val out = RawDevelop.masterFile(app, uri, size)
        val info = runCatching { McRaw.open(app, uri).use { it.info } }.getOrElse {
            android.util.Log.w("McRaw", "can't read $name", it); return null
        }
        if (!out.exists()) {
            main.post { rawProgress = rawProgress + (key to 0f) }
            var last = 0f
            val r = runCatching {
                RawDevelop.develop(app, uri, out, progress = { p -> if (p - last > 0.01f) { last = p; main.post { if (key in rawProgress) rawProgress = rawProgress + (key to p) } } },
                    cancelled = { job?.isActive == false })
            }.onFailure { android.util.Log.w("RawDevelop", "develop failed", it) }.getOrNull()
            main.post { rawProgress = rawProgress - key }
            if (r == null) return null
        }
        val master = Uri.fromFile(out)
        val probed = MediaProbe.probe(app, master) ?: return null
        return probed.copy(name = name, raw = key, rawCal = info.toJson().toString(), tier = DeviceProfiler.profile(app, master, probed).tier)
    }

    /** RAW recordings whose master is being developed again (new decode quality or shading), by asset: how far along. */
    var redeveloping by mutableStateOf<Map<Int, Float>>(emptyMap())
        private set

    /**
     * Develops RAW asset [a]'s master again at [half] resolution and with or without lens [shading]. Its clips keep
     * everything; the new master and its proxies take over once ready.
     */
    fun redevelopRaw(a: MediaAsset, half: Boolean, shading: Boolean) =
        redevelopRaw(a, a.developOptions.copy(half = half, vignette = if (!shading) DevelopOptions.VIGNETTE_OFF else a.developOptions.vignette.coerceAtLeast(DevelopOptions.VIGNETTE_FULL)))

    /** Develops RAW asset [a]'s master again with options [o] (the MCRAW panel's Develop section). */
    fun redevelopRaw(a: MediaAsset, o: DevelopOptions) {
        val rawUri = a.raw?.let(Uri::parse) ?: return
        val half = o.half; val shading = o.shading
        if (a.id in redeveloping || a.developOptions == o) return
        val app = getApplication<Application>()
        redeveloping = redeveloping + (a.id to 0f)
        viewModelScope.launch {
            val fresh = withContext(Dispatchers.IO) {
                val size = runCatching {
                    app.contentResolver.query(rawUri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
                }.getOrDefault(0L).let { if (it == 0L && rawUri.scheme == "file") File(rawUri.path!!).length() else it }
                val out = RawDevelop.masterFile(app, rawUri, size, o)
                var last = 0f
                val ok = out.exists() || runCatching {
                    RawDevelop.develop(app, rawUri, out, progress = { p -> if (p - last > 0.01f) { last = p; main.post { if (a.id in redeveloping) redeveloping = redeveloping + (a.id to p) } } },
                        cancelled = { false }, opts = o) != null
                }.onFailure { android.util.Log.w("RawDevelop", "develop failed", it) }.getOrDefault(false)
                if (!ok) null
                else MediaProbe.probe(app, Uri.fromFile(out))?.let { p ->
                    a.copy(uri = Uri.fromFile(out).toString(), width = p.width, height = p.height, durationUs = p.durationUs, fps = p.fps,
                        hasAudio = p.hasAudio, rawHalf = half, rawShading = shading, rawDev = o.toJson().toString(), tier = DeviceProfiler.profile(app, Uri.fromFile(out), p).tier)
                }
            }
            redeveloping = redeveloping - a.id
            if (fresh == null) { tell("Couldn't develop the RAW again"); return@launch }
            val id = a.id
            proxyBuilder.cancel(setOf(id))
            assets = assets + (id to fresh)
            proxies = proxies - id
            playProxies = playProxies - id
            seekables = seekables - id
            proxyBuilder.enqueue(fresh)
            syncLayers(true)
            save()
            confirmTick++
        }
    }

    fun dismissFailed(key: String) {
        importQueue = importQueue.filterNot { it.key == key }
    }

    /**
      "Add" do popup de pré-visualização: põe o trecho [inUs]..[outUs] de [a] na V0, a partir do playhead.
      Em cima de um clip: no corte mais próximo. Num corte: ali. Num vão: no playhead. Depois do último: no fim.
      Nunca sobrescreve: o que vem depois é empurrado só o quanto for preciso (o vão livre é usado primeiro).
     */
    fun addRange(a: MediaAsset, inUs: Long, outUs: Long): Boolean {
        if (a.isAudio || a.isImage || a.offline || V0 in lockedTracks) return false
        val from = inUs.coerceIn(0L, a.durationUs)
        val to = outUs.coerceIn(from, a.durationUs)
        val len = to - from
        if (len < MIN_CLIP_US) return false
        val v0 = tracks.first { it.id == V0 }.clips.sortedBy { it.startUs }
        val ph = playheadUs
        val inside = v0.firstOrNull { ph > it.startUs && ph < it.endUs }
        val at = when {
            inside != null -> if (ph - inside.startUs < inside.durationUs / 2) inside.startUs else inside.endUs
            v0.isEmpty() -> ph
            ph >= v0.last().endUs -> v0.last().endUs
            else -> ph
        }
        val clip = Clip(nextClipId++, a.id, from, to)
        val ts = if (v0Ripple) {
            // V0 em Ripple: igual a soltar na V0 (as outras faixas acompanham).
            val index = v0.count { it.endUs <= at }
            ripple(insertV0(tracks, clip, index), at, len)
        } else {
            // V0 em Free: usa o vão que houver e empurra só o que faltar (na própria V0).
            val next = v0.firstOrNull { it.startUs >= at }
            val room = if (next == null) Long.MAX_VALUE else next.startUs - at
            val push = if (room >= len) 0L else len - room
            insert(pushed(tracks, DropTarget(V0, at, len, pushFromUs = at, pushUs = push), null), clip, V0, true, at)
        }
        commit(ts)
        selectedClipId = clip.id
        confirmTick++
        // O playhead vai para o fim do trecho: a próxima adição entra logo depois. Apague esta linha se não quiser isso.
        locate(clip.id)?.let { seek(it.startUs + it.clip.durationUs) }
        return true
    }

    /** Tap on a media card: video goes after the last clip on V0, audio to the first audio lane at the playhead. */
    fun addAsset(a: MediaAsset) {
        val clip = Clip(nextClipId++, a.id, 0L, if (a.isImage) photoUs else a.durationUs)
        if (a.isAudio) {
            val t = tracks.filter { !it.video && it.id !in lockedTracks }.minByOrNull { it.id }
            commit(insert(tracks, clip, t?.id ?: NEW_AUDIO, false, playheadUs))
        } else if (V0 !in lockedTracks) {
            // Mesma regra do colar: pela posição do playhead, empurrando o que vem depois.
            val lane = tracks.first { it.id == V0 }
            val over = lane.clips.firstOrNull { playheadUs >= it.startUs && playheadUs < it.endUs }
            val at = when {
                over == null -> playheadUs
                playheadUs - over.startUs < over.durationUs / 2 -> over.startUs
                else -> over.endUs
            }
            if (v0Ripple) {
                val index = lane.clips.count { it.startUs < at }
                commit(ripple(insertV0(tracks, clip, index), at, clip.durationUs))
            } else {
                val after = lane.clips.filter { it.startUs >= at }.minOfOrNull { it.startUs }
                val push = if (after == null) 0L else (at + clip.durationUs - after).coerceAtLeast(0L)
                commit(insert(makeRoom(tracks, V0, at, push), clip, V0, true, at))
            }
        } else return
        selectedClipId = clip.id
    }

    /**
     * Which lane a clip of the given kind lands on when the finger is over [laneKey]: a track id,
     * NEW_VIDEO for the space above the top video layer, or NEW_AUDIO for the space below the last lane.
     * [exceptClip] is the clip being moved, if any.
     */
    private fun targetLane(video: Boolean, laneKey: Int, exceptClip: Long?): Int {
        val lane = tracks.firstOrNull { it.id == laneKey }
        // Rule 5: with no other video anywhere, video can only go on V0.
        val noOtherVideo = tracks.none { t -> t.video && t.clips.any { it.id != exceptClip && it.assetId >= 0 } }
        return when {
            !video -> if (lane != null && !lane.video && lane.id !in lockedTracks) lane.id else NEW_AUDIO
            noOtherVideo -> V0
            // Any visual lane takes any visual clip: video, text and adjustment share lanes.
            lane != null && lane.video && lane.id !in lockedTracks -> lane.id
            // Over the audio lanes or below them: the nearest video layer is the base.
            laneKey == NEW_AUDIO || (lane != null && !lane.video) -> V0
            else -> NEW_VIDEO
        }
    }

    /** A media item is being dragged over lane [laneKey] (null when outside the timeline) with its left edge at [timeUs]. */
    fun hoverDrop(a: MediaAsset, laneKey: Int?, timeUs: Long) {
        if (laneKey == null) {
            clearDrop()
            return
        }
        val target = targetLane(!a.isAudio, laneKey, null)
        if (target in lockedTracks) {
            clearDrop()
            return
        }
        val start = grabStart(timeUs, a.durationUs)
        dropFingerUs = timeUs
        dropMedia = a
        dropClip = Clip(-1L, a.id, 0L, a.durationUs).copy(startUs = start)
        heldGrabFrac = if (a.durationUs > 0L) ((timeUs - start).toFloat() / a.durationUs).coerceIn(0f, 1f) else 0.5f
        drop = if (target == V0 && v0Ripple) slot(target, timeUs, a.durationUs, null) else {
            val dest = compactSnap(shapeCenterUs(start, a.durationUs, !a.isAudio), a.durationUs, !a.isAudio, emptySet(), emptyList())
            when {
                dest != null -> slot(target, dest, a.durationUs, null, preSnapped = dest)
                compactHalfUs(a.durationUs, !a.isAudio) < a.durationUs / 2 -> {
                    guide(null); slot(target, start, a.durationUs, null, preSnapped = start.coerceAtLeast(0L))
                }
                else -> slot(target, start, a.durationUs, null)
            }
        }
    }

    /** The landing spot on [target] for a clip wanting to start at [wantUs]: snapped, then moved clear of other clips. */
    private fun slot(target: Int, wantUs: Long, durationUs: Long, exceptClip: Long?, preSnapped: Long? = null): DropTarget {
        if (target == V0 && v0Ripple) { guide(null); return cut(wantUs, durationUs, exceptClip) }
        val others = (tracks.firstOrNull { it.id == target }?.clips ?: emptyList()).filter { it.id != exceptClip }
        val raw = wantUs.coerceAtLeast(0L)
        val snapped = preSnapped ?: snap(raw, durationUs, exceptClip)
        // Tick when entering a different lane or clicking onto a different snap edge.
        val slotId = if (snapped != raw) snapped else -1L
        if (target != lastDropLane) hapticTick++
        lastDropLane = target
        lastDropSlot = slotId
        // Free: cai exatamente onde a linha do magnet está; o que estiver ali é sobrescrito, nada é empurrado.
        val adjustmentLane = tracks.firstOrNull { it.id == target }?.adjustment == true
        val (start, push) = if (isGlued(target) && !adjustmentLane) landing(others, snapped, durationUs) else Pair<Long, Pair<Long, Long>?>(snapped, null)
        if (push != null && push.second > 0L && (lastPushFrom != push.first)) hapticTick++
        lastPushFrom = push?.first ?: -1L
        return DropTarget(target, start, durationUs, pushFromUs = push?.first ?: 0L, pushUs = push?.second ?: 0L)
    }

    private var lastPushFrom = -1L

    /**
     * Where a clip of [durationUs] dropped with its start at [wantUs] lands on a free lane, among [others]: in the
     * gap it was dropped in (over a clip, the gap on the side of that clip it is nearer to). If it fits there it is
     * kept inside that gap; if the gap is too small, it goes at the start of the gap and the clips after it move
     * along by what is missing, returned as (from, by).
     */
    private fun landing(others: List<Clip>, wantUs: Long, durationUs: Long): Pair<Long, Pair<Long, Long>?> {
        val sorted = others.sortedBy { it.startUs }
        val s = wantUs.coerceAtLeast(0L)
        // The clip boundary the gap starts after (index of the first clip to the right of the gap).
        var next = sorted.indexOfFirst { it.endUs > s }
        if (next >= 0) {
            val c = sorted[next]
            // Over a clip: whichever side of it the clip being dropped mostly is.
            if (s >= c.startUs && s + durationUs / 2 > c.startUs + c.durationUs / 2) next += 1
        } else next = sorted.size
        val gapStart = if (next == 0) 0L else sorted[next - 1].endUs
        val gapEnd = sorted.getOrNull(next)?.startUs ?: Long.MAX_VALUE
        if (gapEnd - gapStart >= durationUs) return s.coerceIn(gapStart, gapEnd - durationUs) to null
        return gapStart to (gapEnd to durationUs - (gapEnd - gapStart))
    }

    /** Rule 2 (Ripple mode): the cut on V0 nearest to [wantUs], as an insertion point. */
    private fun cut(wantUs: Long, durationUs: Long, exceptClip: Long?): DropTarget {
        val v0 = tracks.first { it.id == V0 }.clips
        val own = v0.firstOrNull { it.id == exceptClip }
        val rest = v0.filter { it.id != exceptClip }
        // Measure against V0 as it will be without the clip being moved.
        val t = when {
            own == null -> wantUs
            wantUs >= own.endUs -> wantUs - own.durationUs
            wantUs > own.startUs -> own.startUs
            else -> wantUs
        }.coerceAtLeast(0L)
        var at = 0L
        var index = rest.size
        for ((i, c) in rest.withIndex()) {
            if (t < at + c.durationUs / 2) {
                index = i
                break
            }
            at += c.durationUs
        }
        val cutUs = rest.take(index).sumOf { it.durationUs }
        if (V0 != lastDropLane || index.toLong() != lastDropSlot) hapticTick++
        lastDropLane = V0
        lastDropSlot = index.toLong()
        // Shown where that cut is now: after the moved clip's footprint if the cut lies beyond it.
        val shown = cutUs + if (own != null && index > v0.indexOf(own)) own.durationUs else 0L
        return DropTarget(V0, shown, durationUs, index)
    }

    /** V0 with [clip] put into cut [index] (taking it out first if it is already there), packed from zero. */
    private fun insertV0(ts: List<Track>, clip: Clip, index: Int): List<Track> = ts.map { t ->
        if (t.id != V0) t else {
            val rest = t.clips.filter { it.id != clip.id }.sortedBy { it.startUs }.toMutableList()
            rest.add(index.coerceIn(0, rest.size), clip)
            t.copy(clips = pack(rest))
        }
    }

    private fun pack(ordered: List<Clip>, fromUs: Long = 0L): List<Clip> {
        var at = fromUs
        return ordered.map { c -> c.copy(startUs = at).also { at += c.durationUs } }
    }

    /**
     * Clips on the unlocked lanes that start at or after [fromUs] move by [deltaUs] (ripple delete),
     * re-seated in order so a shift can never make two overlap.
     */
    private fun ripple(ts: List<Track>, fromUs: Long, deltaUs: Long, includeV0: Boolean = false): List<Track> = if (deltaUs == 0L) ts else ts.map { t ->
        if ((t.id == V0 && !includeV0) || t.id in lockedTracks) t
        else {
            var floor = 0L
            t.copy(clips = t.clips.sortedBy { it.startUs }.map { c ->
                val moved = if (c.startUs >= fromUs) c.startUs + deltaUs else c.startUs
                c.copy(startUs = maxOf(moved, floor)).also { floor = it.endUs }
            })
        }
    }

    fun clearDrop() {
        guide(null)
        drop = null
        dropClip = null
        dropMedia = null
        dropFingerUs = null
        lastDropLane = Int.MIN_VALUE
        lastDropSlot = -1L
        lastPushFrom = -1L
    }

    /** O começo do clip arrastado de fora: o dedo segura um pouco para dentro dele (no máximo a metade). */
    private fun grabStart(fingerUs: Long, durationUs: Long): Long {
        val grab = (pullPx * 5 / pxPerSec * 1e6f).toLong()
        return (fingerUs - minOf(durationUs / 2, grab)).coerceAtLeast(0L)
    }

    /**
     * Abre [pushUs] de espaço na faixa [trackId] a partir de [fromUs]. Numa faixa de vídeo, o que está ligado aos
     * clips empurrados (o áudio) anda junto, mesmo que fique um vazio.
     */
    private fun makeRoom(ts: List<Track>, trackId: Int, fromUs: Long, pushUs: Long): List<Track> {
        val lane = ts.firstOrNull { it.id == trackId } ?: return ts
        if (pushUs <= 0L) return ts
        val (moving, staying) = lane.clips.partition { it.startUs >= fromUs }
        val links = if (lane.video) moving.map { it.link }.filter { it != 0L }.toSet() else emptySet()
        val stayingLinks = staying.map { it.link }.toSet()
        return ts.map { t ->
            val first = when {
                t.id == trackId -> fromUs
                t.id in lockedTracks -> null
                else -> t.clips.filter { it.link in links && (it.startUs >= fromUs - 50_000L || it.link !in stayingLinks) }
                    .minOfOrNull { it.startUs }
            }
            if (first == null) t
            else t.copy(clips = t.clips.map { c -> if (c.startUs >= first) c.copy(startUs = c.startUs + pushUs) else c })
        }
    }

    fun dropAsset(a: MediaAsset) {
        val d = drop ?: return
        clearDrop()
        confirmTick++
        val clip = Clip(nextClipId++, a.id, 0L, a.durationUs)
        if (!isGlued(d.trackId)) commit(overwrite(tracks, clip, d.trackId, !a.isAudio, d.startUs))
        else if (d.trackId == V0) commit(ripple(insertV0(tracks, clip, d.index), d.startUs, clip.durationUs))
        else commit(insert(pushed(tracks, d, null), clip, d.trackId, !a.isAudio, d.startUs))
        selectedClipId = clip.id
    }

    /** The clips a drop makes room for, moved along on their lane (not [except], the clip being moved). */
    private fun pushed(ts: List<Track>, d: DropTarget, except: Long?): List<Track> = if (d.pushUs <= 0L) ts else ts.map { t ->
        if (t.id != d.trackId) t
        else t.copy(clips = t.clips.map { c -> if (c.id != except && c.startUs >= d.pushFromUs) c.copy(startUs = c.startUs + d.pushUs) else c })
    }

    /** Puts [clip] on track [trackId] (creating it for NEW_VIDEO / NEW_AUDIO) at the first free spot from [startUs]. */
    private fun insert(ts: List<Track>, clip: Clip, trackId: Int, video: Boolean, startUs: Long): List<Track> {
        val list = ts.toMutableList()
        var i = list.indexOfFirst { it.id == trackId }
        if (i < 0) {
            // A new video layer goes on top of the existing ones; a new audio lane at the bottom of the stack.
            // A new adjustment layer goes above the pictures and adjustments, below any text.
            i = when {
                clip.isAdjustment -> list.indexOfLast { it.pictures || it.adjustment } + 1
                video -> list.indexOfLast { it.pictures } + 1
                else -> 0
            }
            list.add(i, if (clip.isAdjustment) Track(nextTrackId++, true, emptyList(), nextAdjustmentName(list), adjustment = true)
                else Track(nextTrackId++, video, emptyList(), nextName(video, list)))
        }
        val t = list[i]
        val others = t.clips.filter { it.id != clip.id }
        list[i] = t.copy(clips = others + clip.copy(startUs = freeStart(others, startUs, clip.durationUs)))
        return list
    }

    /** Rule 5: first position at or after [desired] where a clip of [durationUs] fits between [others]. */
    private fun freeStart(others: List<Clip>, desired: Long, durationUs: Long): Long {
        var s = desired.coerceAtLeast(0L)
        for (c in others.sortedBy { it.startUs }) if (s < c.endUs && s + durationUs > c.startUs) s = c.endUs
        return s
    }

    /**
     * Modo Free: limpa o trecho [fromUs, toUs) da faixa para o clip solto ali, como o overwrite do Premiere:
     * o que está dentro some, o que é cortado pelas bordas é aparado, um clip que envolve o trecho é dividido em dois.
     */
    private fun carve(clips: List<Clip>, fromUs: Long, toUs: Long): List<Clip> = clips.flatMap { c ->
        val kept: List<Clip> = when {
            c.endUs <= fromUs || c.startUs >= toUs -> listOf(c)
            c.startUs >= fromUs && c.endUs <= toUs -> emptyList()
            c.startUs < fromUs && c.endUs > toUs -> {
                val (left, rest) = halves(c, fromUs - c.startUs)
                listOf(left, halves(rest, toUs - rest.startUs).second)
            }
            c.startUs < fromUs -> listOf(halves(c, fromUs - c.startUs).first)
            else -> listOf(halves(c, toUs - c.startUs).second.copy(id = c.id))
        }
        kept.filter { it.durationUs >= MIN_CLIP_US || (it.isAdjustment && it.durationUs > 0L) }
    }

    /** Modo Free: [clip] vai exatamente em [startUs] na faixa [trackId] (criada se for NEW_VIDEO / NEW_AUDIO), sobrescrevendo o que estiver ali. */
    private fun overwrite(ts: List<Track>, clip: Clip, trackId: Int, video: Boolean, startUs: Long): List<Track> {
        val at = startUs.coerceAtLeast(0L)
        val placed = clip.copy(startUs = at)
        val list = ts.toMutableList()
        var i = list.indexOfFirst { it.id == trackId }
        if (i < 0) {
            i = when {
                clip.isAdjustment -> list.indexOfLast { it.pictures || it.adjustment } + 1
                video -> list.indexOfLast { it.pictures } + 1
                else -> 0
            }
            list.add(i, if (clip.isAdjustment) Track(nextTrackId++, true, emptyList(), nextAdjustmentName(list), adjustment = true)
                else Track(nextTrackId++, video, emptyList(), nextName(video, list)))
        }
        val t = list[i]
        list[i] = t.copy(clips = carve(t.clips.filter { it.id != clip.id }, at, placed.endUs) + placed)
        return list
    }

    /** Pulls [startUs] onto a nearby edge (timeline start, playhead, other clips) by either end of the clip. */
    private fun snap(startUs: Long, durationUs: Long, excludeId: Long?): Long {
        if (!snapEnabled || pxPerSec <= 0f) { guide(null); return startUs }
        var best = startUs
        var bestEdge: Long? = null
        var bestDistance = (pullPx / pxPerSec * 1e6f).toLong()
        val own = excludeId?.let(::locate)?.clip
        val parts = listOf(0L, durationUs) + (own?.beatTimes?.map { it - own.startUs } ?: emptyList())
        val edges = ArrayList<Long>()
        fun consider(edge: Long) {
            edges += edge
            for (part in parts) {
                val candidate = edge - part
                val d = abs(candidate - startUs)
                if (candidate >= 0 && d < bestDistance) {
                    bestDistance = d
                    best = candidate
                    bestEdge = edge
                }
            }
        }
        consider(0L)
        consider(playheadUs)
        for (t in tracks) for (c in t.clips) if (c.id != excludeId) {
            consider(c.startUs)
            consider(c.endUs)
            for (b in c.beatTimes) consider(b)
        }
        for (m in markers) consider(m)
        guide(bestEdge)
        if (bestEdge != null) {
            // As outras pontas do clip que também encostaram em alguma borda ganham a sua linha.
            val tol = (1_000_000f / pxPerSec).toLong().coerceAtLeast(500L)
            snapGuideMore = parts.mapNotNull { part -> edges.firstOrNull { abs(it - (best + part)) <= tol } }.distinct().filter { it != bestEdge }
        }
        return best
    }

    /**
     * The magnet for an adjustment clip: either end **or its centre** sticks to the playhead, to
     * any clip edge on any lane (so it can centre itself over the cut between two clips below,
     * which is where a transition layer belongs) and to markers. Then it lands on the frame
     * grid, so the layer keeps its exact frame count while clicking onto the cut.
     */
    private fun adjustmentSnap(startUs: Long, durationUs: Long, excludeId: Long): Long {
        val grid = frameGrid()
        if (!snapEnabled || pxPerSec <= 0f) { guide(null); return grid.snap(startUs.coerceAtLeast(0L)) }
        var best = startUs
        var bestEdge: Long? = null
        var bestDistance = (pullPx / pxPerSec * 1e6f).toLong()
        val parts = listOf(0L, durationUs / 2, durationUs)
        val edges = ArrayList<Long>()
        fun consider(edge: Long) {
            edges += edge
            for (part in parts) {
                val candidate = edge - part
                val d = abs(candidate - startUs)
                if (candidate >= 0 && d < bestDistance) {
                    bestDistance = d
                    best = candidate
                    bestEdge = edge
                }
            }
        }
        consider(0L)
        consider(playheadUs)
        for (t in tracks) for (c in t.clips) if (c.id != excludeId) {
            consider(c.startUs)
            consider(c.endUs)
            for (b in c.beatTimes) consider(b)
        }
        for (m in markers) consider(m)
        guide(bestEdge)
        if (bestEdge != null) {
            val tol = (1_000_000f / pxPerSec).toLong().coerceAtLeast(500L)
            snapGuideMore = parts.mapNotNull { part -> edges.firstOrNull { abs(it - (best + part)) <= tol } }
                .distinct().filter { it != bestEdge }
        }
        return grid.snap(best.coerceAtLeast(0L))
    }

    // ---- editing -------------------------------------------------------------------

    private fun withClip(clipId: Long, f: (Clip) -> List<Clip>): List<Track> =
        tracks.map { t -> if (t.clips.none { it.id == clipId }) t else t.copy(clips = t.clips.flatMap { if (it.id == clipId) f(it) else listOf(it) }) }

    /** What is selected, which decides which tools and pages make sense to offer. */
    enum class Selection { NONE, VIDEO, SILENT_VIDEO, PICTURE, AUDIO, CAPTION, ADJUSTMENT }

    val selection: Selection
        get() {
            val l = selectedClipId?.let(::locate) ?: return Selection.NONE
            if (l.clip.isCaption) return Selection.CAPTION
            if (l.clip.isAdjustment) return Selection.ADJUSTMENT
            val a = assets[l.clip.assetId] ?: return Selection.NONE
            return when {
                tracks.firstOrNull { it.id == l.trackId }?.video != true -> Selection.AUDIO
                a.isImage -> Selection.PICTURE
                a.hasAudio -> Selection.VIDEO
                else -> Selection.SILENT_VIDEO
            }
        }

    /** The clip [split] would cut: the selected one if the playhead is inside it, otherwise the picture on top there. */
    private fun splitTarget(): Located? {
        val sel = selectedClipId?.let(::locate)?.takeIf { playheadUs > it.startUs && playheadUs < it.clip.endUs }
        val target = sel ?: topVideoAt(playheadUs) ?: return null
        val local = playheadUs - target.clip.startUs
        val min = if (target.clip.isAdjustment) 4_000L else MIN_CLIP_US
        return target.takeIf { it.trackId !in lockedTracks && local >= min && local <= it.clip.durationUs - min }
    }

    /** False when the playhead is in a gap, on a locked lane, or too close to a clip's edge to leave two usable pieces. */
    val canSplit: Boolean get() = splitTarget() != null

    fun split() {
        val target = splitTarget() ?: return
        val c = target.clip
        val local = playheadUs - c.startUs
        // Ligados cortam juntos no playhead (quem o playhead não atravessa fica como está);
        // as metades da direita formam um grupo novo, as da esquerda mantêm o grupo.
        val group = linkedIds(c.id).mapNotNull(::locate)
            .filter { it.trackId !in lockedTracks && TimelineOps.crosses(it.clip, playheadUs) }
        if (group.size < 2) {
            val (left, right) = halves(c, local)
            commit(withClip(c.id) { listOf(left, right) })
            selectedClipId = right.id
            return
        }
        val newLink = nextClipId++
        var ts = tracks
        val rights = ArrayList<Long>()
        var mainRight: Long? = null
        for (l in group) {
            val (left, right0) = halves(l.clip, playheadUs - l.clip.startUs)
            val right = right0.copy(link = newLink)
            rights += right.id
            if (l.clip.id == c.id) mainRight = right.id
            ts = ts.map { t -> if (t.clips.none { it.id == l.clip.id }) t else t.copy(clips = t.clips.flatMap { if (it.id == l.clip.id) listOf(left, right) else listOf(it) }) }
        }
        commit(ts)
        selectedClipId = mainRight
        multiSel = rights.toSet()
    }

    /** The clips at the playhead that [trimLeft] and [trimRight] act on: the one [split] would cut and those linked to it. */
    private fun trimTargets(main: Clip): Set<Long> = linkedIds(main.id).mapNotNull(::locate)
        .filter { it.trackId !in lockedTracks && TimelineOps.crosses(it.clip, playheadUs) }.map { it.clip.id }.toSet()

    /** Removes what is before the playhead in that clip and closes the space (Premiere's Q). */
    fun trimLeft() = trimAtPlayhead(before = true)

    /** Removes what is after the playhead in that clip and closes the space (Premiere's W). */
    fun trimRight() = trimAtPlayhead(before = false)

    private fun trimAtPlayhead(before: Boolean) {
        val target = splitTarget() ?: return
        pause()
        val c = target.clip
        val at = playheadUs
        val cut = TimelineOps.trimAt(tracks, trimTargets(c), at, before, ::halves)
        // Everything after moves back by what was removed, on every unlocked lane, so sound stays in step.
        val removed = if (before) at - c.startUs else c.endUs - at
        commit(ripple(cut, if (before) at else c.endUs, -removed, includeV0 = true))
        selectedClipId = c.id
        multiSel = emptySet()
        confirmTick++
        if (before) seek(c.startUs)
    }

    /** Whether any unlocked lane has a clip the playhead can cut. */
    val canSplitAll: Boolean get() = tracks.any { t -> t.id !in lockedTracks && t.clips.any { TimelineOps.crosses(it, playheadUs) } }

    /** Cuts every unlocked lane at the playhead; [split] still cuts just one clip. */
    fun splitAll() {
        if (!canSplitAll) return
        pause()
        val before = selectedClipId
        val cut = TimelineOps.splitAll(tracks, playheadUs, lockedTracks, ::halves) { nextClipId++ }
        commit(cut.tracks)
        selectedClipId = before?.let { cut.rights[it] ?: it }
        multiSel = emptySet()
        confirmTick++
    }

    /** [c] cut in two [local] into it. */
    private fun halves(c: Clip, local: Long): Pair<Clip, Clip> {
        // Both pieces keep the placement and sound; arrival effects stay with the left piece, departure ones go right.
        val cutSrc = c.srcAt(local)
        // A ramp is cut too: each piece keeps the speeds it had over its own part of the source.
        val u = (cutSrc - c.inUs).toFloat() / c.srcLenUs.coerceAtLeast(1L)
        fun part(a: Float, b: Float) = Ramp.slice(c.ramp, a, b)
        val right = c.copy(id = nextClipId++, inUs = cutSrc, startUs = c.startUs + local, transition = null, animIn = null, snd = c.snd.copy(fadeInUs = 0L), ramp = part(u, 1f))
        return c.copy(outUs = cutSrc, animOut = null, snd = c.snd.copy(fadeOutUs = 0L), ramp = part(0f, u)) to right
    }

    // ---- speed ramps ---------------------------------------------------------------------------------------------------

    /** Sets the selected clip's speed curve (empty: back to one speed), keeping where it starts; one undo step. */
    fun setRamp(r: List<Float>, live: Boolean = false) {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks || l.clip.isCaption || assets[l.clip.assetId]?.isImage == true) return
        val old = l.clip
        var nc = old.copy(ramp = if (Ramp.isFree(r)) r else r.map { it.coerceIn(0.1f, 10f) })
        // The average speed, which the rest of the editor reads where it only needs a rough figure.
        nc = if (r.isEmpty()) nc.copy(speed = 1f) else nc.copy(speed = (nc.srcLenUs.toFloat() / nc.durationUs.coerceAtLeast(1L)).coerceIn(0.1f, 10f))
        // Ripple: what comes after it moves with its new end. Free: only what would overlap moves, gaps are kept.
        val delta = nc.endUs - old.endUs
        val ts = tracks.map { t ->
            if (t.id != l.trackId) t
            else if (isGlued(l.trackId)) t.copy(clips = t.clips.map { x -> if (x.id == old.id) nc else if (x.startUs >= old.endUs) x.copy(startUs = x.startUs + delta) else x })
            else {
                var floor = nc.endUs
                t.copy(clips = t.clips.map { x ->
                    if (x.id == old.id) nc
                    else if (x.startUs >= old.endUs) x.copy(startUs = maxOf(x.startUs, floor)).also { floor = it.endUs }
                    else x
                })
            }
        }
        if (live) liveTracks(ts) else commit(ts)
    }

    /** The speed curve sheet is open. */
    var rampOpen by mutableStateOf(false)
    fun openRamp() {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.clip.isCaption || assets[l.clip.assetId]?.isImage == true) return
        pause(); rampOpen = true
    }

    fun rampEditEnd() = canvasEditEnd()

    // ---- beats ------------------------------------------------------------------------------------------------------

    /** A beat as it lies on the timeline: the clip it belongs to, its source time there, and its number, counted along the whole timeline. */
    class Beat(val clipId: Long, val srcUs: Long, val timeUs: Long, val n: Int)

    /** Every beat on the timeline in order, by clip. Numbers follow time, so a clip moved between others renumbers them. */
    val beats: Map<Long, List<Beat>> by androidx.compose.runtime.derivedStateOf {
        val all = ArrayList<Triple<Long, Long, Long>>()
        for (t in tracks) for (c in t.clips) for (b in c.beats) if (b >= c.inUs && b < c.outUs) all += Triple(c.startUs + c.localOfSrc(b), c.id, b)
        all.sortWith(compareBy({ it.first }, { it.second }))
        var n = 0
        var last = Long.MIN_VALUE
        // Two at the very same moment (a sound and its copy) are one beat, with one number.
        all.map { (at, id, src) -> if (at - last > 2_000L || n == 0) { n++; last = at }; Beat(id, src, at, n) }.groupBy { it.clipId }
    }

    /** All of them in order. */
    val beatList: List<Beat> by androidx.compose.runtime.derivedStateOf { beats.values.flatten().sortedWith(compareBy({ it.timeUs }, { it.clipId })) }

    fun beatsClip(): Clip? = beatsClipId?.let(::locate)?.clip

    fun canBeat(c: Clip): Boolean = !c.isCaption && assets[c.assetId]?.let { it.hasAudio || it.isAudio } == true

    fun openBeats(id: Long? = selectedClipId) {
        val c = id?.let(::locate)?.clip ?: return
        if (!canBeat(c)) return
        canvasEditEnd()
        pause()
        actionClipId = null
        assets[c.assetId]?.let { waves.request(it) }
        beatsClipId = c.id
        selectedClipId = c.id
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
    }

    fun closeBeats() {
        if (isPlaying) pause()
        choosePlayRate(1f)
        beatsClipId = null
    }

    fun choosePlayRate(r: Float) {
        playRate = r
        layers.values.forEach { it.rate = r }
    }

    /** Plays the clip being marked, from the playhead (from its start again at its end), and stops at its end. */
    fun playBeats() {
        if (isPlaying) { pause(); return }
        val c = beatsClip() ?: return
        if (playheadUs < c.startUs || playheadUs >= c.endUs - 60_000L) seek(c.startUs)
        togglePlay()
        stopAtUs = c.endUs
    }

    /** The marked clip's beat right at the playhead, if there is one. */
    fun beatHere(): Beat? {
        val id = beatsClipId ?: return null
        val reach = (600_000f / meta.fps).toLong().coerceAtLeast(12_000L)
        return beats[id]?.minByOrNull { abs(it.timeUs - playheadUs) }?.takeIf { abs(it.timeUs - playheadUs) <= reach }
    }

    /** Marks a beat at the playhead, also while playing. */
    fun addBeat() {
        val c = beatsClip() ?: return
        if (playheadUs < c.startUs || playheadUs >= c.endUs) return
        val src = c.srcAt(playheadUs - c.startUs)
        // A finger that bounces does not leave two.
        if (c.beats.any { abs(it - src) < 40_000L * c.speed }) return
        setBeats(c.id, (c.beats + src).sorted())
    }

    fun removeBeat(clipId: Long, srcUs: Long) {
        val c = locate(clipId)?.clip ?: return
        if (srcUs in c.beats) setBeats(clipId, c.beats - srcUs)
    }

    /** Takes away every beat the clip plays (those trimmed out of view stay). */
    fun clearBeats() {
        val c = beatsClip() ?: return
        setBeats(c.id, c.beats.filter { it !in c.inUs until c.outUs })
    }

    /** One undo step, without stopping or reloading anything that plays. */
    private fun setBeats(id: Long, list: List<Long>) {
        if (locate(id)?.trackId in lockedTracks || locate(id)?.clip?.beats == list) return
        pushUndo(tracks)
        tracks = withClip(id) { listOf(it.copy(beats = list)) }
        canUndo = true
        canRedo = false
        hapticTick++
        save()
    }

    fun jumpBeat(forward: Boolean) {
        val list = beatsClipId?.let { beats[it] } ?: return
        (if (forward) list.firstOrNull { it.timeUs > playheadUs + 4_000 } else list.lastOrNull { it.timeUs < playheadUs - 4_000 })?.let { seek(it.timeUs) }
    }

    // ---- markers -----------------------------------------------------------------------------------------------------

    /** Flags on the timeline (µs), set by a double tap on the playhead's time, also while playing; the magnet catches them. */
    var markers by mutableStateOf<List<Long>>(emptyList())
        private set

    /** Plants a flag at the playhead, or takes away the one there. Does not stop playback. */
    fun toggleMarker() {
        val tol = (1_000_000f / meta.fps).toLong()
        val near = markers.firstOrNull { abs(it - playheadUs) <= tol }
        if (near != null) markerNames = markerNames - near
        markers = if (near != null) markers - near else (markers + playheadUs).sorted()
        confirmTick++
        save()
    }

    fun removeMarker(us: Long) { markers = markers - us; markerNames = markerNames - us; save() }
    fun clearMarkers() { markers = emptyList(); markerNames = emptyMap(); save() }

    /** Nomes das bandeiras, pelo tempo de cada uma. */
    var markerNames by mutableStateOf<Map<Long, String>>(emptyMap())
        private set

    fun nameMarker(us: Long, name: String) {
        val clean = name.trim().take(40)
        markerNames = if (clean.isEmpty()) markerNames - us else markerNames + (us to clean)
        save()
    }

    fun jumpMarker(forward: Boolean) {
        val t = if (forward) markers.firstOrNull { it > playheadUs + 1000 } else markers.lastOrNull { it < playheadUs - 1000 }
        t?.let { seek(it) }
    }

    // ---- freeze frame, save frame ---------------------------------------------------------------------------------

    /** Busy making a freeze frame or saving a frame. */
    var stillBusy by mutableStateOf(false)
        private set

    /**
     * Freeze frame: the frame under the playhead held for [holdUs] as a picture clip, the clip split around it and what
     * follows on its lane moved later. The held frame keeps the clip's place, grade, effects and key.
     */
    /**
     * Freeze frame: the exact frame under the playhead (decoded from the original file at full size, not the proxy)
     * becomes a still of [holdUs] placed right after the end of its clip on the same layer, carrying the clip's grade,
     * place and size. What came after on that layer moves along to make room. The clip itself is left whole.
     */
    fun freezeFrame(holdUs: Long = 1_500_000L) {
        val l = (selectedClipId?.let(::locate)?.takeIf { playheadUs >= it.clip.startUs && playheadUs < it.clip.endUs } ?: topVideoAt(playheadUs)) ?: return
        val a = assets[l.clip.assetId]?.takeIf { !it.isAudio && !it.isImage } ?: return
        if (l.trackId in lockedTracks || stillBusy) return
        pause()
        stillBusy = true
        val app = getApplication<Application>()
        val c = l.clip
        val local = (playheadUs - c.startUs).coerceIn(0L, c.durationUs - 1)
        val src = c.srcAt(local)
        val path = originalOf(a)
        viewModelScope.launch {
            val img = withContext(Dispatchers.IO) {
                runCatching {
                    // The exact decoder first (full size, any format); if it cannot finish in a few seconds (some
                    // decoders never hand the frame over), the system's own reader of the closest frame instead.
                    val t0 = System.nanoTime()
                    val deadline = t0 + 6_000_000_000L
                    val g = ExactFrameGrabber(app)
                    val exact = runCatching { try { g.grab(path, src, a.width, a.height) { System.nanoTime() > deadline } } finally { g.close() } }
                        .onFailure { android.util.Log.w("Freeze", "exact grab failed", it) }.getOrNull()
                    val bmp = exact ?: runCatching {
                        val r = android.media.MediaMetadataRetriever()
                        try {
                            if (path.startsWith("content:") || path.startsWith("file:")) r.setDataSource(app, Uri.parse(path)) else r.setDataSource(path)
                            r.getFrameAtTime(src, android.media.MediaMetadataRetriever.OPTION_CLOSEST)
                        } finally { r.release() }
                    }.onFailure { android.util.Log.w("Freeze", "retriever failed", it) }.getOrNull() ?: return@runCatching null
                    val tGrab = System.nanoTime()
                    val dir = File(app.filesDir, "frames").apply { mkdirs() }
                    // JPEG at full quality: the frame came from 4:2:0 video, so nothing visible is lost, and it is
                    // written in a fraction of the time a lossless PNG of a 4K frame takes (seconds, on a phone).
                    val f = File(dir, "freeze-${System.currentTimeMillis()}.jpg")
                    f.outputStream().buffered(1 shl 16).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, it) }
                    android.util.Log.i("Freeze", "grab ${(tGrab - t0) / 1_000_000} ms (${if (exact != null) "exact" else "retriever"}), write ${(System.nanoTime() - tGrab) / 1_000_000} ms, ${bmp.width}x${bmp.height}")
                    MediaProbe.probe(app, Uri.fromFile(f))?.copy(name = "Freeze frame", dateMs = System.currentTimeMillis())
                }.onFailure { android.util.Log.w("Freeze", "failed", it) }.getOrNull()
            }
            stillBusy = false
            if (img == null) { tell("Couldn't freeze this frame"); return@launch }
            val asset = img.copy(id = (assets.keys.maxOrNull() ?: 0) + 1)
            assets = assets + (asset.id to asset)
            val at = c.endUs
            val frozen = c.copy(id = nextClipId++, assetId = asset.id, inUs = 0L, outUs = holdUs, startUs = at, speed = 1f, ramp = emptyList(), transition = null, animIn = null, animOut = null,
                snd = c.snd.copy(muted = true), stab = null, cinema = null, keys = emptyList(), tf = c.tfAt(local), link = 0L)
            val ts = tracks.map { t ->
                if (t.id != l.trackId) t
                else t.copy(clips = t.clips.map { x -> if (x.id != c.id && x.startUs >= c.endUs) x.copy(startUs = x.startUs + holdUs) else x } + frozen)
            }
            commit(ts)
            selectedClipId = frozen.id
            save()
        }
    }

    /** Saves the frame under the playhead, as the export draws it (every layer, grade, text), to Pictures/Graden. */
    fun saveFrame() {
        if (stillBusy) return
        pause()
        stillBusy = true
        val app = getApplication<Application>()
        val us = playheadUs.coerceIn(0L, (tracks.maxOfOrNull { it.endUs } ?: 1L) - 1)
        val proj = exportProject(ColorSpaces.REC709.name)
        val w = meta.width; val h = meta.height
        val name = meta.name.ifBlank { "Graden" }.replace(Regex("[^A-Za-z0-9 _-]"), "") + " " + timecode(us, meta.fps).replace(':', '.')
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val comp = com.graden.editor.export.Compositor(app, proj, w, h)
                    val bmp = try {
                        check(comp.start(null))
                        comp.render(us, 0L)
                        val buf = java.nio.ByteBuffer.allocateDirect(w * h * 4).order(java.nio.ByteOrder.nativeOrder())
                        comp.readFrame(buf)
                        buf.position(0)
                        val b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                        b.copyPixelsFromBuffer(buf)
                        android.graphics.Bitmap.createBitmap(b, 0, 0, w, h, android.graphics.Matrix().apply { preScale(1f, -1f) }, false)
                    } finally { comp.release() }
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
                        put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES + "/Graden")
                    }
                    val uri = app.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("no media store")
                    app.contentResolver.openOutputStream(uri)!!.use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    true
                }.onFailure { android.util.Log.w("SaveFrame", "failed", it) }.getOrDefault(false)
            }
            stillBusy = false
            tell(if (ok) "Frame saved to Pictures/Graden" else "Couldn't save the frame")
        }
    }

    // ---- remove silence ----------------------------------------------------------------------------------------------

    /**
     * The quiet stretches of clip [id] that Remove silence would cut, in source time: every run below [thresholdDb]
     * (from the waveform's 20 ms peaks) at least [minMs] long, shortened by [padMs] at each end so words keep their
     * breath. Empty while the waveform is still being read.
     */
    fun silences(id: Long, thresholdDb: Float, minMs: Float, padMs: Float): List<LongRange> {
        val c = locate(id)?.clip ?: return emptyList()
        val a = assets[c.assetId] ?: return emptyList()
        val peaks = waves.get(a) ?: run { waves.request(a); return emptyList() }
        val rate = WaveformCache.PEAKS_PER_SEC
        val th = 10f.pow(thresholdDb / 20f) * 255f
        val i0 = (c.inUs * rate / 1_000_000L).toInt().coerceIn(0, peaks.size)
        val i1 = (c.outUs * rate / 1_000_000L).toInt().coerceIn(i0, peaks.size)
        val out = ArrayList<LongRange>()
        val pad = (padMs * 1000).toLong()
        var start = -1
        for (i in i0..i1) {
            val quiet = i < i1 && (peaks[i].toInt() and 0xFF) < th
            if (quiet && start < 0) start = i
            if (!quiet && start >= 0) {
                val s0 = start * 1_000_000L / rate; val s1 = i * 1_000_000L / rate
                // A silence at the very start or end of the clip is cut right to the edge.
                val a0 = if (start <= i0) c.inUs else s0 + pad
                val a1 = if (i >= i1) c.outUs else s1 - pad
                if (s1 - s0 >= (minMs * 1000).toLong() && a1 - a0 > 20_000L) out += a0..a1
                start = -1
            }
        }
        return out
    }

    /** Cuts [silences] out of clip [id]: one undo step. On V0 everything after closes up. Returns how many were cut. */
    fun removeSilences(id: Long, thresholdDb: Float, minMs: Float, padMs: Float): Int {
        val l = locate(id) ?: return 0
        if (l.trackId in lockedTracks) return 0
        val c = l.clip
        val cuts = silences(id, thresholdDb, minMs, padMs)
        if (cuts.isEmpty()) return 0
        // The parts that stay, in source time.
        val keep = ArrayList<Pair<Long, Long>>()
        var from = c.inUs
        for (r in cuts) { if (r.first > from) keep += from to r.first; from = r.last }
        if (c.outUs > from) keep += from to c.outUs
        val pieces = ArrayList<Clip>()
        var at = c.startUs
        for ((k, p) in keep.withIndex()) {
            if (p.second - p.first < MIN_CLIP_US / 2) continue
            val first = k == 0; val last = k == keep.size - 1
            val piece = c.copy(
                id = if (pieces.isEmpty()) c.id else nextClipId++, inUs = p.first, outUs = p.second, startUs = at,
                transition = if (first) c.transition else null, animIn = if (first) c.animIn else null, animOut = if (last) c.animOut else null,
                snd = c.snd.copy(fadeInUs = if (first) c.snd.fadeInUs else 0L, fadeOutUs = if (last) c.snd.fadeOutUs else 0L),
            )
            pieces += piece
            at += piece.durationUs
        }
        if (pieces.isEmpty()) return 0
        val removedUs = c.durationUs - pieces.sumOf { it.durationUs }
        var next = withClip(c.id) { pieces }
        if (l.trackId == V0 && v0Ripple) next = ripple(next.map { t -> if (t.id != V0) t else t.copy(clips = pack(t.clips)) }, c.endUs, -removedUs)
        commit(next)
        if (soundClipId != null) soundClipId = pieces.first().id
        selectedClipId = pieces.first().id
        return cuts.size
    }

    fun deleteSelected() {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks) return
        val group = linkedIds(l.clip.id)
        if (group.size >= 2) {
            // Delete num clip ligado apaga o grupo inteiro.
            multiSel = group
            selectedClipId = null
            deleteMulti()
            return
        }
        val removed = withClip(l.clip.id) { emptyList() }
        commit(if (l.trackId == V0 && v0Ripple) ripple(removed, l.clip.endUs, -l.clip.durationUs) else removed)
    }

    /** O vão da faixa [trackId] que contém [us], se houver. */
    fun gapAt(trackId: Int, us: Long): Gap? {
        val t = tracks.firstOrNull { it.id == trackId } ?: return null
        var prevEnd = 0L
        for (c in t.clips.sortedBy { it.startUs }) {
            if (us < c.startUs) return if (us >= prevEnd && c.startUs - prevEnd >= 1000L) Gap(trackId, prevEnd, c.startUs) else null
            prevEnd = maxOf(prevEnd, c.endUs)
        }
        return null
    }

    /** Toque num vão: seleciona (outro toque no mesmo, ou fora, solta). */
    fun tapGap(trackId: Int, us: Long) {
        multiSel = emptySet()
        val found = gapAt(trackId, us)
        if (found == null || trackId in lockedTracks) { tapClip(null); return }
        val same = selectedGap?.let { it.trackId == found.trackId && it.startUs == found.startUs } == true
        selectedClip(null)
        selectedGap = if (same) null else found
    }

    private fun selectedClip(id: Long?) { selectedClipId = id; actionClipId = null; cutMarksHidden = false }

    /** Fecha o vão selecionado. Na V0 as outras faixas acompanham, para o som não perder a sincronia. */
    fun deleteGap() {
        val gp = selectedGap ?: return
        if (gp.trackId in lockedTracks) return
        val len = gp.endUs - gp.startUs
        val ts = if (gp.trackId == V0) ripple(tracks, gp.endUs, -len, includeV0 = true)
        else tracks.map { t -> if (t.id != gp.trackId) t else t.copy(clips = t.clips.map { if (it.startUs >= gp.endUs) it.copy(startUs = it.startUs - len) else it }) }
        confirmTick++
        commit(ts)
    }

    fun toggleGlue(trackId: Int) {
        if (trackId < 0) return
        val on = trackId !in gluedTracks
        gluedTracks = if (on) gluedTracks + trackId else gluedTracks - trackId
        saveGlued()
        clearDrop()
        if (on && trackId == V0 && V0 !in lockedTracks) {
            // V0 volta a ser sem espaços: os buracos fecham e as outras faixas acompanham (um passo de undo).
            val gaps = ArrayList<Pair<Long, Long>>()
            var cursor = 0L
            for (c in tracks.first { it.id == V0 }.clips.sortedBy { it.startUs }) {
                if (c.startUs > cursor) gaps += cursor to c.startUs
                cursor = c.endUs
            }
            if (gaps.isNotEmpty()) {
                var ts = tracks
                for ((from, to) in gaps.asReversed()) ts = ripple(ts, to, from - to)
                commit(ts)
            }
        } else if (on && trackId !in lockedTracks) {
            // Lane colada fora da V0: os vãos entre clips fecham (só nela; o primeiro clip fica onde está).
            val clips = tracks.firstOrNull { it.id == trackId }?.clips?.sortedBy { it.startUs } ?: emptyList()
            val hasGap = clips.zipWithNext().any { (a, b) -> b.startUs > a.endUs }
            if (hasGap) commit(tracks)
        }
    }

    /** Deleta e fecha o espaço em todas as faixas destravadas (áudio acompanha). */
    fun rippleDeleteSelected() {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks) return
        commit(ripple(withClip(l.clip.id) { emptyList() }, l.clip.endUs, -l.clip.durationUs, includeV0 = true))
    }

    /**
     * Duplicate: a parallel copy at the same time, on the next lane of the same kind above this one. If that
     * lane has anything in the way (even partly), nothing there is moved: a new lane is opened directly
     * above this one for the copy instead.
     */
    /**
     * Duplicate: a parallel copy at the same time, on a new lane opened directly above this one, so nothing
     * already on the timeline is moved or covered.
     */
    fun duplicateSelected() {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks) return
        val group = linkedIds(l.clip.id).mapNotNull(::locate).filter { it.trackId !in lockedTracks }
        if (group.size >= 2) {
            // Duplicate num clip ligado duplica o grupo inteiro, cada um numa faixa nova acima da sua,
            // e as cópias nascem ligadas entre si num grupo novo.
            val newLink = nextClipId++
            val list = tracks.toMutableList()
            val copies = ArrayList<Long>()
            var mainCopy: Long? = null
            for (g in group.sortedByDescending { tracks.indexOfFirst { t -> t.id == it.trackId } }) {
                val gi = list.indexOfFirst { it.id == g.trackId }
                val src = list[gi]
                val copy = g.clip.copy(id = nextClipId++, transition = null, link = newLink)
                copies += copy.id
                if (g.clip.id == l.clip.id) mainCopy = copy.id
                list.add(gi + 1, Track(nextTrackId++, src.video, listOf(copy),
                    if (src.adjustment) nextAdjustmentName(list) else nextName(src.video, list), src.captions, src.adjustment))
            }
            commit(list)
            selectedClipId = mainCopy
            multiSel = copies.toSet()
            return
        }
        val idx = tracks.indexOfFirst { it.id == l.trackId }
        val src = tracks[idx]
        // A transition belongs to the cut it sits on; the copy has no cut, so it starts plain.
        val copy = l.clip.copy(id = nextClipId++, transition = null, link = 0L)
        val list = tracks.toMutableList()
        list.add(idx + 1, Track(nextTrackId++, src.video, listOf(copy),
            if (src.adjustment) nextAdjustmentName(list) else nextName(src.video, list), src.captions, src.adjustment))
        commit(list)
        selectedClipId = copy.id
    }

    // ---- copiar e colar clipes ------------------------------------------------------------------

    /**
     * The copied clips: a little project of its own (their lanes, with starts counted from the first one, and the
     * media they use). Also written to disk, so it can be pasted into another project or after closing the app.
     */
    private var copied by mutableStateOf<ProjectStore.Loaded?>(null)

    private val clipboardDir get() = File(getApplication<Application>().filesDir, "clipboard")

    /** Há algo copiado esperando para ser colado. */
    val hasClipboard: Boolean get() = copied != null

    fun clearClipboard() {
        copied = null
        val dir = clipboardDir
        viewModelScope.launch(saver) { runCatching { dir.deleteRecursively() } }
    }

    /**
     * The copied style: a preset of the clip it came from (transform, keyframes, crop, opacity,
     * Motion Blur, Mirror, Effects and Blend), keyframe times as a share of the clip, so pasting it
     * stretches them to the new clip. Also written to disk, like the clip clipboard.
     */
    private var copiedStyle by mutableStateOf<TransformPreset?>(null)

    private val styleFile get() = File(getApplication<Application>().filesDir, "style-clipboard.json")

    val hasStyleClipboard: Boolean get() = copiedStyle != null

    fun clearStyleClipboard() {
        copiedStyle = null
        val f = styleFile
        viewModelScope.launch(saver) { runCatching { f.delete() } }
    }

    /** Whether the selected clip has any style worth copying. */
    val selectedHasStyle: Boolean
        get() = motionClip()?.let { c ->
            !c.tf.isIdentity || c.keys.isNotEmpty() || c.opacity != 1f || c.motionBlur.on ||
                c.mirrors.isNotEmpty() || c.efx != Efx() || c.blend != Blend.NORMAL
        } == true

    /** Copies the selected picture, adjustment or text clip's style. */
    fun copyStyle() {
        if (!selectedHasStyle) return
        val c = motionClip() ?: return
        val style = TransformPreset.of("Style", c, wholeStyle = true)
        copiedStyle = style
        val f = styleFile
        viewModelScope.launch(saver) { runCatching { f.writeText(style.toJson().toString()) } }
        say("Style copied")
    }

    /** Puts the copied style on the selected clip, as one undo step. */
    fun pasteStyle() {
        val style = copiedStyle ?: return
        val c = motionClip() ?: return
        if (locate(c.id)?.trackId in lockedTracks) { say("This layer is locked"); return }
        commit(withClip(c.id) { listOf(style.applyTo(it)) })
        say("Style pasted")
    }

    /** Copia a seleção múltipla (marquee) ou, se não há, o clipe selecionado. */
    fun copySelected() {
        val ids = when {
            multiSel.isNotEmpty() -> multiSel.toList()
            selectedClipId != null -> linkedIds(selectedClipId!!).toList()
            else -> emptyList()
        }
        val found = ids.mapNotNull { id ->
            val l = locate(id) ?: return@mapNotNull null
            val t = tracks.firstOrNull { it.id == l.trackId } ?: return@mapNotNull null
            Triple(l, t, tracks.indexOf(t))
        }
        if (found.isEmpty()) return
        val first = found.minOf { it.first.startUs }
        val chosen = found.map { it.first.clip.id }.toSet()
        // Lanes in their own order, bottom to top, each holding only what was copied.
        val lanes = tracks.mapNotNull { t ->
            val clips = t.clips.filter { it.id in chosen }.sortedBy { it.startUs }.map { it.copy(startUs = it.startUs - first) }
            if (clips.isEmpty()) null else t.copy(clips = clips)
        }
        val used = lanes.flatMap { it.clips }.map { it.assetId }.toMutableSet()
        used += used.mapNotNull { assets[it]?.reverseOf?.takeIf { original -> original >= 0 } }
        val pool = assets.filterKeys { it in used }
        val board = ProjectStore.Loaded(pool, lanes, UiState(), meta)
        copied = board
        val dir = clipboardDir
        viewModelScope.launch(saver) { runCatching { ProjectStore(dir).save(pool.values, lanes, UiState(), board.meta) } }
        say(if (found.size == 1) "Clip copied" else "${found.size} clips copied")
    }

    /** Recorta a seleção: copia para a mesma área de transferência e remove; colar é o Paste de sempre. */
    fun cutSelected() {
        copySelected()
        val n = copied?.tracks?.sumOf { it.clips.size } ?: return
        if (multiSel.isNotEmpty()) deleteMulti() else deleteSelected()
        say(if (n == 1) "Clip cut" else "$n clips cut")
    }

    /**
      Cola o que foi copiado pela posição do playhead, na faixa de mesmo nome e tipo (ou numa nova): sobre um clipe, vai
      para a borda mais próxima da faixa do primeiro clipe copiado (início se o playhead está na metade esquerda, fim na
      direita); num corte, entra no corte; fora de qualquer clipe, entra no playhead. Insere (empurra o que vem
      depois), não sobrescreve. Vários clipes mantêm a distância que tinham entre si. Funciona entre projetos: a mídia
      que não está no aparelho entra como offline, com a estrutura toda.
     */
    fun pasteClip() {
        val board = copied ?: return
        val lanes = board.tracks.filter { it.clips.isNotEmpty() }
        if (projectId == null || lanes.isEmpty()) return

        // Which lane here each copied lane goes to; null: a new one.
        val taken = HashSet<Int>()
        val dest: Map<Int, Track?> = lanes.associate { s ->
            fun fits(d: Track) = d.video == s.video && d.id !in taken
            val d = tracks.firstOrNull { it.name == s.name && fits(it) }
            d?.let { taken += it.id }
            s.id to d
        }
        if (dest.values.any { it != null && it.id in lockedTracks }) { say("This layer is locked"); return }

        val app = getApplication<Application>()
        val plan = MediaMatch.plan(board.assets.values, assets) { a ->
            runCatching { app.contentResolver.openFileDescriptor(Uri.parse(a.uri), "r")!!.close() }.isSuccess
        }

        // An empty timeline takes the structure as it was, gaps and all: lanes in Ripple would close them.
        val gaps = lanes.any { t -> t.clips.zipWithNext().any { (a, b) -> b.startUs > a.endUs } || (t.pictures && t.clips.first().startUs > 0L) }
        if (gaps && gluedTracks.isNotEmpty() && tracks.all { it.clips.isEmpty() }) {
            gluedTracks = emptySet()
            saveGlued()
        }

        val first = lanes.minBy { t -> t.clips.minOf { it.startUs } }
        val over = dest[first.id]?.clips?.firstOrNull { playheadUs >= it.startUs && playheadUs < it.endUs }
        val at = when {
            over == null -> playheadUs
            playheadUs - over.startUs < over.durationUs / 2 -> over.startUs
            else -> over.endUs
        }
        // Clipes ligados entre si continuam ligados, num grupo novo; a ligação com quem não foi copiado se perde.
        val newLinks = lanes.flatMap { it.clips }.map { it.link }.filter { it != 0L }.groupingBy { it }.eachCount()
            .filterValues { it >= 2 }.keys.associateWith { nextClipId++ }
        val fresh: Map<Int, List<Clip>> = lanes.associate { t ->
            t.id to t.clips.map { c ->
                // A transição pertence ao corte: só continua se o clipe que termina onde este começa também foi copiado.
                val keep = c.transition != null && t.clips.any { p -> p !== c && p.endUs == c.startUs }
                c.copy(
                    id = nextClipId++,
                    assetId = plan.ids[c.assetId] ?: c.assetId,
                    transition = if (keep) c.transition else null,
                    startUs = at + c.startUs,
                    link = newLinks[c.link] ?: 0L,
                )
            }
        }
        assets = plan.pool
        for (a in plan.fresh) {
            proxyBuilder.enqueue(a)
            waves.request(a)
        }
        if (plan.fresh.any { it.hdr }) probeColours()

        var ts = tracks
        confirmTick++
        // A V0 colada primeiro: ela empurra as outras faixas, e o que se cola nelas entra depois. Depois os vídeos, de
        // baixo para cima, e os áudios, de cima para baixo: assim as faixas novas nascem na mesma ordem.
        val (video, audio) = lanes.partition { it.video }
        val order = (video + audio.asReversed()).sortedByDescending { dest[it.id]?.id == V0 && v0Ripple }
        for (src in order) {
            val clips = fresh.getValue(src.id)
            val laneId = dest[src.id]?.id
            val lane = ts.firstOrNull { it.id == laneId }
            if (lane == null) {
                // Não há faixa igual aqui: vai para uma nova do mesmo tipo.
                val list = ts.toMutableList()
                val slot = if (src.video) list.indexOfLast { if (src.captions) it.video else if (src.adjustment) it.pictures || it.adjustment else it.pictures } + 1 else 0
                val name = src.name.takeIf { n -> list.none { it.name == n } && n != "V0" }
                    ?: if (src.adjustment) nextAdjustmentName(list) else nextName(src.video, list)
                list.add(slot, Track(nextTrackId++, src.video, clips, name, src.captions, src.adjustment))
                ts = list
            } else if (lane.id == V0 && v0Ripple) {
                val index = lane.clips.count { it.startUs < at }
                var next = ts
                clips.forEachIndexed { k, c -> next = insertV0(next, c, index + k) }
                ts = ripple(next, at, clips.sumOf { it.durationUs })
            } else {
                val from = clips.minOf { it.startUs }
                val to = clips.maxOf { it.endUs }
                val after = lane.clips.filter { it.startUs >= from }.minOfOrNull { it.startUs }
                val push = if (after == null) 0L else (to - after).coerceAtLeast(0L)
                var next = makeRoom(ts, lane.id, from, push)
                for (c in clips) next = insert(next, c, lane.id, src.video, c.startUs)
                ts = next
            }
        }
        commit(ts)
        val pasted = fresh.values.flatten()
        if (pasted.size == 1) { selectedClipId = pasted[0].id; multiSel = emptySet() }
        else { selectedClipId = null; multiSel = pasted.map { it.id }.toSet() }
        val missing = pasted.count { !it.isCaption && !it.isAdjustment && assets[it.assetId]?.offline == true }
        if (missing > 0) tell("$missing pasted clip${if (missing == 1) "" else "s"} offline: import the media to relink")
    }

    // ---- seleção em retângulo (marquee) ---------------------------------------------------------

    /** O dedo segurou num espaço livre: solta qualquer seleção e para a reprodução. */
    fun marqueeStart() { pause(); selectedClip(null); selectedGap = null; multiSel = emptySet() }

    /** Durante o arrasto: marca ao vivo os clipes dentro do retângulo. */
    fun marqueePick(ids: Set<Long>) { if (ids != multiSel) multiSel = ids }

    /** Soltou o dedo: se pegou um clipe só, vira a seleção normal dele (com a barra de ferramentas). */
    fun marqueeEnd() {
        val ids = multiSel
        if (ids.size == 1) { multiSel = emptySet(); selectedClip(ids.first()); retargetTransform() }
    }

    /** Apaga os clipes marcados (as faixas travadas ficam como estão); na V0 colada as outras faixas acompanham. */
    fun deleteMulti() {
        val ls = multiSel.mapNotNull(::locate).filter { it.trackId !in lockedTracks }.sortedByDescending { it.startUs }
        if (ls.isEmpty()) return
        var ts = tracks
        for (l in ls) {
            ts = ts.map { t -> if (t.id != l.trackId) t else t.copy(clips = t.clips.filter { it.id != l.clip.id }) }
            if (l.trackId == V0 && v0Ripple) ts = ripple(ts, l.clip.endUs, -l.clip.durationUs)
        }
        multiSel = emptySet()
        commit(ts)
    }

    fun undo() {
        if (canvasBefore != null && visitUndo.isNotEmpty()) {
            visitRedo.addLast(tracks)
            visitMarkAt = 0L
            apply(visitUndo.removeLast())
            canUndo = visitUndo.isNotEmpty() || undo.isNotEmpty()
            canRedo = true
            return
        }
        val prev = undo.removeLastOrNull() ?: return
        redo.addLast(tracks)
        apply(prev)
        saveHistorySoon()
    }

    fun redo() {
        if (canvasBefore != null && visitRedo.isNotEmpty()) {
            visitUndo.addLast(tracks)
            visitMarkAt = 0L
            apply(visitRedo.removeLast())
            canUndo = true
            canRedo = visitRedo.isNotEmpty() || redo.isNotEmpty()
            return
        }
        val next = redo.removeLastOrNull() ?: return
        undo.addLast(tracks)
        apply(next)
        saveHistorySoon()
    }

    private fun pushUndo(before: List<Track>) {
        undo.addLast(before)
        if (undo.size > 200) undo.removeFirst()
        redo.clear()
        saveHistorySoon()
    }

    // Undo history is kept with the project (its most recent steps), so it survives closing the app.
    private val saveHistoryLater = Runnable {
        val st = store ?: return@Runnable
        val u = undo.toList().takeLast(HISTORY_KEPT)
        val r = redo.toList().takeLast(HISTORY_KEPT)
        viewModelScope.launch(saver) { runCatching { st.saveHistory(u, r) } }
    }

    private fun saveHistorySoon() {
        main.removeCallbacks(saveHistoryLater)
        main.postDelayed(saveHistoryLater, 1200)
    }

    private fun commit(ts: List<Track>) {
        pushUndo(tracks)
        apply(ts)
    }

    /**
     * Rules 1, 2, 4 and 5: V0 always exists and is packed from zero, empty lanes close, no video layer
     * sits below V0, and with V0 empty the layer above it becomes V0. Lane order is otherwise kept.
     */
    private fun normalize(ts: List<Track>): List<Track> {
        var list = ts.filter { it.id == V0 || it.clips.isNotEmpty() }.map { t -> t.copy(clips = t.clips.sortedBy { it.startUs }) }
        if (list.none { it.id == V0 }) {
            val at = list.indexOfFirst { it.video }.let { if (it < 0) list.size else it }
            list = list.take(at) + Track(V0, true, emptyList()) + list.drop(at)
        }
        val base = list.indexOfFirst { it.id == V0 }
        // Only a layer of pictures takes V0's place (never a caption layer).
        val above = list.drop(base + 1).firstOrNull { it.pictures }
        if (list[base].clips.isEmpty() && above != null && above.id !in lockedTracks && V0 !in lockedTracks) {
            // The layer's eye and mute state follow it down to V0.
            fun carry(set: Set<Int>) = if (above.id in set) set - above.id + V0 else set - V0
            hiddenTracks = carry(hiddenTracks)
            mutedTracks = carry(mutedTracks)
            gluedTracks = carry(gluedTracks)
            saveGlued()
            if (v0Ripple) {
                // Os espaços da camada fecham ao virar V0 sem espaços; as outras faixas acompanham.
                val gaps = ArrayList<Pair<Long, Long>>()
                var cursor = 0L
                for (c in above.clips) {
                    if (c.startUs > cursor) gaps += cursor to c.startUs
                    cursor = c.endUs
                }
                for ((from, to) in gaps.asReversed()) list = ripple(list, to, from - to)
            }
            list = list.filter { it.id != above.id }.map { if (it.id == V0) it.copy(clips = above.clips) else it }
        }
        val v0 = list.indexOfFirst { it.id == V0 }
        val stray = list.take(v0).filter { it.video }
        if (stray.isNotEmpty()) list = list.take(v0).filter { !it.video } + list[v0] + stray + list.drop(v0 + 1)
        // Text lanes are visual layers like any other: named V1, V2… (projects from before called them C1, C2…).
        if (list.any { it.captions && it.name.startsWith("C") }) {
            val named = ArrayList<Track>()
            for (t in list) named += if (t.captions && t.name.startsWith("C")) t.copy(name = nextName(true, list.filter { o -> !(o.captions && o.name.startsWith("C")) } + named)) else t
            list = named
        }
        // Lane colada não tem espaços entre clips: o normalize fecha qualquer vão que uma edição abra
        // (delete, trim, mover para fora). A V0 cola desde o zero; as outras mantêm onde o primeiro clip está.
        return list.map { t ->
            // Adjustment lanes never pack: their clips keep their exact frame places.
            if (isGlued(t.id) && t.clips.none { it.isAdjustment }) t.copy(clips = pack(t.clips, if (t.id == V0) 0L else t.clips.firstOrNull()?.startUs ?: 0L)) else t
        }
    }

    private fun apply(ts: List<Track>, save: Boolean = true) {
        selectedGap = null
        tracks = normalize(ts)
        playheadUs = playheadUs.coerceIn(0L, totalUs)
        if (selectedClipId?.let(::locate) == null) selectedClipId = null
        if (multiSel.isNotEmpty()) multiSel = multiSel.filter { locate(it) != null }.toSet()
        val ids = tracks.map { it.id }.toSet()
        (layers.keys - ids).forEach {
            layers.remove(it)?.release()
            trackVisible.remove(it)
            layerActive.remove(it)
        }
        for (id in ids) if (id !in layers) {
            val lane = tracks.first { it.id == id }
            layerActive[id] = 0
            layers[id] = LayerPlayer(getApplication(), audioOnly = !lane.video, probeName = "T$id") { active -> layerActive[id] = active }
        }
        syncLayers(true)
        canUndo = undo.isNotEmpty() || visitUndo.isNotEmpty()
        canRedo = redo.isNotEmpty() || visitRedo.isNotEmpty()
        if (save) save()
    }

    /** False while a change is waiting to be written; the save button shows it. */
    var allSaved by mutableStateOf(true)
        private set
    /** When the project last reached storage (wall-clock millis). */
    var lastSavedAt by mutableLongStateOf(0L)
        private set
    /** Bumped when a save asked for with the save button has completed, for its confirmation. */
    var manualSaveTick by mutableIntStateOf(0)
        private set

    private fun uiState() = UiState(playheadUs, _pxPerSec, _laneScale, _snap, mutedTracks, hiddenTracks, lockedTracks, markers, markerNames.filterKeys { it in markers })

    /** Every edit is written straight away, in the background. */
    private fun save() {
        main.removeCallbacks(saveLater)
        val st = store ?: return
        val m = meta
        val a = assets.values.toList()
        val t = tracks
        val ui = uiState()
        val fl = folders
        allSaved = false
        viewModelScope.launch(saver) {
            runCatching { st.save(a, t, ui, m, fl) }.onSuccess {
                main.post {
                    lastSavedAt = System.currentTimeMillis()
                    allSaved = true
                }
            }
        }
    }

    // Small changes that happen in bursts (zooming, scrolling the playhead) are written once they settle.
    private val saveLater = Runnable { save() }

    private fun saveSoon() {
        allSaved = false
        main.removeCallbacks(saveLater)
        main.postDelayed(saveLater, 800)
    }

    /** Writes now, on this thread: used when the app goes to the background, so nothing is lost if it is then closed. */
    fun flush() {
        main.removeCallbacks(saveLater)
        if (main.hasCallbacks(saveHistoryLater)) {
            main.removeCallbacks(saveHistoryLater)
            store?.let { st -> runCatching { st.saveHistory(undo.toList().takeLast(HISTORY_KEPT), redo.toList().takeLast(HISTORY_KEPT)) } }
        }
        val st = store ?: return
        runCatching { st.save(assets.values.toList(), tracks, uiState(), meta, folders) }.onSuccess {
            lastSavedAt = System.currentTimeMillis()
            allSaved = true
        }
    }

    /** The save button: writes at once and confirms it. */
    fun saveManually() {
        flush()
        manualSaveTick++
    }

    val clipCount: Int get() = tracks.sumOf { it.clips.size }

    /** Whether any clip on lane [trackId] has sound (a visual lane then offers a mute). */
    fun laneHasSound(trackId: Int): Boolean = tracks.firstOrNull { it.id == trackId }?.clips?.any { c -> assets[c.assetId]?.let { it.hasAudio && !it.isImage } == true } == true

    fun toggleMute(trackId: Int) {
        mutedTracks = if (trackId in mutedTracks) mutedTracks - trackId else mutedTracks + trackId
        syncLayers(false)
        saveSoon()
    }

    fun toggleHidden(trackId: Int) {
        hiddenTracks = if (trackId in hiddenTracks) hiddenTracks - trackId else hiddenTracks + trackId
        saveSoon()
    }

    fun toggleLock(trackId: Int) {
        lockedTracks = if (trackId in lockedTracks) lockedTracks - trackId else lockedTracks + trackId
        saveSoon()
        if (selectedClipId?.let(::locate)?.trackId == trackId) selectedClipId = null
    }

    // ---- transport -----------------------------------------------------------------

    /**
     * What playback reads for [a]. Video always plays from a proxy, never the original: the edit proxy, or until
     * that is made the quick scrub proxy (picture only). With neither yet, there is nothing to play (null) and the
     * clip waits: the original is never played, since proxies are always made in the end. Sound files and pictures
     * are light and play as they are.
     */
    private fun sourceOf(a: MediaAsset): String? {
        if (a.isAudio || a.isImage) return originalOf(a)
        // Proxy turned off: the original plays, however heavy. A fast phone (or a light clip) keeps up; a slow one drops
        // frames, but the picture is always the real one.
                if (!usesProxy(a)) return originalOf(a)
        playProxies[a.id]?.let { return Uri.fromFile(File(it)).toString() }
        // Proxy pedido à mão e ainda sendo feito: o original toca enquanto isso.
        if (nativePlayback) return originalOf(a)
        proxies[a.id]?.let { return Uri.fromFile(File(it)).toString() }
        return null
    }

    /**
     * Play the original files instead of the edit proxies (remembered on this phone). Off by default: proxies keep
     * any phone smooth. On, playback is the real picture in real time, dropping frames where the phone can't keep up.
     * Scrubbing still uses the light scrub proxy, and export always reads the originals either way.
     */
            var nativePlayback by mutableStateOf(true)
        private set

    init { DeviceProfiler.editProxyEnabled = !nativePlayback }

    /** Arquivos cujo proxy de edição foi pedido com o botão Proxy (do clipe selecionado na hora). */
    var proxyWanted by mutableStateOf<Set<Int>>(emptySet())
        private set

    /** Se a reprodução de [a] lê o proxy de edição: sempre com proxy para todos, senão só nos arquivos pedidos. */
    private fun usesProxy(a: MediaAsset) = !nativePlayback || a.id in proxyWanted

    /** O arquivo do clipe selecionado, se for vídeo (fotos e sons nunca têm proxy de edição). */
    val selectedVideoAsset: MediaAsset?
        get() = selectedClipId?.let(::locate)?.clip?.let { assets[it.assetId] }?.takeIf { !it.isAudio && !it.isImage }

    /** O arquivo do clipe selecionado está com o proxy ligado. */
    val selectedHasProxy: Boolean get() = selectedVideoAsset?.let { it.id in proxyWanted } == true

        /** Guarda no aparelho quais arquivos deste projeto estão com o proxy ligado. */
    private fun saveWanted() {
        val pid = projectId ?: return
        val uris = proxyWanted.mapNotNull { assets[it]?.uri }.toSet()
        getApplication<Application>().getSharedPreferences("proxywanted", 0).edit().putStringSet(pid, uris).apply()
    }

    /** Liga de novo os proxies que estavam ligados quando o projeto foi fechado. */
    private fun loadWanted(pid: String) {
        val uris = getApplication<Application>().getSharedPreferences("proxywanted", 0).getStringSet(pid, null) ?: emptySet()
        proxyWanted = assets.values.filter { it.uri in uris && !it.isAudio && !it.isImage }.map { it.id }.toSet()
        DeviceProfiler.wantedProxies = proxyWanted
    }

    /** Botão Proxy: cria o proxy de edição só do arquivo do clipe selecionado, ou tira de novo. */
    fun toggleProxyForSelected() {
        val a = selectedVideoAsset
        if (a == null) { tell("Select a video clip first"); return }
        if (a.id in proxyWanted) {
            proxyWanted = proxyWanted - a.id
            DeviceProfiler.wantedProxies = proxyWanted
            // Para o proxy de edição se ainda estiver sendo feito; o proxy leve de scrub volta para a fila.
            proxyBuilder.cancel(setOf(a.id))
            proxyBuilder.enqueue(a)
        } else {
            proxyWanted = proxyWanted + a.id
            DeviceProfiler.wantedProxies = proxyWanted
            proxyBuilder.enqueue(a)
        }
        saveWanted()
        itemStamp = null
        syncLayers(true)
    }

        fun chooseNativePlayback(on: Boolean) {
        if (on == nativePlayback) return
        nativePlayback = on
        getApplication<Application>().getSharedPreferences("playback", 0).edit().putBoolean("native", on).apply()
        DeviceProfiler.editProxyEnabled = !on
        if (on) {
            proxyBuilder.cancelPlay()
            retrying = retrying.filterKeys { it.second != ProxyBuilder.Kind.PLAY }
        } else assets.values.forEach { proxyBuilder.enqueue(it) }
        itemStamp = null // every lane's item names its source: build them again and reload the players
        syncLayers(true)
    }

    /** The picture alone, filling the screen (opened from the corner of the preview). */
    var fullscreen by mutableStateOf(false)

    /** What the preview's pictures come from right now, for the small indicator beside the timecode. */
    enum class Source { SCRUB, EDIT, NATIVE, OPTIMIZING }

    val previewSource: Pair<Source, String>
        get() {
            optimizingHere?.let { (_, pct) -> return Source.OPTIMIZING to ("Optimizing" + (pct?.let { " $it%" } ?: "")) }
            if (scrubbing && showProxy) return Source.SCRUB to "Scrub proxy"
            val here = currentAsset
            val onProxy = here != null && usesProxy(here) && here.id in playProxies
            if (nativePlayback && !scrubbing && !onProxy) return Source.NATIVE to (if (isPlaying) "Native · live" else "Native")
            if (isPlaying || scrubbing) return Source.EDIT to "Edit proxy"
            // At rest: how many of the video pictures on screen are already the originals' own frames.
            var visible = 0
            for (t in tracks) {
                if (!t.pictures || t.id in hiddenTracks) continue
                val c = t.clipAt(playheadUs) ?: continue
                val a = assets[c.assetId] ?: continue
                if (a.isImage || a.isAudio) continue
                visible++
            }
            val native = restReady.size
            return when {
                visible == 0 -> Source.NATIVE to "Native"
                native >= visible -> Source.NATIVE to "Native"
                native > 0 -> Source.NATIVE to "Native $native/$visible"
                else -> Source.EDIT to "Edit proxy"
            }
        }

    /** The clip on screen at the playhead is still waiting for its edit proxy: (asset name, percent or null). */
    val optimizingHere: Pair<String, Int?>?
        get() {
            for (t in tracks) if (t.pictures && t.id !in hiddenTracks) {
                val c = t.clipAt(playheadUs) ?: continue
                val a = assets[c.assetId] ?: continue
                if (a.isAudio || a.isImage || a.id in playProxies || !usesProxy(a)) continue
                return a.name to (if (jobAssetId == a.id && jobKind == ProxyBuilder.Kind.PLAY) jobPercent else null)
            }
            return null
        }

    /** Files that cannot be seeked get a seekable copy, made once without re-encoding; the original otherwise. */
    var seekables by mutableStateOf<Map<Int, String>>(emptyMap())
        private set

    fun originalOf(a: MediaAsset): String = seekables[a.id]?.let { Uri.fromFile(File(it)).toString() } ?: a.uri

    /**
     * What a lane's player loads for [c]. Clips either side of a transition are lengthened into their source
     * by half the transition, so both keep moving through the blend: the clip leaving runs on past the cut,
     * and the one arriving starts before it. Where the source has nothing more, it holds on its last frame.
     * The same lengthened item is used throughout, so the player never has to reload when a blend starts.
     */
    private fun item(c: Clip?, lane: Track? = null): LayerPlayer.Item? {
        if (c == null) return null
        // Made once per clip and kept until the timeline or a proxy changes: playback asks for it every frame.
        val stamp = itemStamp
        val playedTracks = playTracks()
        if (stamp == null || stamp.first !== playedTracks || stamp.second !== playProxies || stamp.third !== proxies) {
            itemCache.clear()
            itemStamp = Triple(playedTracks, playProxies, proxies)
        }
        val cacheKey = if (lane == null) c else Pair(lane.id, c)
        if (itemCache.containsKey(cacheKey)) return itemCache[cacheKey]
        return buildItem(c, lane).also { itemCache[cacheKey] = it }
    }

    private val itemCache = HashMap<Any, LayerPlayer.Item?>()
    private var itemStamp: Triple<List<Track>, Map<Int, String>, Map<Int, String>>? = null

    private fun buildItem(c: Clip?, laneIn: Track? = null): LayerPlayer.Item? {
        val lane = laneIn?.let { played(it) }
        val a = c?.let { assets[it.assetId] }?.takeIf { !it.offline } ?: return null
        var clip: Clip = c
        // Picture lanes, and audio lanes across an audio crossfade: both sides need their handles.
        if (lane != null && (lane.pictures || !lane.video)) {
            val after = lane.clips.firstOrNull {
                it.startUs == c.endUs && it.transition != null && (lane.pictures || it.transition!!.isAudioTransition)
            }
            val tIn = c.transition?.takeIf {
                (lane.pictures || it.isAudioTransition) && lane.clips.any { p -> p.endUs == c.startUs }
            }
            val longest = if (a.isImage) Long.MAX_VALUE / 4 else a.durationUs
            if (after != null) clip = clip.copy(outUs = minOf(longest, clip.outUs + (after.transition!!.durationUs / 2 * clip.speed).toLong()))
            if (tIn != null) {
                // Half the transition before the cut, in source time at this clip's speed (pictures always have it).
                val want = (tIn.durationUs / 2 * clip.speed).toLong()
                val pre = if (a.isImage) want else minOf(want, clip.inUs)
                clip = clip.copy(inUs = clip.inUs - pre, startUs = clip.startUs - (pre / clip.speed).toLong())
            }
        }
        val source = sourceOf(a) ?: return null
        return LayerPlayer.Item(clip, source, clip.outUs >= a.durationUs, if (a.isImage) a.mime else null)
    }

    private fun playClips(laneIn: Track): List<Clip> {
        val t = played(laneIn)
        joined[t.id]?.let { if (it.first === t.clips) return it.second }
        val out = ArrayList<Clip>(t.clips.size)
        // In time order, so the clip at any moment can be found by halving (see [laneAt]).
        for (c in t.clips.sortedBy { it.startUs }) {
            val last = out.lastOrNull()
            // Joined only when the sound carries straight on too: same settings and no fade at the join.
            val sameSound = last != null && c.speed == last.speed && last.snd.fadeOutUs == 0L && c.snd.fadeInUs == 0L &&
                c.snd.copy(fadeInUs = 0L, fadeOutUs = 0L) == last.snd.copy(fadeInUs = 0L, fadeOutUs = 0L)
            if (last != null && sameSound && c.transition == null && last.assetId == c.assetId && last.outUs == c.inUs && last.endUs == c.startUs) out[out.size - 1] = last.copy(outUs = c.outUs, snd = last.snd.copy(fadeOutUs = c.snd.fadeOutUs))
            else out += c
        }
        joined[t.id] = t.clips to out
        return out
    }

    /** Index of the first clip in [clips] (in time order) that ends after [us]: the one under it, or the next one. */
    private fun laneAt(clips: List<Clip>, us: Long): Int {
        var lo = 0
        var hi = clips.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (clips[mid].endUs <= us) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** What clip [c] sounds like at the playhead: volume, fades, mute and normalising, with its pan and equaliser. */
    private fun soundOf(c: Clip): SoundNow {
        val sn = c.snd
        // The Sound page on "current sound": only the clip being worked on is heard (a joined run of the same file
        // that contains it counts as it). On "global sound" everything plays, as it will in the export.
        soundClipId?.takeIf { !soundHearAll || hearingClip }?.let { id ->
            val s = soundSolo
            val its = c.id == id || (s != null && c.assetId == s.assetId && c.startUs <= s.startUs && c.endUs >= s.endUs)
            if (!its) return SoundNow(0f, sn.pan, sn.bass, sn.mid, sn.treble, sn.fx)
        }
        var env = 1f
        if (sn.fadeInUs > 0) env *= ((playheadUs - c.startUs).toFloat() / sn.fadeInUs).coerceIn(0f, 1f)
        if (sn.fadeOutUs > 0) env *= ((c.endUs - playheadUs).toFloat() / sn.fadeOutUs).coerceIn(0f, 1f)
        val gain = if (sn.muted) 0f else sn.volume * env * (if (sn.normalize) normalizeGain(c) else 1f)
        return SoundNow(gain * duckGain(c, playheadUs), sn.pan, sn.bass, sn.mid, sn.treble, sn.fx)
    }

    // ---- auto-duck ------------------------------------------------------------------------------------------------

    private var duckStamp: Int? = null
    private val duckCurves = HashMap<Long, FloatArray>()

    /** Steps per second of a duck curve (the waveform's own rate). */
    private val duckRate = WaveformCache.PEAKS_PER_SEC

    /** Clip [c]'s auto-duck gain at timeline time [us] (1 when it does not duck), as the preview and the export use it. */
    fun duckGain(c: Clip, us: Long): Float {
        if (!c.snd.fx.duckOn) return 1f
        val curve = duckCurve(c)
        if (curve.isEmpty()) return 1f
        val pos = (us - c.startUs).toDouble() * duckRate / 1e6
        val i = pos.toInt().coerceIn(0, curve.size - 1)
        val j = (i + 1).coerceAtMost(curve.size - 1)
        val f = (pos - i).toFloat().coerceIn(0f, 1f)
        return curve[i] + (curve[j] - curve[i]) * f
    }

    /**
     * Clip [c]'s duck curve over its time on the timeline, [duckRate] steps a second: the other clips' sound (from their
     * waveforms, at their own levels, any lane not muted, other ducking clips not counted) looked at a little ahead, so
     * the clip is already down when the voice starts; gliding down and back up over the fade time.
     */
    fun duckCurve(c: Clip): FloatArray {
        // Rebuilt only when something it depends on changes (where clips are and how loud, their sound files, mutes);
        // dragging an equaliser or effect slider does not touch it.
        var stamp = mutedTracks.hashCode() * 31 + waves.version
        for (t in tracks) for (o in t.clips) {
            stamp = stamp * 31 + o.id.hashCode(); stamp = stamp * 31 + o.startUs.hashCode(); stamp = stamp * 31 + o.inUs.hashCode()
            stamp = stamp * 31 + o.outUs.hashCode(); stamp = stamp * 31 + o.speed.hashCode(); stamp = stamp * 31 + o.snd.volume.hashCode()
            stamp = stamp * 31 + o.snd.muted.hashCode(); stamp = stamp * 31 + o.snd.fx.duckOn.hashCode()
            if (o.snd.fx.duckOn) { stamp = stamp * 31 + o.snd.fx.duckDb.hashCode(); stamp = stamp * 31 + o.snd.fx.duckThreshold.hashCode(); stamp = stamp * 31 + o.snd.fx.duckFadeMs.hashCode() }
        }
        if (duckStamp != stamp) { duckStamp = stamp; duckCurves.clear() }
        duckCurves[c.id]?.let { return it }
        val fx = c.snd.fx
        val steps = (c.durationUs * duckRate / 1_000_000L).toInt() + 2
        val others = tracks.filter { it.id !in mutedTracks && !it.captions }.flatMap { it.clips }.filter { o ->
            o.id != c.id && !o.snd.muted && !o.snd.fx.duckOn && o.endUs > c.startUs && o.startUs < c.endUs &&
                assets[o.assetId]?.let { it.hasAudio || it.isAudio } == true
        }
        val threshold = 10f.pow(fx.duckThreshold / 20f)
        val down = 10f.pow(fx.duckDb / 20f)
        val look = (fx.duckFadeMs / 2 / 1000f * duckRate).toInt()
        val present = BooleanArray(steps)
        for (o in others) {
            val a = assets[o.assetId] ?: continue
            val peaks = waves.get(a)
            if (peaks == null) { waves.request(a); continue }
            for (k in 0 until steps) {
                if (present[k]) continue
                val us = c.startUs + k * 1_000_000L / duckRate
                if (us < o.startUs || us >= o.endUs) continue
                val src = o.inUs + ((us - o.startUs) * o.speed).toLong()
                val i = (src * duckRate / 1_000_000L).toInt().coerceIn(0, peaks.size - 1)
                val lev = (peaks[i].toInt() and 0xFF) / 255f * o.snd.volume
                if (lev > threshold) present[k] = true
            }
        }
        // Held open across short gaps between words (300 ms), then looked ahead and smoothed.
        val hold = (0.3f * duckRate).toInt()
        val held = BooleanArray(steps)
        var last = -10_000
        for (k in 0 until steps) { if (present[k]) last = k; held[k] = k - last <= hold }
        val out = FloatArray(steps)
        val stepMs = 1000f / duckRate
        val a = (stepMs / fx.duckFadeMs.coerceAtLeast(stepMs)).coerceIn(0f, 1f)
        var g = 1f
        for (k in 0 until steps) {
            val ahead = held[(k + look).coerceAtMost(steps - 1)] || held[k]
            val target = if (ahead) down else 1f
            g += (target - g) * a
            out[k] = g
        }
        duckCurves[c.id] = out
        return out
    }

    private val normCache = HashMap<String, Float>()

    /** The gain that brings [c]'s loudest moment to −1 dB, from its waveform (up to +18 dB, down to −20 dB). */
    fun normalizeGain(c: Clip): Float {
        val a = assets[c.assetId] ?: return 1f
        val key = "${a.uri}|${c.inUs}|${c.outUs}"
        normCache[key]?.let { return it }
        val peaks = waves.get(a) ?: return 1f
        val i0 = (c.inUs * WaveformCache.PEAKS_PER_SEC / 1_000_000L).toInt().coerceIn(0, peaks.size)
        val i1 = (c.outUs * WaveformCache.PEAKS_PER_SEC / 1_000_000L).toInt().coerceIn(i0, peaks.size)
        var m = 0
        for (i in i0 until i1) m = maxOf(m, peaks[i].toInt() and 0xFF)
        val g = (0.89f / (m / 255f).coerceAtLeast(0.02f)).coerceIn(0.1f, 8f)
        return g.also { normCache[key] = it }
    }

    /** Points every lane at the playhead: the clip under it, and the next one if it is close. */
    /** [only]: just that lane (a scrub spreads the lanes over successive frames); null for all of them. */
    private fun syncLayers(exact: Boolean, light: Boolean = false, only: Int? = null) {
        // While playback is starting, every lane is held at the playhead until all are ready, then all start together.
        val playing = isPlaying && !scrubbing && clockRunning
        // While paused, a clip up to ten seconds away is kept parked so that pressing play does not have to open a decoder.
        // While proxies are being made, nothing is parked ahead when paused: those codecs are the proxy job's.
        // Playing, a clip is parked only once it is close (its player then has well over a second to get ready): with many
        // lanes, parking further ahead would hold a decoder per lane for nothing and run the phone out of them.
        // Paused, nothing is parked ahead either: eight layers with a spare player each would hold more decoders than the
        // phone has, and the ones the system then takes back show garbled or black pictures. Play starts all lanes
        // together anyway, so a parked clip gains nothing at rest.
        val reach = if (playing) 1_500_000L else 0L
        for (t in tracks) {
            if (only != null && t.id != only) continue
            val lp = layers[t.id] ?: continue
            lp.rate = playRate
            lp.setVolume(if (t.id in mutedTracks) 0f else 1f)
            val clips = playClips(t)
            // Found by halving the lane's clips (they are in time order), not by walking through all of them.
            val at = laneAt(clips, playheadUs)
            val current = clips.getOrNull(at)?.takeIf { playheadUs >= it.startUs }
            val candidate = clips.getOrNull(if (current != null) at + 1 else at)
            // A long transition starts before the usual reach: its arriving clip must already be rolling then.
            val nextReach = if (!playing) reach else maxOf(reach, (candidate?.transition?.durationUs ?: 0L) / 2 + 200_000L)
            val next = candidate?.takeIf { it.startUs > playheadUs && it.startUs - playheadUs < nextReach }
            // In the second half of a transition the clip being left keeps playing underneath the one arriving.
            // On a video lane that is the picture transition (its sound crossfading unless turned off);
            // on an audio lane, an audio crossfade.
            val tr = current?.transition?.takeIf { t.video || it.isAudioTransition }
            val fadeOut = tr == null || tr.isAudioTransition || tr.crossfade
            val leaving = if (tr != null && playheadUs < current.startUs + tr.durationUs / 2) clips.getOrNull(at - 1)?.takeIf { it.endUs == current.startUs } else null
            // In the first half, the arriving clip is already rolling (it is "next" and starts early), so both are heard.
            val coming = next?.transition?.takeIf {
                (t.video || it.isAudioTransition) && next.startUs - playheadUs < it.durationUs / 2 && current?.endUs == next.startUs
            }
            // With the crossfade turned off, the sound cuts at the edit while the picture still blends.
            val fade = if (leaving != null) fadeOut else coming == null || coming.isAudioTransition || coming.crossfade
            lp.sync(item(current, t), item(next, t), playheadUs, playing, exact, item(leaving, t), light)
            // The crossfade gains now, the clip under the playhead first and the other player second: a picture
            // transition's sound swaps straight across, an audio transition follows its own curve.
            fun gains(fx: Fx, p: Float): Pair<Float, Float> =
                if (fx.isAudioTransition) audioTransitionGains(fx.type, p) else (1f - p.coerceIn(0f, 1f)) to p.coerceIn(0f, 1f)
            val mix: Pair<Float, Float>? = when {
                !fade -> null
                tr != null && leaving != null -> gains(tr, 0.5f + (playheadUs - current.startUs).toFloat() / tr.durationUs)
                    .let { it.second to it.first }
                coming != null -> gains(coming, 0.5f - (next.startUs - playheadUs).toFloat() / coming.durationUs)
                else -> null
            }
            val other = leaving ?: next?.takeIf { coming != null }
            val cur = current?.let { soundOf(it) }
            // Numa faixa de áudio, o próximo pedaço já espera no volume dele: se esperar mudo, o começo sai mudo.
            // Mas se ele chega por uma transição de áudio, o que espera é o handle antes da janela, que tem de
            // ser silêncio: no volume cheio ele vazava antes do crossfade e depois caía pra curva, um fade
            // in-out audível em volta do corte. A curva começa do zero, então esperar mudo não come o começo.
            val parked = if (mix == null && !t.video) next else null
            val parkedGain = if (parked?.transition?.isAudioTransition == true && current?.endUs == parked.startUs) 0f else 1f
            val oth = if (mix != null) other?.let { soundOf(it) } else parked?.let { soundOf(it) }
            lp.setSound(
                cur?.let { it.copy(gain = it.gain * (mix?.first ?: 1f)) }, current?.snd?.pitch ?: 0f,
                oth?.let { it.copy(gain = it.gain * (mix?.second ?: parkedGain)) }, (parked ?: other)?.snd?.pitch ?: 0f,
            )
            val visible = t.video && current != null && current.assetId >= 0 && assets[current.assetId]?.offline != true
            if (trackVisible[t.id] != visible) trackVisible[t.id] = visible
        }
        if (only == null) updateStill()
        scheduleRest(!playing && !scrubbing && trimOrig == null && moveOrig == null && !proxyBusy)
    }

    /** Brings the full-resolution still to the playhead when at rest, and takes it away otherwise. */
    // ---- native frames at rest ---------------------------------------------------------


    /** Called on every change while at rest: once the playhead has settled, the originals' frames are fetched. */
    private fun scheduleRest(atRest: Boolean) {
        val key = if (atRest) "$playheadUs|${System.identityHashCode(tracks)}|${hiddenTracks}" else null
        if (key == restKey) return
        restKey = key
        restGen++
        restTries = 0
        restQueued.clear()
        // Anything moving: the decoders go to playback; thumbnails and exact frames wait.
        thumbs.paused = key == null
        if (key == null) {
            restExec.execute { grabbers[0].close() }
            restExec2.execute { grabbers[1].close() }
        }
        if (restReady.isNotEmpty()) restReady = emptyMap()
        main.removeCallbacks(restLater)
        if (key != null) main.postDelayed(restLater, 200)
    }

    private class RestJob(val trackId: Int, val key: String, val source: String, val srcUs: Long, val w: Int, val h: Int)

    /**
     * Fetches, for every picture lane showing a clip at the playhead, the exact frame from the original file, at the size
     * it is shown at, largest first, one at a time. Each lane switches from the proxy to it as it arrives.
     */
    private fun refineRest() {
        if (isPlaying || scrubbing || proxyBusy || trimOrig != null || moveOrig != null) return
        val gen = restGen
        val screenW = getApplication<Application>().resources.displayMetrics.widthPixels.toFloat()
        val canvasW = screenW
        val canvasH = screenW / meta.aspect.coerceAtLeast(0.1f)
        val jobs = ArrayList<Pair<Float, RestJob>>()
        var unsure = false
        for (t in tracks) {
            if (!t.pictures || t.id in hiddenTracks) continue
            if (restReady.containsKey(t.id) || t.id in restQueued) continue
            val c = t.clipAt(playheadUs) ?: continue
            if (laneFx(t) != null) continue
            val a = assets[c.assetId] ?: continue
            if (a.isImage || a.isAudio || a.width <= 0 || a.offline) continue
            val (bw, bh) = CanvasGeoMath.base(canvasW, canvasH, a.width.toFloat() / a.height, meta.scaling == "Fill")
            val scale = (centreScaleOf(c) * c.tf.scale).coerceAtLeast(0.05f)
            // Decoded at the size it is shown at, but never less than 270 pixels on its short side (small windows stay
            // crisp) and never more than the file has; in exactly the file's shape, so it fits the frame it replaces.
            val shownW = bw * scale
            val shortSide = minOf(a.width, a.height).toFloat()
            val want = maxOf(shownW / a.width * shortSide, 270f).coerceAtMost(shortSide)
            val w = (a.width * want / shortSide).roundToInt().coerceAtLeast(2)
            val h = (a.height * want / shortSide).roundToInt().coerceAtLeast(2)
            // The very frame the lane has on screen (players report it), so the swap shows the same picture, sharper;
            // the playhead's own time only if the player has not reported one.
            val srcUs = c.srcAt(playheadUs - c.startUs)
            val clips = playClips(t)
            val pc = clips.getOrNull(laneAt(clips, playheadUs))
            // The very frame on screen; if it cannot be told yet, this lane waits for the next pass rather than guess.
            val shown = pc?.let { item(it, t) }?.let { onScreenFrameUs(t, it) }?.takeIf { abs(it - srcUs) < 500_000L }
            if (shown == null) {
                unsure = true
                continue
            }
            val frameUs = shown
            restQueued += t.id
            jobs += (bw * bh * scale * scale) to RestJob(t.id, "${c.id}@$frameUs", originalOf(a), frameUs, w, h)
        }
        jobs.sortByDescending { it.first }
        if (unsure && restTries < 6) {
            restTries++
            main.postDelayed(restLater, 250)
        }
        val app = getApplication<Application>()
        val t0 = android.os.SystemClock.uptimeMillis()
        // Largest first, shared between the two workers in turn.
        for (w in 0 until REST_WORKERS) {
            val mine = jobs.filterIndexed { i, _ -> i % REST_WORKERS == w }.map { it.second }
            (if (w == 0) restExec else restExec2).execute {
                for ((n, j) in mine.withIndex()) {
                    if (gen != restGen) { grabbers[w].close(); return@execute }
                    // The exact frame, decoded by the file's own decoder (see ExactFrameGrabber: the platform's retriever
                    // hands back the keyframe before it instead, seconds away in long-keyframe footage).
                    val bmp = grabbers[w].grab(j.source, j.srcUs, j.w, j.h) { gen != restGen } ?: continue
                    main.post {
                        if (gen != restGen) return@post
                        // The lane switches to it only once it has been drawn, never showing a stale or empty picture first.
                        GradeGl.view("R${j.trackId}")?.showStill(bmp) {
                            if (gen != restGen) return@showStill
                            restReady = restReady + (j.trackId to j.key)
                            android.util.Log.d("PlayProbe", "REST lane ${j.trackId} native ${bmp.width}x${bmp.height} after ${android.os.SystemClock.uptimeMillis() - t0}ms")
                        }
                    }
                }
                // Done: the decoder goes back to the phone, for playback.
                grabbers[w].close()
            }
        }
    }

    /** A proxy is being made; the editor keeps its own codec use to a minimum meanwhile. */
    private val proxyBusy: Boolean get() = jobAssetId != -1

    private fun updateStill() {
        // The full-quality still is a decoder of the original (often 4K): not while a proxy job needs the hardware.
        // The single full-screen still is replaced by native frames for every lane (see refineRest); it stays off.
        val top: Located? = null
        val a = top?.let { assets[it.clip.assetId] }
        // Nothing to improve on if the lane is already showing the original; and a transition or animation
        // in progress is drawn by the lanes themselves, which a still on top would hide.
        // Only when that one picture fills the canvas as it is: the still covers the whole canvas, so with a
        // placed or cropped layer, or with more than one layer showing, it would hide what is underneath.
        val layersShowing = tracks.count { it.pictures && it.id !in hiddenTracks && it.clipAt(playheadUs) != null }
        if (top == null || a == null || a.isImage || nativePlayback || a.id !in playProxies || tracks.any { it.pictures && laneFx(it) != null } ||
            !top.clip.tf.isIdentity || layersShowing > 1
        ) {
            stillWanted = false
            stillVisible = false
            return
        }
        stillWanted = true
        val ms = top.clip.srcAt(playheadUs - top.startUs) / 1000L
        val src = originalOf(a)
        if (stillLoaded != src || abs(still.currentPosition - ms) > 4L) stillAskedAt = System.nanoTime()
        if (stillLoaded != src) {
            stillLoaded = src
            stillSource = a.uri
            stillVisible = false
            still.setMediaItem(MediaItem.fromUri(src), ms)
            still.prepare()
        } else if (abs(still.currentPosition - ms) > 4L) {
            stillVisible = false
            still.seekTo(ms)
        }
    }

    /** Timeline time according to the first lane that is actually playing a clip. */
    private fun leadClock(): Long? {
        for (t in tracks) {
            val c = playClips(t).firstOrNull { playheadUs >= it.startUs && playheadUs < it.endUs } ?: continue
            val i = item(c, t) ?: continue
            layers[t.id]?.clockOf(i)?.let { return it }
        }
        return null
    }

    fun togglePlay() {
        if (isPlaying) {
            pause()
            return
        }
        if (totalUs <= 0L) return
        if (playheadUs >= totalUs - 50_000L) playheadUs = 0L
        isPlaying = true
        clockRunning = false
        lastFrameNanos = 0L
        // Give the players a moment to actually start before time moves, so nothing begins late.
        startHoldUntil = System.nanoTime() + 1_000_000_000L
        syncLayers(true)
    }

    fun pause() {
        // Stop on the frame that is on screen, not on the clock (which runs a little ahead of the pictures): the playhead
        // moves to the very frame the top picture is showing, so nothing jumps and the native frame is that same frame.
        if (isPlaying) shownFrameTime()?.let { playheadUs = it.coerceIn(0L, totalUs) }
        isPlaying = false
        stopAtUs = Long.MAX_VALUE
        hearingClip = false
        saveSoon()
        layers.values.forEach { it.pause() }
        updateStill()
        scheduleRest(!scrubbing && trimOrig == null && moveOrig == null && !proxyBusy)
    }

    /**
     * Called once per display frame while playing. The clock is a lane that is really playing, so
     * sound and picture set the pace and that lane never needs correcting; in gaps, time just runs.
     */
    fun onFrame(nanos: Long) {
        val dtUs = if (lastFrameNanos == 0L) 0L else (nanos - lastFrameNanos) / 1000L
        lastFrameNanos = nanos
        if (isPlaying && dtUs > 30_000L) android.util.Log.d("PlayProbe", "UI FRAME GAP ${dtUs / 1000}ms")
        if (!isPlaying || scrubbing || trimOrig != null || moveOrig != null) return
        val somethingHere = tracks.any { it.clipAt(playheadUs) != null }
        playheadUs = if (!clockRunning) {
            // Starting: every lane is held, paused, at the playhead until all of them are ready (or a second has passed);
            // then the clock starts and they all start on the same frame, so none runs ahead and has to wait.
            if (allReady() || !somethingHere || nanos >= startHoldUntil) clockRunning = true
            playheadUs
        } else {
            // Running: the timeline keeps its own steady time, from the display's frame clock. Every lane follows
            // it; a lane that slips is brought back on its own and can never hold up the playhead or the others.
            playheadUs + (dtUs.coerceAtMost(250_000L) * playRate).toLong()
        }.coerceAtMost(totalUs)
        if (playheadUs >= totalUs || playheadUs >= stopAtUs) {
            pause()
            return
        }
        val t0 = System.nanoTime()
        syncLayers(false)
        val ms = (System.nanoTime() - t0) / 1e6
        if (ms > 2.0) android.util.Log.d("PlayProbe", "SLOW sync %.1fms".format(ms))
    }

    private fun allReady(): Boolean = tracks.all { t ->
        val clips = playClips(t)
        val c = clips.getOrNull(laneAt(clips, playheadUs))?.takeIf { playheadUs >= it.startUs } ?: return@all true
        val i = item(c, t) ?: return@all true
        layers[t.id]?.ready(i) != false
    }

    /**
     * The file time of the frame lane [t] really has on screen for [item]: the view's stamp on the frame it drew, matched to
     * the player's record of what it released with that stamp. Exact; null if it cannot be told.
     */
    private fun onScreenFrameUs(t: Track, item: LayerPlayer.Item): Long? {
        val lp = layers[t.id] ?: return null
        if (lp.shownFrameUs(item) == null) return null
        val k = lp.activeIndex
        val ns = GradeGl.view("L${t.id}-$k")?.lastFrameNs?.takeIf { it != 0L } ?: return null
        return lp.frameForStamp(k, ns)
    }

    /** Timeline time of the frame the top picture lane really has on screen, if it is close to the playhead. */
    private fun shownFrameTime(): Long? {
        for (t in tracks.asReversed()) {
            if (!t.pictures || t.id in hiddenTracks) continue
            val clips = playClips(t)
            val c = clips.getOrNull(laneAt(clips, playheadUs))?.takeIf { playheadUs >= it.startUs } ?: continue
            val i = item(c, t) ?: continue
            val pts = onScreenFrameUs(t, i) ?: return null
            val us = i.clip.startUs + ((pts - i.clip.inUs) / i.clip.speed).toLong()
            return us.takeIf { abs(it - playheadUs) < 300_000L }
        }
        return null
    }

    /** False while playback is starting and time waits for the lanes to roll. */
    private var clockRunning = false

    fun seek(us: Long) {
        pause()
        playheadUs = us.coerceIn(0L, totalUs)
        syncLayers(true)
    }

    fun stepFrames(n: Int) {
        val frameUs = 1_000_000.0 / fps
        seek((((playheadUs / frameUs).roundToLong() + n) * frameUs).roundToLong())
    }

    fun jumpClip(direction: Int) {
        val edges = (listOf(0L) + tracks.flatMap { t -> t.clips.flatMap { listOf(it.startUs, it.endUs) } }).sorted()
        val target = if (direction < 0) edges.lastOrNull { it < playheadUs - 1000L } ?: 0L
        else edges.firstOrNull { it > playheadUs + 1000L } ?: totalUs
        seek(target)
    }

    private var lastScrubSync = 0L
    private var scrubLane = 0

    /** Where the finger has taken the playhead, before the magnet pulls it onto a cut (see [scrubBy]). */
    private var scrubRaw = 0L

    fun scrubStart() {
        if (scrubbing) return
        pause()
        scrubRaw = playheadUs
        scrubbing = true
        updateStill()
    }

    /**
     * Moves the playhead by [deltaUs]. With [snap] (the finger dragging the timeline), the magnet pulls it onto a cut
     * nearby: the finger's own position is kept apart ([scrubRaw]), so the playhead lets go again as the finger moves
     * on, and the two never drift apart.
     */
    /**
     * A keyframe of the selected clip close to [us]: a light catch (a little wider than the magnet's, and on even with
     * the magnet off) so the playhead can be stopped right on one, with a tick, to change or take it away.
     */
    private fun nearKeyframe(us: Long): Long? {
        val c = motionClip() ?: return null
        if (c.keys.isEmpty() || pxPerSec <= 0f) return null
        val start = locate(c.id)?.startUs ?: return null
        val reach = (snapPx * 1.6f / pxPerSec * 1e6f).toLong()
        return c.keys.map { start + c.localOf(it) }.filter { it in start until start + c.durationUs }.minByOrNull { abs(it - us) }?.takeIf { abs(it - us) <= reach }
    }

    fun scrubBy(deltaUs: Long, snap: Boolean = false): Boolean {
        val t0 = System.nanoTime()
        val raw = ((if (snap) scrubRaw else playheadUs) + deltaUs).coerceIn(0L, totalUs)
        scrubRaw = raw
        val edge = if (snap) (nearEdge(raw, null, withPlayhead = false)?.let { if (it == 0L || it > totalUs) null else it } ?: nearKeyframe(raw)) else null
        if (snap) guide(edge)
        val target = edge ?: raw
        val moved = target != playheadUs
        playheadUs = target
        var fallback = false
        if (moved) {
            if (!showScrubFrame(target)) {
                fallback = true
                proxyActive = false
                showProxy = false
            }
            // Every layer follows the drag, not just the one the quick scrub frame stands in for: one lane per step, in
            // turn, so no single frame carries the work of all of them. The exact frame comes when the finger lets go.
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastScrubSync >= 12L) {
                lastScrubSync = now
                val video = tracks.filter { it.pictures }
                if (video.isNotEmpty()) {
                    scrubLane = (scrubLane + 1) % video.size
                    syncLayers(true, light = true, only = video[scrubLane].id)
                }
            }
        }
        val ms = (System.nanoTime() - t0) / 1e6
        if (ms > 2.0) android.util.Log.d("PlayProbe", "SLOW scrub %s %.2fms".format(if (fallback) "players" else "frame", ms))
        return moved
    }

    /** Shows the proxy frame of the picture on top at [us]; false in a gap or if that clip has no proxy yet. */
    /** Where the scrub frame's picture sits: the same place as the clip it stands in for. */
    var scrubTf by mutableStateOf(Tf())
        private set

    private fun showScrubFrame(us: Long): Boolean {
        // In a transition the lanes draw the blend themselves; a single scrub frame would hide it.
        if (tracks.any { it.pictures && laneFxAt(it, us) }) return false
        // Only where one picture fills the frame alone. With layers on top of each other, the lanes draw themselves:
        // a single scrub frame for the top one, swapping between layers at their cuts, made the layer below jump (it
        // was the scrub frame one moment and that lane's own player the next) and the top one zoom in and out.
        val showing = tracks.count { it.pictures && it.id !in hiddenTracks && it.clipAt(us) != null }
        if (showing > 1) return false
        val top = topVideoAt(us) ?: return false
        val p = proxies[top.clip.assetId] ?: return false
        val aspect = assets[top.clip.assetId]?.let { it.width.toFloat() / it.height } ?: overlayAspect
        proxyActive = true
        val local = (us - top.startUs).coerceIn(0L, top.clip.durationUs - 1)
        // Placed where its keyframes have it at this moment, exactly as the lane (and the export) draws it.
        scrubShow(p, top.clip.srcAt(local), aspect, top.clip.tfAt(local), top.clip)
        return true
    }

    fun scrubEnd() {
        guide(null)
        if (!scrubbing) return
        scrubbing = false
        settle()
    }

    /** Scrolls the timeline during a drag (edge auto-scroll). The preview catches up in [settle]. */
    fun panBy(deltaUs: Long): Boolean {
        val target = (playheadUs + deltaUs).coerceIn(0L, totalUs)
        if (target == playheadUs) return false
        if (isPlaying) pause()
        playheadUs = target
        return true
    }

    /** Brings the full-quality players to the playhead and lets go of the scrub frame once they have had time to show theirs. */
    fun settle() {
        saveSoon()
        proxyActive = false
        syncLayers(true)
        main.postDelayed({ if (!scrubbing && trimOrig == null) showProxy = false }, 350)
    }

    fun zoomBy(factor: Float, min: Float, max: Float) {
        pxPerSec = (pxPerSec * factor).coerceIn(min, max)
    }

    /** The Trim tool: selects the clip under the playhead (the picture on top, else any lane) so its handles appear. */
    fun selectAtPlayhead() {
        val l = topVideoAt(playheadUs) ?: tracks.firstNotNullOfOrNull { t -> t.clipAt(playheadUs)?.let { Located(t.id, it, it.startUs) } } ?: return
        if (l.trackId !in lockedTracks) selectedClipId = l.clip.id
    }

    /** The timeline's width in pixels, as laid out. */
    var timelineW = 0f

    /** 1 as the selected clip's edges are pointed out, fading to 0. */
    var edgeFlash by mutableFloatStateOf(0f)
        private set
    private var edgeAnim: android.animation.ValueAnimator? = null

    /**
     * Trim on a picture: it has no in and out points of its own, its length is simply where its edges are. So the
     * timeline glides until the whole clip is in view with both edges in reach, and they light up to be dragged.
     */
    fun showEdges() {
        if (selectedClipId == null) selectAtPlayhead()
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks) { say("This layer is locked"); return }
        pause()
        actionClipId = null
        cutMarksHidden = false
        val pps0 = pxPerSec
        val from = playheadUs
        val to = l.startUs + l.clip.durationUs / 2
        // Half the timeline for the clip, unless it already sits comfortably in view.
        val w = l.clip.durationUs / 1e6f * pps0
        val pps1 = if (timelineW > 0f && (w > timelineW * 0.6f || w < timelineW * 0.12f)) (timelineW * 0.5f / (l.clip.durationUs / 1e6f)).coerceIn(minPps, maxPps) else pps0
        edgeAnim?.cancel()
        edgeAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1500
            addUpdateListener { a ->
                val t = (a.currentPlayTime / 340f).coerceIn(0f, 1f).let { 1f - (1f - it) * (1f - it) * (1f - it) }
                if (a.currentPlayTime < 400L) {
                    pxPerSec = pps0 * Math.pow((pps1 / pps0).toDouble(), t.toDouble()).toFloat()
                    playheadUs = (from + (to - from) * t).toLong()
                }
                edgeFlash = 1f - a.animatedFraction
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var landed = false
                override fun onAnimationEnd(a: android.animation.Animator) { edgeFlash = 0f; if (!landed) { landed = true; syncLayers(true) } }
            })
            start()
        }
        main.postDelayed({ if (!isPlaying && !scrubbing) syncLayers(true) }, 420L)
    }

    /** How far the timeline zooms out and in (pixels per second), as it was laid out. */
    var minPps = 0.1f
    var maxPps = 2000f

    /** The clip whose action bar is up (a second tap on the selected clip); shown only while it stays selected. */
    var actionClipId by mutableStateOf<Long?>(null)
        private set
    val actionBar: Boolean get() = actionClipId != null && actionClipId == selectedClipId

    /** O grupo ligado de [clipId] (ele incluído), ou só ele se não estiver ligado a ninguém. */
    private fun linkedIds(clipId: Long): Set<Long> {
        val ids = withLinked(setOf(clipId))
        return if (ids.size >= 2) ids else setOf(clipId)
    }

    /** First tap selects (white frame); a second tap on it brings up its action bar (accent frame); a third lets go. */
    fun tapClip(clipId: Long?) {
        // Seleção de um grupo ligado: tocar num membro é o toque normal (barra de ações, soltar), não o liga/desliga do marquee.
        val linkedSel = selectedClipId != null && multiSel.size >= 2 && multiSel == linkedIds(selectedClipId!!)
        if (multiSel.isNotEmpty() && !linkedSel) {
            // Com vários marcados, tocar num clip o tira da seleção (ou o põe, se não estava); tocar no vazio solta tudo.
            selectedGap = null
            if (clipId == null) { multiSel = emptySet(); return }
            val next = if (clipId in multiSel) multiSel - clipId else multiSel + clipId
            when (next.size) {
                0 -> multiSel = emptySet()
                1 -> { multiSel = emptySet(); selectedClip(next.first()) }
                else -> multiSel = next
            }
            return
        }
        selectedGap = null
        if (clipId != null && clipId == selectedClipId) {
            if (actionClipId == clipId) { selectedClipId = null; actionClipId = null; multiSel = emptySet() } else actionClipId = clipId
        } else {
            selectedClipId = clipId
            actionClipId = null
            // Tocar num clip ligado seleciona o grupo inteiro: as ferramentas agem sobre todos.
            multiSel = if (clipId == null) emptySet() else linkedIds(clipId).takeIf { it.size >= 2 } ?: emptySet()
        }
        cutMarksHidden = false
        retargetTransform()
    }

    /**
     * The "+" marks on the cuts are put away once a clip is moved or trimmed (they sit right where the handles and
     * edges are, so they get in the way); they come back with the next tap anywhere on the timeline.
     */
    var cutMarksHidden by mutableStateOf(false)
        private set

    // ---- trimming ------------------------------------------------------------------

    /** A caption has no file: it trims as a still picture does, either edge out as far as its neighbours allow. */
    private val captionAsset = MediaAsset(CAPTION_ASSET, "", "Caption", 0L, 1920, 1080, 30f, false, false, "image/x-caption")
    private fun assetOf(c: Clip): MediaAsset? = assets[c.assetId] ?: when {
        c.isCaption -> captionAsset
        // An adjustment clip trims like a still of the canvas's own shape, with no source length.
        c.isAdjustment -> MediaAsset(ADJUSTMENT_ASSET, "", "Adjustment", 0L, meta.width, meta.height, fps, false, false, "image/x-adjustment")
        else -> null
    }

    /**
     * Aplica aos companheiros ligados o mesmo deslocamento de bordas do clip aparado: cada um estende
     * até onde o material e os vizinhos deixam; quem fica sem material para no último trecho disponível,
     * enquanto o clip aparado continua. [base] é o projeto como estava quando o trim começou.
     */
    private fun linkedTrimmed(base: List<Track>, companions: List<Located>, mainOrig: Clip, mainUpdated: Clip, ts: List<Track>): List<Track> {
        val leftDelta = mainUpdated.startUs - mainOrig.startUs
        val rightDelta = mainUpdated.endUs - mainOrig.endUs
        if (companions.size < 2 || (leftDelta == 0L && rightDelta == 0L)) return ts
        var out = ts
        for (l in companions) {
            if (l.clip.id == mainOrig.id || l.trackId in lockedTracks) continue
            val c = l.clip
            val a = assetOf(c) ?: continue
            val lane = base.firstOrNull { it.id == l.trackId }?.clips?.filter { it.id != c.id } ?: emptyList()
            val floor = lane.filter { it.endUs <= c.startUs }.maxOfOrNull { it.endUs } ?: 0L
            val ceiling = lane.filter { it.startUs >= c.endUs }.minOfOrNull { it.startUs }
            // Zona morta: se a borda do clip aparado já passou da do companheiro (ex.: vídeo estendido
            // além do material do áudio), voltar com ela não recolhe o companheiro até as bordas se
            // encontrarem; daí em diante voltam a andar sincronizados. Vale para os dois lados.
            val effLeft = when {
                leftDelta > 0L && mainOrig.startUs < c.startUs -> maxOf(0L, leftDelta - (c.startUs - mainOrig.startUs))
                leftDelta < 0L && mainOrig.startUs > c.startUs -> minOf(0L, leftDelta + (mainOrig.startUs - c.startUs))
                else -> leftDelta
            }
            val effRight = when {
                rightDelta < 0L && mainOrig.endUs > c.endUs -> minOf(0L, rightDelta + (mainOrig.endUs - c.endUs))
                rightDelta > 0L && mainOrig.endUs < c.endUs -> maxOf(0L, rightDelta - (c.endUs - mainOrig.endUs))
                else -> rightDelta
            }
            var updated = c
            val minUs = if (c.isAdjustment) frameGrid().us(1L) else MIN_CLIP_US
            if (effLeft != 0L) {
                updated = if (a.isImage) {
                    val newStart = (c.startUs + effLeft).coerceIn(floor, c.endUs - minUs)
                    c.copy(startUs = newStart, outUs = c.inUs + (c.endUs - newStart))
                } else {
                    val room = c.startUs - floor
                    val newIn = (c.inUs + (effLeft * c.speed).toLong()).coerceIn(maxOf(0L, c.inUs - (room * c.speed).toLong()), c.outUs - MIN_CLIP_US)
                    c.copy(inUs = newIn, startUs = c.startUs + ((newIn - c.inUs) / c.speed).toLong())
                }
            }
            if (effRight != 0L) {
                val u = updated
                updated = if (a.isImage) {
                    val newEnd = (u.endUs + effRight).coerceIn(u.startUs + minUs, ceiling ?: Long.MAX_VALUE)
                    u.copy(outUs = u.inUs + (newEnd - u.startUs))
                } else {
                    val maxOut = if (ceiling == null) a.durationUs else minOf(a.durationUs, u.outUs + ((ceiling - u.endUs) * u.speed).toLong())
                    u.copy(outUs = (u.outUs + (effRight * u.speed).toLong()).coerceIn(u.inUs + MIN_CLIP_US, maxOf(u.inUs + MIN_CLIP_US, maxOut)))
                }
            }
            if (updated != c) out = out.map { t -> if (t.clips.none { it.id == c.id }) t else t.copy(clips = t.clips.map { if (it.id == c.id) updated else it }) }
        }
        return out
    }

    fun trimStart(left: Boolean) {
        val l = selectedClipId?.let(::locate) ?: return
        cutMarksHidden = true
        val a = assetOf(l.clip) ?: return
        pause()
        trimOrig = l
        trimLinkedOrig = linkedIds(l.clip.id).mapNotNull(::locate)
        trimLeft = left
        trimOrigPlayhead = playheadUs
        trimSide = if (left) -1 else 1
        trimBefore = tracks
        updateStill()
        trimProxy = proxies[a.id]
        trimProxy?.let {
            proxyActive = true
            scrubShow(it, if (left) l.clip.inUs else l.clip.outUs - 1, a.width.toFloat() / a.height, l.clip.tfAt(if (left) 0L else l.clip.durationUs - 1), l.clip)
        }
    }

    /** [deltaUs] is the total finger travel since the trim began. The other edge stays where it is. */
    fun trimDrag(fingerUs: Long) {
        val l = trimOrig ?: return
        val orig = l.clip
        val a = assetOf(orig) ?: return
        // The magnet: the edge under the finger is pulled onto a nearby edge (another clip's, the playhead where it is
        // now, the start). The timeline never moves for a trim (except the edge auto-scroll), so these stay put while
        // the finger looks for them. A V0 end moves the clips after it along, so it snaps against the other lanes only.
        val rawDeltaUs = run {
            val v0Right = l.trackId == V0 && !trimLeft && v0Ripple
            val moving = if (trimLeft) orig.startUs + fingerUs else orig.endUs + fingerUs
            val edge = nearEdge(moving, orig.id, exceptLane = if (v0Right) V0 else null, reachPx = pullPx)
            guide(edge)
            if (edge == null) fingerUs else edge - (if (trimLeft) orig.startUs else orig.endUs)
        }
        // An adjustment clip's edges live on the project's frame grid: 8 frames stays 8 frames.
        val deltaUs = if (orig.isAdjustment) {
            val grid = frameGrid()
            val edge = if (trimLeft) orig.startUs + rawDeltaUs else orig.endUs + rawDeltaUs
            grid.snap(edge) - (if (trimLeft) orig.startUs else orig.endUs)
        } else rawDeltaUs
        val sp = orig.speed
        // The finger moves in timeline time; the source moves at the clip's speed.
        val srcDelta = (deltaUs * sp).toLong()
        if (l.trackId == V0 && v0Ripple) {
            // Rule 2: on V0 the clip keeps its place and the clips after it follow its new length.
            val longest = if (a.isImage) Long.MAX_VALUE / 4 else a.durationUs
            if (trimLeft) {
                val newIn = (orig.inUs + srcDelta).coerceIn(if (a.isImage) orig.outUs - longest else 0L, orig.outUs - MIN_CLIP_US)
                if (!a.isImage) trimProxy?.let { scrub.show(it, newIn) }
                val moved = orig.copy(inUs = newIn, startUs = orig.startUs + ((newIn - orig.inUs) / sp).toLong())
                tracks = linkedTrimmed(trimBefore ?: tracks, trimLinkedOrig, orig, moved,
                    tracks.map { t -> if (t.id != V0) t else t.copy(clips = t.clips.map { if (it.id == orig.id) moved else it }) })
                return
            }
            val updated = run {
                val newOut = (orig.outUs + srcDelta).coerceIn(orig.inUs + MIN_CLIP_US, longest)
                if (!a.isImage) trimProxy?.let { scrub.show(it, newOut - (1_000_000f / a.fps).toLong()) }
                orig.copy(outUs = newOut)
            }
            tracks = linkedTrimmed(trimBefore ?: tracks, trimLinkedOrig, orig, updated,
                tracks.map { t -> if (t.id != V0) t else t.copy(clips = pack(t.clips.map { if (it.id == orig.id) updated else it })) })
            return
        }
        val others = tracks.first { it.id == l.trackId }.clips.filter { it.id != orig.id }
        val updated = if (a.isImage) {
            // Rule 3: a picture has no source length, so either edge can be pulled out as far as its neighbours allow.
            val minUs = if (orig.isAdjustment) frameGrid().us(1L) else MIN_CLIP_US
            if (trimLeft) {
                val floor = others.filter { it.endUs <= orig.startUs }.maxOfOrNull { it.endUs } ?: 0L
                val newStart = (orig.startUs + deltaUs).coerceIn(floor, orig.endUs - minUs)
                orig.copy(startUs = newStart, outUs = orig.inUs + (orig.endUs - newStart))
            } else {
                val ceiling = others.filter { it.startUs >= orig.endUs }.minOfOrNull { it.startUs } ?: Long.MAX_VALUE
                orig.copy(outUs = orig.inUs + ((orig.endUs + deltaUs).coerceIn(orig.startUs + minUs, ceiling) - orig.startUs))
            }
        } else if (trimLeft) {
            // Not past the start of the source, not past the start of the timeline, not into the clip before.
            val room = orig.startUs - (others.filter { it.endUs <= orig.startUs }.maxOfOrNull { it.endUs } ?: 0L)
            val newIn = (orig.inUs + srcDelta).coerceIn(maxOf(0L, orig.inUs - (room * sp).toLong()), orig.outUs - MIN_CLIP_US)
            trimProxy?.let { scrub.show(it, newIn) }
            orig.copy(inUs = newIn, startUs = orig.startUs + ((newIn - orig.inUs) / sp).toLong())
        } else {
            val nextStart = others.filter { it.startUs >= orig.endUs }.minOfOrNull { it.startUs }
            val maxOut = if (nextStart == null) a.durationUs else minOf(a.durationUs, orig.outUs + ((nextStart - orig.endUs) * sp).toLong())
            val newOut = (orig.outUs + srcDelta).coerceIn(orig.inUs + MIN_CLIP_US, maxOf(orig.inUs + MIN_CLIP_US, maxOut))
            trimProxy?.let { scrub.show(it, newOut - (1_000_000f / a.fps).toLong()) }
            orig.copy(outUs = newOut)
        }
        tracks = linkedTrimmed(trimBefore ?: tracks, trimLinkedOrig, orig, updated,
            withClip(orig.id) { listOf(updated) })
    }

    fun trimEnd() {
        guide(null)
        val l = trimOrig ?: return
        trimOrig = null
        trimSide = 0
        val before = trimBefore
        val now = locate(l.clip.id)?.clip
        if (before != null && now != l.clip) pushUndo(before)
        if (l.trackId == V0 && trimLeft && v0Ripple) tracks = tracks.map { t -> if (t.id != V0) t else t.copy(clips = pack(t.clips)) }
        if (l.trackId == V0 && now != null && v0Ripple) tracks = ripple(tracks, l.clip.endUs, now.durationUs - l.clip.durationUs)
        apply(tracks)
        settle()
    }

    // ---- transitions and clip animations ---------------------------------------------

    enum class FxSlot { TRANSITION, IN, OUT }
    data class FxTarget(val clipId: Long, val slot: FxSlot)
    /** [clips] says which clip each of the lane's two players is showing, when that is not simply the current one. */
    class LaneFx(val looks: Array<Look?>, val backdrop: androidx.compose.ui.graphics.Color?, val clips: Array<Clip?> = arrayOfNulls(2))

    /**
     * The part of a lane's transition that stays the same from frame to frame: which player is on top, which clip
     * each shows, the backdrop. The preview recomposes only when this changes; the moving part (position, opacity,
     * wipe) is read per frame in the pictures' graphics layers, which costs no recomposition.
     */
    data class LaneFxShape(val z: List<Float>, val looking: List<Boolean>, val backdrop: androidx.compose.ui.graphics.Color?, val clips: List<Clip?>)

    fun laneFxShape(t: Track): LaneFxShape? = laneFx(t)?.let { fx ->
        LaneFxShape(fx.looks.map { it?.z ?: 0f }, fx.looks.map { it != null }, fx.backdrop, fx.clips.toList())
    }

    /** The clip and slot the transition sheet is editing, if it is open. */
    var fxTarget by mutableStateOf<FxTarget?>(null)
        private set
    private var fxBefore: List<Track>? = null
    private var stopAtUs = Long.MAX_VALUE

    /** The clip on the same lane that ends exactly where [c] starts: the other side of a cut. */
    fun clipBefore(c: Clip): Clip? = tracks.firstOrNull { t -> t.clips.any { it.id == c.id } }?.clips?.firstOrNull { it.endUs == c.startUs }

    fun fxOf(t: FxTarget): Fx? = locate(t.clipId)?.clip?.let {
        when (t.slot) {
            FxSlot.TRANSITION -> it.transition
            FxSlot.IN -> it.animIn
            FxSlot.OUT -> it.animOut
        }
    }

    /** Whether the sheet is editing a cut on an audio lane: the picker then offers the audio crossfades. */
    fun fxIsAudio(t: FxTarget): Boolean =
        locate(t.clipId)?.let { l -> tracks.firstOrNull { it.id == l.trackId }?.video == false } == true

    /** The shortest a transition may be: an audio crossfade can be a click-removing 10 ms; a picture one, 100 ms. */
    fun fxMinUs(t: FxTarget): Long = if (fxIsAudio(t)) 10_000L else 100_000L

    /** A transition may take up to half of the shorter clip on each side of the cut; an animation up to half its clip. */
    fun fxMaxUs(t: FxTarget): Long {
        val c = locate(t.clipId)?.clip ?: return 100_000L
        val room = if (t.slot == FxSlot.TRANSITION) minOf(c.durationUs, clipBefore(c)?.durationUs ?: c.durationUs) else c.durationUs / 2
        return room.coerceIn(fxMinUs(t), 5_000_000L)
    }

    /** Between In and Out on the animation sheet, keeping what was done as part of the same visit. */
    fun switchFxSlot(slot: FxSlot) { fxTarget = fxTarget?.copy(slot = slot) }

    fun openFx(clipId: Long, slot: FxSlot) {
        val l = locate(clipId) ?: return
        // Picture transitions and animations act on pictures and on adjustment layers (the effect
        // arrives and leaves with them); a cut on an audio lane has the audio crossfades instead,
        // and no opening/closing animation.
        val lane = tracks.firstOrNull { it.id == l.trackId } ?: return
        if (!lane.video && slot != FxSlot.TRANSITION) return
        if (l.trackId in lockedTracks || (slot == FxSlot.TRANSITION && clipBefore(l.clip) == null)) return
        pause()
        fxBefore = tracks
        fxTarget = FxTarget(clipId, slot)
    }

    private fun writeFx(t: FxTarget, fx: Fx?) {
        tracks = withClip(t.clipId) { c ->
            listOf(
                when (t.slot) {
                    FxSlot.TRANSITION -> c.copy(transition = fx)
                    FxSlot.IN -> c.copy(animIn = fx)
                    FxSlot.OUT -> c.copy(animOut = fx)
                }
            )
        }
        syncLayers(true)
        saveSoon()
    }

    /** Picks a transition (null removes it) and plays it through once so it can be seen. */
    fun setFx(type: String?) {
        val t = fxTarget ?: return
        writeFx(t, type?.let { Fx(it, (fxOf(t)?.durationUs ?: 500_000L).coerceAtMost(fxMaxUs(t)), fxOf(t)?.crossfade ?: true) })
        if (type != null) previewFx()
    }

    fun setCrossfade(on: Boolean) {
        val t = fxTarget ?: return
        val cur = fxOf(t) ?: return
        writeFx(t, cur.copy(crossfade = on))
    }

    fun setFxDuration(us: Long) {
        val t = fxTarget ?: return
        val cur = fxOf(t) ?: return
        writeFx(t, cur.copy(durationUs = us.coerceIn(fxMinUs(t), fxMaxUs(t))))
    }

    /**
     * Puts the open transition on every cut of every unlocked lane of the same kind (an audio crossfade
     * on the audio lanes, a picture transition on the video lanes), shortened where a clip is too short for it.
     */
    fun applyFxToAllCuts() {
        val t = fxTarget ?: return
        val fx = fxOf(t) ?: return
        if (t.slot != FxSlot.TRANSITION) return
        val audio = fxIsAudio(t)
        tracks = tracks.map { tr ->
            if (tr.id in lockedTracks || tr.video == audio) tr else tr.copy(clips = tr.clips.map { c ->
                val prev = tr.clips.firstOrNull { it.endUs == c.startUs }
                if (prev == null) c else c.copy(transition = fx.copy(durationUs = fx.durationUs.coerceAtMost(minOf(c.durationUs, prev.durationUs))))
            })
        }
        syncLayers(true)
    }

    /** Plays from just before the open transition to just after it, then stops. */
    fun previewFx() {
        val t = fxTarget ?: return
        val c = locate(t.clipId)?.clip ?: return
        val d = fxOf(t)?.durationUs ?: return
        val (from, to) = when (t.slot) {
            FxSlot.TRANSITION -> c.startUs - d / 2 - 500_000L to c.startUs + d / 2 + 350_000L
            FxSlot.IN -> c.startUs - 150_000L to c.startUs + d + 350_000L
            FxSlot.OUT -> c.endUs - d - 500_000L to c.endUs
        }
        seek(from.coerceAtLeast(0L))
        togglePlay()
        stopAtUs = to
    }

    fun closeFx() {
        val before = fxBefore
        fxTarget = null
        fxBefore = null
        if (before != null && before != tracks) pushUndo(before)
        apply(tracks)
    }

    /** True if [us] falls inside a transition on lane [t]. */
    private fun laneFxAt(laneIn: Track, us: Long): Boolean {
        val t = played(laneIn)
        val all = playTracks()
        // An adjustment layer's IN/OUT animates the lane too.
        if (all.adjustmentAnimationAt(all.indexOfFirst { it.id == t.id }, us, hiddenTracks) != null) return true
        // So does the clip's own shake. (An adjustment layer's shake moves the whole group in the
        // preview, rest frame and all, so it needs no gate here.)
        if (shaken(t.clipAt(us), us, null) != null) return true
        return t.clips.any { c ->
            val tr = c.transition ?: return@any false
            us >= c.startUs - tr.durationUs / 2 && us < c.startUs + tr.durationUs / 2 && t.clips.any { it.endUs == c.startUs }
        }
    }

    /**
     * How lane [t]'s two players are shown right now, or null when it is just showing its current clip.
     * In a transition the player on the clip being left and the one on the clip arriving each get a look.
     */
    fun laneFx(laneIn: Track): LaneFx? {
        val t = played(laneIn)
        val ph = playheadUs
        // The IN/OUT of an adjustment layer above this lane, laid over whatever the lane shows.
        val all = playTracks()
        val adj = all.adjustmentAnimationAt(all.indexOfFirst { it.id == t.id }, ph, hiddenTracks)
        val active = layerActive[t.id] ?: 0
        for (c in t.clips) {
            val tr = c.transition ?: continue
            val start = c.startUs - tr.durationUs / 2
            if (ph < start || ph >= start + tr.durationUs) continue
            val def = Transitions.byId[tr.type] ?: continue
            if (t.clips.none { it.endUs == c.startUs }) continue
            val p = (ph - start).toFloat() / tr.durationUs
            // Before the cut the active player is still on the old clip; after it, on the new one.
            val leaving = if (ph < c.startUs) active else 1 - active
            val looks = arrayOfNulls<Look>(2)
            looks[leaving] = Look().also { def.out(it, p); it.z = if (def.outOnTop) 1f else 0f }.let { l -> adj?.let { l.stackedWith(it) } ?: l }
            looks[1 - leaving] = Look().also { def.into(it, p); it.z = if (def.outOnTop) 0f else 1f }.let { l -> adj?.let { l.stackedWith(it) } ?: l }
            val shown = arrayOfNulls<Clip>(2)
            shown[leaving] = t.clips.firstOrNull { it.endUs == c.startUs }
            shown[1 - leaving] = c
            for (i in 0..1) looks[i] = shaken(shown[i], ph, looks[i])
            return LaneFx(looks, def.backdrop, shown)
        }
        val c = t.clipAt(ph) ?: return null
        var look: Look? = null
        c.animIn?.let { fx ->
            val def = Transitions.byId[fx.type]
            val into = ph - c.startUs
            if (def != null && into < fx.durationUs) look = Look().also { def.into(it, into.toFloat() / fx.durationUs) }
        }
        c.animOut?.let { fx ->
            val def = Transitions.byId[fx.type]
            val left = c.endUs - ph
            if (def != null && left < fx.durationUs) look = (look ?: Look()).also { def.out(it, 1f - left.toFloat() / fx.durationUs) }
        }
        val own = look
        val animated = if (own == null) adj else if (adj == null) own else own.stackedWith(adj)
        val only = shaken(c, ph, animated) ?: return null
        return LaneFx(arrayOfNulls<Look>(2).also { it[active] = only }, null)
    }

    // ---- placing pictures on the canvas ----------------------------------------------

    private var canvasBefore: List<Track>? = null

    /** A live change inside a visit: remembered as its own undo step, coalesced while a drag runs on. */
    private fun liveTracks(ts: List<Track>) {
        if (ts == tracks) return
        val now = android.os.SystemClock.uptimeMillis()
        if (canvasBefore == null) {
            canvasBefore = tracks
            visitUndo.clear(); visitRedo.clear()
            visitUndo.addLast(tracks)
            visitMarkAt = now
        } else if (visitUndo.isEmpty() || now - visitMarkAt > 700L) {
            visitUndo.addLast(tracks)
            if (visitUndo.size > 200) visitUndo.removeFirst()
            visitMarkAt = now
        }
        visitRedo.clear()
        tracks = ts
        canUndo = true
        canRedo = false
    }

    /** Takes a visit back whole (the sheet's ✕) and forgets its steps. */
    private fun cancelVisit() {
        val b = canvasBefore ?: return
        canvasBefore = null
        visitUndo.clear(); visitRedo.clear()
        apply(b)
    }

    /** The selected clip if it is a picture under the playhead, which the canvas can place. */
    fun canvasClip(): Located? {
        val l = selectedClipId?.let(::locate) ?: return null
        if (tracks.firstOrNull { it.id == l.trackId }?.pictures != true || l.trackId in hiddenTracks) return null
        return l.takeIf { playheadUs >= it.clip.startUs && playheadUs < it.clip.endUs }
    }

    /** Video lanes from the highest down, with the clip each shows at the playhead: the order to test touches in. */
    fun canvasStack(): List<Pair<Track, Clip>> =
        tracks.asReversed().filter { it.pictures && it.id !in hiddenTracks && it.id !in lockedTracks }.mapNotNull { t -> t.clipAt(playheadUs)?.let { t to it } }

    // ---- localizar: da mídia para a timeline e de volta ----

    /** A mídia a destacar quando a tela de mídia abre. */
    var mediaReveal by mutableStateOf<Int?>(null)

    /** Os clipes da timeline que usam este arquivo (ou a cópia invertida dele). */
    fun clipsOf(assetId: Int): List<Clip> = tracks.flatMap { it.clips }
        .filter { it.assetId == assetId || assets[it.assetId]?.reverseOf == assetId }
        .sortedBy { it.startUs }
        .distinctBy { it.startUs }

    /** Vai até o próximo uso do arquivo; depois do último, volta ao primeiro. */
    fun showInTimeline(assetId: Int) {
        val uses = clipsOf(assetId)
        if (uses.isEmpty()) return
        val next = uses.indexOfFirst { it.startUs + it.durationUs / 2 > playheadUs + 1000 }.coerceAtLeast(0)
        val c = uses[next]
        mediaBoxOpen = false
        seek(c.startUs + c.durationUs / 2)
        selectScene(c.id)
        tell("Clip ${next + 1} of ${uses.size}")
    }

    /** Abre a tela de mídia no arquivo deste clipe. */
    fun showInMedia(clipId: Long) {
        val clip = locate(clipId)?.clip ?: return
        var a = assets[clip.assetId] ?: return
        if (a.isReversed) a = assets[a.reverseOf] ?: return
        if (isBuiltIn(a)) return
        pause()
        stopSelecting()
        mediaTab = "All"
        mediaSearch = ""
        mediaFolder = a.folderId ?: FOLDER_ALL
        mediaReveal = a.id
        mediaBoxOpen = true
    }

    // ---- tags e busca ----

    var mediaSearch by mutableStateOf("")

    fun tagList(text: String): List<String> = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** Todas as tags usadas no projeto. */
    val allTags: List<String> get() = assets.values.flatMap { tagList(it.tags) }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

    /** [replace]: troca as tags; senão, soma às que já existem (vários arquivos de uma vez). */
    fun setTags(ids: Set<Int>, text: String, replace: Boolean) {
        assets = assets.mapValues { (id, a) ->
            if (id !in ids || isBuiltIn(a)) a else {
                val all = if (replace) tagList(text) else tagList(a.tags) + tagList(text)
                a.copy(tags = all.distinctBy { it.lowercase() }.joinToString(", "))
            }
        }
        save()
    }

    /** Se o nome ou as tags têm todas as palavras da busca, sem ligar para acentos e maiúsculas. */
    fun matches(asset: MediaAsset, query: String): Boolean {
        if (query.isBlank()) return true
        // Uma cópia invertida usa o nome e as tags do original.
        val a = if (asset.isReversed) assets[asset.reverseOf] ?: asset else asset
        val text = plain(a.name + " " + a.tags)
        return plain(query).split(' ').all { it in text }
    }

    private fun plain(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "").lowercase()

    fun selectOnCanvas(clipId: Long?) {
        selectedClipId = clipId
        retargetTransform()
    }

    /** Tocar numa cena do mapa: seleciona como o toque na timeline (limpa marquee/gap, grupo ligado junto). */
    fun selectScene(clipId: Long) {
        selectedGap = null
        selectedClipId = clipId
        actionClipId = null
        multiSel = linkedIds(clipId).takeIf { it.size >= 2 } ?: emptySet()
        cutMarksHidden = false
        retargetTransform()
    }

    /** Arrastar uma cena do mapa sobre a timeline: o destino é para uma cópia daquele corte. */
    fun hoverDropClip(clip: Clip, laneKey: Int?, timeUs: Long) {
        if (laneKey == null) {
            clearDrop()
            return
        }
        val target = targetLane(true, laneKey, null)
        if (target in lockedTracks) {
            clearDrop()
            return
        }
        val start = grabStart(timeUs, clip.durationUs)
        dropFingerUs = timeUs
        dropMedia = assets[clip.assetId]
        dropClip = clip.copy(startUs = start)
        heldGrabFrac = if (clip.durationUs > 0L) ((timeUs - start).toFloat() / clip.durationUs).coerceIn(0f, 1f) else 0.5f
        drop = if (target == V0 && v0Ripple) slot(target, timeUs, clip.durationUs, null) else {
            val dest = compactSnap(shapeCenterUs(start, clip.durationUs, true), clip.durationUs, true, setOf(clip.id),
                clip.beatTimes.map { it - clip.startUs })
            when {
                dest != null -> slot(target, dest, clip.durationUs, null, preSnapped = dest)
                compactHalfUs(clip.durationUs, true) < clip.durationUs / 2 -> {
                    guide(null); slot(target, start, clip.durationUs, null, preSnapped = start.coerceAtLeast(0L))
                }
                else -> slot(target, start, clip.durationUs, null)
            }
        }
    }

    /** Seta das cenas: insere uma cópia do corte na V0 pela posição do playhead, como o colar. */
    fun insertScene(clip: Clip) {
        if (V0 in lockedTracks) { say("This layer is locked"); return }
        val copy = clip.copy(id = nextClipId++, link = 0L, transition = null)
        val lane = tracks.first { it.id == V0 }
        val over = lane.clips.firstOrNull { playheadUs >= it.startUs && playheadUs < it.endUs }
        val at = when {
            over == null -> playheadUs
            playheadUs - over.startUs < over.durationUs / 2 -> over.startUs
            else -> over.endUs
        }
        if (v0Ripple) {
            val index = lane.clips.count { it.startUs < at }
            commit(ripple(insertV0(tracks, copy, index), at, copy.durationUs))
        } else {
            val after = lane.clips.filter { it.startUs >= at }.minOfOrNull { it.startUs }
            val push = if (after == null) 0L else (at + copy.durationUs - after).coerceAtLeast(0L)
            commit(insert(makeRoom(tracks, V0, at, push), copy, V0, true, at))
        }
        confirmTick++
        selectedClipId = copy.id
        multiSel = emptySet()
    }

    /** Soltar a cena arrastada: entra uma cópia do corte (sem o vínculo), como soltar uma mídia. */
    fun dropSceneClip(clip: Clip) {
        val d = drop ?: return
        clearDrop()
        confirmTick++
        val copy = clip.copy(id = nextClipId++, link = 0L)
        if (!isGlued(d.trackId)) commit(overwrite(tracks, copy, d.trackId, true, d.startUs))
        else if (d.trackId == V0) commit(ripple(insertV0(tracks, copy, d.index), d.startUs, copy.durationUs))
        else commit(insert(pushed(tracks, d, null), copy, d.trackId, true, d.startUs))
        selectedClipId = copy.id
        multiSel = emptySet()
    }

    fun canvasEditStart() {
        pause()
        if (canvasBefore == null) canvasBefore = tracks
    }

    /** Where clip [c] sits at the playhead: its keyframes there, or its fixed place. */
    fun shownTf(c: Clip): Tf = if (c.keys.isEmpty()) c.tf else c.tfAt(playheadUs - c.startUs)

    /**
     * Live change during a gesture; [canvasEditEnd] makes it one undo step. On a clip with keyframes, moving it sets the
     * keyframe at the playhead (adding one there if there is none), as in every editor with keyframes.
     */
    fun setTf(clipId: Long, tf: Tf) {
        liveTracks(withClip(clipId) { c ->
            listOf(
                if (c.keys.isEmpty()) c.copy(tf = tf)
                else c.withKeyAt(playheadUs - c.startUs) { it.copy(x = tf.x, y = tf.y, scale = tf.scale, rot = tf.rot, skew = tf.skew, skewAxis = tf.skewAxis) }
                    .copy(tf = c.tf.copy(cropL = tf.cropL, cropT = tf.cropT, cropR = tf.cropR, cropB = tf.cropB, flipH = tf.flipH, flipV = tf.flipV, pivotX = tf.pivotX, pivotY = tf.pivotY, skew = tf.skew, skewAxis = tf.skewAxis))
            )
        })
    }

    // ---- keyframes and opacity ---------------------------------------

    /** The picture clip the motion tools act on: the selected one. */
    fun motionClip(): Clip? = selectedClipId?.let(::locate)?.clip?.takeIf {
        it.isAdjustment || it.isCaption || assets[it.assetId]?.isAudio == false
    }

    private fun editMotion(live: Boolean = false, f: (Clip) -> Clip) {
        val c = motionClip() ?: return
        val l = locate(c.id) ?: return
        if (l.trackId in lockedTracks) return
        val ts = withClip(c.id) { listOf(f(it)) }
        if (live) liveTracks(ts) else commit(ts)
    }

    /** One undo step for a slider's whole drag. */
    fun motionEditEnd() = canvasEditEnd()

    /** The keyframe at the playhead on the selected clip, if there is one. */
    fun keyHere(): Key? = motionClip()?.let { c -> if (playheadUs < c.startUs || playheadUs >= c.endUs) null else c.keyNear(c.srcAt(playheadUs - c.startUs)) }

    // ---- moving a keyframe along the clip -------------------------------------------------
    private var keyMoveOrig: Triple<Long, Long, Long>? = null // clip id, current srcUs, local time when picked up

    /** Picks up the selected clip's keyframe at timeline time [atUs] to drag it along the clip. */
    fun keyMoveStart(atUs: Long): Boolean {
        val c = selectedClipId?.let(::locate)?.clip ?: return false
        if (locate(c.id)?.trackId in lockedTracks) return false
        val kf = c.keys.minByOrNull { kotlin.math.abs(c.startUs + c.localOf(it) - atUs) } ?: return false
        keyMoveOrig = Triple(c.id, kf.srcUs, c.localOf(kf))
        canvasEditStart()
        pause()
        seek(c.startUs + c.localOf(kf))
        return true
    }

    /** Drags the picked-up keyframe by [deltaUs] of timeline time, over its neighbours if it goes that far. */
    fun keyMoveDrag(deltaUs: Long) {
        val (clipId, origSrc, origLocal) = keyMoveOrig ?: return
        val c = locate(clipId)?.clip ?: return
        val sorted = c.keys.sortedBy { it.srcUs }
        val i = sorted.indexOfFirst { it.srcUs == origSrc }
        val kf = sorted.getOrNull(i) ?: return
        val frame = (1_000_000f / fps.coerceAtLeast(1f)).toLong().coerceAtLeast(1L)
        val wantLocal = origLocal + deltaUs
        val wantSrc = c.srcAt(wantLocal.coerceIn(0L, (c.durationUs - 1).coerceAtLeast(0L)))
        var newSrc = wantSrc.coerceIn(c.inUs, c.outUs - 1)
        // Crossing a neighbour is fine; landing exactly on one is not (keyframes are told apart by
        // their time), so step one frame past it in the direction of the drag.
        if (sorted.any { it.srcUs == newSrc && it.srcUs != kf.srcUs }) {
            newSrc = (newSrc + if (wantSrc >= kf.srcUs) frame else -frame).coerceIn(c.inUs, c.outUs - 1)
            if (sorted.any { it.srcUs == newSrc && it.srcUs != kf.srcUs }) return
        }
        if (newSrc == kf.srcUs) return
        liveTracks(withClip(clipId) { cl ->
            listOf(cl.copy(keys = cl.keys.map { if (it.srcUs == kf.srcUs) it.copy(srcUs = newSrc) else it }.sortedBy { it.srcUs }))
        })
        keyMoveOrig = Triple(clipId, newSrc, origLocal)
        seek(c.startUs + c.localOfSrc(newSrc))
    }

    fun keyMoveEnd() {
        keyMoveOrig = null
        canvasEditEnd()
    }

    /** Adds a keyframe at the playhead with what is shown there, or takes away the one that is there. */
    fun toggleKey() {
        val c = motionClip() ?: return
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
        val here = keyHere()
        editMotion { cl ->
            if (here == null) cl.withKeyAt(playheadUs - cl.startUs) { it }
            else {
                val rest = cl.keys.filter { it.srcUs != here.srcUs }
                // The last keyframe gone: the clip keeps the place and opacity it had there.
                if (rest.isEmpty()) cl.copy(keys = rest, tf = cl.tf.copy(x = here.x, y = here.y, scale = here.scale, rot = here.rot, skew = here.skew, skewAxis = here.skewAxis), opacity = here.opacity * cl.opacity)
                else cl.copy(keys = rest)
            }
        }
    }

    /** Moves the playhead to the next (or previous) keyframe of the selected clip. */
    fun jumpKey(forward: Boolean) {
        val c = motionClip() ?: return
        val times = c.keys.map { c.startUs + c.localOf(it) }.filter { it in c.startUs until c.endUs }
        val t = if (forward) times.firstOrNull { it > playheadUs + 1000 } else times.lastOrNull { it < playheadUs - 1000 }
        t?.let { pause(); seek(it) }
    }

    fun setKeyEase(ease: Int) {
        val here = keyHere() ?: return
        editMotion { c -> c.copy(keys = c.keys.map { if (it === here || it.srcUs == here.srcUs) it.copy(ease = ease) else it }) }
    }

    /**
     * The two keyframes the playhead sits between on the selected clip (on a keyframe: the stretch after it, or before
     * it on the last one; before the first keyframe or after the last, the nearest stretch), or null when the clip has
     * no stretch at all: what the Curve button works on.
     */
    fun curveSegment(): Pair<Key, Key>? {
        val c = motionClip() ?: return null
        if (c.keys.size < 2 || playheadUs < c.startUs || playheadUs >= c.endUs) return null
        val local = playheadUs - c.startUs
        val ks = c.keys
        val tol = 20_000L
        val i = ks.indexOfLast { c.localOf(it) <= local + tol }
        return when {
            i < 0 -> ks[0] to ks[1]
            i < ks.size - 1 -> ks[i] to ks[i + 1]
            else -> ks[i - 1] to ks[i]
        }
    }

    /** Every stretch between keyframes on the selected clip, in order. */
    fun curveSegments(): List<Pair<Key, Key>> {
        val c = motionClip() ?: return emptyList()
        return c.keys.zipWithNext()
    }

    /** Which stretch the Curve sheet is editing, 0-based, or -1 when it is shut or its stretch has gone. */
    fun curveSegmentIndex(): Int {
        val src = curveKeySrc ?: return -1
        return curveSegments().indexOfFirst { it.first.srcUs == src }
    }

    /** The stretches on the timeline, as (start, end) times, in order. */
    fun curveSegmentSpans(): List<Pair<Long, Long>> {
        val c = motionClip() ?: return emptyList()
        return curveSegments().map { (a, b) -> (c.startUs + c.localOf(a)) to (c.startUs + c.localOf(b)) }
    }

    /**
     * Moves the Curve sheet to the stretch [direction] steps away, playhead to its middle, so each stretch of a
     * many-keyframe clip can take its own preset without shutting the sheet and hunting the timeline.
     */
    fun gotoCurveSegment(direction: Int) {
        val segs = curveSegments()
        val i = curveSegmentIndex()
        if (i < 0) return
        val j = i + direction
        if (j !in segs.indices) return
        if (isPlaying) pause()
        curveKeySrc = segs[j].first.srcUs
        curveSpan()?.let { (from, to) -> seek((from + to) / 2) }
    }

    /** The keyframe (by its source time) whose curve the Curve sheet is editing; null when the sheet is shut. */
    var curveKeySrc by mutableStateOf<Long?>(null)
        private set

    /** What the Curve sheet is picking a curve for: the whole stretch, or one property of it. */
    var curveProp by mutableStateOf(CurveProp.ALL)

    /** True while the curve graph is open, so the Transform page can give it more height. */
    var curveGraphOpen by mutableStateOf(false)

    fun openCurve() { canvasEditEnd(); curveProp = CurveProp.ALL; curveKeySrc = curveSegment()?.first?.srcUs }

    /** Shuts the Curve sheet: [keep] makes what was picked one undo step, else the curve goes back to how it was. */
    fun closeCurve(keep: Boolean = true) {
        if (isPlaying) pause()
        if (keep) canvasEditEnd() else cancelVisit()
        curveKeySrc = null
    }

    /** The stretch the sheet is editing, as it is now; null once either end has gone. */
    fun curveEditing(): Pair<Key, Key>? {
        val src = curveKeySrc ?: return null
        val c = motionClip() ?: return null
        val i = c.keys.indexOfFirst { it.srcUs == src }
        return if (i < 0 || i >= c.keys.size - 1) null else c.keys[i] to c.keys[i + 1]
    }

    /**
     * Sets the edited stretch's curve for [curveProp] (null: a property back to the stretch's curve, the stretch
     * back to the keyframe's own ease); kept, as one undo step, when the sheet is closed with ✓.
     */
    fun setCurve(k: KCurve?) {
        val src = curveKeySrc ?: return
        editMotion(live = true) { c -> c.copy(keys = c.keys.map { if (it.srcUs == src) it.withCurve(curveProp, k) else it }) }
    }

    /** The edited stretch on the timeline, as (start, end) times. */
    fun curveSpan(): Pair<Long, Long>? {
        val (a, b) = curveEditing() ?: return null
        val c = motionClip() ?: return null
        return (c.startUs + c.localOf(a)) to (c.startUs + c.localOf(b))
    }

    /** Plays the edited stretch once, keyframe to keyframe; pauses when playing. */
    fun previewCurve(fromStart: Boolean = false) {
        if (isPlaying) { pause(); if (!fromStart) return }
        val (from, to) = curveSpan() ?: return
        seek(if (!fromStart && playheadUs in from until to - 40_000L) playheadUs else from)
        togglePlay()
        stopAtUs = to
    }

    /** Puts the playhead at [t] (0..1) through the edited stretch. */
    fun seekCurve(t: Float) {
        val (from, to) = curveSpan() ?: return
        if (isPlaying) pause()
        seek(from + ((to - from) * t.coerceIn(0f, 1f)).toLong())
    }

    fun clearKeys() = editMotion { c -> c.copy(tf = c.tfAt(playheadUs - c.startUs), keys = emptyList()) }

    /** A slow push in with a drift, from the clip's start to its end (photos: the Ken Burns look). */
    fun kenBurns(zoomIn: Boolean) = editMotion { c ->
        val a = c.srcAt(0L)
        val b = c.srcAt((c.durationUs - 1).coerceAtLeast(0L))
        val s0 = c.tf.scale * (if (zoomIn) 1f else 1.18f)
        val s1 = c.tf.scale * (if (zoomIn) 1.18f else 1f)
        c.copy(keys = listOf(Key(a, c.tf.x, c.tf.y, s0, c.tf.rot, 1f, Ease.SMOOTH), Key(b, c.tf.x + 0.03f, c.tf.y - 0.02f, s1, c.tf.rot, 1f, Ease.SMOOTH)))
    }

    /** Opacity: the keyframe's at the playhead when the clip has keyframes, else the whole clip's. */
    fun setOpacity(v: Float, live: Boolean) = editMotion(live) { c ->
        if (c.keys.isEmpty()) c.copy(opacity = v.coerceIn(0f, 1f)) else c.withKeyAt(playheadUs - c.startUs) { it.copy(opacity = v.coerceIn(0f, 1f)) }
    }

    // ---- transform (Move + fixed pivot) ---------------------------------------------------------------------------

    /** The clip whose Transform sheet is open; null when shut. */
    var transformClipId by mutableStateOf<Long?>(null)
        private set

    fun openTransform() {
        val c = motionClip() ?: return
        // Transform comes to the front: whatever dock was over it is kept and shut first.
        if (fxTarget != null) closeFx()
        if (curveKeySrc != null) closeCurve(keep = true)
        if (blendClipId != null) closeBlend(keep = true)
        if (transformClipId == c.id) return
        canvasEditEnd()
        pause()
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
        transformClipId = c.id
    }

    /**
     * Picking another picture, adjustment or text clip while Effects is open moves the page to
     * it, so there is no need to close, select and reopen. The visit so far is kept as one undo
     * step, like closing with ✓; picking audio or empty space leaves the page where it is.
     */
    private fun retargetTransform() {
        val current = transformClipId ?: return
        val c = motionClip() ?: return
        if (c.id == current) return
        canvasEditEnd()
        pause()
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
        transformClipId = c.id
        curveKeySrc = null
        curveProp = CurveProp.ALL
    }

    /** Shuts the sheet: [keep] makes the changes one undo step, else they are all taken back. */
    fun closeTransform(keep: Boolean) {
        if (keep) canvasEditEnd() else cancelVisit()
        transformClipId = null
        curveKeySrc = null
        curveProp = CurveProp.ALL
    }

    /** Whether a keyframe sits at the playhead on the Transform sheet's clip. */
    fun transformKeyHere(): Boolean {
        val c = transformClip() ?: return false
        return playheadUs >= c.startUs && playheadUs < c.endUs && c.keyNear(c.srcAt(playheadUs - c.startUs)) != null
    }

    /**
     * Adds a keyframe at the playhead on the Transform sheet's clip, or takes away the one there, as part of the
     * sheet's visit: no need to shut it and click the clip on the timeline first.
     */
    fun toggleTransformKey() {
        val c = transformClip() ?: return
        selectedClipId = c.id
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
        val here = keyHere()
        editTransformClip { cl ->
            if (here == null) cl.withKeyAt(playheadUs - cl.startUs) { it }
            else {
                val rest = cl.keys.filter { it.srcUs != here.srcUs }
                if (rest.isEmpty()) cl.copy(keys = rest, tf = cl.tf.copy(x = here.x, y = here.y, scale = here.scale, rot = here.rot, skew = here.skew, skewAxis = here.skewAxis), opacity = here.opacity * cl.opacity)
                else cl.copy(keys = rest)
            }
        }
        if (curveEditing() == null) curveKeySrc = curveSegment()?.first?.srcUs
    }

    /** Moves the playhead to the Transform clip's next (or previous) keyframe. */
    fun jumpTransformKey(forward: Boolean) {
        val c = transformClip() ?: return
        selectedClipId = c.id
        jumpKey(forward)
    }

    /** Points the Curve tab inside Transform at the stretch under the playhead, keeping the sheet's visit intact. */
    fun prepareTransformCurve() {
        val c = transformClip() ?: return
        selectedClipId = c.id
        // Fora do clip não há trecho: volta ao início dele, como openTransform, senão a aba nasce em branco.
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
        if (curveEditing() == null) curveKeySrc = curveSegment()?.first?.srcUs
    }

    /** Sets the Transform clip's Motion Blur, as part of the sheet's visit. */
    fun setMotionBlur(mb: MotionBlur) {
        editTransformClip { it.copy(motionBlur = mb) }
    }

    /** Opacity from the Transform page's Move tab: the keyframe's at the playhead, else the clip's. */
    fun setTransformOpacity(v: Float) {
        val c = transformClip() ?: return
        if (c.keys.isNotEmpty() && (playheadUs < c.startUs || playheadUs >= c.endUs)) return
        canvasEditStart()
        editTransformClip { clip ->
            if (clip.keys.isEmpty()) clip.copy(opacity = v.coerceIn(0f, 1f))
            else clip.withKeyAt(playheadUs - clip.startUs) { it.copy(opacity = v.coerceIn(0f, 1f)) }
        }
    }

    /** Glow and RGB split from the Effects page's controls, as part of the sheet's visit. */
    fun setEfx(change: (Efx) -> Efx) {
        canvasEditStart()
        // Applied to the clip as it is now, so one control never writes back another's old value.
        editTransformClip { it.copy(efx = change(it.efx)) }
    }

    /** Takes away every Mirror effect a preset left on the Effects clip, as part of the sheet's visit. */
    fun resetMirrors() {
        canvasEditStart()
        editTransformClip { it.copy(mirrors = emptyList()) }
    }

    /** Keeps the Effects visit and opens the text editor on the same clip. */
    fun openTextFromTransform() {
        val c = transformClip() ?: return
        if (!c.isCaption) return
        selectedClipId = c.id
        closeTransform(keep = true)
        openText(c.id, 0)
    }

    /** Crop from the Transform page's Crop tab, as part of the sheet's visit. */
    fun setTransformCrop(f: (Tf) -> Tf) {
        canvasEditStart()
        editTransformClip { c ->
            val tf = f(c.tf)
            c.copy(tf = tf.copy(
                cropL = tf.cropL.coerceIn(0f, 0.98f), cropT = tf.cropT.coerceIn(0f, 0.98f),
                cropR = tf.cropR.coerceIn(0f, 0.98f), cropB = tf.cropB.coerceIn(0f, 0.98f),
            ))
        }
    }

    /** Keeps the Transform visit and opens the visual Crop page on the same clip. */
    fun openCropFromTransform() {
        val c = transformClip() ?: return
        if (c.isAdjustment) return
        selectedClipId = c.id
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs)
        closeTransform(keep = true)
        openCrop()
    }

    /** The shader's Motion Blur uniforms for [c] at the playhead, or null when off or still. */
    fun motionBlurFor(c: Clip?): FloatArray? {
        if (c == null) return null
        if (c.isAdjustment || c.isCaption) return ownMotionBlurFor(c)
        val all = playTracks()
        val lane = all.indexOfFirst { t -> t.clips.any { it.id == c.id } }
        val clip = all.getOrNull(lane)?.clips?.firstOrNull { it.id == c.id } ?: c
        val a = assets[clip.assetId] ?: return null
        val aspect = if (a.width > 0 && a.height > 0) a.width.toFloat() / a.height else 16f / 9f
        return all.shakeBlur(
            lane, clip, playheadUs, (1_000_000f / fps.coerceAtLeast(1f)).toLong(), hiddenTracks, ownMotionBlurFor(clip),
            meta.aspect, aspect, meta.scaling == "Fill", centreScaleOf(clip),
        )
    }

    private fun ownMotionBlurFor(c: Clip?): FloatArray? {
        if (c == null || !c.motionBlur.on) return null
        if (c.isAdjustment) return c.motionBlurUniforms(
            playheadUs - c.startUs, (1_000_000f / fps.coerceAtLeast(1f)).toLong(),
            meta.aspect, meta.aspect, false, 1f,
        )
        val a = assets[c.assetId] ?: return null
        val aspect = if (a.width > 0 && a.height > 0) a.width.toFloat() / a.height else 16f / 9f
        return c.motionBlurUniforms(
            playheadUs - c.startUs, (1_000_000f / fps.coerceAtLeast(1f)).toLong(),
            meta.aspect, aspect, meta.scaling == "Fill", centreScaleOf(c),
        )
    }

    /**
     * The grade shader's Skew uniforms for a picture clip at the playhead (shear factor, skew axis in
     * radians, pivot), or null when there is none. An adjustment clip's skew is drawn by its own shader
     * over the composition, and text does not draw it.
     */
    fun skewFor(c: Clip?): FloatArray? {
        if (c == null || c.isAdjustment || c.isCaption) return null
        val local = (playheadUs - c.startUs).coerceIn(0L, (c.durationUs - 1).coerceAtLeast(0L))
        val tf = c.tfAt(local)
        if (tf.skew == 0f) return null
        return floatArrayOf(skewFactor(tf.skew), Math.toRadians(tf.skewAxis.toDouble()).toFloat(), tf.pivotX, tf.pivotY)
    }

    /** The shutter sub-time transforms for an adjustment clip at the playhead, or null when still/off. */
    fun shutterTapsFor(c: Clip?): FloatArray? {
        if (c == null || !c.isAdjustment) return null
        return c.shutterTaps(playheadUs - c.startUs, (1_000_000f / fps.coerceAtLeast(1f)).toLong())
    }

    // ---- Transform presets (kept across projects and restarts) ---------------------------

    private val transformPrefs get() = getApplication<Application>().getSharedPreferences("transforms", 0)
    private val transformPresetFile get() = File(getApplication<Application>().filesDir, "transform-presets.json")

    /** Saved and imported Transform presets, newest first. */
    var transformPresets by mutableStateOf(loadTransformPresets())
        private set

    /** The last `.prfpset` import's report, shown in the Presets panel until dismissed. */
    var presetImportReport by mutableStateOf<String?>(null)
        private set

    fun clearPresetImportReport() { presetImportReport = null }

    private fun loadTransformPresets(): List<TransformPreset> = runCatching {
        // Imported packs can be far larger than SharedPreferences should hold, so the library
        // lives in a file now; the old preferences copy is read once, until the next save.
        val file = transformPresetFile
        val text = if (file.exists()) file.readText()
        else getApplication<Application>().getSharedPreferences("transforms", 0).getString("presets", "[]")
        val a = org.json.JSONArray(text)
        (0 until a.length()).map { TransformPreset.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    private fun storeTransformPresets(list: List<TransformPreset>) {
        transformPresets = list
        val text = org.json.JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
        // Written straight away, in order: two quick saves must not land out of order on disk.
        runCatching { transformPresetFile.writeText(text) }
    }

    /** Imports Premiere `.prfpset` and JSON animation files into the Transform preset library. */
    fun importTransformPresets(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val presets = ArrayList<TransformPreset>()
                    val skipped = ArrayList<String>()
                    val warnings = ArrayList<String>()
                    var failed = 0
                    var firstError: Throwable? = null
                    for (uri in uris) {
                        try {
                            val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
                                val out = java.io.ByteArrayOutputStream()
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    require(out.size() <= PrFpset.MAX_BYTES) { "preset file is too large" }
                                }
                                out.toByteArray()
                            } ?: error("could not open the file")
                            val parsed = if (JsonAnim.looksLikeJson(bytes)) JsonAnim.parse(bytes) else PrFpset.parse(bytes)
                            presets += parsed.presets
                            skipped += parsed.skipped
                            warnings += parsed.warnings
                        } catch (e: Throwable) {
                            failed++
                            if (firstError == null) firstError = e
                        }
                    }
                    if (presets.isEmpty() && skipped.isEmpty() && firstError != null) throw firstError
                    if (failed > 0) warnings += "$failed file${if (failed == 1) "" else "s"} could not be read"
                    PrFpsetImportResult(presets, skipped, warnings)
                }
            }
            val parsed = result.getOrElse {
                val detail = it.message?.takeIf { message -> message.isNotBlank() }
                presetImportReport = "Couldn't import that file." + (detail?.let { message -> "\n$message" } ?: "")
                tell("Couldn't import that file")
                return@launch
            }
            if (parsed.presets.isNotEmpty()) {
                val names = parsed.presets.map { it.name }.toSet()
                storeTransformPresets(parsed.presets + transformPresets.filter { it.name !in names })
            }
            val partial = parsed.presets.count { it.ignored.isNotEmpty() }
            val head = when {
                parsed.presets.isEmpty() -> "No supported presets found"
                parsed.presets.size == 1 -> "1 preset imported"
                else -> "${parsed.presets.size} presets imported"
            }
            val counts = listOfNotNull(
                if (partial > 0) "$partial partial" else null,
                if (parsed.skipped.isNotEmpty()) "${parsed.skipped.size} skipped" else null,
            )
            val details = (parsed.warnings + parsed.skipped).take(4)
            presetImportReport = (listOf(head + if (counts.isEmpty()) "" else " · " + counts.joinToString(" · ")) + details)
                .joinToString("\n")
            tell(if (parsed.presets.isEmpty()) "No supported presets in that file" else head)
        }
    }

    /** Imports a JSON animation copied to the clipboard (from a chat or a text editor). */
    fun pasteTransformAnimation() {
        val app = getApplication<Application>()
        val clipboard = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(app)?.toString()
        if (text.isNullOrBlank()) { tell("Clipboard is empty"); return }
        runCatching { JsonAnim.parse(text) }.onSuccess { parsed ->
            val names = parsed.presets.map { it.name }.toSet()
            storeTransformPresets(parsed.presets + transformPresets.filter { it.name !in names })
            val head = if (parsed.presets.size == 1) "1 animation imported" else "${parsed.presets.size} animations imported"
            presetImportReport = (listOf(head) + parsed.skipped.take(4)).joinToString("\n")
            tell(head)
        }.onFailure {
            presetImportReport = "Couldn't read that JSON." + (it.message?.let { message -> "\n$message" } ?: "")
            tell("Couldn't read that JSON")
        }
    }

    fun saveTransformPreset(name: String) {
        val c = transformClip() ?: return
        val n = name.ifBlank {
            generateSequence(1) { it + 1 }.map { "Preset $it" }.first { free -> transformPresets.none { it.name == free } }
        }
        storeTransformPresets(listOf(TransformPreset.of(n, c)) + transformPresets.filter { it.name != n })
        tell("Preset saved")
    }

    fun deleteTransformPreset(name: String) = storeTransformPresets(transformPresets.filter { it.name != name })

    /** Deletes a whole preset folder: own presets for "My Presets", else the imported bin path. */
    fun deleteTransformPresetFolder(path: String) = storeTransformPresets(transformPresets.filter { p ->
        if (path == "My Presets") p.imported
        else if (path == "Imported") !(p.imported && " ▸ " !in p.name)
        else !(p.imported && (p.name == path || p.name.startsWith("$path ▸ ")))
    })

    /** Puts [p] on the Transform sheet's clip, as part of the sheet's visit, so undo and ✕ take it back. */
    fun applyTransformPreset(p: TransformPreset) {
        val c = transformClip() ?: return
        if (locate(c.id)?.trackId in lockedTracks) { tell("Layer locked"); return }
        canvasEditStart()
        editTransformClip { p.applyTo(it) }
        // Os keyframes mudaram: aponta a aba Curve para o trecho novo, com o playhead de volta no clip.
        curveKeySrc = null
        prepareTransformCurve()
        val kept = if (c.isAdjustment) " · ${framesOf(c)}f kept" else ""
        tell((if (p.ignored.isEmpty()) "Preset applied" else "Preset applied · Partial: ${p.ignored.take(2).joinToString(", ")}") + kept)
    }

    /** The clip the sheet works on, as it is now. */
    fun transformClip(): Clip? = transformClipId?.let(::locate)?.clip

    /** A live change to the sheet's own clip, kept as one undo step when the sheet is closed with ✓. */
    private fun editTransformClip(f: (Clip) -> Clip) {
        val id = transformClipId ?: return
        if (locate(id)?.trackId in lockedTracks) return
        val ts = withClip(id) { listOf(f(it)) }
        liveTracks(ts)
    }

    /**
     * Move from the Transform sheet: position, scale and rotation at the playhead, through the same [setTf]
     * the preview gesture uses, so a clip with keyframes gets its keyframe there set (or added).
     */
    fun editTransform(f: (Tf) -> Tf) {
        val c = transformClip() ?: return
        if (locate(c.id)?.trackId in lockedTracks) return
        if (playheadUs < c.startUs || playheadUs >= c.endUs) return
        canvasEditStart()
        setTf(c.id, f(shownTf(c)))
    }

    /**
     * Moves the clip's fixed pivot (0..1 across the whole picture). Position is compensated everywhere it
     * is stored — the fixed place and every keyframe, each by its own scale and rotation — so the picture
     * does not jump; only the point it scales and turns about changes.
     */
    fun setPivot(px: Float, py: Float) {
        val nx = px.coerceIn(0f, 1f)
        val ny = py.coerceIn(0f, 1f)
        editTransformClip { c ->
            val a = assetOf(c) ?: return@editTransformClip c
            val ca = meta.aspect.coerceAtLeast(0.1f)
            val base = CanvasGeoMath.base(ca, 1f, a.width.toFloat() / a.height.coerceAtLeast(1), !c.isAdjustment && meta.scaling == "Fill")
            val dx = (nx - c.tf.pivotX) * base.first
            val dy = (ny - c.tf.pivotY) * base.second
            val k = centreScaleOf(c)
            val mx = if (c.tf.flipH) -1f else 1f
            val my = if (c.tf.flipV) -1f else 1f
            fun shifted(x: Float, y: Float, scale: Float, rot: Float, skew: Float, skewAxis: Float): Pair<Float, Float> {
                val r = Math.toRadians(rot.toDouble())
                var sx = dx * k * scale * mx
                var sy = dy * k * scale * my
                // The pivot move is sheared like the picture, before it is turned.
                if (skew != 0f) {
                    val a = Math.toRadians(skewAxis.toDouble())
                    val u = sx * cos(a) + sy * sin(a)
                    val v = -sx * sin(a) + sy * cos(a)
                    val su = u + skewFactor(skew) * v
                    sx = (su * cos(a) - v * sin(a)).toFloat()
                    sy = (su * sin(a) + v * cos(a)).toFloat()
                }
                val vx = (sx * cos(r) - sy * sin(r)).toFloat()
                val vy = (sx * sin(r) + sy * cos(r)).toFloat()
                return (x + vx / ca) to (y + vy)
            }
            val (tx, ty) = shifted(c.tf.x, c.tf.y, c.tf.scale, c.tf.rot, c.tf.skew, c.tf.skewAxis)
            c.copy(
                tf = c.tf.copy(x = tx, y = ty, pivotX = nx, pivotY = ny),
                keys = c.keys.map { key ->
                    val (kx, ky) = shifted(key.x, key.y, key.scale, key.rot, key.skew, key.skewAxis)
                    key.copy(x = kx, y = ky)
                },
            )
        }
    }

    // ---- blend ----------------------------------------------------------------------------------------------------

    /** The clip whose Blend sheet is open; null when shut. */
    var blendClipId by mutableStateOf<Long?>(null)
        private set

    fun openBlend() {
        // A picture or an adjustment layer; text has no blend.
        val c = motionClip()?.takeIf { !it.isCaption } ?: return
        canvasEditEnd()
        pause()
        if (playheadUs < c.startUs || playheadUs >= c.endUs) seek(c.startUs + c.durationUs / 2)
        blendClipId = c.id
    }

    /** Shuts the sheet: [keep] makes the changes one undo step, else they are all taken back. */
    fun closeBlend(keep: Boolean) {
        if (keep) canvasEditEnd() else cancelVisit()
        blendClipId = null
    }

    /** The clip the sheet works on, as it is now. */
    fun blendClip(): Clip? = blendClipId?.let(::locate)?.clip

    /** Sets the mode, shown at once; kept (one undo step with the opacity) when the sheet is closed with ✓. */
    fun setBlend(mode: Int) {
        val id = blendClipId ?: return
        if (locate(id)?.trackId in lockedTracks) return
        val ts = withClip(id) { listOf(it.copy(blend = mode.coerceIn(0, Blend.COUNT - 1))) }
        liveTracks(ts)
    }

    /**
     * What is under the clip at the playhead: the picture on the nearest lane below that shows one there (null: only
     * the black canvas). The mode tiles mix the clip's frame with it.
     */
    fun blendBelow(): Clip? {
        val id = blendClipId ?: return null
        val l = locate(id) ?: return null
        val at = playheadUs.coerceIn(l.clip.startUs, l.clip.endUs - 1)
        val i = tracks.indexOfFirst { it.id == l.trackId }
        for (j in i - 1 downTo 0) {
            val t = tracks[j]
            if (!t.video || t.id in hiddenTracks) continue
            t.clipAt(at)?.takeIf { !it.isCaption && !it.isAdjustment }?.let { return it }
        }
        return null
    }

    /** The source time [c] shows at the playhead (its first frame if the playhead is outside it), for its tile picture. */
    fun srcShown(c: Clip): Long = c.srcAt((playheadUs - c.startUs).coerceIn(0L, (c.durationUs - 1).coerceAtLeast(0L)))

    fun shownOpacity(c: Clip): Float = if (c.keys.isEmpty()) c.opacity else c.opacityAt(playheadUs - c.startUs)


    fun canvasEditEnd() {
        val before = canvasBefore ?: return
        canvasBefore = null
        val steps = visitUndo.toList()
        visitUndo.clear(); visitRedo.clear()
        if (before != tracks) {
            // Each action of the visit is its own undo step, not the whole visit at once.
            if (steps.isEmpty()) pushUndo(before)
            else {
                redo.clear()
                for (step in steps) {
                    undo.addLast(step)
                    if (undo.size > 200) undo.removeFirst()
                }
                saveHistorySoon()
            }
            apply(tracks)
        }
    }

    /**
     * Sizes the selected picture, as cropped and turned, to the canvas and centres it: [cover] fills the
     * canvas (cutting off what overhangs), otherwise the whole picture fits inside it, with bars where the
     * shapes differ. Crop, quarter turns and mirroring are kept.
     */
    private fun placeToCanvas(cover: Boolean) {
        val l = canvasClip() ?: return
        val a = assets[l.clip.assetId] ?: return
        val t = l.clip.tf
        val ca = meta.aspect
        // Work in canvas units: width ca, height 1.
        val base = CanvasGeoMath.base(ca, 1f, a.width.toFloat() / a.height.coerceAtLeast(1), meta.scaling == "Fill")
        var cw = base.first * (1f - t.cropL - t.cropR)
        var chh = base.second * (1f - t.cropT - t.cropB)
        val quarter = ((t.rot / 90f).roundToInt() % 4 + 4) % 4
        val rot = quarter * 90f
        if (quarter % 2 == 1) cw = chh.also { chh = cw }
        val k = centreScaleOf(l.clip)
        val s = (if (cover) maxOf(ca / cw, 1f / chh) else minOf(ca / cw, 1f / chh)) / k
        // The middle of the kept part, from the pivot, then mirrored, turned and scaled as shown.
        val dx = ((t.cropL - t.cropR) / 2f - (t.pivotX - 0.5f)) * base.first
        val dy = ((t.cropT - t.cropB) / 2f - (t.pivotY - 0.5f)) * base.second
        val r = Math.toRadians(rot.toDouble())
        val ss = s * k
        val mx = if (t.flipH) -1f else 1f
        val my = if (t.flipV) -1f else 1f
        val ox = ((dx * mx * cos(r) - dy * my * sin(r)) * ss).toFloat()
        val oy = ((dx * mx * sin(r) + dy * my * cos(r)) * ss).toFloat()
        canvasEditStart()
        setTf(l.clip.id, t.copy(scale = s, rot = rot, x = -ox / ca, y = -oy))
        canvasEditEnd()
    }

    fun fitCanvas() = placeToCanvas(cover = false)

    fun fillCanvas() = placeToCanvas(cover = true)

    // ---- colour ----------------------------------------------------------------------

    /** The Color page is open. The editor's tools and timeline give way to scopes, wheels and a scrub-only timeline. */
    var colorOpen by mutableStateOf(false)
        private set
    /** Shows every picture ungraded, to compare. */
    var colorBypass by mutableStateOf(false)
    var scopeSettings by mutableStateOf(ScopeSettings())
        private set
    /** The latest scope picture, and how the scope area should be laid out. */
    var scopeImage by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
        private set
    @Volatile private var scopesWanted = false
    var scopeOptionsOpen by mutableStateOf(false)
    /** The scope drawn tall, at the cost of room for the controls. */
    var scopeBig by mutableStateOf(false)
    private val scopes = ScopeEngine { bmp -> if (colorOpen) scopeImage = bmp.asImageBitmap() }
    private var gradeBefore: List<Track>? = null

    /** Light levels of the picture the scopes see (for the HDR scope). */
    var scopeStats by mutableStateOf<ScopeEngine.Stats?>(null)
        private set

    init {
        GradeGl.scopeSink = { buf, w, h -> if (scopesWanted) scopes.submit(buf, w, h) }
        scopes.onStats = { scopeStats = it }
    }

    fun setScopes(s: ScopeSettings) {
        scopeSettings = s
        syncScopes()
    }

    /** The scope engine is told what the read-back signal is (HDR PQ or SDR) and the peaks to mark. */
    private fun syncScopes() {
        val s = scopeSettings.copy(hdr = hdrPreview, peakNits = meta.masterNits, screenNits = GradeGl.displayPeak.toInt())
        if (s != scopes.settings) scopes.settings = s
    }

    /**
     * The clip being graded: the selected picture if the playhead is on it (so a lower layer can be graded too),
     * otherwise the picture on top at the playhead, as in Resolve.
     */
    val gradeTarget: Located? by androidx.compose.runtime.derivedStateOf {
        // Derived: while the playhead runs through one clip nothing that shows its grade is built again, frame after frame.
        val sel = selectedClipId?.let(::locate)
        if (sel != null && tracks.firstOrNull { it.id == sel.trackId }?.pictures == true &&
            playheadUs >= sel.clip.startUs && playheadUs < sel.clip.endUs
        ) sel
        else topVideoAt(playheadUs)
    }

    /** The picture on top at the playhead (the one the still and scrub frames stand in for). */
    val topClip: Clip? get() = topVideoAt(playheadUs)?.clip

    /** The top picture the preview holds: as [topClip], and at the very end of a clip still that clip, not none. */
    val shownTopClip: Clip?
        get() = topClip ?: tracks.asReversed().firstOrNull { it.pictures && it.id !in hiddenTracks && it.shownAt(playheadUs) != null }?.shownAt(playheadUs)

    /** The grade a lane's picture is shown with right now (null: as it is), for the preview. */
    fun gradeFor(c: Clip?): Grade? = if (colorBypass || c == null) null else c.grade

    /** Which preview picture feeds the scopes: the one showing the clip being graded. */
    fun scopeKey(): String? {
        if (!colorOpen) return null
        val t = gradeTarget ?: return null
        val top = topVideoAt(playheadUs)
        if (top?.clip?.id == t.clip.id) {
            if (showProxy) return "scrub"
            if (stillVisible) return "still"
        }
        return "L${t.trackId}-${layerActive[t.trackId] ?: 0}"
    }

    fun openColor() {
        if (colorOpen) return
        val t = gradeTarget
        if (t != null) selectedClipId = t.clip.id
        colorOpen = true
        scopesWanted = true
        scopes.redraw()
    }

    fun closeColor() {
        gradeEnd()
        gradeGroup = emptySet()
        colorOpen = false
        scopesWanted = false
        colorBypass = false
        GradeGl.scopeTag = null
    }

    /** Starts one change to the grade (a drag, a reset…); [gradeEnd] makes it one undo step. */
    fun gradeStart() {
        if (gradeBefore == null) gradeBefore = tracks
    }

    /** Live: the preview redraws straight away, nothing is reloaded or saved until the change ends. */
    fun setGrade(update: (Grade) -> Grade) {
        val l = gradeTarget ?: return
        if (l.trackId in lockedTracks) return
        val g = update(l.clip.grade)
        if (g == l.clip.grade) return
        var ts = withClip(l.clip.id) { listOf(it.copy(grade = g)) }
        // Every other clip in the group gets the same change, applied to its own grade.
        for (id in gradeGroup) {
            if (id == l.clip.id) continue
            val other = locate(id) ?: continue
            if (other.trackId in lockedTracks) continue
            tracks = ts
            ts = withClip(id) { listOf(it.copy(grade = update(it.grade))) }
        }
        tracks = ts
    }

    /** Clips graded together with the one under the playhead (long-press clips on the Color page's timeline). */
    var gradeGroup by mutableStateOf<Set<Long>>(emptySet())
        private set

    /** Adds [clipId] to the group, or takes it out; the clip being graded joins it first. */
    fun toggleGradeGroup(clipId: Long) {
        val base = if (gradeGroup.isEmpty()) setOfNotNull(gradeTarget?.clip?.id) else gradeGroup
        gradeGroup = if (clipId in base) base - clipId else base + clipId
        if (gradeGroup.size <= 1) gradeGroup = emptySet()
    }

    fun clearGradeGroup() {
        gradeGroup = emptySet()
    }

    fun gradeEnd() {
        val before = gradeBefore ?: return
        gradeBefore = null
        if (before == tracks) return
        pushUndo(before)
        canUndo = true
        canRedo = false
        saveSoon()
    }

    /** One step, for taps: a reset or a preset. */
    fun gradeOnce(update: (Grade) -> Grade) {
        gradeStart()
        setGrade(update)
        gradeEnd()
    }

    // ---- copying grades, presets ---------------------------------------------------------

    private val gradePrefs get() = getApplication<Application>().getSharedPreferences("grades", 0)

    /** The grade copied last (kept across projects and restarts); null: none. */
    var copiedGrade by mutableStateOf(runCatching { gradePrefs.getString("copied", null)?.let { Grade.fromJson(org.json.JSONObject(it)) } }.getOrNull())
        private set

    /** Saved grade presets, by name, newest first. */
    var gradePresets by mutableStateOf(loadPresets())
        private set

    private fun loadPresets(): List<Pair<String, Grade>> = runCatching {
        val a = org.json.JSONArray(getApplication<Application>().getSharedPreferences("grades", 0).getString("presets", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("n") to Grade.fromJson(o.getJSONObject("g")) } }
    }.getOrDefault(emptyList())

    private fun gradeSource(): Clip? = gradeTarget?.clip ?: selectedClipId?.let(::locate)?.clip

    /** Which parts of [copiedGrade] were copied (see [GradeParts]); null: all of it. */
    var copiedParts by mutableStateOf(gradePrefs.getString("copiedParts", null)?.split(',')?.toSet())
        private set

    /** The grade the part picker is choosing from; null: it is shut. */
    var partsFrom by mutableStateOf<Grade?>(null)
        private set
    var partsRaw = false
        private set

    /** Opens the part picker on the clip being graded, or the selected one. */
    fun openCopyParts() {
        val c = gradeSource() ?: return
        if (isPlaying) pause()
        partsRaw = assets[c.assetId]?.isRaw == true
        partsFrom = c.grade
    }

    fun closeCopyParts() { partsFrom = null }

    /** Copies the grade: all of it, or only [parts]. */
    fun copyGrade(parts: Set<String>? = null) {
        val g = partsFrom?.takeIf { parts != null } ?: gradeSource()?.grade ?: return
        copiedGrade = g
        copiedParts = parts
        gradePrefs.edit().putString("copied", g.toJson().toString()).apply { if (parts == null) remove("copiedParts") else putString("copiedParts", parts.joinToString(",")) }.apply()
        tell(if (parts == null) "Grade copied" else "${parts.size} part${if (parts.size == 1) "" else "s"} copied")
    }

    /** Pastes the copied grade, or the copied parts of it, onto the clip being graded (and its group), or the selected clip. */
    fun pasteGrade() {
        val g = copiedGrade ?: return
        val parts = copiedParts
        if (gradeTarget != null) gradeOnce { GradeParts.apply(g, it, parts) }
        else {
            val c = selectedClipId?.let(::locate) ?: return
            if (c.trackId in lockedTracks) return
            commit(withClip(c.clip.id) { listOf(it.copy(grade = GradeParts.apply(g, it.grade, parts))) })
        }
        tell(if (parts == null) "Grade pasted" else "${parts.size} part${if (parts.size == 1) "" else "s"} pasted")
    }

    /** Every picture clip gets this clip's grade. */
    fun gradeToAll() {
        val g = gradeSource()?.grade ?: return
        commit(tracks.map { t -> if (!t.pictures || t.id in lockedTracks) t else t.copy(clips = t.clips.map { it.copy(grade = g) }) })
        tell("Grade applied to every clip")
    }

    fun saveGradePreset(name: String) {
        val g = gradeSource()?.grade ?: return
        gradePresets = (listOf(name.ifBlank { "Look ${gradePresets.size + 1}" } to g) + gradePresets.filter { it.first != name }).take(40)
        gradePrefs.edit().putString("presets", org.json.JSONArray().apply { gradePresets.forEach { (n, gr) -> put(org.json.JSONObject().put("n", n).put("g", gr.toJson())) } }.toString()).apply()
    }

    fun deleteGradePreset(name: String) {
        gradePresets = gradePresets.filter { it.first != name }
        gradePrefs.edit().putString("presets", org.json.JSONArray().apply { gradePresets.forEach { (n, gr) -> put(org.json.JSONObject().put("n", n).put("g", gr.toJson())) } }.toString()).apply()
    }

    /** Moves the playhead into [clipId] (from the Color page's timeline), so it becomes the clip being graded. */
    fun gradeClip(clipId: Long) {
        val l = locate(clipId) ?: return
        selectedClipId = clipId
        if (playheadUs < l.clip.startUs || playheadUs >= l.clip.endUs) seek(l.clip.startUs + l.clip.durationUs / 2)
    }

    // ---- reverse ---------------------------------------------------------------------

    /** Reversals being made, as clip id → progress 0..1, for the timeline to show on the clip. */
    var reversing by mutableStateOf<Map<Long, Float>>(emptyMap())
        private set
    private val reverseJobs = HashMap<Long, kotlinx.coroutines.Job>()

    /** A short message for the screen to show once, with a counter so the same text can show again. */
    var notice by mutableStateOf<Pair<Int, String>?>(null)
        private set
    /** A short note to the user. */
    fun say(text: String) = tell(text)

    private fun tell(text: String) {
        notice = (notice?.first ?: 0) + 1 to text
    }

    /** True when the selected clip plays backwards. */
    val selectedReversed: Boolean get() = selectedClipId?.let(::locate)?.let { assets[it.clip.assetId]?.isReversed } == true

    /**
     * The Reverse tool. A forwards clip is switched to a reversed copy of the part it uses, made in the background
     * the first time (the clip shows the progress, and can be edited meanwhile); a reversed clip goes back to its
     * original. Either way it is one undo step, and placement, sound settings and speed stay as they were. Tapping
     * again while a copy is being made stops it.
     */
    fun reverseSelected() {
        val l = selectedClipId?.let(::locate) ?: return
        if (l.trackId in lockedTracks) return
        val c = l.clip
        val a = assets[c.assetId] ?: return
        if (a.isImage) return
        reverseJobs[c.id]?.let { job ->
            job.cancel()
            reverseJobs.remove(c.id)
            reversing = reversing - c.id
            tell("Reverse stopped")
            return
        }
        if (a.isReversed) {
            val orig = assets[a.reverseOf] ?: return
            commit(withClip(c.id) { listOf(flipped(it, a, orig)) })
            tell("Playing forwards")
            return
        }
        // A reversed copy that already covers this range is reused.
        assets.values.firstOrNull { it.reverseOf == a.id && it.revInUs <= c.inUs && it.revOutUs >= c.outUs }?.let { r ->
            commit(withClip(c.id) { listOf(flipped(it, a, r)) })
            tell("Reversed")
            return
        }
        val app = getApplication<Application>()
        val from = c.inUs
        val to = c.outUs
        val dir = File(app.filesDir, "reversed").apply { mkdirs() }
        val out = File(dir, "${a.uri.hashCode().toUInt()}_${from}_$to.${if (a.isAudio) "m4a" else "mp4"}")
        val src = Uri.parse(originalOf(a))
        val project = projectId
        reversing = reversing + (c.id to 0f)
        // Started only once it is on record, so the finally block below can tell it is the current job.
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                if (!out.exists()) Reverser.reverse(app, src, a, from, to, out) { p ->
                    main.post { if (c.id in reversing) reversing = reversing + (c.id to p) }
                }
                val uri = Uri.fromFile(out)
                val probed = withContext(Dispatchers.IO) {
                    MediaProbe.probe(app, uri)?.let { if (it.isAudio) it else it.copy(tier = DeviceProfiler.profile(app, uri, it).tier) }
                } ?: throw Reverser.Failed("The reversed copy could not be read")
                if (projectId != project) return@launch
                val r = probed.copy(
                    id = (assets.keys.maxOrNull() ?: 0) + 1, name = a.name, reverseOf = a.id, revInUs = from, revOutUs = to,
                    durationUs = minOf(probed.durationUs.takeIf { it > 0 } ?: (to - from), to - from),
                )
                assets = assets + (r.id to r)
                proxyBuilder.enqueue(r)
                waves.request(r)
                // The clip may have been trimmed or moved meanwhile; whatever it is now is what gets reversed.
                val now = locate(c.id)
                if (now != null && now.clip.assetId == a.id) {
                    commit(withClip(c.id) { listOf(flipped(it, a, r)) })
                    tell("Reversed")
                } else save()
            } catch (e: kotlinx.coroutines.CancellationException) {
                out.delete()
                throw e
            } catch (e: Exception) {
                out.delete()
                tell((e as? Reverser.Failed)?.message ?: "Couldn't reverse this clip")
            } finally {
                if (reverseJobs[c.id] === coroutineContext[kotlinx.coroutines.Job]) {
                    reverseJobs.remove(c.id)
                    reversing = reversing - c.id
                }
            }
        }
        reverseJobs[c.id] = job
        job.start()
    }

    /**
     * [c] moved from [from] onto [to], where one of the two is the reversed copy of the other: the same stretch of
     * picture, counted from the other end. Time t in the copy is revOut - t in the original.
     */
    private fun flipped(c: Clip, from: MediaAsset, to: MediaAsset): Clip {
        val rev = if (to.isReversed) to else from
        val len = rev.durationUs
        val (lo, hi) = if (to.isReversed) 0L to len else rev.revInUs to rev.revOutUs
        // The same formula works both ways round.
        val ni = (rev.revOutUs - c.outUs).coerceIn(lo, hi)
        val no = (rev.revOutUs - c.inUs).coerceIn(lo, hi).coerceAtLeast(ni + MIN_CLIP_US)
        return c.copy(assetId = to.id, inUs = ni, outUs = no, beats = c.beats.map { rev.revOutUs - it }.filter { it >= 0L }.sorted())
    }

    // ---- sound -----------------------------------------------------------------------

    /** The clip whose Sound page is open, and the project as it was when it opened (for cancel and undo). */
    var soundClipId by mutableStateOf<Long?>(null)
        private set

    /** The Sound page plays every sound (true) or only the clip being worked on (false, the default). */
    var soundHearAll by mutableStateOf(false)
        private set
    fun chooseSoundHearAll(all: Boolean) {
        if (all == soundHearAll) return
        soundHearAll = all
        syncLayers(false) // the gains change at once, playing or not
    }
    /** "Hear clip" is playing: the clip alone, until playback stops. */
    var hearingClip = false
        private set
    /** The clip the Sound page is on, for hearing it alone. */
    private val soundSolo: Clip? get() = soundClipId?.let(::locate)?.clip

    /**
     * Where the Sound page is: its tab, the effect open in the Effects tab, and Remove silence's settings. Kept here,
     * not in the page, so turning the phone or resizing the window (which builds the page again in another layout)
     * never loses them.
     */
    var soundTab by mutableStateOf("MIX")
    var soundFxOpen by mutableStateOf<String?>(null)
    var silenceDb by mutableFloatStateOf(-40f)
    var silenceMinMs by mutableFloatStateOf(500f)
    var silencePadMs by mutableFloatStateOf(120f)

    /** The upright Sound page: the share of its height the controls take (the timeline gets the rest). */
    var soundControlsFraction by mutableFloatStateOf(0.62f)

    /** In the Sound page, the picture area shows the clip's waveform (true) instead of the picture. */
    var soundWaveInPicture by mutableStateOf(false)
    private var soundBefore: List<Track>? = null

    fun openSound(): Boolean {
        val l = selectedClipId?.let(::locate) ?: return false
        if (l.trackId in lockedTracks) return false
        pause()
        soundBefore = tracks
        soundClipId = l.clip.id
        return true
    }

    /**
     * Other clips playing this clip's sound at the same moment: the extracted copy of a video's sound, or the
     * video an extracted copy came from. With both sounding, a change to one is drowned out by the other.
     */
    fun sameSoundElsewhere(clipId: Long): List<Located> {
        val l = locate(clipId) ?: return emptyList()
        val c = l.clip
        return tracks.flatMap { t -> t.clips.map { Located(t.id, it, it.startUs) } }.filter { o ->
            o.clip.id != c.id && o.clip.assetId == c.assetId && !o.clip.snd.muted && o.trackId !in mutedTracks &&
                o.clip.speed == c.speed && abs((o.clip.startUs - o.clip.inUs / o.clip.speed) - (c.startUs - c.inUs / c.speed)) < 1000f &&
                o.clip.startUs < c.endUs && o.clip.endUs > c.startUs
        }
    }

    /** Mutes the other copies of the open clip's sound (from the Sound page), in the same undo step. */
    fun muteSameSoundElsewhere() {
        val id = soundClipId ?: return
        val others = sameSoundElsewhere(id).map { it.clip.id }.toSet()
        tracks = tracks.map { t -> t.copy(clips = t.clips.map { if (it.id in others) it.copy(snd = it.snd.copy(muted = true)) else it }) }
        syncLayers(false)
    }

    /** A live change from the Sound page; heard straight away, one undo step when the page is closed. */
    fun setSnd(update: (Snd) -> Snd) {
        val id = soundClipId ?: return
        tracks = withClip(id) { listOf(it.copy(snd = update(it.snd))) }
        syncLayers(false)
    }

    /**
     * The Sound page moves on to another clip's sound (picked on its own timeline). Everything changed on the page,
     * across every clip, stays one undo step, and the cross still puts all of it back.
     */
    fun switchSound(id: Long) {
        val l = locate(id) ?: return
        if (l.trackId in lockedTracks || soundClipId == id) return
        pause()
        soundClipId = id
        selectedClipId = id
    }

    /** The clips whose sound can be edited, lane by lane (top lane first): video with sound, and sound clips. */
    val soundLanes: List<Pair<Track, List<Clip>>>
        get() = tracks.asReversed().filter { !it.captions }.mapNotNull { t ->
            val cs = t.clips.filter { c -> assets[c.assetId]?.let { it.hasAudio || it.isAudio } == true }
            if (cs.isEmpty()) null else t to cs
        }

    /** Plays the clip once, from its start, so the sound settings can be heard in place. */
    fun previewSound() {
        val c = soundClipId?.let(::locate)?.clip ?: return
        // "Hear clip" is always the clip alone, whatever the switch says; the transport plays as the switch says.
        hearingClip = true
        seek(c.startUs)
        togglePlay()
        stopAtUs = c.endUs
    }

    fun closeSound(keep: Boolean) {
        val before = soundBefore
        pause()
        soundClipId = null
        soundBefore = null
        if (before == null) return
        if (!keep) apply(before, save = true)
        else if (before != tracks) {
            pushUndo(before)
            apply(tracks)
        }
    }

    /**
     * Extract sound: the clip's sound gets a copy of its own, a clip of the same file on a new audio lane at the
     * same time. The video keeps its sound; mute it on its Sound page if only the extracted copy should be heard.
     */
    fun extractSound() {
        val l = selectedClipId?.let(::locate) ?: return
        val a = assets[l.clip.assetId] ?: return
        if (!a.hasAudio || a.isAudio || l.trackId in lockedTracks) return
        // O som extraído nasce ligado ao vídeo (mover um leva o outro); se o vídeo já está num grupo, o som entra nele.
        val group = if (l.clip.link != 0L) l.clip.link else nextClipId++
        val copy = l.clip.copy(id = nextClipId++, transition = null, animIn = null, animOut = null, tf = Tf(), link = group)
        val list = tracks.map { t ->
            if (t.id != l.trackId) t else t.copy(clips = t.clips.map { c -> if (c.id == l.clip.id) c.copy(link = group) else c })
        }.toMutableList()
        list.add(0, Track(nextTrackId++, false, listOf(copy), nextName(false)))
        commit(list)
        selectedClipId = copy.id
        confirmTick++
    }

    // ---- the crop page -----------------------------------------------------------------

    class CropSession(val clipId: Long, val asset: MediaAsset, val before: Tf)

    var cropSession by mutableStateOf<CropSession?>(null)
        private set
    /** The placement being edited on the crop page (crop, quarter turns, mirroring). */
    var cropTf by mutableStateOf(Tf())
    /** A still of the clip at the playhead, large enough to crop against. */
    var cropFrame by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
        private set

    /** The Crop tool: opens the crop page for the selected picture, or the one on top at the playhead. */
    fun openCrop(): Boolean {
        val l = (canvasClip() ?: topVideoAt(playheadUs))?.takeIf { it.trackId !in lockedTracks } ?: return false
        val a = assets[l.clip.assetId] ?: return false
        pause()
        selectedClipId = l.clip.id
        cropSession = CropSession(l.clip.id, a, l.clip.tf)
        cropTf = l.clip.tf
        cropFrame = null
        val atUs = l.clip.srcAt((playheadUs - l.clip.startUs).coerceIn(0L, l.clip.durationUs - 1))
        viewModelScope.launch {
            cropFrame = withContext(Dispatchers.IO) { runCatching { stillOf(a, atUs) }.getOrNull() }
        }
        return true
    }

    private fun stillOf(a: MediaAsset, atUs: Long): androidx.compose.ui.graphics.ImageBitmap? {
        val app = getApplication<Application>()
        val uri = Uri.parse(originalOf(a))
        val bmp = if (a.isImage) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            app.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 1600) sample *= 2
            app.contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } else {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(app, uri)
                val long = maxOf(a.width, a.height).toFloat()
                val k = minOf(1f, 1600f / long)
                r.getScaledFrameAtTime(atUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST, (a.width * k).toInt(), (a.height * k).toInt())
                    ?: r.getFrameAtTime(atUs)
            } finally {
                r.release()
            }
        }
        return bmp?.asImageBitmap()
    }

    fun applyCrop() {
        val c = cropSession ?: return
        if (cropTf != c.before) commit(withClip(c.clipId) { listOf(it.copy(tf = cropTf)) })
        closeCrop()
    }

    fun closeCrop() {
        cropSession = null
        cropFrame = null
    }

    // ---- stabilisation ---------------------------------------------------------------

    /** The clip open on the Stabilize page (null: closed). */
    var stabClipId by mutableStateOf<Long?>(null)
        private set
    val stabOpen: Boolean get() = stabClipId != null
    /** Shows the clip as shot, to compare. */
    var stabCompare by mutableStateOf(false)
    /** Per clip being measured: how far along, 0..1. */
    var stabProgress by mutableStateOf<Map<Long, Float>>(emptyMap())
        private set
    private val stabJobs = HashMap<Long, java.util.concurrent.atomic.AtomicBoolean>()

    /** A clip's stabilisation ready to draw, and what it was made from (so a change makes it again). */
    class StabEntry(val sig: List<Any?>, val track: StabTrack?, val analysed: Boolean)
    var stabTracks by mutableStateOf<Map<Long, StabEntry>>(emptyMap())
        private set
    private val stabBusy = HashSet<Long>()
    private val stabAgain = HashSet<Long>()
    private val stabExec = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    private fun stabSig(c: Clip) = listOf(c.assetId, c.inUs, c.outUs, c.stab, stabProgress.containsKey(c.id))

    /** The stabilisation [c] is drawn with in the preview right now, if any. Asks for it to be made when it is out of date. */
    fun stabFor(c: Clip?): StabTrack? {
        val s = c?.stab ?: return null
        if (!s.on || (stabCompare && c.id == stabClipId)) return null
        return stabTrackOf(c)
    }

    /** [c]'s stabilisation track whether it is shown or not (for the page's graph); made when out of date. */
    fun stabTrackOf(c: Clip): StabTrack? {
        if (c.stab == null) return null
        val e = stabTracks[c.id]
        if (e == null || e.sig != stabSig(c)) makeStab(c)
        // While it is made again, the last one is kept, so a slider drag never flickers.
        return e?.track
    }

    /** Whether [c] has been measured (its motion is known), from the last time its stabilisation was made. */
    fun stabAnalysed(c: Clip): Boolean? = stabTracks[c.id]?.analysed

    private fun makeStab(c: Clip) {
        if (c.id in stabBusy) { stabAgain += c.id; return }
        val a = assets[c.assetId] ?: return
        val app = getApplication<Application>()
        stabBusy += c.id
        val sig = stabSig(c)
        viewModelScope.launch {
            val e = withContext(stabExec) {
                val t = Stabilizer.track(app, a, c.inUs, c.outUs, c.stab ?: Stab())
                StabEntry(sig, t, t != null)
            }
            stabBusy -= c.id
            stabTracks = stabTracks + (c.id to e)
            // A measurement that is not there yet is not started on its own: the page asks for Analyse.
            if (stabAgain.remove(c.id)) locate(c.id)?.clip?.let { makeStab(it) }
        }
    }

    /** The file time of [c]'s frame at the playhead (for pictures that are not playing). */
    fun stabStillUs(c: Clip?): Long? = c?.srcAt((playheadUs - c.startUs).coerceIn(0L, (c.durationUs - 1).coerceAtLeast(0L)))

    /** The clip on the Stabilize page. */
    val stabTarget: Located? get() = stabClipId?.let(::locate)

    // ---- cinema ----------------------------------------------------------------------

    var cinemaClipId by mutableStateOf<Long?>(null)
        private set
    val cinemaOpen: Boolean get() = cinemaClipId != null
    val cinemaTarget: Located? get() = cinemaClipId?.let(::locate)
    /** Setup or analysis running: 0..1 (null: idle), what it is, and what went wrong last. */
    var cinemaProgress by mutableStateOf<Float?>(null)
        private set
    var cinemaBusy by mutableStateOf("")
        private set
    var cinemaError by mutableStateOf<String?>(null)
    var cinemaInstalled by mutableStateOf(false)
        private set
    /** The analysis size: the long edge the picture is measured at. Bigger is finer and slower. */
    var cinemaEdge by mutableStateOf(1280)
    var cinemaView by mutableStateOf(0)
    /** What the AI runs on here: the NPU when this phone supports it, else the CPU; corrected by what really ran. */
    var cinemaEngine by mutableStateOf(if (CinemaModels.hexagon != null) "NPU" else "CPU")
        private set
    /** A foldable's fold, as Android reports it (null on other phones): for the tabletop layout. */
    var fold by mutableStateOf<Fold?>(null)
    /** Where a tap landed, until focus has been worked out for it. */
    var cinemaPending by mutableStateOf<androidx.compose.ui.geometry.Offset?>(null)
        private set
    private val cinemaRuns = mutableStateMapOf<Long, CinemaRun>()
    private var cinemaStop: java.util.concurrent.atomic.AtomicBoolean? = null
    private var cinemaResolve: kotlinx.coroutines.Job? = null

    fun openCinema(): Boolean {
        val l = (selectedClipId?.let(::locate)?.takeIf { tracks.firstOrNull { t -> t.id == it.trackId }?.pictures == true } ?: topVideoAt(playheadUs))
            ?.takeIf { it.trackId !in lockedTracks } ?: return false
        val a = assets[l.clip.assetId] ?: return false
        if (a.isImage) { tell("Cinema works on video clips"); return false }
        pause()
        selectedClipId = l.clip.id
        cinemaClipId = l.clip.id
        cinemaError = null
        cinemaInstalled = CinemaModels.installed(getApplication())
        if (playheadUs < l.clip.startUs || playheadUs >= l.clip.endUs) seek(l.clip.startUs)
        if (cinemaFor(l.clip) == null) resolveCinema(l.clip)
        return true
    }

    /** The page works on the clip under the playhead, as Color does. */
    fun cinemaFollow() {
        val l = gradeTarget ?: return
        if (l.clip.id == cinemaClipId) return
        val a = assets[l.clip.assetId] ?: return
        if (a.isImage) return
        cinemaClipId = l.clip.id
        selectedClipId = l.clip.id
        if (cinemaRuns[l.clip.id] == null) resolveCinema(l.clip)
    }

    fun closeCinema() {
        gradeEnd()
        cinemaClipId = null
        showCinemaView(0)
    }

    fun showCinemaView(v: Int) { cinemaView = v; CinemaGl.view = v; CinemaGl.redraw?.invoke() }

    /** What the preview and overlay draw from for [c]: null when Cinema is off or the file isn't measured. */
    fun cinemaFor(c: Clip?): CinemaRun? = if (c?.cinema?.on == true) cinemaRuns[c.id] else null

    /** The run of the clip open on the page, on or not. */
    val cinemaRun: CinemaRun? get() = cinemaClipId?.let { cinemaRuns[it] }

    fun cinemaUs(c: Clip): Long = stabStillUs(c) ?: c.inUs

    fun setCinema(update: (Cinema) -> Cinema) {
        val l = cinemaTarget ?: run { cinemaPending = null; return }
        if (l.trackId in lockedTracks) { cinemaPending = null; return }
        val n = update(l.clip.cinema ?: Cinema())
        if (n == l.clip.cinema) { cinemaPending = null; return }
        tracks = withClip(l.clip.id) { listOf(it.copy(cinema = n)) }
        resolveCinema(locate(l.clip.id)?.clip ?: return)
    }

    fun setCinemaOnce(update: (Cinema) -> Cinema) {
        gradeStart()
        setCinema(update)
        gradeEnd()
    }

    /** Applies the clip's lens and focus to its analysis. Cheap: nothing is measured again. */
    private fun resolveCinema(c: Clip) {
        val a = assets[c.assetId] ?: return
        val ci = c.cinema ?: Cinema()
        cinemaResolve?.cancel()
        cinemaResolve = viewModelScope.launch {
            kotlinx.coroutines.delay(60)
            val run = withContext(Dispatchers.Default) { runCatching { CinemaRun.build(getApplication(), a.uri, ci) }.getOrNull() }
            // Whatever came of it, the "Focusing" tag goes: it stayed up for good when a rebuild failed.
            cinemaPending = null
            if (run != null) {
                cinemaRuns[c.id] = run
                // A measured file: the lens is ready to use on this clip.
                if (locate(c.id)?.clip?.cinema == null) tracks = withClip(c.id) { listOf(it.copy(cinema = Cinema())) }
            }
        }
    }

    /** Sets up the engine if needed, then measures the open clip's file, once. */
    fun analyseCinema() {
        val l = cinemaTarget ?: return
        val a = assets[l.clip.assetId] ?: return
        if (cinemaProgress != null) return
        val stop = java.util.concurrent.atomic.AtomicBoolean(false); cinemaStop = stop
        cinemaError = null; cinemaProgress = 0f
        val app = getApplication<Application>()
        val edge = cinemaEdge
        viewModelScope.launch(Dispatchers.Default) {
            val failure = runCatching {
                if (!CinemaModels.installed(app)) {
                    cinemaUi { cinemaBusy = "Setting up Cinema (${CinemaModels.downloadMb} MB, once)" }
                    CinemaModels.install(app, { p -> cinemaUi { cinemaProgress = p } }, { stop.get() }).getOrThrow()
                }
                cinemaUi { cinemaInstalled = true; cinemaBusy = "Analysing"; cinemaProgress = 0f }
                val s = com.graden.editor.cinema.Settings().also { it.analysisEdge = edge }
                com.graden.editor.cinema.AiEngine.onNpu = false
                com.graden.editor.cinema.ClipAnalyzer.run(app, android.net.Uri.parse(a.uri), s, stop) { p, m ->
                    cinemaUi { cinemaProgress = p / 100f; cinemaBusy = m; cinemaEngine = if (com.graden.editor.cinema.AiEngine.onNpu) "NPU" else "CPU" }
                }
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                cinemaProgress = null
                if (failure != null) { if (!stop.get()) cinemaError = failure.message ?: "Couldn't analyse this clip"; android.util.Log.w("Cinema", "analysis", failure) }
                else locate(l.clip.id)?.clip?.let { c ->
                    if (c.cinema == null) tracks = withClip(c.id) { listOf(it.copy(cinema = Cinema())) }
                    resolveCinema(locate(c.id)?.clip ?: c)
                    saveSoon()
                }
            }
        }
    }
    private fun cinemaUi(f: () -> Unit) { main.post(f) }

    fun cancelCinema() { cinemaStop?.set(true) }

    /**
     * Tap on subject or place: single follows it and may let go, double holds on to it. Focus arrives at the frame tapped,
     * so the pull starts earlier by its length ([seconds], else the clip's speed); across a cut, or at the start of the clip,
     * it is instant.
     */
    fun cinemaTap(x: Float, y: Float, strong: Boolean, seconds: Float? = null, subjectId: Int? = null) {
        val c = cinemaTarget?.clip ?: return
        val run = cinemaRun ?: return
        cinemaPending = androidx.compose.ui.geometry.Offset(x, y)
        val i = run.index(cinemaUs(c))
        var hit: com.graden.editor.cinema.FocusTrack.Subject? = null
        // A drag ends on the subject whose mark it was let go on, or on the depth right under the finger: it no longer
        // snaps to any box the finger happens to be inside.
        if (seconds != null) hit = subjectId?.let { id -> run.track.candidates[i].firstOrNull { it.id == id } }
        else for (v in run.track.candidates[i]) {
            if (v.score > 1 && x >= v.left && x <= v.right && y >= v.top && y <= v.bottom && (hit == null || (v.right - v.left) * (v.bottom - v.top) < (hit.right - hit.left) * (hit.bottom - hit.top))) hit = v
        }
        viewModelScope.launch(Dispatchers.Default) {
            val d = hit?.d ?: runCatching { run.maps(i).at(x, y) }.getOrDefault(.5f)
            withContext(Dispatchers.Main) {
                setCinemaOnce { ci ->
                    val at = run.cache.times[i]
                    val j = run.index((at - ((seconds ?: ci.pull) * 1e6f).toLong()).coerceAtLeast(c.inUs))
                    val calm = j < i && run.cache.scenes[j] == run.cache.scenes[i]
                    val from = if (calm) run.cache.times[j] else at
                    val length = (at - from) / 1e6f
                    val then = if (calm) hit?.let { h -> run.track.candidates[j].firstOrNull { it.id == h.id } } else hit
                    val k = when {
                        // The subject as it was when the pull begins, so tracking takes hold of the right one.
                        then != null -> CinemaKey(from, FocusEdits.TRACK, then.x, then.y, then.d, length, strong)
                        hit != null -> CinemaKey(at, FocusEdits.TRACK, hit.x, hit.y, hit.d, 0f, strong)
                        else -> CinemaKey(from, FocusEdits.FIXED, x, y, d, length, true)
                    }
                    ci.copy(keys = (ci.keys.filter { it.us < from - 1000 || it.us > at + 1000 } + k).sortedBy { it.us })
                }
            }
        }
    }

    /** Moves the playhead to file time [us] of the open clip. */
    fun cinemaSeek(us: Long) {
        val l = cinemaTarget ?: return
        seek(l.clip.startUs + ((us - l.clip.inUs) / l.clip.speed).toLong())
    }

    /** Changes one focus point. */
    fun cinemaKey(us: Long, update: (CinemaKey) -> CinemaKey) = setCinema { c -> c.copy(keys = c.keys.map { if (it.us == us) update(it) else it }) }

    /**
     * Moves a focus point in time and sets its length, kept clear of its neighbours. A tracked subject is picked up where it
     * is at the new time, so it can't lose hold of it. Returns where the point ended up.
     */
    fun cinemaMoveKey(us: Long, to: Long, seconds: Float): Long {
        val c = cinemaTarget?.clip ?: return us
        val run = cinemaRun ?: return us
        val keys = c.cinema?.keys ?: return us
        val n = keys.indexOfFirst { it.us == us }
        if (n < 0) return us
        val k = keys[n]
        val gap = 40_000L
        val low = keys.getOrNull(n - 1)?.let { it.us + (it.seconds * 1e6f).toLong() + gap } ?: c.inUs
        val high = (keys.getOrNull(n + 1)?.us?.minus(gap) ?: c.outUs).coerceAtLeast(low)
        val length = (seconds * 1e6f).toLong().coerceIn(0L, high - low)
        val i = run.index(to.coerceIn(low, high - length))
        val time = run.cache.times[i]
        val was = run.track.candidates[run.index(us)].minByOrNull { kotlin.math.abs(it.x - k.x) + kotlin.math.abs(it.y - k.y) }
        val then = if (k.mode == FocusEdits.TRACK && was != null) run.track.candidates[i].firstOrNull { it.id == was.id } else null
        setCinema { ci -> ci.copy(keys = ci.keys.map { if (it.us != us) it else it.copy(us = time, seconds = length / 1e6f, x = then?.x ?: it.x, y = then?.y ?: it.y, depth = then?.d ?: it.depth) }) }
        return time
    }

    /** Takes out one focus point, or all of them when [us] is null. */
    fun cinemaDropKey(us: Long?) = setCinemaOnce { c -> c.copy(keys = if (us == null) emptyList() else c.keys.filter { it.us != us }) }

    /** A focus point here that hands back to automatic focus. */
    fun cinemaAutoHere() {
        val c = cinemaTarget?.clip ?: return
        val run = cinemaRun ?: return
        val time = run.cache.times[run.index(cinemaUs(c))]
        setCinemaOnce { ci -> ci.copy(keys = (ci.keys.filter { kotlin.math.abs(it.us - time) > 1000 } + CinemaKey(time, FocusEdits.AUTO, .5f, .5f, .5f, ci.pull, false)).sortedBy { it.us }) }
    }

    /** Holds focus at a depth from here on. */
    fun cinemaFixHere(depth: Float) {
        val c = cinemaTarget?.clip ?: return
        val run = cinemaRun ?: return
        val time = run.cache.times[run.index(cinemaUs(c))]
        setCinema { ci -> ci.copy(keys = (ci.keys.filter { kotlin.math.abs(it.us - time) > 1000 } + CinemaKey(time, FocusEdits.FIXED, .5f, .5f, depth, ci.pull)).sortedBy { it.us }) }
    }

    fun removeCinema() { setCinemaOnce { Cinema(on = false) }; cinemaTarget?.clip?.let { c -> tracks = withClip(c.id) { listOf(it.copy(cinema = null)) } } }

    fun openStab(): Boolean {
        val l = (selectedClipId?.let(::locate)?.takeIf { tracks.firstOrNull { t -> t.id == it.trackId }?.pictures == true } ?: topVideoAt(playheadUs))
            ?.takeIf { it.trackId !in lockedTracks } ?: return false
        val a = assets[l.clip.assetId] ?: return false
        if (a.isImage) { tell("A still picture has no motion to stabilise"); return false }
        pause()
        selectedClipId = l.clip.id
        stabClipId = l.clip.id
        stabCompare = false
        if (playheadUs < l.clip.startUs || playheadUs >= l.clip.endUs) seek(l.clip.startUs)
        // Nothing starts on its own: the page offers Analyse (or, when the motion is measured already, Stabilize).
        val c = l.clip
        c.stab?.let { stabRes = it.analysisRes }
        refreshStabMeasured()
        return true
    }

    fun closeStab() {
        gradeEnd()
        stabClipId = null
        stabCompare = false
    }

    /** Measures the motion of the clip on the page (again, if [detailed] differs). Runs in the background, with progress. */
    fun analyseStab() {
        val l = stabTarget ?: return
        val c = l.clip
        val a = assets[c.assetId] ?: return
        if (c.id in stabProgress) return
        val detailed = c.stab?.detailed == true
        val gyro = Stabilizer.engineOf(c.stab ?: Stab()) == Stab.GYRO
        val res = stabRes
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        stabJobs[c.id] = stop
        stabProgress = stabProgress + (c.id to 0f)
        val app = getApplication<Application>()
        // The edit proxy is quicker to read than the original and has the same frames at the same times. The visual
        // gyro reads the original: it needs the rows in the order the sensor read them, and every bit of detail.
        val path = if (gyro) a.uri else playProxies[a.id] ?: originalOf(a)
        viewModelScope.launch {
            var last = 0f
            val result = withContext(Dispatchers.Default) {
                val progress = { p: Float -> if (p - last > 0.01f) { last = p; main.post { if (c.id in stabProgress) stabProgress = stabProgress + (c.id to p) } } }
                if (gyro) Stabilizer.analyseGyro(app, path, 0, c.inUs, c.outUs, detailed, Stabilizer.key(a, c.inUs, c.outUs, detailed, res), progress, { stop.get() }, res)
                    // A file the phone cannot read as it is: its seekable copy instead.
                    ?: originalOf(a).takeIf { it != path && !stop.get() }?.let { alt ->
                        Stabilizer.analyseGyro(app, alt, 0, c.inUs, c.outUs, detailed, Stabilizer.key(a, c.inUs, c.outUs, detailed, res), progress, { stop.get() }, res)
                    }
                else Stabilizer.analyse(app, path, 0, c.inUs, c.outUs, detailed, Stabilizer.key(a, c.inUs, c.outUs, detailed), progress, { stop.get() })
            }
            stabJobs.remove(c.id)
            stabProgress = stabProgress - c.id
            if (result == null) {
                if (!stop.get()) tell("Couldn't follow the motion in this clip")
                return@launch
            }
            confirmTick++
            if (stabClipId == c.id) stabMeasured = true
            val now = locate(c.id)?.clip ?: return@launch
            if (now.stab == null) {
                commit(withClip(c.id) { listOf(it.copy(stab = Stab(detailed = detailed, analysisRes = res))) })
            } else {
                if (now.stab.analysisRes != res) tracks = withClip(c.id) { listOf(it.copy(stab = it.stab?.copy(analysisRes = res))) }
                stabTracks = stabTracks - c.id
            }
            locate(c.id)?.clip?.let { makeStab(it) }
        }
    }

    /** Measures in detail when detailed analysis is asked for and only the quick measurement exists. */
    fun analyseStabIfNeeded() {
        val c = stabTarget?.clip ?: return
        val a = assets[c.assetId] ?: return
        if (c.stab?.detailed != true) { stabTracks = stabTracks - c.id; return }
        viewModelScope.launch {
            val has = withContext(stabExec) {
                if (Stabilizer.engineOf(c.stab ?: Stab()) == Stab.GYRO) Stabilizer.findGyro(getApplication(), a, c.inUs, c.outUs, true) != null
                else Stabilizer.find(getApplication(), a, c.inUs, c.outUs, true) != null
            }
            if (!has) analyseStab() else stabTracks = stabTracks - c.id
        }
    }

    fun cancelStabAnalysis() {
        val id = stabClipId ?: return
        stabJobs[id]?.set(true)
    }

    /** Live change to the stabilisation of the clip on the page; [gradeEnd] makes the drag one undo step. */
    fun setStab(update: (Stab) -> Stab) {
        val l = stabTarget ?: return
        if (l.trackId in lockedTracks) return
        val s = update(l.clip.stab ?: Stab())
        if (s == l.clip.stab) return
        tracks = withClip(l.clip.id) { listOf(it.copy(stab = s)) }
    }

    /** One change, one undo step. */
    fun setStabOnce(update: (Stab) -> Stab) {
        gradeStart()
        setStab(update)
        gradeEnd()
    }

    /** Whether the clip on the page has its motion measured already, at [stabRes] (null: not known yet). */
    var stabMeasured by mutableStateOf<Boolean?>(null)
        private set

    /** The resolution the motion is measured at, long side in px (the last one chosen; 960 to start with). */
    var stabRes by mutableStateOf(VGyro.LONG)
        private set

    fun chooseStabRes(r: Int) {
        if (r == stabRes) return
        stabRes = r
        // A stabilised clip keeps the resolution its measurement is used at.
        if (stabTarget?.clip?.stab != null) setStabOnce { it.copy(analysisRes = r) }
        refreshStabMeasured()
    }

    private fun refreshStabMeasured() {
        val l = stabTarget ?: return
        val a = assets[l.clip.assetId] ?: return
        val c = l.clip
        val r = stabRes
        stabMeasured = null
        viewModelScope.launch {
            val has = withContext(stabExec) { Stabilizer.measured(getApplication(), a, c.inUs, c.outUs, c.stab ?: Stab(), r) }
            if (stabClipId == c.id && stabRes == r) stabMeasured = has
        }
    }

    /** The page's main button: measures the motion when it is not measured yet, else stabilises with it. */
    fun analyseOrApply() {
        val c = stabTarget?.clip ?: return
        if (stabMeasured == true && c.stab == null) { setStabOnce { it.copy(analysisRes = stabRes) }; return }
        analyseStab()
    }

    /** Takes the stabilisation off the clip (its measurement is kept, so turning it back on is instant). */
    fun removeStab() {
        val l = stabTarget ?: return
        if (l.clip.stab == null) return
        commit(withClip(l.clip.id) { listOf(it.copy(stab = null)) })
        stabTracks = stabTracks - l.clip.id
        tell("Stabilization removed")
    }

    // ---- captions ---------------------------------------------------------------------

    /** A caption run in progress: what it is doing, how far (0..1), and which clip of how many. */
    class CaptionRun(val title: String, val progress: Float, val detail: String)
    var captionRun by mutableStateOf<CaptionRun?>(null)
        private set
    @Volatile private var captionStop = false
    /** The captions sheet: null closed; else for the whole project (-1) or a clip's id. */
    var captionSheetFor by mutableStateOf<Long?>(null)

    fun openCaptions(clipId: Long?) {
        captionSheetFor = clipId ?: -1L
        // The earlier speaker and sound models are replaced by better ones: free their space.
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) { CaptionModels.removeRetired(app) }
    }

    /** The clips whose sound is captioned, in timeline order: every clip with sound, on picture and sound lanes. */
    private fun soundClips(only: Long?): List<Pair<Track, Clip>> = tracks.flatMap { t ->
        if (t.captions) emptyList() else t.clips.filter { c ->
            val a = assets[c.assetId] ?: return@filter false
            (only == null || c.id == only) && (a.hasAudio || a.isAudio) && !a.isImage
        }.map { t to it }
    }.sortedBy { it.second.startUs }

    /**
     * Makes captions: for the whole project ([clipId] null) onto one new caption layer at the top, or for one clip into
     * the free space of the caption layer right above it (a new one there when that is taken). Each caption is a line
     * of dialogue or a sentence, as subtitles are cut.
     */
    fun makeCaptions(clipId: Long?, lang: String) {
        if (captionRun != null) return
        val app = getApplication<Application>()
        val sources = soundClips(clipId)
        if (sources.isEmpty()) { tell(if (clipId == null) "No clip with sound to caption" else "This clip has no sound"); return }
        captionStop = false
        captionRun = CaptionRun("Loading the speech model", 0f, "")
        viewModelScope.launch {
            val made = withContext(Dispatchers.Default) {
                // The voice finder (under 1 MB) comes with the speech models; fetched here for those downloaded before it.
                if (CaptionModels.vad(app) == null) withContext(Dispatchers.IO) { CaptionModels.download(app, CaptionModels.VAD, {}, { false }) }
                runCatching {
                    Captioner.Session(app).use { session ->
                        val all = ArrayList<Pair<Clip, Cue>>()
                        for ((i, pair) in sources.withIndex()) {
                            if (captionStop) return@runCatching null
                            val (_, c) = pair
                            val a = assets[c.assetId] ?: continue
                            main.post { captionRun = CaptionRun("Listening", i.toFloat() / sources.size, "${a.name} · ${i + 1} of ${sources.size}") }
                            val cues = session.caption(originalOf(a), c.inUs, c.outUs, lang) { p ->
                                main.post { if (captionRun != null) captionRun = CaptionRun("Writing captions", (i + p) / sources.size, "${a.name} · ${i + 1} of ${sources.size}") }
                            } ?: if (captionStop) return@runCatching null else continue
                            for (cue in cues) all += c to cue
                        }
                        all
                    }
                }
            }
            captionRun = null
            val list = made.getOrElse { tell(it.message ?: "Couldn't make captions"); return@launch } ?: run { tell("Captions stopped"); return@launch }
            // To the timeline: each caption where its words are heard (the clip's speed and trim applied).
            val timed = list.mapNotNull { (c, cue) ->
                val s = (c.startUs + (cue.startUs - c.inUs) / c.speed).toLong().coerceIn(c.startUs, c.endUs)
                val e = (c.startUs + (cue.endUs - c.inUs) / c.speed).toLong().coerceIn(c.startUs, c.endUs)
                if (e - s < MIN_CLIP_US) null else Triple(s, e, cue)
            }
            if (timed.isEmpty()) { tell("No speech or music found"); return@launch }
            placeCaptions(clipId, timed)
        }
    }

    /** The size new captions get ([Caption.SIZES], normal by default). */
    var captionSize by mutableStateOf(getApplication<Application>().getSharedPreferences("captions", 0).getInt("size", 2))
        private set

    fun chooseCaptionSize(i: Int) {
        captionSize = i.coerceIn(0, 4)
        getApplication<Application>().getSharedPreferences("captions", 0).edit().putInt("size", captionSize).apply()
    }

    /** Whether the project has captions already (so their size can be changed too). */
    val hasCaptions: Boolean get() = tracks.any { t -> t.captions && t.clips.isNotEmpty() }

    /** Every caption in the project at [captionSize] (one undo step). */
    fun applyCaptionSizeToAll() {
        if (!hasCaptions) return
        commit(tracks.map { t -> if (!t.captions || t.id in lockedTracks) t else t.copy(clips = t.clips.map { c -> c.caption?.let { cap -> c.copy(caption = cap.copy(size = captionSize)) } ?: c }) })
        tell("Captions resized")
    }

    // ---- texts (captions and titles) ------------------------------------------------------------------

    /** The text being styled in the text panel (its clip id), and which tab of it is open. */
    var textPanelFor by mutableStateOf<Long?>(null)
    var textTab by mutableIntStateOf(0)

    fun openText(clipId: Long, tab: Int = 0) { pause(); selectedClipId = clipId; textTab = tab; textPanelFor = clipId }

    /** The selected clip's text, or null. */
    fun captionOf(clipId: Long?): Caption? = clipId?.let(::locate)?.clip?.caption

    /** Starts a change to a text that may take many steps (a slider, a drag): it is one undo step, ended by [textEditEnd]. */
    fun textEditStart() = canvasEditStart()
    fun textEditEnd() = canvasEditEnd()

    /**
     * Changes the text of clip [clipId] by [f] (between [textEditStart] and [textEditEnd]: live, one undo step; else
     * one step of its own). [lane]: every text on its lane the same way (a whole set of captions).
     */
    fun styleText(clipId: Long, lane: Boolean = false, f: (Caption) -> Caption) {
        val l = locate(clipId) ?: return
        if (l.trackId in lockedTracks || l.clip.caption == null) return
        val ts = tracks.map { t ->
            if (t.id != l.trackId) t
            else t.copy(clips = t.clips.map { c -> if ((c.id == clipId || lane) && c.caption != null) c.copy(caption = f(c.caption)) else c })
        }
        if (canvasBefore != null) apply(ts) else commit(ts)
    }

    /**
     * A text's animation being shown in the preview (the clip and µs into it), without moving the playhead: picked in
     * the text panel, it plays once over the picture as it is.
     */
    var textDemo by mutableStateOf<Pair<Long, Long>?>(null)
        private set
    private var textDemoJob: kotlinx.coroutines.Job? = null

    fun previewTextAnim(clipId: Long, out: Boolean) {
        val c = locate(clipId)?.clip ?: return
        val cap = c.caption ?: return
        val dur = c.durationUs
        val span = kotlin.math.min(if (out) cap.outUs else cap.inUs, dur / 2) + 300_000L
        val from = if (out) (dur - span).coerceAtLeast(0L) else 0L
        textDemoJob?.cancel()
        textDemoJob = viewModelScope.launch {
            val t0 = System.nanoTime()
            while (true) {
                val t = from + (System.nanoTime() - t0) / 1000L
                if (t > from + span) break
                textDemo = clipId to t.coerceAtMost(dur - 1)
                kotlinx.coroutines.delay(16)
            }
            // Holds the end for a moment, then shows the text as it is at the playhead again.
            kotlinx.coroutines.delay(250)
            textDemo = null
        }
    }

    /** How long a text added by hand lasts at first. */
    val textUs = 3_000_000L

    /** Adds [cap] as a text at the playhead: on the top text lane where it is free there, else on a new one at the top. */
    fun addText(cap: Caption) {
        val at = playheadUs
        val list = tracks.toMutableList()
        val free = list.lastOrNull { t -> t.captions && t.id !in lockedTracks && t.id !in hiddenTracks && t.clips.none { it.startUs < at + textUs && it.endUs > at } }
        val clip = Clip(nextClipId++, CAPTION_ASSET, 0L, textUs, at, caption = cap)
        if (free != null) list[list.indexOf(free)] = free.copy(clips = free.clips + clip)
        else list.add(list.indexOfLast { it.video } + 1, Track(nextTrackId++, true, listOf(clip), nextName(true, list), captions = true))
        commit(list)
        mediaBoxOpen = false
        openText(clip.id, 0)
    }

    /**
     * Adds an adjustment layer of exactly [frames] project frames at the playhead (snapped to the
     * frame grid): on the top adjustment lane where it is free there, else on a new one above the
     * pictures. It opens in Transform, ready for a preset; applying one keeps this length.
     */
    fun addAdjustment(frames: Int) {
        val grid = frameGrid()
        val startFrame = grid.frame(playheadUs).coerceAtLeast(0L)
        val start = grid.us(startFrame)
        val duration = grid.us(startFrame + frames.coerceAtLeast(1)) - start
        val list = tracks.toMutableList()
        val free = list.lastOrNull { t ->
            t.adjustment && t.id !in lockedTracks && t.id !in hiddenTracks &&
                t.clips.none { it.startUs < start + duration && it.endUs > start }
        }
        val clip = Clip(nextClipId++, ADJUSTMENT_ASSET, 0L, duration, start, adjustment = true)
        if (free != null) list[list.indexOf(free)] = free.copy(clips = free.clips + clip)
        else list.add(list.indexOfLast { it.pictures || it.adjustment } + 1,
            Track(nextTrackId++, true, listOf(clip), nextAdjustmentName(list), adjustment = true))
        commit(list)
        mediaBoxOpen = false
        selectedClipId = clip.id
        seek(start)
        openTransform()
        tell("Adjustment layer · ${frames.coerceAtLeast(1)}f")
    }

    /**
     * Sets the Transform clip's length to exactly [frames] project frames (adjustment layers only),
     * keeping its start on the frame grid and stopping at the next clip on its lane. Part of the
     * Transform visit, so ✕ takes it back. Keyframes already applied do not rescale: reapply the
     * preset after changing the length, as in Premiere.
     */
    fun setAdjustmentFrames(frames: Int) {
        val c = transformClip()?.takeIf { it.isAdjustment } ?: return
        val l = locate(c.id) ?: return
        if (l.trackId in lockedTracks) return
        val grid = frameGrid()
        val startFrame = grid.frame(c.startUs).coerceAtLeast(0L)
        val start = grid.us(startFrame)
        val want = grid.us(startFrame + frames.coerceAtLeast(1)) - start
        val ceiling = tracks.first { it.id == l.trackId }.clips
            .filter { it.id != c.id && it.startUs >= c.endUs }.minOfOrNull { it.startUs }
        val duration = if (ceiling == null) want else want.coerceAtMost((ceiling - start).coerceAtLeast(grid.us(1L)))
        if (start == c.startUs && duration == c.durationUs) return
        canvasEditStart()
        // Keep inUs: the right half of a split starts mid-animation, and lengthening it must
        // extend that animation, not restart it.
        editTransformClip { it.copy(startUs = start, outUs = it.inUs + duration) }
    }

    /** A text from the media box is dragged over lane [laneKey] (null: outside the timeline), its left edge at [timeUs]. */
    fun hoverText(laneKey: Int?, timeUs: Long) {
        if (laneKey == null) { clearDrop(); return }
        val lane = tracks.firstOrNull { it.id == laneKey }
        val target = if (lane != null && lane.captions && lane.id !in lockedTracks) lane.id else NEW_VIDEO
        drop = slot(target, timeUs, textUs, null)
    }

    /** Drops the dragged text [cap] where [hoverText] showed. */
    fun dropText(cap: Caption) {
        val d = drop ?: return
        clearDrop()
        confirmTick++
        val clip = Clip(nextClipId++, CAPTION_ASSET, 0L, textUs, d.startUs, caption = cap)
        val list = pushed(tracks, d, null).toMutableList()
        val i = list.indexOfFirst { it.id == d.trackId }
        if (i >= 0) list[i] = list[i].copy(clips = if (isGlued(d.trackId)) list[i].clips + clip.copy(startUs = freeStart(list[i].clips, d.startUs, textUs))
            else carve(list[i].clips, d.startUs, d.startUs + textUs) + clip.copy(startUs = d.startUs))
        else list.add(list.indexOfLast { it.video } + 1, Track(nextTrackId++, true, listOf(clip), nextName(true, list), captions = true))
        commit(list)
        selectedClipId = clip.id
    }

    /**
     * The text on the picture under [p] (preview pixels of a [w] × [h] canvas), the highest one first: its clip, or
     * null. For touching texts on the preview.
     */
    fun textAt(p: androidx.compose.ui.geometry.Offset, w: Float, h: Float): Clip? {
        val area = CaptionRender.videoRect(tracks, assets, hiddenTracks, playheadUs, w, h, meta.scaling == "Fill")
        for (t in tracks.asReversed()) {
            if (!t.video || t.id in hiddenTracks) continue
            val c = t.clipAt(playheadUs) ?: continue
            val cap = c.caption ?: continue
            val tf = c.tfAt(playheadUs - c.startUs)
            val b = CaptionRender.bounds(cap, area, tf) ?: continue
            // Undo its turn (its own and the Transform's), so a turned text is touched where it shows.
            val r = Math.toRadians(-(cap.rot + tf.rot).toDouble())
            val dx = p.x - b.centerX(); val dy = p.y - b.centerY()
            val lx = (dx * kotlin.math.cos(r) - dy * kotlin.math.sin(r)).toFloat() + b.centerX()
            val ly = (dx * kotlin.math.sin(r) + dy * kotlin.math.cos(r)).toFloat() + b.centerY()
            if (b.contains(lx, ly)) return c
        }
        return null
    }

    fun cancelCaptions() { captionStop = true; Captioner.cancel() }

    /** Lays the captions on a caption layer: speech first, then lyrics, then music, each where the others leave room. */
    private fun placeCaptions(clipId: Long?, cues: List<Triple<Long, Long, Cue>>) {
        val src = clipId?.let(::locate)
        var list = tracks.toMutableList()
        // The layer: for one clip, the caption layer right above its lane where it is free over the clip; else a new one.
        val newLane = { at: Int -> Track(nextTrackId++, true, emptyList(), nextName(true, list), captions = true).also { list.add(at, it) } }
        var lane: Track = if (src != null) {
            val i = list.indexOfFirst { it.id == src.trackId }
            val next = list.getOrNull(i + 1)
            val free = next != null && next.captions && next.id !in lockedTracks && next.clips.none { it.startUs < src.clip.endUs && it.endUs > src.clip.startUs }
            if (free) next!! else newLane(i + 1)
        } else newLane(list.size)
        val placed = ArrayList(lane.clips)
        val order = cues.sortedWith(compareBy({ it.third.kind }, { it.first }))
        for ((s0, e0, cue) in order) {
            var s = s0; var e = e0
            // Around what is there already: trimmed to the free part, or left out when too little is free.
            for (o in placed) {
                if (o.startUs < e && o.endUs > s) {
                    if (o.startUs <= s) s = o.endUs else e = o.startUs
                }
            }
            if (e - s < 400_000) continue
            placed += Clip(nextClipId++, CAPTION_ASSET, 0L, e - s, s, caption = Caption(cue.text, cue.kind, if (s == s0) cue.tintFrom else -1, captionSize))
        }
        val made = placed.size - lane.clips.size
        if (made <= 0) { tell("No room for the captions"); return }
        lane = lane.copy(clips = placed.sortedBy { it.startUs })
        list = list.map { if (it.id == lane.id) lane else it }.toMutableList()
        commit(list)
        tell("$made captions on ${lane.name}")
    }

    /** Puts a subtitle file's lines (.srt, .vtt, .ass) on a new caption layer, at their own times. */
    fun importSubtitles(uri: Uri) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val lines = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.openInputStream(uri)!!.use { String(it.readBytes(), Charsets.UTF_8) }.let(Subtitles::parse) }.getOrDefault(emptyList())
            }
            if (lines.isEmpty()) { tell("No subtitles found in that file"); return@launch }
            placeCaptions(null, lines.map { Triple(it.startUs, it.endUs, Cue(it.startUs, it.endUs, it.text, Cue.SPEECH)) })
        }
    }

    /** Writes the texts on the timeline into [uri] as SubRip. */
    fun exportSubtitles(uri: Uri) {
        val app = getApplication<Application>()
        val text = Subtitles.srt(tracks, hiddenTracks)
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { app.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } }.isSuccess }
            tell(if (ok) "Subtitles saved" else "Couldn't save the subtitles")
        }
    }

    val hasTexts: Boolean get() = tracks.any { t -> t.captions && t.clips.isNotEmpty() }

    /** The caption whose words are being edited (null: none). */
    var captionEditFor by mutableStateOf<Long?>(null)

    // The models: which are here (bumped when one arrives or goes), and downloads in progress by model id (0..1).
    var modelsTick by mutableStateOf(0)
        private set
    var modelDownloads by mutableStateOf<Map<String, Float>>(emptyMap())
        private set
    /** Why a model's last download failed, by model id, in words (cleared when it is tried again). */
    var modelErrors by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    private fun downloadError(e: Throwable, host: String): String = when (e) {
        is java.net.UnknownHostException -> "Can't reach $host. Check the connection (or its DNS), or add the file from storage."
        is java.net.SocketTimeoutException -> "The connection timed out. Try again; the download resumes where it stopped."
        is java.net.ConnectException, is java.net.NoRouteToHostException -> "No connection to $host. Try again when online."
        is javax.net.ssl.SSLException -> "The secure connection to $host failed. Try again on another network."
        else -> e.message ?: "The download failed. Try again."
    }
    private val downloadStops = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicBoolean>()

    fun downloadModel(spec: CaptionModels.Spec) {
        if (spec.id in modelDownloads) { downloadStops[spec.id]?.set(true); return }
        val app = getApplication<Application>()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        downloadStops[spec.id] = stop
        modelDownloads = modelDownloads + (spec.id to 0f)
        modelErrors = modelErrors - spec.id
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) {
                CaptionModels.download(app, spec, { p -> main.post { if (spec.id in modelDownloads) modelDownloads = modelDownloads + (spec.id to p) } }, { stop.get() })
            }
            modelDownloads = modelDownloads - spec.id
            downloadStops.remove(spec.id)
            val speech = spec === CaptionModels.WHISPER_BEST || spec === CaptionModels.WHISPER_FAST
            if (r.isSuccess && speech) {
                CaptionModels.choose(app, spec.id)
                if (CaptionModels.vad(app) == null) withContext(Dispatchers.IO) { CaptionModels.download(app, CaptionModels.VAD, {}, { stop.get() }) }
            }
            r.onFailure { if (!stop.get()) modelErrors = modelErrors + (spec.id to downloadError(it, android.net.Uri.parse(spec.url).host ?: "the server")) }
            modelsTick++
        }
    }

    /** Adds a model from storage: a Whisper model of one's own ([target] null), or one of the listed GGUF models. */
    fun importModel(uri: android.net.Uri, target: CaptionModels.Spec?) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { CaptionModels.import(app, uri, target) }
            r.onSuccess { tell("${target?.title ?: "Your Whisper model"} is ready") }.onFailure { tell(it.message ?: "Couldn't add the model") }
            modelsTick++
        }
    }

    fun chooseWhisper(id: String) { CaptionModels.choose(getApplication(), id); modelsTick++ }

    fun deleteModel(spec: CaptionModels.Spec?) {
        val app = getApplication<Application>()
        if (spec == null) java.io.File(CaptionModels.dir(app), CaptionModels.WHISPER_OWN_FILE).delete() else CaptionModels.delete(app, spec)
        modelsTick++
    }

    /** Changes the words of caption clip [clipId]. */
    fun setCaptionText(clipId: Long, text: String) {
        val l = locate(clipId) ?: return
        if (l.clip.caption == null || l.trackId in lockedTracks) return
        // A two-speaker caption keeps its second line grey: from wherever the line break now is.
        commit(withClip(clipId) { listOf(it.copy(caption = it.caption?.let { cap ->
            cap.copy(text = text, tintFrom = if (cap.tintFrom > 0 && '\n' in text) text.indexOf('\n') + 1 else -1)
        })) })
    }

    /** What captioning would cover: the clips with sound and their total length. */
    fun captionSources(clipId: Long?): Pair<Int, Long> = soundClips(clipId).let { l -> l.size to l.sumOf { it.second.durationUs } }

    // ---- the trim page ---------------------------------------------------------------

    /**
     * A clip being trimmed on its own page.
     * (what follows moves along), and on other lanes up to the next clip.
     */
    /**
     * A clip being trimmed. [prev] and [next] are its neighbours on the same lane, shown on the trim page so
     * a gap can be seen and closed. On V0 the clips always touch (what follows moves along), so there are no
     * limits; on other lanes an edge may go up to its neighbour, or to the start of the timeline.
     */
    class TrimSession(val trackId: Int, val asset: MediaAsset, val orig: Clip, val prev: Clip?, val next: Clip?, val ripple: Boolean = true) {
        val onV0: Boolean get() = trackId == 0 && ripple
    }

    var trimSession by mutableStateOf<TrimSession?>(null)
        private set
    var trimIn by mutableLongStateOf(0L)
        private set
    var trimOut by mutableLongStateOf(0L)
        private set
    /** Where the trim page's preview is, in source time. */
    var trimPos by mutableLongStateOf(0L)
        private set
    var trimPlaying by mutableStateOf(false)
        private set
    /** The speed being set on the trim page. */
    var trimSpeed by mutableFloatStateOf(1f)
        private set
    /** True when the trim page changes the clip's length by its speed rather than by cutting it. */
    var trimBySpeed by mutableStateOf(false)

    /** The speed curve being set on the trim page (see [Ramp]); empty: one speed, [trimSpeed]. */
    var trimRamp by mutableStateOf<List<Float>>(emptyList())
        private set
    /** The Speed side shows the curve editor rather than the single speed. */
    var trimCurveMode by mutableStateOf(false)

    /** The selection's length on the timeline at the speed (or curve) being set. */
    val trimLengthUs: Long get() = if (trimRamp.isEmpty()) ((trimOut - trimIn) / trimSpeed).toLong() else Ramp.table(trimRamp, (trimOut - trimIn).coerceAtLeast(1L)).last().toLong()

    /** The average speed: the single speed, or what the curve comes to over the whole clip. */
    val trimAvgSpeed: Float get() = if (trimRamp.isEmpty()) trimSpeed else ((trimOut - trimIn).toFloat() / trimLengthUs.coerceAtLeast(1L)).coerceIn(0.1f, 10f)

    /** Sets the curve (empty: back to the single speed). The clip's start stays; on a free lane its end moves. */
    fun shapeTrimRamp(r: List<Float>) {
        trimRamp = r
        if (r.isEmpty()) trimSpeed = trimSpeed.coerceIn(0.1f, 10f)
    }

    /** The speed of the clip at source time [src] on the trim page. */
    fun trimSpeedAtSrc(src: Long): Float =
        if (trimRamp.isEmpty()) trimSpeed else Ramp.speedAtSrc(trimRamp, (src - trimIn).toFloat() / (trimOut - trimIn).coerceAtLeast(1L))

    /** Timeline time inside the clip (from its start) of source time [src], with the curve. */
    fun trimLocalOf(src: Long): Long =
        if (trimRamp.isEmpty()) ((src - trimIn) / trimSpeed).toLong() else Ramp.localOf(trimRamp, (trimOut - trimIn).coerceAtLeast(1L), src - trimIn)

    /** Source time at timeline time [local] inside the clip (from its start), with the curve. */
    fun trimSrcOfLocal(local: Long): Long =
        if (trimRamp.isEmpty()) trimIn + (local * trimSpeed).toLong() else trimIn + Ramp.srcOf(trimRamp, (trimOut - trimIn).coerceAtLeast(1L), local)

    /** The clip as the trim page has it now. */
    private fun trimmedClip(t: TrimSession): Clip = t.orig.copy(
        inUs = trimIn, outUs = trimOut, speed = trimAvgSpeed, ramp = if (Ramp.isFlat(trimRamp)) emptyList() else trimRamp,
        startUs = if (t.onV0) t.orig.startUs else trimStartUs,
    )

    /** Where the clip starts on the timeline while it is being trimmed (a left edge pulled on a free lane moves it). */
    var trimStartUs by mutableLongStateOf(0L)
        private set
    val trimEndUs: Long get() = trimStartUs + trimLengthUs

    private val unlimited = Long.MAX_VALUE / 4

    /** Lengthening keeping the start has no limit: clips after it are pushed along. */
    private fun roomRight(t: TrimSession) = unlimited

    /**
     * Lengthening keeping the end (pulling the left edge on a free lane) pushes the clips before it back, as far as
     * the start of the timeline: they can be packed up against zero but no further.
     */
    private fun roomLeft(t: TrimSession): Long {
        if (t.onV0) return unlimited
        val before = tracks.first { it.id == t.trackId }.clips.filter { it.id != t.orig.id && it.endUs <= t.orig.startUs }
        return trimEndUs - before.sumOf { it.durationUs }
    }

    /**
     * The lane as it would be with the trim being made: this clip at its new place and length, and the clips either
     * side pushed out of its way (on V0 they are simply packed). Used both to draw the trim page and to apply it.
     */
    fun trimLaneNow(): List<Clip> {
        val t = trimSession ?: return emptyList()
        val me = trimmedClip(t)
        val lane = tracks.first { it.id == t.trackId }.clips.filter { it.id != me.id }
        if (t.onV0) return pack((lane.filter { it.startUs < t.orig.startUs } + me + lane.filter { it.startUs > t.orig.startUs }).sortedBy { if (it.id == me.id) t.orig.startUs else it.startUs })
        var floor = me.endUs
        val after = lane.filter { it.startUs >= t.orig.endUs }.sortedBy { it.startUs }.map { c -> c.copy(startUs = maxOf(c.startUs, floor)).also { floor = it.endUs } }
        var ceil = me.startUs
        val before = lane.filter { it.endUs <= t.orig.startUs }.sortedByDescending { it.startUs }.map { c ->
            c.copy(startUs = minOf(c.startUs, ceil - c.durationUs).coerceAtLeast(0L)).also { ceil = it.startUs }
        }
        return before.reversed() + me + after
    }

    /** True while the trim is pushing a neighbour out of its place (for the trim page's cue). */
    fun trimPushing(prev: Boolean): Boolean {
        val t = trimSession ?: return false
        val now = trimLaneNow()
        val orig = if (prev) t.prev else t.next
        val moved = orig?.let { o -> now.firstOrNull { it.id == o.id } } ?: return false
        return moved.startUs != orig.startUs
    }

    /** How long the clip may become keeping its start (for the trim page's length presets). */
    fun trimRoomRight(): Long = trimSession?.let(::roomRight) ?: unlimited

    /** Sets the speed directly (0.1× to 10×), keeping the start, within the room the clip has on its lane. */
    fun changeTrimSpeed(v: Float) {
        val t = trimSession ?: return
        val floor = (trimOut - trimIn).toFloat() / roomRight(t)
        trimRamp = emptyList()
        trimSpeed = v.coerceIn(maxOf(0.1f, floor), 10f)
    }

    /**
     * Speed side: makes the clip last [lenUs] on the timeline by changing its speed, cutting nothing. With [fromLeft]
     * (on a free lane) the end stays put and the start moves, as when its left edge is pulled.
     */
    fun setTrimLengthBySpeed(lenUs: Long, fromLeft: Boolean = false) {
        val t = trimSession ?: return
        val end = trimEndUs
        val len = lenUs.coerceIn(MIN_CLIP_US, if (fromLeft) roomLeft(t) else roomRight(t))
        if (trimRamp.isNotEmpty()) {
            // A curve keeps its shape and is scaled as a whole to the new length.
            val k = trimLengthUs.toFloat() / len
            trimRamp = Ramp.free(Ramp.points(trimRamp).map { it.first to it.second * k })
        } else trimSpeed = ((trimOut - trimIn).toFloat() / len).let {
            // Back at its own length, to within half a frame: exactly 1×, not a hair off it.
            if (abs(trimOut - trimIn - len) <= trimFrameUs() / 2) 1f else it.coerceIn(0.1f, 10f)
        }
        if (fromLeft && !t.onV0) trimStartUs = end - trimLengthUs
    }

    /** The trim page's own player: the whole source, unclipped, so frames outside the clip can be reached. */
    private val trimPlayerLazy = lazy {
        ExoPlayer.Builder(getApplication()).build().apply {
            setSeekParameters(SeekParameters.EXACT)
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isPlaying && trimPlaying && playbackState == Player.STATE_ENDED) trimPlaying = false
                }
                override fun onRenderedFirstFrame() { trimShown = true }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY && trimSeekWanted && !trimPlaying) trimSeek(trimPos, fast = true)
                }
            })
        }
    }
    val trimPlayer: ExoPlayer by trimPlayerLazy

    /** The source's frame length, for snapping and nudging. */
    fun trimFrameUs(): Long = (1_000_000f / (trimSession?.asset?.fps ?: fps).coerceAtLeast(1f)).toLong()

    /** The Trim tool: opens the trim page for the selected clip, or the one under the playhead. Pictures have nothing to trim. */
    // ---- the trim page's own undo ----
    // Steps taken on the trim page can be undone and redone there without touching anything else. When the page
    // closes with Done, all of them together become a single step of the main undo.

    private data class TrimSnap(val tracks: List<Track>, val clipId: Long, val inUs: Long, val outUs: Long, val speed: Float, val startUs: Long, val ramp: List<Float>)

    private val trimHistory = ArrayList<TrimSnap>()
    private var trimAt = 0
    var canTrimUndo by mutableStateOf(false)
        private set
    var canTrimRedo by mutableStateOf(false)
        private set

    private fun trimSnap(): TrimSnap? {
        val t = trimSession ?: return null
        return TrimSnap(tracks, t.orig.id, trimIn, trimOut, trimSpeed, trimStartUs, trimRamp)
    }

    private fun trimHistoryChanged() {
        canTrimUndo = trimAt > 0
        canTrimRedo = trimAt < trimHistory.size - 1
    }

    /** Marks the end of one change on the trim page (a drag let go, a chip pressed, a frame step). */
    fun trimMark() {
        val s = trimSnap() ?: return
        if (trimHistory.getOrNull(trimAt) == s) return
        while (trimHistory.size > trimAt + 1) trimHistory.removeAt(trimHistory.size - 1)
        trimHistory += s
        trimAt = trimHistory.size - 1
        if (trimHistory.size > 100) {
            trimHistory.removeAt(0)
            trimAt--
        }
        trimHistoryChanged()
    }

    fun trimUndo() {
        if (trimAt <= 0) return
        trimAt--
        restoreTrim(trimHistory[trimAt])
    }

    fun trimRedo() {
        if (trimAt >= trimHistory.size - 1) return
        trimAt++
        restoreTrim(trimHistory[trimAt])
    }

    private fun restoreTrim(s: TrimSnap) {
        tracks = s.tracks
        val l = locate(s.clipId) ?: return
        val a = assets[l.clip.assetId] ?: return
        selectedClipId = s.clipId
        startTrimOn(l, a)
        trimIn = s.inUs
        trimOut = s.outUs
        trimSpeed = s.speed
        trimRamp = s.ramp
        trimStartUs = s.startUs
        trimSeek(trimIn)
        trimHistoryChanged()
    }

    /** The project as it was when the trim page opened: what cancel goes back to, and the one undo step for it all. */
    private var trimBeforeAll: List<Track>? = null
    private var trimPageLinkedOrig: List<Located> = emptyList()

    fun openTrim(bySpeed: Boolean = false): Boolean {
        trimBySpeed = bySpeed
        if (selectedClipId == null) selectAtPlayhead()
        val l = selectedClipId?.let(::locate) ?: return false
        val a = assets[l.clip.assetId] ?: return false
        if (a.isImage || l.trackId in lockedTracks) return false
        pause()
        trimBeforeAll = tracks
        startTrimOn(l, a)
        // At the moment the editor was on, if that is in the clip.
        if (playheadUs > l.startUs && playheadUs < l.startUs + l.clip.durationUs) trimSeek(l.clip.srcAt(playheadUs - l.startUs).coerceIn(trimIn, trimOut - 1))
        trimHistory.clear()
        trimAt = 0
        trimSnap()?.let { trimHistory += it }
        trimHistoryChanged()
        return true
    }

    private fun startTrimOn(l: Located, a: MediaAsset) {
        val lane = tracks.first { it.id == l.trackId }.clips
        val next = lane.filter { it.startUs >= l.clip.endUs && it.id != l.clip.id }.minByOrNull { it.startUs }
        val prev = lane.filter { it.endUs <= l.clip.startUs && it.id != l.clip.id }.maxByOrNull { it.endUs }
        trimSession = TrimSession(l.trackId, a, l.clip, prev, next, v0Ripple)
        trimPageLinkedOrig = linkedIds(l.clip.id).mapNotNull(::locate)
        trimStartUs = l.clip.startUs
        trimIn = l.clip.inUs
        trimOut = l.clip.outUs
        trimPos = l.clip.inUs
        trimPlaying = false
        trimSpeed = l.clip.speed
        trimRamp = l.clip.ramp
        trimCurveMode = l.clip.ramp.isNotEmpty()
        // The playback proxy is used where there is one: it seeks quickly, with the same timestamps as the original.
        val src = playProxies[a.id]?.let { Uri.fromFile(File(it)).toString() } ?: originalOf(a)
        trimShown = false
        trimPlayer.volume = 1f
        trimPlayer.setMediaItem(MediaItem.fromUri(src), trimIn / 1000L)
        trimPlayer.prepare()
    }

    /** Which clip of how many on its lane the trim page is on, for "2 / 5". */
    fun trimPlace(): Pair<Int, Int> {
        val t = trimSession ?: return 0 to 0
        val lane = tracks.first { it.id == t.trackId }.clips.sortedBy { it.startUs }
        return (lane.indexOfFirst { it.id == t.orig.id } + 1) to lane.size
    }

    /**
     * Moves the trim page to the previous or next clip on the same lane (pictures included in the order but
     * skipped, having nothing to trim). What was done to this clip is kept; it all becomes one undo step at the end.
     */
    fun trimSwitch(toNext: Boolean): Boolean {
        val t = trimSession ?: return false
        stageTrim()
        val lane = tracks.first { it.id == t.trackId }.clips.sortedBy { it.startUs }
        val here = lane.indexOfFirst { it.id == t.orig.id }
        val order = if (toNext) lane.drop(here + 1) else lane.take(here).reversed()
        val target = order.firstOrNull { assets[it.assetId]?.isImage == false } ?: run {
            // Nothing that way: stay, re-reading this clip as staged.
            locate(t.orig.id)?.let { l -> assets[l.clip.assetId]?.let { startTrimOn(l, it) } }
            return false
        }
        val a = assets[target.assetId] ?: return false
        selectedClipId = target.id
        startTrimOn(Located(t.trackId, target, target.startUs), a)
        trimMark()
        return true
    }

    /** Moves the trim page to clip [id], on any lane (a tap on it), its playhead at timeline time [atUs]. */
    fun trimSwitchTo(id: Long, atUs: Long? = null): Boolean {
        val t = trimSession ?: return false
        if (id == t.orig.id || !canTrim(id)) return false
        stageTrim()
        val l = locate(id) ?: return false
        val a = assets[l.clip.assetId] ?: return false
        selectedClipId = id
        startTrimOn(l, a)
        if (atUs != null) trimSeek(l.clip.srcAt((atUs - l.startUs).coerceIn(0L, l.clip.durationUs)).coerceIn(trimIn, trimOut - 1))
        trimMark()
        return true
    }

    /** True for a clip with something to trim (not a picture or a text), on a lane that is not locked. */
    fun canTrim(id: Long): Boolean = locate(id)?.let { l -> l.trackId !in lockedTracks && assets[l.clip.assetId]?.isImage == false } == true

    /** Every time the magnet knows apart from the lane being trimmed: the other lanes' cuts, beats and flags. */
    fun trimCatches(): LongArray {
        val t = trimSession ?: return LongArray(0)
        val out = ArrayList<Long>(markers)
        for (tr in tracks) for (c in tr.clips) { if (tr.id != t.trackId) { out += c.startUs; out += c.endUs }; if (c.id != t.orig.id) out += c.beatTimes }
        return out.toLongArray()
    }

    /** Writes the trim being made (and anything it pushed) into the project, without an undo step of its own. */
    private fun stageTrim() {
        val t = trimSession ?: return
        val updated = trimmedClip(t)
        if (updated == t.orig) return
        val lane = trimLaneNow()
        var ts = tracks.map { tr -> if (tr.id == t.trackId) tr.copy(clips = lane) else tr }
        // Os ligados acompanham as bordas, até onde o material de cada um deixa.
        ts = linkedTrimmed(trimBeforeAll ?: tracks, trimPageLinkedOrig, t.orig, updated, ts)
        if (t.trackId == V0 && v0Ripple) ts = ripple(ts, t.orig.endUs, updated.durationUs - t.orig.durationUs)
        tracks = normalize(ts)
    }

    private fun snapFrame(us: Long): Long {
        val f = trimFrameUs()
        return (us + f / 2) / f * f
    }

    /** Moves the start of the selection; the end stays. [preview] shows the frame there. */
    fun setTrimIn(us: Long, preview: Boolean = true, snap: Boolean = true) {
        val t = trimSession ?: return
        val end = trimEndUs
        val maxSrcLen = (minOf(roomLeft(t), unlimited) * trimAvgSpeed).toLong().coerceAtLeast(0L)
        val v = if (snap) snapFrame(us) else us
        trimIn = v.coerceIn(maxOf(0L, trimOut - maxSrcLen), trimOut - MIN_CLIP_US)
        // On a free lane the right edge stays where it is and the start moves.
        if (!t.onV0) trimStartUs = end - trimLengthUs
        if (preview) trimSeek(trimIn, fast = true)
    }

    fun setTrimOut(us: Long, preview: Boolean = true, snap: Boolean = true) {
        val t = trimSession ?: return
        val maxSrcLen = (minOf(roomRight(t), unlimited) * trimAvgSpeed).toLong()
        val v = if (snap) snapFrame(us) else us
        trimOut = v.coerceIn(trimIn + MIN_CLIP_US, minOf(t.asset.durationUs, trimIn + maxSrcLen))
        if (preview) trimSeek(trimOut - trimFrameUs(), fast = true)
    }

    /** A preset length: kept from the start where it fits, otherwise pulled back from the end of the source. */
    fun setTrimDuration(d: Long) {
        val t = trimSession ?: return
        if (trimBySpeed) {
            setTrimLengthBySpeed(d)
            return
        }
        // [d] is timeline length; at this speed it takes d × speed of the source.
        val len = (minOf(d, roomRight(t)) * trimAvgSpeed).toLong().coerceIn(MIN_CLIP_US, t.asset.durationUs)
        var inUs = trimIn
        if (inUs + len > t.asset.durationUs) inUs = t.asset.durationUs - len
        trimIn = inUs
        trimOut = inUs + len
        trimSeek(trimIn)
    }

    fun resetTrim() {
        val t = trimSession ?: return
        trimSpeed = 1f
        trimRamp = emptyList()
        trimIn = 0L
        trimOut = minOf(t.asset.durationUs, roomRight(t))
        trimSeek(trimIn)
    }

    /**
     * Shows source time [us]. [fast], while a finger moves: the next frame is asked for only once the last has arrived,
     * so the picture keeps up with the finger instead of falling behind a queue of seeks.
     */
    fun trimSeek(us: Long, fast: Boolean = false) {
        val t = trimSession ?: return
        trimPos = us.coerceIn(0L, t.asset.durationUs)
        if (fast && trimPlayer.playbackState == Player.STATE_BUFFERING) { trimSeekWanted = true; return }
        trimSeekWanted = false
        // The proxy is quick to seek exactly; a full-size file lands on its nearest keyframe while moving.
        trimPlayer.setSeekParameters(if (fast && playProxies[t.asset.id] == null) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
        trimPlayer.seekTo(trimPos / 1000L)
    }
    private var trimSeekWanted = false
    private var trimShown = false

    /** If the page's picture still has nothing on it (its view came after the frame did), the frame is drawn again. */
    fun trimWake() {
        if (trimSession == null || trimShown || trimPlaying) return
        // A seek to the very place it is at does nothing, so a hair beside it.
        trimPlayer.seekTo(trimPos / 1000L + 1L)
    }

    /** Moves the trim page's playhead by whole frames, within the clip. */
    fun trimStep(frames: Int) {
        if (trimSession == null) return
        if (trimPlaying) trimTogglePlay()
        val f = trimFrameUs()
        trimSeek((trimPos + f / 2 + frames * f).let { it - it % f }.coerceIn(trimIn, maxOf(trimIn, trimOut - f)))
    }

    /** The clip starts (or ends) at the playhead. */
    fun trimStartHere() { if (trimPos > trimIn && trimPos < trimOut) { setTrimIn(trimPos); trimSettle(); trimMark() } }
    fun trimEndHere() { if (trimPos > trimIn && trimPos < trimOut) { val at = trimPos; setTrimOut(at); trimSeek(minOf(at, trimOut)); trimMark() } }

    /** True where the trim page can cut the clip in two. */
    val canTrimSplit: Boolean get() = trimSession != null && trimLocalOf(trimPos) >= MIN_CLIP_US && trimLocalOf(trimPos) <= trimLengthUs - MIN_CLIP_US

    /** Cuts the clip in two at the playhead and goes on with the right piece; one step of the page's undo. */
    fun trimSplit() {
        if (!canTrimSplit) return
        val t = trimSession ?: return
        val src = trimPos
        stageTrim()
        val c = locate(t.orig.id)?.clip ?: return
        val (left, right) = halves(c, c.localOfSrc(src).coerceIn(MIN_CLIP_US, c.durationUs - MIN_CLIP_US))
        tracks = normalize(withClip(c.id) { listOf(left, right) })
        val l = locate(right.id) ?: return
        selectedClipId = right.id
        startTrimOn(l, t.asset)
        trimMark()
        confirmTick++
    }

    /** After a drag: the exact frame. */
    fun trimSettle() = trimSeek(trimPos)

    fun trimTogglePlay() {
        if (trimPlaying) {
            trimPlayer.pause()
            trimPlaying = false
            return
        }
        if (trimPos < trimIn || trimPos >= trimOut - trimFrameUs()) trimSeek(trimIn)
        trimPlayer.playbackParameters = androidx.media3.common.PlaybackParameters(trimSpeedAtSrc(trimPos))
        trimPlayer.play()
        trimPlaying = true
    }

    /** Each frame while the trim page plays: follows the player and loops back at the end of the selection. */
    fun trimTick() {
        if (!trimPlaying) return
        trimPos = trimPlayer.currentPosition * 1000L
        // Along a curve the player's speed follows it, changed only when it has moved enough to matter.
        if (trimRamp.isNotEmpty()) {
            val want = trimSpeedAtSrc(trimPos)
            if (kotlin.math.abs(want - trimPlayer.playbackParameters.speed) > want * 0.015f) trimPlayer.playbackParameters = androidx.media3.common.PlaybackParameters(want)
        }
        if (trimPos >= trimOut) {
            trimPlayer.pause()
            trimPlaying = false
            trimSeek(trimIn)
        }
    }

    /** Keeps the new trim. On V0 everything after the clip moves by the change in length, as with any V0 trim. */
    /** Keeps everything done on the trim page, across all the clips visited, as one undo step. */
    fun applyTrim() {
        val t = trimSession ?: return
        stageTrim()
        val before = trimBeforeAll
        trimBeforeAll = null
        if (before != null && before != tracks) {
            pushUndo(before)
            apply(tracks)
        }
        selectedClipId = t.orig.id
        endTrimPage()
    }

    /** Cancel: everything on the lane goes back to how it was when the trim page opened. */
    fun closeTrim() {
        trimBeforeAll?.let { apply(it, save = true) }
        trimBeforeAll = null
        endTrimPage()
    }

    private fun endTrimPage() {
        trimPlayer.pause()
        trimPlayer.clearMediaItems()
        trimPlaying = false
        trimSession = null
        syncLayers(true)
    }

    // ---- reordering lanes ----------------------------------------------------------

    /** The lane being dragged up or down by its header, if any. */
    var reorderingTrack by mutableStateOf<Int?>(null)
        private set
    private var reorderBefore: List<Track>? = null

    /** Long-press on a lane's header picks the lane up. V0 is the base and stays put. */
    fun reorderStart(trackId: Int): Boolean {
        if (trackId == V0 || tracks.none { it.id == trackId }) return false
        pause()
        reorderBefore = tracks
        reorderingTrack = trackId
        return true
    }

    /** The dragged lane is over lane [overId]: it takes that lane's place if rule 1 allows it. */
    fun reorderOver(overId: Int) {
        val id = reorderingTrack ?: return
        if (overId == id) return
        val list = tracks.toMutableList()
        val from = list.indexOfFirst { it.id == id }
        val to = list.indexOfFirst { it.id == overId }
        if (from < 0 || to < 0) return
        list.add(to, list.removeAt(from))
        // No video layer below the base.
        if (list.take(list.indexOfFirst { it.id == V0 }).any { it.video }) return
        tracks = list
        hapticTick++
    }

    fun reorderEnd() {
        val before = reorderBefore
        reorderBefore = null
        reorderingTrack = null
        if (before != null && before.map { it.id } != tracks.map { it.id }) {
            pushUndo(before)
            confirmTick++
            apply(tracks)
        }
    }

    // ---- picking a clip up and putting it down somewhere else ------------------------

    /** Long-press on a clip picks it up. It stays where it is, greyed, until it is dropped. */
    /**
     * O corte da faixa [trackId] sob o centro do clip segurado, se houver: dois clips encostados
     * (fim de um = início do outro, fora os que estão sendo levados) e o centro dentro do alcance do ímã.
     */
    private fun cutUnderCenter(trackId: Int, centerUs: Long, excludeIds: Set<Long>): Long? {
        if (!snapEnabled || pxPerSec <= 0f) return null
        val lane = tracks.firstOrNull { it.id == trackId } ?: return null
        val clips = lane.clips.filter { it.id !in excludeIds }.sortedBy { it.startUs }
        val tol = (pullPx / pxPerSec * 1e6f).toLong()
        var best: Long? = null
        var bestDist = tol
        for (i in 0 until clips.size - 1) {
            val cut = clips[i].endUs
            if (cut != clips[i + 1].startUs) continue
            val d = abs(cut - centerUs)
            if (d <= bestDist) { bestDist = d; best = cut }
        }
        return best
    }

    /** Metade da largura do shape compacto 16:9 do clip segurado, em µs (metade da duração se ele não encolhe). */
    private fun compactHalfUs(durationUs: Long, video: Boolean): Long {
        if (pxPerSec <= 0f) return durationUs / 2
        val dp = pullPx / 12f
        val laneHdp = (if (timelineCompact) (if (video) 40f else 32f) else (if (video) 54f else 46f)) * laneScale
        val compactW = (laneHdp - 6f) * dp * 16f / 9f
        val realW = durationUs / 1e6f * pxPerSec
        if (realW <= compactW) return durationUs / 2
        return (compactW / 2f / pxPerSec * 1e6f).toLong()
    }

    /** O centro do shape compacto como desenhado: embaixo do dedo, na posição relativa em que foi pego. */
    private fun shapeCenterUs(proposedStartUs: Long, durationUs: Long, video: Boolean): Long {
        val half = compactHalfUs(durationUs, video)
        return proposedStartUs + (heldGrabFrac * durationUs).toLong() + ((0.5f - heldGrabFrac) * 2 * half).toLong()
    }

    /**
     * Ímã do shape compacto: quem encosta nas bordas é o shape reduzido centrado no clip, não o clip
     * inteiro — assim ele encosta na linha branca sem pular, e ao soltar o clip encaixa de verdade.
     * Devolve o início de destino já encaixado, ou null se o clip não encolhe ou nada está perto.
     * [beatOffsets] são as batidas do clip segurado medidas do início dele.
     */
    private fun compactSnap(centerUs: Long, durationUs: Long, video: Boolean, excludeIds: Set<Long>, beatOffsets: List<Long>): Long? {
        if (!snapEnabled || pxPerSec <= 0f) return null
        val half = compactHalfUs(durationUs, video)
        if (half >= durationUs / 2) return null
        val pullUs = (pullPx / pxPerSec * 1e6f).toLong()
        // Pontos do shape: esquerda, direita e batidas (fração da largura -> deslocamento no clip).
        val points = ArrayList<Pair<Long, Long>>() // ponto no shape (µs do centro) -> deslocamento no clip
        points += -half to 0L
        points += half to durationUs
        for (b in beatOffsets) points += (centerUs - half + 2 * half * b / durationUs - centerUs) to b
        var bestDest: Long? = null
        var bestGuide: Long? = null
        var bestDist = pullUs
        fun consider(target: Long) {
            for ((point, offset) in points) {
                val d = abs(centerUs + point - target)
                if (d <= bestDist) { bestDist = d; bestGuide = target; bestDest = target - offset }
            }
        }
        consider(0L)
        consider(playheadUs)
        for (t in tracks) for (c in t.clips) if (c.id !in excludeIds) {
            consider(c.startUs)
            consider(c.endUs)
            for (b in c.beatTimes) consider(b)
        }
        for (m in markers) consider(m)
        val dest = bestDest ?: return null
        if (dest < 0L) return null
        guide(bestGuide)
        snapGuideMore = emptyList()
        return dest
    }

    fun moveStart(clipId: Long): Boolean {
        val l = locate(clipId) ?: return false
        if (l.trackId in lockedTracks) return false
        cutMarksHidden = true
        pause()
        moveOrig = l
        movingClipId = clipId
        selectedClipId = clipId
        multiSel = emptySet()
        retargetTransform()
        updateStill()
        return true
    }

    /**
     * The picked-up clip has travelled [deltaUs] sideways and the finger is over lane [laneKey]
     * (null: stay on its own lane). Video and audio clips stay on lanes of their own kind.
     */
    fun moveDrag(deltaUs: Long, laneKey: Int?, fingerUs: Long? = null) {
        if (groupOrig != null) { groupDrag(deltaUs, laneKey, fingerUs); return }
        val l = moveOrig ?: return
        if (fingerUs != null && l.clip.durationUs > 0L)
            heldGrabFrac = ((fingerUs - (l.clip.startUs + deltaUs)).toFloat() / l.clip.durationUs).coerceIn(0f, 1f)
        val video = tracks.first { it.id == l.trackId }.video
        // A caption stays on caption layers: its own, or another one it is dragged over.
        // An adjustment clip stays on adjustment layers, or opens a new one above the top.
        val target = when {
            l.clip.isCaption -> tracks.firstOrNull { it.id == laneKey && it.video && it.id !in lockedTracks }?.id
                ?: if (laneKey == NEW_VIDEO) NEW_VIDEO else l.trackId
            l.clip.isAdjustment -> tracks.firstOrNull { it.id == laneKey && it.video && it.id !in lockedTracks }?.id
                ?: if (laneKey == NEW_VIDEO) NEW_ADJUSTMENT else l.trackId
            laneKey == null -> l.trackId
            else -> targetLane(video, laneKey, l.clip.id)
        }
        // Centro sobre um corte da faixa: a linha branca acende no corte e soltar insere empurrando.
        // Uma camada de ajuste não insere: o centro dela gruda no corte de baixo pelo ímã.
        val cut = if ((target == V0 && v0Ripple) || l.clip.isAdjustment) null
            else cutUnderCenter(target, shapeCenterUs(l.clip.startUs + deltaUs, l.clip.durationUs, video), setOf(l.clip.id))
        if (cut != null) {
            guide(cut)
            if (drop?.insertCut != true || drop?.startUs != cut) hapticTick++
            drop = DropTarget(target, cut, l.clip.durationUs, pushFromUs = cut, pushUs = l.clip.durationUs, insertCut = true)
        } else {
            val want = l.clip.startUs + deltaUs
            // An adjustment clip has the magnet like any other — either end sticks to clip
            // edges and the playhead — and then lands on the frame grid, so an 8-frame layer
            // stays exactly 8 frames while still clicking onto the cut it belongs to.
            val dest = if (l.clip.isAdjustment) adjustmentSnap(want, l.clip.durationUs, l.clip.id)
                else compactSnap(shapeCenterUs(want, l.clip.durationUs, video), l.clip.durationUs, video, setOf(l.clip.id),
                l.clip.beatTimes.map { it - l.clip.startUs })
            drop = when {
                dest != null -> slot(target, dest, l.clip.durationUs, l.clip.id, preSnapped = dest)
                // Clip encolhido sem ímã no shape: nada de ímã pelas bordas reais, senão o shape pula.
                compactHalfUs(l.clip.durationUs, video) < l.clip.durationUs / 2 -> {
                    guide(null); slot(target, want, l.clip.durationUs, l.clip.id, preSnapped = want.coerceAtLeast(0L))
                }
                else -> slot(target, want, l.clip.durationUs, l.clip.id)
            }
        }
    }

    fun moveEnd() {
        if (groupOrig != null) { groupEnd(); return }
        val l = moveOrig ?: return
        val d = drop
        moveOrig = null
        movingClipId = null
        clearDrop()
        if (d == null) return
        val c = l.clip
        val v0 = tracks.first { it.id == V0 }.clips
        if (d.trackId == l.trackId && (if (l.trackId == V0 && v0Ripple) d.index == v0.indexOfFirst { it.id == c.id } else d.startUs == c.startUs)) return
        val video = tracks.first { it.id == l.trackId }.video
        var ts = withClip(c.id) { emptyList() }
        if (d.insertCut) {
            // Entra no corte: abre espaço empurrando (o áudio ligado aos empurrados acompanha).
            ts = insert(makeRoom(ts, d.trackId, d.startUs, c.durationUs), c, d.trackId, video, d.startUs)
            if (l.trackId == V0 && v0Ripple) ts = ripple(ts, c.endUs, -c.durationUs)
        } else if (d.trackId == V0 && v0Ripple) {
            ts = insertV0(ts, c, d.index)
            if (l.trackId != V0) ts = ripple(ts, v0.take(d.index).sumOf { it.durationUs }, c.durationUs)
        } else {
            ts = if (isGlued(d.trackId) && !c.isAdjustment) insert(pushed(ts, d, c.id), c, d.trackId, video, d.startUs)
                 else overwrite(ts, c, d.trackId, video, d.startUs)
            if (l.trackId == V0 && v0Ripple) ts = ripple(ts, c.endUs, -c.durationUs)
        }
        confirmTick++
        commit(ts)
        selectedClipId = c.id
    }

    // ---- mover vários clipes de uma vez ----------------------------------------------------------

    /** Os clipes marcados que andam juntos (por ordem de início), enquanto o grupo está levantado. */
    private var groupOrig by mutableStateOf<List<Located>?>(null)
    private var groupDelta = 0L
    private var lastGroupIndex = -2
    /** O clip segurado do grupo: ele pode trocar de faixa sozinho, os outros só andam na horizontal. */
    var groupPickedId by mutableStateOf<Long?>(null)
        private set
    /** A faixa para onde cada clip do grupo vai cair (clip → faixa; -1/-2: faixa nova). */
    var groupTargetTracks by mutableStateOf<Map<Long, Int>>(emptyMap())
        private set

    /** Quanto o grupo andaria se fosse solto agora (para desenhar o destino enquanto o dedo arrasta). */
    var groupShiftUs by mutableStateOf(0L)
        private set
    /** Centro do clip segurado sobre um corte: a faixa e o corte onde o grupo entra empurrando (null: não). */
    var groupInsertLane by mutableStateOf<Int?>(null)
        private set
    var groupInsertCutUs by mutableStateOf(0L)
        private set
    var groupInsertPushUs by mutableStateOf(0L)
        private set

    val groupMoving: Boolean get() = groupOrig != null

    /** O que soltar o grupo agora faz: quanto cada clipe anda de fato e, na V0 colada, em que corte o bloco entra (-1: nenhum). */
    private class GroupPlan(val shiftUs: Long, val v0Index: Int)

    private fun groupPlan(deltaUs: Long): GroupPlan {
        val g = groupOrig ?: return GroupPlan(0L, -1)
        val d = deltaUs.coerceAtLeast(-g.minOf { it.startUs })
        val sel = g.filter { it.trackId == V0 }
        if (!v0Ripple || sel.isEmpty()) return GroupPlan(d, -1)
        // V0 colada: os marcados nela viram um bloco que entra no corte mais próximo da sua ponta esquerda.
        val ids = sel.map { it.clip.id }.toSet()
        val rest = tracks.first { it.id == V0 }.clips.filter { it.id !in ids }.sortedBy { it.startUs }
        val first = sel.first()
        val want = (first.startUs + d).coerceAtLeast(0L)
        // A posição desejada medida na V0 sem os clipes que estão sendo levados.
        val t = want - sel.sumOf { (want - it.startUs).coerceIn(0L, it.clip.durationUs) }
        var at = 0L
        var index = rest.size
        for ((i, c) in rest.withIndex()) {
            if (t < at + c.durationUs / 2) { index = i; break }
            at += c.durationUs
        }
        val landing = rest.take(index).sumOf { it.durationUs }
        // As outras faixas andam o mesmo que o bloco, para continuarem alinhadas com ele.
        return GroupPlan(landing - first.startUs, index)
    }

    /** Segurar um clipe da seleção múltipla pega todos os marcados; segurar um clipe ligado pega o grupo dele. */
    fun groupMoveStart(clipId: Long): Boolean {
        val base: Set<Long> = if (clipId in multiSel) multiSel else setOf(clipId)
        val ls = withLinked(base).mapNotNull(::locate).filter { it.trackId !in lockedTracks }
        if (ls.size < 2 || ls.none { it.clip.id == clipId }) return false
        // Quem anda junto fica marcado: assim se vê o grupo e a barra com Link/Unlink aparece ao soltar.
        selectedClip(null)
        selectedGap = null
        multiSel = ls.map { it.clip.id }.toSet()
        cutMarksHidden = true
        pause()
        groupOrig = ls.sortedBy { it.startUs }
        groupPickedId = clipId
        groupTargetTracks = emptyMap()
        groupDelta = 0L
        groupShiftUs = 0L
        groupInsertLane = null
        groupInsertPushUs = 0L
        lastGroupIndex = groupPlan(0L).v0Index
        return true
    }
    private fun groupDrag(deltaUs: Long, laneKey: Int? = null, fingerUs: Long? = null) {
        val g = groupOrig ?: return
        // Vertical: os clips do mesmo tipo do segurado trocam de faixa junto com ele, mantendo a
        // distância entre as faixas (dois vídeos sobem juntos); os de outro tipo ficam (vídeo sobe, áudio fica).
        val picked = g.firstOrNull { it.clip.id == groupPickedId }
        if (picked != null && fingerUs != null && picked.clip.durationUs > 0L)
            heldGrabFrac = ((fingerUs - (picked.startUs + deltaUs)).toFloat() / picked.clip.durationUs).coerceIn(0f, 1f)
        if (picked != null && laneKey != null) {
            val pickedTrack = tracks.first { it.id == picked.trackId }
            val dest = when {
                picked.clip.isCaption -> tracks.firstOrNull { it.id == laneKey && it.video && it.id !in lockedTracks }?.id
                    ?: if (laneKey == NEW_VIDEO) NEW_VIDEO else picked.trackId
                picked.clip.isAdjustment -> tracks.firstOrNull { it.id == laneKey && it.video && it.id !in lockedTracks }?.id
                    ?: if (laneKey == NEW_VIDEO) NEW_ADJUSTMENT else picked.trackId
                else -> targetLane(pickedTrack.video, laneKey, picked.clip.id)
            }
            val kindLanes = tracks.filter { it.video == pickedTrack.video }
            val pickedIdx = kindLanes.indexOfFirst { it.id == picked.trackId }
            val destIdx = when (dest) {
                NEW_VIDEO, NEW_ADJUSTMENT -> -1
                NEW_AUDIO -> kindLanes.size
                else -> kindLanes.indexOfFirst { it.id == dest }
            }
            val steps = destIdx - pickedIdx
            groupTargetTracks = g.mapNotNull { l ->
                val lt = tracks.first { it.id == l.trackId }
                if (lt.video != pickedTrack.video) return@mapNotNull null
                val idx = kindLanes.indexOfFirst { it.id == l.trackId } + steps
                val d = when {
                    idx < 0 -> if (pickedTrack.adjustment) NEW_ADJUSTMENT else NEW_VIDEO
                    idx >= kindLanes.size -> when {
                        pickedTrack.adjustment -> kindLanes.last().id
                        pickedTrack.video -> V0
                        else -> NEW_AUDIO
                    }
                    else -> kindLanes[idx].id
                }
                l.clip.id to d
            }.toMap()
        }
        // V0 colada: o bloco entra em cortes e não há ímã; nos demais casos o ímã puxa pelas pontas dos clipes marcados.
        val snapped = if (v0Ripple && g.any { it.trackId == V0 }) { guide(null); deltaUs } else groupSnap(g, deltaUs)
        // A group carrying an adjustment clip lands it on the frame grid.
        val delta = g.firstOrNull { it.clip.isAdjustment }?.let { adj ->
            frameGrid().snap((adj.startUs + snapped).coerceAtLeast(0L)) - adj.startUs
        } ?: snapped
        groupDelta = delta
        val p = groupPlan(delta)
        groupShiftUs = p.shiftUs
        if (p.v0Index != lastGroupIndex) { lastGroupIndex = p.v0Index; hapticTick++ }
        // Centro do clip segurado sobre um corte da faixa de destino: entra no corte empurrando,
        // em vez de sobrescrever; o resto do grupo (o áudio ligado) anda o mesmo tanto.
        // Segurando uma camada de ajuste não insere: o centro dela gruda no corte pelo ímã
        // do groupSnap, como no arrasto simples.
        groupInsertLane = null
        groupInsertPushUs = 0L
        if (picked != null && !picked.clip.isAdjustment && !(v0Ripple && g.any { it.trackId == V0 })) {
            val destLane = groupTargetTracks[picked.clip.id] ?: picked.trackId
            if (destLane >= 0) {
                val center = shapeCenterUs(picked.startUs + deltaUs, picked.clip.durationUs, tracks.first { it.id == picked.trackId }.video)
                val cut = cutUnderCenter(destLane, center, g.map { it.clip.id }.toSet())
                if (cut != null) {
                    if (groupInsertCutUs != cut) hapticTick++
                    groupInsertLane = destLane
                    groupInsertCutUs = cut
                    val onLane = g.filter { (groupTargetTracks[it.clip.id] ?: it.trackId) == destLane }
                    groupInsertPushUs = onLane.maxOf { it.clip.endUs } - onLane.minOf { it.startUs }
                    groupShiftUs = if (picked.clip.isAdjustment) frameGrid().snap(cut) - picked.startUs else cut - picked.startUs
                    groupDelta = groupShiftUs
                    guide(cut)
                } else {
                    // Ímã do shape compacto do clip segurado, como no clip único.
                    val pickedVideo = tracks.first { it.id == picked.trackId }.video
                    val dest = if (picked.clip.isAdjustment) null
                        else compactSnap(shapeCenterUs(picked.startUs + deltaUs, picked.clip.durationUs, pickedVideo),
                        picked.clip.durationUs, pickedVideo, g.map { it.clip.id }.toSet(),
                        picked.clip.beatTimes.map { it - picked.clip.startUs })
                    if (dest != null) {
                        groupShiftUs = if (picked.clip.isAdjustment) frameGrid().snap(dest) - picked.startUs else dest - picked.startUs
                        groupDelta = groupShiftUs
                    }
                }
            }
        }
    }

    /** Puxa o deslocamento do grupo para uma borda próxima, por qualquer ponta (início, fim, batida) de um clipe marcado. */
    private fun groupSnap(g: List<Located>, deltaUs: Long): Long {
        if (!snapEnabled || pxPerSec <= 0f) { guide(null); return deltaUs }
        val ids = g.map { it.clip.id }.toSet()
        val floor = -g.minOf { it.startUs }
        // As pontas do grupo, onde estavam quando foi levantado.
        val parts = ArrayList<Long>()
        for (l in g) {
            parts += l.startUs; parts += l.clip.endUs; parts += l.clip.beatTimes
            // O centro de uma camada de ajuste gruda no corte de baixo, como no arrasto simples.
            if (l.clip.isAdjustment) parts += l.startUs + l.clip.durationUs / 2
        }
        var best = deltaUs
        var bestEdge: Long? = null
        var bestDistance = (pullPx / pxPerSec * 1e6f).toLong()
        val edges = ArrayList<Long>()
        fun consider(edge: Long) {
            edges += edge
            for (p in parts) {
                val candidate = edge - p
                val d = abs(candidate - deltaUs)
                if (candidate >= floor && d < bestDistance) { bestDistance = d; best = candidate; bestEdge = edge }
            }
        }
        consider(0L)
        consider(playheadUs)
        for (t in tracks) for (c in t.clips) if (c.id !in ids) {
            consider(c.startUs)
            consider(c.endUs)
            for (b in c.beatTimes) consider(b)
        }
        for (m in markers) consider(m)
        guide(bestEdge)
        if (bestEdge != null) {
            // As outras pontas que também encostaram em alguma borda ganham a sua linha.
            val tol = (1_000_000f / pxPerSec).toLong().coerceAtLeast(500L)
            snapGuideMore = parts.mapNotNull { part -> edges.firstOrNull { abs(it - (part + best)) <= tol } }.distinct().filter { it != bestEdge }
        }
        return best
    }

    private fun groupEnd() {
        val g = groupOrig ?: return
        val plan = groupPlan(groupDelta)
        val targetTracks = groupTargetTracks
        val insertLane = groupInsertLane
        val insertCut = groupInsertCutUs
        val insertPush = groupInsertPushUs
        groupOrig = null
        groupPickedId = null
        groupTargetTracks = emptyMap()
        groupShiftUs = 0L
        groupInsertLane = null
        groupInsertPushUs = 0L
        guide(null)
        cutMarksHidden = false
        // 1. Tira os clipes do grupo de onde estão.
        val ids = g.map { it.clip.id }.toSet()
        var ts = tracks.map { t -> if (t.clips.none { it.id in ids }) t else t.copy(clips = t.clips.filter { it.id !in ids }) }
        // Inserção no corte: abre o espaço uma vez, empurrando (o áudio ligado aos empurrados acompanha).
        if (insertLane != null) ts = makeRoom(ts, insertLane, insertCut, insertPush)
        // 2. V0 colada: o bloco entra no corte escolhido.
        if (plan.v0Index >= 0) {
            var index = plan.v0Index
            for (l in g.filter { it.trackId == V0 && (targetTracks[it.clip.id] ?: V0) == V0 }) ts = insertV0(ts, l.clip, index++)
        }
        // 3. Os demais, deslocados: colada empurra, livre sobrescreve. Quem trocou de faixa cai na nova;
        //    vários para a mesma faixa nova dividem a faixa criada pelo primeiro.
        val created = HashMap<Int, Int>()
        for (l in g.filter { !(plan.v0Index >= 0 && it.trackId == V0 && (targetTracks[it.clip.id] ?: V0) == V0) }) {
            val c = l.clip
            val to = (l.startUs + plan.shiftUs).coerceAtLeast(0L)
            val video = tracks.first { it.id == l.trackId }.video
            val dest0 = targetTracks[l.clip.id] ?: l.trackId
            val dest = if (dest0 < 0) created[dest0] ?: dest0 else dest0
            val beforeIds = ts.map { it.id }.toSet()
            ts = when {
                insertLane != null -> insert(ts, c, dest, video, to)
                dest == V0 && v0Ripple && l.trackId != V0 -> insertV0(ts, c, ts.first { it.id == V0 }.clips.count { it.endUs <= to })
                isGlued(dest) && !c.isAdjustment -> insert(pushed(ts, DropTarget(dest, to, c.durationUs, pushFromUs = to, pushUs = c.durationUs), null), c, dest, video, to)
                else -> overwrite(ts, c, dest, video, to)
            }
            if (dest0 < 0 && dest0 !in created) ts.firstOrNull { it.id !in beforeIds }?.let { created[dest0] = it.id }
        }
        if (ts == tracks) return
        confirmTick++
        commit(ts)
    }

    // ---- ligar clipes (link) ----------------------------------------------------------------------

    /** Os grupos de clipes ligados (grupo → quantos): só valem os que têm ao menos dois clipes. */
    val linkGroups: Map<Long, Int>
        get() {
            var any = false
            for (t in tracks) for (c in t.clips) if (c.link != 0L) { any = true; break }
            if (!any) return emptyMap()
            return tracks.flatMap { it.clips }.filter { it.link != 0L }.groupingBy { it.link }.eachCount().filterValues { it >= 2 }
        }

    /** O clipe selecionado está ligado a outros. */
    val selectedLinked: Boolean
        get() {
            val c = selectedClipId?.let(::locate)?.clip ?: return false
            return c.link != 0L && c.link in linkGroups
        }

    /** [ids] mais todos os clipes ligados a algum deles. */
    private fun withLinked(ids: Set<Long>): Set<Long> {
        val links = ids.mapNotNull { locate(it)?.clip?.link }.filter { it != 0L }.toSet()
        if (links.isEmpty()) return ids
        return ids + tracks.flatMap { it.clips }.filter { it.link in links }.map { it.id }
    }

    /** Liga os clipes da seleção múltipla num só grupo; os grupos que já tinham algum deles se juntam ao novo. */
    fun linkSelected() {
        val ids = multiSel
        if (ids.size < 2) return
        val touched = ids.mapNotNull { locate(it)?.clip?.link }.filter { it != 0L }.toSet()
        val fresh = nextClipId++
        confirmTick++
        commit(tracks.map { t ->
            t.copy(clips = t.clips.map { c -> if (c.id in ids || (c.link != 0L && c.link in touched)) c.copy(link = fresh) else c })
        })
    }

    /** Desfaz o grupo de cada clipe marcado: todos os que estavam ligados a eles ficam soltos. */
    fun unlinkSelected() {
        val ids = if (multiSel.isNotEmpty()) multiSel else listOfNotNull(selectedClipId).toSet()
        val touched = ids.mapNotNull { locate(it)?.clip?.link }.filter { it != 0L }.toSet()
        if (touched.isEmpty()) return
        confirmTick++
        commit(tracks.map { t ->
            t.copy(clips = t.clips.map { c -> if (c.link in touched) c.copy(link = 0L) else c })
        })
    }

    override fun onCleared() {
        layers.values.forEach { it.release() }
        still.release()
        scrub.release()
        proxyBuilder.release()
        scopes.release()
        GradeGl.scopeSink = null
        saver.close()
    }
}

/** A fold across the window: half open or flat, along the width (tabletop) or the height, and where it is in window pixels. */
data class Fold(val halfOpen: Boolean, val horizontal: Boolean, val top: Int, val bottom: Int)
