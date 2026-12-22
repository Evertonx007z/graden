package com.graden.editor.ui

import android.net.Uri
import android.view.LayoutInflater
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import com.graden.editor.EditorViewModel
import com.graden.editor.MediaAsset
import com.graden.editor.R
import java.io.File

private fun pvClock(us: Long): String {
    val cs = us.coerceAtLeast(0L) / 10_000L
    return "%02d:%02d.%02d".format(cs / 6000, (cs / 100) % 60, cs % 100)
}

/**
  Pré-visualização rápida de um arquivo da caixa de mídia (estilo Source Monitor): player, filmstrip para
  saltar a qualquer ponto, passo de quadro e marcas IN/OUT. Nada vai para a timeline.
 */
@OptIn(UnstableApi::class)
@Composable
fun SourcePreviewDialog(vm: EditorViewModel, a: MediaAsset, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val proxy = vm.playProxies[a.id]
    // Proxy de edição se existir; senão o original. (Para usar o proxy leve de scrub, sem áudio e a 10 fps,
    // troque "vm.originalOf(a)" por "vm.proxies[a.id]?.let { Uri.fromFile(File(it)).toString() } ?: vm.originalOf(a)")
    val src = remember(a.id, proxy) { proxy?.let { Uri.fromFile(File(it)).toString() } ?: vm.originalOf(a) }
    val exo = remember { ExoPlayer.Builder(ctx).build().apply { setSeekParameters(SeekParameters.EXACT) } }
    var pos by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var inUs by remember { mutableStateOf<Long?>(null) }
    var outUs by remember { mutableStateOf<Long?>(null) }
    var loop by remember { mutableStateOf(false) }
    var added by remember { mutableStateOf<Boolean?>(null) }
    val dur = a.durationUs.coerceAtLeast(1L)
    val frame = (1_000_000f / a.fps.coerceAtLeast(1f)).toLong()
    // Salto dos botões «: 1/20 do clipe (entre 2 s e 30 s), para clipes longos andarem mais rápido.
    val jump = (dur / 20).coerceIn(2_000_000L, 30_000_000L)

    DisposableEffect(exo) {
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_ENDED) return
                if (loop) { exo.seekTo((inUs ?: 0L) / 1000L); exo.play() } else playing = false
            }
        }
        exo.addListener(l)
        onDispose { exo.removeListener(l); exo.release() }
    }
    LaunchedEffect(src) {
        exo.setMediaItem(MediaItem.fromUri(src))
        exo.prepare()
        exo.seekTo(0L)
    }
    LaunchedEffect(playing) {
        if (playing) exo.play() else exo.pause()
        while (playing) {
            pos = exo.currentPosition * 1000L
            // Loop: ao chegar no OUT (ou no fim, sem OUT), volta para o IN (ou para o início).
            val s = inUs
            val e = outUs
            if (loop && (s != null || e != null) && pos >= (e ?: dur)) {
                exo.seekTo((s ?: 0L) / 1000L)
                pos = s ?: 0L
            }
            withFrameNanos { }
        }
    }
    LaunchedEffect(added) { if (added != null) { kotlinx.coroutines.delay(1300); added = null } }

    fun seek(us: Long, fast: Boolean = false) {
        val t = us.coerceIn(0L, dur - 1)
        pos = t
        exo.setSeekParameters(if (fast) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
        exo.seekTo(t / 1000L)
    }
    fun toggle() {
        if (!playing) {
            val s = inUs
            val e = outUs
            // Com loop ligado e marcas definidas, o play começa dentro do trecho.
            if (loop && (s != null || e != null)) { if (pos < (s ?: 0L) || pos >= (e ?: dur)) seek(s ?: 0L) }
            else if (pos >= dur - frame) seek(0L)
        }
        playing = !playing
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // Janela inteira, descontando o recorte da câmera e as barras laterais.
        val view = androidx.compose.ui.platform.LocalView.current
        val dens = androidx.compose.ui.platform.LocalDensity.current
        // A janela do diálogo pode abrir deslocada (recorte da câmera) sem encolher: mede o que sobra até a borda da tela.
        var visiblePx by remember { mutableIntStateOf(0) }
        Box(Modifier.fillMaxSize().onGloballyPositioned {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            visiblePx = (view.resources.displayMetrics.widthPixels - loc[0]).coerceIn(1, it.size.width)
        }) {
        BoxWithConstraints(if (visiblePx > 0) Modifier.width(with(dens) { visiblePx.toDp() }).fillMaxHeight() else Modifier.fillMaxSize()) {
            val wide = maxWidth > maxHeight

            val header: @Composable () -> Unit = {
                Row(Modifier.fillMaxWidth().height(if (wide) 44.dp else 48.dp).pane().padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    BarKey(Lucide.X, "Close") { onClose() }
                    Text(
                        a.name, color = Palette.Text, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    )
                    Text(clipLength(a.durationUs), color = Palette.TextDim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
            }

            val video: @Composable (Modifier) -> Unit = { m ->
                Box(m.pane().background(Color.Black), contentAlignment = Alignment.Center) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { c ->
                            (LayoutInflater.from(c).inflate(R.layout.preview_player, null) as PlayerView).apply { this.player = exo }
                        },
                    )
                    // Toque na imagem: play/pause.
                    Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { toggle() })
                }
            }

            val controls: @Composable (Modifier) -> Unit = { m ->
                Column(m.pane().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(if (wide) 6.dp else 8.dp)) {
                    PageDeck(
                        left = { k ->
                            Column {
                                DeckTime(Palette.Accent, 12.5f, k) { pvClock(pos) }
                                Text(pvClock(dur), color = Palette.TextDim, fontSize = k.sp(10f), lineHeight = k.sp(12f), fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
                            }
                        },
                        right = { },
                    ) { k ->
                        DeckButton(Lucide.ChevronsLeft, "Back", k, side = 33f) { seek(pos - jump) }
                        DeckButton(Lucide.FrameBack, "Back one frame", k, side = 33f) { playing = false; seek(pos - frame) }
                        PlayKey(playing, k.dp(44f), if (playing) "Pause" else "Play") { toggle() }
                        DeckButton(Lucide.FrameForward, "Forward one frame", k, side = 33f) { playing = false; seek(pos + frame) }
                        DeckButton(Lucide.ChevronsRight, "Forward", k, side = 33f) { seek(pos + jump) }
                    }
                    Filmstrip(
                        vm, a, pos, dur, inUs, outUs,
                        onSeek = { us, fast -> seek(us, fast) },
                        onSettle = { seek(pos) },
                        // Paisagem: a faixa estica e ocupa a altura que sobrar. Retrato: altura fixa.
                        modifier = Modifier.padding(horizontal = 10.dp)
                            .then(if (wide) Modifier.weight(1f).heightIn(min = 40.dp) else Modifier.height(64.dp)),
                    )
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        MarkKey("IN", inUs, Modifier.weight(1f), onMark = {
                            inUs = pos
                            if ((outUs ?: Long.MAX_VALUE) <= pos) outUs = null
                        }, onClear = { inUs = null })
                        MarkKey("OUT", outUs, Modifier.weight(1f), onMark = {
                            outUs = pos
                            if ((inUs ?: -1L) >= pos) inUs = null
                        }, onClear = { outUs = null })
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        LoopKey(loop, Modifier.width(92.dp)) { loop = !loop }
                        val s = inUs ?: 0L
                        val e = outUs ?: dur
                        AddKey(
                            when (added) { true -> "Added"; false -> "Can't add"; null -> "Add to timeline" },
                            "${pvClock(e - s)} · at ${vm.tc(vm.playheadUs)}",
                            Modifier.weight(1f),
                        ) { added = vm.addRange(a, s, e) }
                    }
                }
            }

            Column(
                Modifier.fillMaxSize()
                    .padding(horizontal = 8.dp, vertical = if (wide) 8.dp else 28.dp)
                    .clip(sq(22)).background(Palette.Bg).padding(5.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                header()
                if (wide) {
                    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        video(Modifier.weight(1f).fillMaxHeight())
                        controls(Modifier.weight(1f).fillMaxHeight())
                    }
                } else {
                    video(Modifier.fillMaxWidth().weight(1f))
                    controls(Modifier.fillMaxWidth())
                }
            }
        }
        }
    }
}

/** Faixa de miniaturas do clipe inteiro: toque ou arraste para saltar a qualquer ponto. */
@Composable
private fun Filmstrip(
    vm: EditorViewModel, a: MediaAsset, pos: Long, dur: Long, inUs: Long?, outUs: Long?,
    onSeek: (Long, Boolean) -> Unit, onSettle: () -> Unit, modifier: Modifier = Modifier,
) {
    val seekNow by rememberUpdatedState(onSeek)
    val settleNow by rememberUpdatedState(onSettle)
    val proxy = vm.proxies[a.id]
    fun timeAt(x: Float, w: Int): Long = (x / w.coerceAtLeast(1) * dur).toLong().coerceIn(0L, dur)
    BoxWithConstraints(
        modifier.fillMaxWidth().well(sq(10))
            .pointerInput(dur) { detectTapGestures { o -> seekNow(timeAt(o.x, size.width), false) } }
            .pointerInput(dur) {
                detectDragGestures(
                    onDragStart = { o -> seekNow(timeAt(o.x, size.width), true) },
                    onDragEnd = { settleNow() },
                    onDragCancel = { settleNow() },
                ) { ch, _ ->
                    ch.consume()
                    seekNow(timeAt(ch.position.x, size.width), true)
                }
            },
    ) {
        val w = maxWidth
        val n = (maxWidth / 96.dp).toInt().coerceAtLeast(2)
        vm.thumbs.version // recompõe quando uma miniatura chega
        Row(Modifier.fillMaxSize()) {
            for (i in 0 until n) {
                val t = (dur * (i + 0.5f) / n).toLong()
                Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF0B0B0E))) {
                    vm.thumbs.get(a, t, proxy)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                }
            }
        }
        if (inUs != null || outUs != null) {
            val s = inUs ?: 0L
            val e = outUs ?: dur
            Box(
                Modifier.offset(x = w * (s.toFloat() / dur)).width(w * ((e - s).coerceAtLeast(0L).toFloat() / dur)).fillMaxHeight()
                    .background(Palette.Accent.copy(alpha = 0.28f)).border(1.dp, Palette.Accent),
            )
        }
        Box(Modifier.offset(x = w * (pos.toFloat() / dur) - 1.dp).width(2.dp).fillMaxHeight().background(Color.White))
    }
}

/** Marca de entrada ou saída: toque marca no ponto atual; o X limpa. */
@Composable
private fun MarkKey(label: String, value: Long?, modifier: Modifier, onMark: () -> Unit, onClear: () -> Unit) {
    Row(
        modifier.height(46.dp).raised(sq(13)).clickable(onClick = onMark).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (label == "IN") Lucide.TrimStart else Lucide.TrimEnd, null, tint = Palette.Accent, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(label, color = if (value != null) Palette.Accent else Palette.TextDim, fontSize = 8.5.sp, letterSpacing = 0.8.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(value?.let(::pvClock) ?: "--:--.--", color = Palette.Text, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
        }
        if (value != null) Icon(
            Lucide.X, "Clear $label", tint = Palette.TextDim,
            modifier = Modifier.size(26.dp).clip(CircleShape).clickable(onClick = onClear).padding(5.dp),
        )
    }
}

/** Liga/desliga o loop dentro do IN/OUT. */
@Composable
private fun LoopKey(on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.height(46.dp).raised(sq(13), on = on).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Text("Loop", color = if (on) Kit.Ink else Palette.Text, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** Adiciona o trecho IN→OUT à timeline, no playhead. */
@Composable
private fun AddKey(title: String, sub: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.height(46.dp).raised(sq(13), on = true).clickable(onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        Icon(Lucide.Plus, null, tint = Kit.Ink, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Column {
            Text(title, color = Kit.Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(sub, color = Kit.Ink.copy(alpha = 0.7f), fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
    }
}
