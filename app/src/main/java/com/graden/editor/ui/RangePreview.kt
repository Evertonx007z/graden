@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.graden.editor.ui

// Pré-renderizar trecho: a seleção na timeline, o render rápido (sem áudio) e o player.

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import com.graden.editor.EditorViewModel
import com.graden.editor.export.Compositor
import com.graden.editor.export.ExportProject
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** A grade de quadros do projeto, a mesma da exportação (29,97 é 30000/1001). */
private class FrameGrid(fps: Float) {
    private val ntsc = fps % 1f != 0f && kotlin.math.abs(fps * 1.001f - (fps * 1.001f).roundToInt()) < 0.01f
    private val num: Long = if (ntsc) (fps * 1.001f).roundToInt() * 1000L else (fps * 1000f).roundToInt().toLong()
    private val den: Long = if (ntsc) 1001L else 1000L
    fun us(n: Long): Long = n * 1_000_000L * den / num
    fun frame(us: Long): Long = (us.toDouble() * num / (den * 1_000_000.0)).roundToLong()
    fun snap(us: Long): Long = us(frame(us))
    /** O quadro que o player mostra na posição [ms]. */
    fun frameAtMs(ms: Long): Int = ((ms + 2) * num / (den * 1000L)).toInt()
}

internal object RangePreview {
    /** As duas pontas da seleção, em microssegundos na timeline. */
    var a by mutableStateOf<Long?>(null)
    var b by mutableStateOf<Long?>(null)
    var creating by mutableStateOf(false)
    /** Verdadeiro enquanto renderiza ou enquanto o player está aberto. */
    var busy by mutableStateOf(false)
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var file by mutableStateOf<File?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var firstFrame = 0L
        private set
    var frames = 0
        private set

    @Volatile private var cancelled = false
    private var projectId: String? = null

    fun clear() { a = null; b = null; creating = false }

    /** A seleção de um projeto não passa para outro. */
    fun keepFor(id: String?) {
        if (id != projectId) { clear(); projectId = id }
    }

    fun start(context: Context, vm: EditorViewModel, fromUs: Long, toUs: Long) {
        if (busy) return
        val grid = FrameGrid(vm.fps)
        val total = ((vm.totalUs * vm.fps) / 1_000_000.0).toLong()
        val first = grid.frame(fromUs)
        val last = grid.frame(toUs).coerceAtMost(total)
        if (last <= first) return
        cancelled = false
        progress = 0f; file = null; error = null
        firstFrame = first
        frames = (last - first).toInt()
        busy = true
        // O editor solta os decodificadores, como na exportação.
        vm.exportOpen = true
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        try {
            val project = vm.exportProject("Rec.709 Gamma 2.4")
            val out = File(app.cacheDir, "preview.mp4")
            Thread({
                var failure: String? = null
                try {
                    render(app, project, grid, first, last, out) { p -> main.post { progress = p } }
                } catch (e: Throwable) {
                    android.util.Log.e("RangePreview", "falhou", e)
                    failure = e.message ?: e.javaClass.simpleName
                }
                main.post {
                    if (cancelled) close(vm)
                    else if (failure != null) error = failure
                    else file = out
                }
            }, "range-preview").start()
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        }
    }

    fun cancel() { cancelled = true }

    fun close(vm: EditorViewModel) {
        file = null; error = null
        vm.exportOpen = false
        busy = false
    }

    /** Desenha os quadros [first] até antes de [last] com o mesmo Compositor da exportação, em 480p. */
    private fun render(
        context: Context, project: ExportProject, grid: FrameGrid, first: Long, last: Long, out: File, onProgress: (Float) -> Unit,
    ) {
        out.delete()
        val scale = (480f / minOf(project.meta.width, project.meta.height)).coerceAtMost(1f)
        val w = ((project.meta.width * scale).toInt() / 16 * 16).coerceAtLeast(16)
        val h = ((project.meta.height * scale).toInt() / 16 * 16).coerceAtLeast(16)
        var comp: Compositor? = null
        var codec: MediaCodec? = null
        var input: Surface? = null
        var muxer: MediaMuxer? = null
        var started = false
        try {
            val compositor = Compositor(context, project, w, h)
            comp = compositor
            val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setFloat(MediaFormat.KEY_FRAME_RATE, project.meta.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            val encoder = MediaCodec.createEncoderByType("video/avc")
            codec = encoder
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            input = surface
            encoder.start()
            compositor.start(surface)
            val mux = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux
            val info = MediaCodec.BufferInfo()
            var track = -1

            fun drain(end: Boolean) {
                var idle = 0
                while (true) {
                    val o = encoder.dequeueOutputBuffer(info, if (end) 10_000L else 0L)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!end) return
                        if (++idle > 1000) throw IllegalStateException("O encoder parou de responder")
                        continue
                    }
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = mux.addTrack(encoder.outputFormat)
                        mux.start()
                        started = true
                        continue
                    }
                    if (o < 0) continue
                    val buffer = encoder.getOutputBuffer(o)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && started) mux.writeSampleData(track, buffer, info)
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    encoder.releaseOutputBuffer(o, false)
                    if (eos) return
                }
            }

            for (n in first until last) {
                if (cancelled) return
                val us = grid.us(n)
                compositor.render(us, (us - grid.us(first)) * 1000L)
                drain(false)
                if ((n - first) % 10 == 0L) onProgress((n - first).toFloat() / (last - first))
            }
            encoder.signalEndOfInputStream()
            drain(true)
        } finally {
            comp?.release()
            codec?.let { runCatching { it.stop() }; it.release() }
            input?.release()
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }
}

private val RangeBlue = Color(0xFF8AA8FF)

/** A seleção desenhada por cima da timeline, com as alças e o botão de pré-renderizar. */
@Composable
internal fun RangeOverlay(vm: EditorViewModel) {
    val context = LocalContext.current
    LaunchedEffect(vm.projectId) { RangePreview.keepFor(vm.projectId) }
    val a = RangePreview.a
    val b = RangePreview.b
    val raw = remember { DoubleArray(1) }

    fun moved(dx: Float): Long {
        raw[0] = (raw[0] + dx / vm.pxPerSec * 1_000_000.0).coerceIn(0.0, vm.totalUs.toDouble())
        return FrameGrid(vm.fps).snap(raw[0].toLong())
    }

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val width = constraints.maxWidth.toFloat()
        val rulerH = if (vm.timelineCompact) 26.dp else 34.dp
        fun xOf(us: Long): Float = width / 2 + (us - vm.playheadUs) / 1_000_000f * vm.pxPerSec

        if (a != null && b != null) {
            Canvas(Modifier.fillMaxSize()) {
                val left = 46.dp.toPx() // os cabeçalhos das faixas ficam livres
                val x0 = xOf(minOf(a, b)).coerceIn(left, size.width.coerceAtLeast(left))
                val x1 = xOf(maxOf(a, b)).coerceIn(left, size.width.coerceAtLeast(left))
                drawRect(RangeBlue.copy(alpha = 0.18f), Offset(x0, 0f), Size(x1 - x0, size.height))
                for (x in listOf(xOf(a), xOf(b))) if (x >= left) drawLine(RangeBlue, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
            }
        }

        // Sem seleção: a alça no playhead. Puxe para um lado para criar o trecho.
        if (vm.totalUs > 0L && (a == null || b == null || RangePreview.creating)) {
            RangeHandle(
                Modifier.align(Alignment.BottomCenter),
                onStart = {
                    vm.pause()
                    raw[0] = vm.playheadUs.toDouble()
                    val at = FrameGrid(vm.fps).snap(vm.playheadUs)
                    RangePreview.creating = true
                    RangePreview.a = at
                    RangePreview.b = at
                },
                onDrag = { dx -> RangePreview.b = moved(dx) },
                onEnd = {
                    RangePreview.creating = false
                    if (RangePreview.a == RangePreview.b) RangePreview.clear()
                },
            )
        }

        if (a != null && b != null && !RangePreview.creating) {
            for (isA in listOf(true, false)) {
                RangeHandle(
                    Modifier.align(Alignment.BottomStart).offset {
                        val us = (if (isA) RangePreview.a else RangePreview.b) ?: 0L
                        val x = xOf(us)
                        IntOffset(if (x < 46.dp.toPx()) -10_000 else (x - 16.dp.toPx()).roundToInt(), 0)
                    },
                    onStart = { vm.pause(); raw[0] = ((if (isA) RangePreview.a else RangePreview.b) ?: 0L).toDouble() },
                    onDrag = { dx -> if (isA) RangePreview.a = moved(dx) else RangePreview.b = moved(dx) },
                    onEnd = {},
                )
            }
            val from = minOf(a, b)
            val to = maxOf(a, b)
            Row(
                Modifier.align(Alignment.TopEnd).padding(top = rulerH + 4.dp, end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                RangeChip("Pré-renderizar %.1f s".format((to - from) / 1_000_000.0), Palette.Accent) {
                    vm.pause()
                    RangePreview.start(context, vm, from, to)
                }
                RangeChip("✕", Color(0xFF34353E)) { RangePreview.clear() }
            }
        }
    }

    if (RangePreview.busy) RangeDialog(vm)
}

@Composable
private fun RangeHandle(modifier: Modifier, onStart: () -> Unit, onDrag: (Float) -> Unit, onEnd: () -> Unit) {
    val start by rememberUpdatedState(onStart)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onEnd)
    Box(
        modifier.size(32.dp, 44.dp).pointerInput(Unit) {
            detectHorizontalDragGestures(onDragStart = { start() }, onDragEnd = { end() }, onDragCancel = { end() }) { change, dx ->
                change.consume()
                drag(dx)
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(12.dp, 32.dp).background(RangeBlue, RoundedCornerShape(6.dp)))
    }
}

@Composable
private fun RangeChip(text: String, color: Color, onClick: () -> Unit) {
    Box(Modifier.background(color, RoundedCornerShape(50)).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp)) {
        Text(text, color = Color.White, fontSize = 12.sp)
    }
}

@Composable
private fun RangeDialog(vm: EditorViewModel) {
    val file = RangePreview.file
    val error = RangePreview.error
    Dialog(
        onDismissRequest = { if (file == null && error == null) RangePreview.cancel() else RangePreview.close(vm) },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(), contentAlignment = Alignment.Center) {
            when {
                error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Não deu para pré-renderizar: $error", color = Color.White, modifier = Modifier.padding(16.dp))
                    TextButton(onClick = { RangePreview.close(vm) }) { Text("Fechar") }
                }
                file != null -> RangePlayer(vm, file)
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Pré-renderizando… ${(RangePreview.progress * 100).toInt()}%", color = Color.White)
                    TextButton(onClick = { RangePreview.cancel() }) { Text("Cancelar") }
                }
            }
        }
    }
}

@Composable
private fun RangePlayer(vm: EditorViewModel, file: File) {
    val context = LocalContext.current
    val grid = remember { FrameGrid(vm.fps) }
    val player = remember(file) {
        ExoPlayer.Builder(context).build().apply {
            setSeekParameters(SeekParameters.EXACT)
            repeatMode = Player.REPEAT_MODE_ONE
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    var frame by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf(true) }
    var slow by remember { mutableStateOf(false) }
    val lastFrame = (RangePreview.frames - 1).coerceAtLeast(0)

    LaunchedEffect(player) {
        while (true) {
            frame = grid.frameAtMs(player.currentPosition).coerceIn(0, lastFrame)
            playing = player.playWhenReady
            delay(30)
        }
    }

    fun step(d: Int) {
        player.pause()
        playing = false
        frame = (frame + d).coerceIn(0, lastFrame)
        player.seekTo(((grid.us(frame.toLong()) - 100L) / 1000L).coerceAtLeast(0L))
    }

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        AndroidView(
            factory = { PlayerView(it).apply { useController = false; this.player = player } },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        Text(vm.tc(grid.us(RangePreview.firstFrame + frame)), color = Color.White, fontSize = 13.sp)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(onClick = { step(-1) }) { Text("◀ quadro") }
            TextButton(onClick = { if (playing) player.pause() else player.play() }) { Text(if (playing) "Pausar" else "Tocar") }
            TextButton(onClick = { step(1) }) { Text("quadro ▶") }
            TextButton(onClick = { slow = !slow; player.setPlaybackSpeed(if (slow) 0.25f else 1f) }) { Text(if (slow) "Velocidade 1×" else "Velocidade 0,25×") }
            TextButton(onClick = {
                val at = grid.us(RangePreview.firstFrame + frame)
                player.pause()
                RangePreview.close(vm)
                vm.seek(at)
            }) { Text("Ver na timeline") }
            TextButton(onClick = { RangePreview.close(vm) }) { Text("Fechar") }
        }
    }
}
