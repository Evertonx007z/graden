@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.graden.editor.ui

// Pré-renderizar trecho: a seleção na timeline, o render rápido (com áudio) e o player.

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.graden.editor.EditorViewModel
import com.graden.editor.export.AudioSamples
import com.graden.editor.export.Compositor
import com.graden.editor.export.ExportFolder
import com.graden.editor.export.ExportProject
import com.graden.editor.export.mixAudio
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A grade de quadros do projeto, a mesma da exportação (29,97 é 30000/1001). */
private class FrameGrid(fps: Float) {
    private val ntsc = fps % 1f != 0f && kotlin.math.abs(fps * 1.001f - (fps * 1.001f).roundToInt()) < 0.01f
    private val num: Long = if (ntsc) (fps * 1.001f).roundToInt() * 1000L else (fps * 1000f).roundToInt().toLong()
    private val den: Long = if (ntsc) 1001L else 1000L
    fun us(n: Long): Long = n * 1_000_000L * den / num
    fun frame(us: Long): Long = (us.toDouble() * num / (den * 1_000_000.0)).roundToLong()
    fun snap(us: Long): Long = us(frame(us))
    /** O primeiro quadro em [t] ou depois: é a partir dele que um clipe que começa em [t] aparece na exportação. */
    fun firstAt(t: Long): Long {
        var n = (t.toDouble() * num / (den * 1_000_000.0)).toLong()
        while (us(n) < t) n++
        return n
    }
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
    /** O último quadro desenhado, para a tela de progresso. */
    var thumb by mutableStateOf<Bitmap?>(null)
        private set
    /** Formato do vídeo pré-renderizado, para o player. */
    var aspect = 16f / 9f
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
        val first = grid.firstAt(fromUs)
        val last = grid.firstAt(toUs).coerceAtMost(total)
        if (last <= first) return
        cancelled = false
        progress = 0f; file = null; error = null; thumb = null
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
                    render(app, project, grid, first, last, out) { p, picture -> main.post { progress = p; thumb = picture } }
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
        file = null; error = null; thumb = null
        vm.exportOpen = false
        busy = false
    }

    /** Desenha os quadros [first] até antes de [last] com o mesmo Compositor da exportação, em 480p. */
    private fun render(
        context: Context, project: ExportProject, grid: FrameGrid, first: Long, last: Long, out: File, onProgress: (Float, Bitmap) -> Unit,
    ) {
        out.delete()
        val scale = (480f / minOf(project.meta.width, project.meta.height)).coerceAtMost(1f)
        val w = ((project.meta.width * scale).toInt() / 16 * 16).coerceAtLeast(16)
        val h = ((project.meta.height * scale).toInt() / 16 * 16).coerceAtLeast(16)
        aspect = w.toFloat() / h
        var comp: Compositor? = null
        var codec: MediaCodec? = null
        var input: Surface? = null
        var muxer: MediaMuxer? = null
        var started = false
        var samples: AudioSamples? = null
        val audioFile = File(context.cacheDir, "preview-audio.bin")
        try {
            // O som do trecho é misturado primeiro, com o mesmo misturador da exportação.
            val audioFormat = mixAudio(
                context, project, 192_000, 48_000, null, audioFile,
                progress = {}, cancelled = { cancelled },
                fromUs = grid.us(first), toUs = grid.us(last),
            )
            if (cancelled) return
            if (audioFormat != null) samples = AudioSamples(audioFile).also { it.next() }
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
            var audioTrack = -1
            val audioBuffer = ByteBuffer.allocateDirect(64 * 1024)
            val audioInfo = MediaCodec.BufferInfo()
            var lastAudioUs = -1L

            /** Grava o som até [untilUs], intercalado com a imagem. */
            fun writeAudio(untilUs: Long) {
                val s = samples ?: return
                // Long.MAX_VALUE marca o fim do arquivo de som.
                while (started && s.timeUs != Long.MAX_VALUE && s.timeUs <= untilUs) {
                    audioBuffer.clear()
                    audioBuffer.put(s.data)
                    audioBuffer.flip()
                    // Cada amostra precisa de um tempo maior que o da anterior (alguns aparelhos fecham o app se não).
                    lastAudioUs = maxOf(s.timeUs, lastAudioUs + 1)
                    audioInfo.set(0, s.data.size, lastAudioUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    mux.writeSampleData(audioTrack, audioBuffer, audioInfo)
                    if (!s.next()) break
                }
            }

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
                        if (audioFormat != null) audioTrack = mux.addTrack(audioFormat)
                        mux.start()
                        started = true
                        continue
                    }
                    if (o < 0) continue
                    val buffer = encoder.getOutputBuffer(o)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && started) {
                        mux.writeSampleData(track, buffer, info)
                        writeAudio(info.presentationTimeUs)
                    }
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
                if ((n - first) % 15 == 0L) onProgress((n - first).toFloat() / (last - first), compositor.preview())
            }
            encoder.signalEndOfInputStream()
            drain(true)
            writeAudio(Long.MAX_VALUE - 1) // o resto do som
        } finally {
            samples?.close()
            audioFile.delete()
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

    val haptics = LocalHapticFeedback.current
    var held by remember { mutableStateOf<Long?>(null) } // onde o ímã está segurando a alça

    /** Cola [t] na ponta mais próxima, com um toque de vibração; longe de todas, encaixa no quadro. */
    fun magnet(t: Long, withPlayhead: Boolean = true): Long {
        val edge = nearestEdge(vm, t, withPlayhead)
        if (edge != null && edge != held) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        held = edge
        return edge ?: FrameGrid(vm.fps).snap(t)
    }

    // A posição do dedo fica separada da posição colada, para a alça soltar quando o dedo se afasta.
    fun moved(dx: Float): Long {
        raw[0] = (raw[0] + dx / vm.pxPerSec * 1_000_000.0).coerceIn(0.0, vm.totalUs.toDouble())
        return magnet(raw[0].toLong())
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
                // A linha branca do ímã, como a que aparece ao mover um clipe.
                held?.let { val x = xOf(it); if (x >= left) drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 1.2f.dp.toPx()) }
            }
        }

        // Sem seleção: a alça no playhead. Puxe para um lado para criar o trecho.
        if (vm.totalUs > 0L && (a == null || b == null || RangePreview.creating)) {
            RangeHandle(
                Modifier.align(Alignment.BottomCenter),
                onStart = {
                    vm.pause()
                    raw[0] = vm.playheadUs.toDouble()
                    val at = magnet(vm.playheadUs, withPlayhead = false)
                    RangePreview.creating = true
                    RangePreview.a = at
                    RangePreview.b = at
                },
                onDrag = { dx -> RangePreview.b = moved(dx) },
                onEnd = {
                    RangePreview.creating = false
                    held = null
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
                    onEnd = { held = null },
                )
            }
            val from = minOf(a, b)
            val to = maxOf(a, b)
            RangeBar(
                "%.1f s".format((to - from) / 1_000_000.0),
                Modifier.align(Alignment.TopEnd).padding(top = rulerH + 4.dp, end = 8.dp),
                onRender = { vm.pause(); RangePreview.start(context, vm, from, to) },
                onClose = { RangePreview.clear() },
            )
        }
    }

}

/** A ponta de clipe, batida, bandeira ou playhead ao alcance do ímã; nulo se não há ou se o ímã está desligado. */
private fun nearestEdge(vm: EditorViewModel, t: Long, withPlayhead: Boolean): Long? {
    if (!vm.snapEnabled || vm.pxPerSec <= 0f) return null
    // O alcance é 3 vezes o dos clipes, para a alça grudar com mais facilidade.
    val reach = (vm.snapPx * 3f / vm.pxPerSec * 1_000_000f).toLong()
    val edges = ArrayList<Long>()
    edges.add(0L)
    if (withPlayhead) edges.add(vm.playheadUs)
    for (track in vm.tracks) for (c in track.clips) {
        edges.add(c.startUs)
        edges.add(c.endUs)
        edges.addAll(c.beatTimes)
    }
    edges.addAll(vm.markers)
    return edges.filter { kotlin.math.abs(it - t) < reach }.minByOrNull { kotlin.math.abs(it - t) }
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

/** Tela de progresso, no mesmo desenho da janela "Importing". */
@Composable
internal fun RangeProgress(vm: EditorViewModel) {
    if (!RangePreview.busy || RangePreview.file != null) return
    val error = RangePreview.error
    val leave = { if (error == null) RangePreview.cancel() else RangePreview.close(vm) }
    BackHandler { leave() }
    val progress = RangePreview.progress
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color(0xD9000000)).pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) {
        // Com o celular deitado o cartão fica mais estreito, para caber na altura.
        val cardW = minOf(maxWidth - 44.dp, (maxHeight - 190.dp).coerceAtLeast(120.dp) * (16f / 9f) + 44.dp, 440.dp)
        Column(
            Modifier.width(cardW).clip(RoundedCornerShape(28.dp)).background(Kit.Sheet)
                .border(1.dp, Kit.Hair, RoundedCornerShape(28.dp)).padding(22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (error == null) "Pré-renderizando" else "Não deu certo", color = Kit.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text("Trecho de %.1f s".format(RangePreview.frames / vm.fps), color = Kit.Dim, fontSize = 13.sp)
                }
                Icon(
                    Lucide.X, "Cancelar", tint = Palette.TextDim,
                    modifier = Modifier.size(40.dp).clip(CircleShape).background(Kit.Raised).clickable { leave() }.padding(10.dp),
                )
            }
            Spacer(Modifier.height(14.dp))
            if (error != null) Text(error, color = Kit.Bad, fontSize = 13.sp)
            else {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(20.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                    RangePreview.thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    Box(Modifier.fillMaxSize().background(Color(0x73000000)))
                    CircularProgressIndicator(
                        progress = { progress }, modifier = Modifier.size(84.dp), color = Palette.Accent,
                        trackColor = Color(0x33FFFFFF), strokeWidth = 5.dp,
                    )
                    Text("${(progress * 100).toInt()}%", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(16.dp))
                Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(Kit.Raised)) {
                    Box(Modifier.fillMaxWidth(progress).height(8.dp).clip(CircleShape).background(Kit.Primary))
                }
                Spacer(Modifier.height(10.dp))
                Text("Mantenha o Graden aberto enquanto o trecho fica pronto.", color = Kit.Dim, fontSize = 12.sp)
            }
        }
    }
}

/** O player do trecho, no mesmo desenho da tela cheia do editor. */
@Composable
internal fun RangePlayer(vm: EditorViewModel) {
    val file = RangePreview.file ?: return
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    BackHandler { RangePreview.close(vm) }
    // Esconde as barras do sistema, como a tela cheia do editor.
    DisposableEffect(Unit) {
        val act = generateSequence(view.context) { (it as? android.content.ContextWrapper)?.baseContext }.filterIsInstance<android.app.Activity>().firstOrNull()
        act?.window?.let { w ->
            val c = androidx.core.view.WindowCompat.getInsetsController(w, w.decorView)
            c.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        (act as? com.graden.editor.MainActivity)?.fullPlayer = true
        onDispose { (act as? com.graden.editor.MainActivity)?.let { it.fullPlayer = false; it.restoreBars() } }
    }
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
    var controls by remember { mutableStateOf(true) }
    var poke by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var savedIn by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val lastFrame = (RangePreview.frames - 1).coerceAtLeast(0)

    LaunchedEffect(player) {
        while (true) {
            frame = grid.frameAtMs(player.currentPosition).coerceIn(0, lastFrame)
            playing = player.playWhenReady
            delay(30)
        }
    }
    LaunchedEffect(controls, playing, poke) { if (controls && playing) { delay(3000); controls = false } }

    fun goTo(i: Int) {
        player.pause()
        playing = false
        frame = i.coerceIn(0, lastFrame)
        player.seekTo(((grid.us(frame.toLong()) - 100L) / 1000L).coerceAtLeast(0L))
        poke++
    }
    fun toggle() {
        if (player.playWhenReady) player.pause() else player.play()
        playing = player.playWhenReady
        poke++
    }
    fun save() {
        if (saving || savedIn != null) return
        saving = true; saveError = null
        val app = context.applicationContext
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { saveToPhone(app, file) } }
            saving = false
            savedIn = result.getOrNull()
            saveError = result.exceptionOrNull()?.message
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).clipToBounds()) {
        val k = DeckUnit(maxWidth.coerceAtMost(440.dp) / 400f, LocalDensity.current)
        val side = maxWidth > maxHeight
        AndroidView(
            factory = { TextureView(it).also { tv -> player.setVideoTextureView(tv) } },
            modifier = Modifier.align(Alignment.Center).aspectRatio(RangePreview.aspect),
        )
        Box(Modifier.fillMaxSize().pointerInput(Unit) {
            detectTapGestures(onTap = { controls = !controls; poke++ }, onDoubleTap = { toggle() })
        })
        AnimatedVisibility(controls, Modifier.fillMaxSize(), enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize()) {
                val play: @Composable () -> Unit = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DeckButton(Lucide.FrameBack, "Voltar um quadro", k) { goTo(frame - 1) }
                        Spacer(Modifier.width(10.dp))
                        PlayKey(playing, 56.dp) { toggle() }
                        Spacer(Modifier.width(10.dp))
                        DeckButton(Lucide.FrameForward, "Avançar um quadro", k) { goTo(frame + 1) }
                    }
                }
                val saveButton: @Composable () -> Unit = {
                    Row(
                        Modifier.height(42.dp).raised(RoundedCornerShape(13.dp)).clickable { save() }.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (savedIn != null) Lucide.Check else Lucide.Download, null, tint = Color.White, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (saving) "Salvando…" else if (savedIn != null) "Salvo" else "Salvar", color = Color.White, fontSize = 12.sp, maxLines = 1)
                    }
                }
                val exit: @Composable () -> Unit = {
                    Box(
                        Modifier.size(42.dp).raised(RoundedCornerShape(13.dp)).clickable { RangePreview.close(vm) },
                        contentAlignment = Alignment.Center,
                    ) { Icon(Lucide.Minimize, "Voltar ao editor", tint = Color.White, modifier = Modifier.size(18.dp)) }
                }
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xC0000000))))
                        .padding(horizontal = 20.dp).padding(top = 40.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    savedIn?.let { Text("Salvo em $it", color = Color.White, fontSize = 12.sp) }
                    saveError?.let { Text("Não deu para salvar: $it", color = Kit.Bad, fontSize = 12.sp) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DeckTime(Palette.Accent, 15f, k) { vm.tc(grid.us(RangePreview.firstFrame + frame)) }
                        Text(
                            " / " + vm.tc(grid.us(RangePreview.firstFrame + RangePreview.frames)),
                            color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 1,
                        )
                        Spacer(Modifier.weight(1f))
                        RangeChip(if (slow) "1×" else "0,25×", Color(0xFF34353E)) {
                            slow = !slow
                            player.setPlaybackSpeed(if (slow) 0.25f else 1f)
                            poke++
                        }
                        Spacer(Modifier.width(6.dp))
                        RangeChip("Ver na timeline", Color(0xFF34353E)) {
                            val at = grid.us(RangePreview.firstFrame + frame)
                            player.pause()
                            RangePreview.close(vm)
                            vm.seek(at)
                        }
                    }
                    RangeSeekBar(frame, lastFrame) { goTo(it) }
                    if (side) Row(verticalAlignment = Alignment.CenterVertically) {
                        play()
                        Spacer(Modifier.weight(1f))
                        saveButton(); Spacer(Modifier.width(10.dp)); exit()
                    } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        saveButton(); play(); exit()
                    }
                }
            }
        }
    }
}

/** A barra de posição, igual à da tela cheia, andando de quadro em quadro. */
@Composable
private fun RangeSeekBar(frame: Int, lastFrame: Int, onSeek: (Int) -> Unit) {
    val seek by rememberUpdatedState(onSeek)
    var dragging by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxWidth().height(28.dp)
            .pointerInput(lastFrame) {
                detectTapGestures { o -> seek((o.x / size.width * lastFrame).roundToInt()) }
            }
            .pointerInput(lastFrame) {
                detectHorizontalDragGestures(
                    onDragStart = { o -> dragging = true; seek((o.x / size.width * lastFrame).roundToInt()) },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                ) { change, _ -> seek((change.position.x / size.width * lastFrame).roundToInt()) }
            }
            .drawBehind {
                val y = size.height / 2
                val f = if (lastFrame > 0) frame.toFloat() / lastFrame else 0f
                val th = (if (dragging) 5.dp else 3.dp).toPx()
                drawRoundRect(Color(0x55FFFFFF), Offset(0f, y - th / 2), Size(size.width, th), CornerRadius(th / 2))
                drawRoundRect(Palette.Accent, Offset(0f, y - th / 2), Size(size.width * f, th), CornerRadius(th / 2))
                drawCircle(Color.White, (if (dragging) 9.dp else 7.dp).toPx(), Offset(size.width * f, y))
            },
    )
}

/** Copia o trecho para o celular: a pasta escolhida na exportação ou, sem escolha, Movies/Graden. Devolve onde ficou. */
private fun saveToPhone(context: Context, source: File): String {
    val name = "Previa_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
    val resolver = context.contentResolver
    fun write(uri: Uri) = resolver.openOutputStream(uri)!!.use { out -> source.inputStream().use { it.copyTo(out, 1 shl 20) } }

    ExportFolder.tree(context)?.let { tree ->
        val ok = runCatching {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            write(DocumentsContract.createDocument(resolver, parent, "video/mp4", name)!!)
        }.isSuccess
        if (ok) return ExportFolder.label(context)
    }
    val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, name)
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Graden")
        put(MediaStore.Video.Media.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        ?: throw IllegalStateException("Não foi possível criar o arquivo em Movies/Graden")
    try {
        write(uri)
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    } catch (e: Exception) {
        resolver.delete(uri, null, null)
        throw e
    }
    return "Movies/Graden"
}
