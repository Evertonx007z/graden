package com.graden.editor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.Clip
import com.graden.editor.EditorViewModel
import com.graden.editor.MediaAsset
import com.graden.editor.timecode
import kotlin.math.roundToInt

private class Scene(val clip: Clip, val asset: MediaAsset, val lane: String)

/** A aba aberta (0: cenas, 1: marcadores), lembrada enquanto o app está aberto. */
private var sceneTab by mutableIntStateOf(0)

/**
 * A button that opens a grid with one picture per clip on the timeline; tap one to go there,
 * slide across a thumbnail to scrub it, hold and drag one onto the timeline to drop a copy.
 * The button lives inside the timeline's own area, so the tool bar never slides under it.
 */
@Composable
fun SceneMap(
    vm: EditorViewModel,
    timelineBounds: Rect,
    onDragStart: (Clip, Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
) {
    if (vm.page != Page.EDIT || vm.fullscreen || vm.transformClipId != null || RangePreview.file != null || RangePreview.busy) return
    var open by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        if (!open) {
            val density = LocalDensity.current
            val confined = if (timelineBounds.width > 0f && timelineBounds.height > 0f) {
                Modifier
                    .offset { IntOffset(timelineBounds.left.roundToInt(), timelineBounds.top.roundToInt()) }
                    .size(with(density) { timelineBounds.width.toDp() }, with(density) { timelineBounds.height.toDp() })
            } else Modifier.fillMaxSize()
            Box(confined) {
                Row(
                    Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp)
                        .clip(CircleShape).background(Kit.Primary)
                        .clickable { vm.pause(); open = true }
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Lucide.Film, null, tint = Kit.Ink, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Scenes", color = Kit.Ink, fontSize = 14.sp)
                }
            }
        } else {
            // Stay composed (invisible) during a drag: the drag gesture lives in a cell of this grid.
            Box(Modifier.fillMaxSize().alpha(if (dragging) 0f else 1f)) {
                SceneGrid(
                    vm,
                    onClose = { open = false },
                    onDragStart = { clip, pos -> dragging = true; onDragStart(clip, pos) },
                    onDrag = onDrag,
                    onDragEnd = { dragging = false; open = false; onDragEnd() },
                )
            }
        }
    }
}

@Composable
private fun SceneGrid(
    vm: EditorViewModel,
    onClose: () -> Unit,
    onDragStart: (Clip, Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
) {
    BackHandler { onClose() }
    var query by remember { mutableStateOf("") }
    val scenes = vm.tracks
        .filter { it.pictures && it.id !in vm.hiddenTracks }
        .flatMap { track ->
            track.clips.mapNotNull { c ->
                val a = vm.assets[c.assetId]
                if (a == null || a.isAudio || vm.isBuiltIn(a)) null else Scene(c, a, track.name)
            }
        }
        .sortedBy { it.clip.startUs }
        .filter { vm.matches(it.asset, query) }
    val now = vm.playheadUs
    val current = scenes.indexOfLast { now >= it.clip.startUs && now < it.clip.endUs }
    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = current.coerceAtLeast(0))
    // Miniaturas animadas: um relógio de 700 ms, que só roda com a animação ligada.
    var animate by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(animate) {
        while (animate) {
            kotlinx.coroutines.delay(700)
            tick++
        }
    }
    // Anima a fileira inteira onde o dedo deslizou por último (começa na da cena atual).
    var animClip by remember { mutableStateOf(scenes.getOrNull(current.coerceAtLeast(0))?.clip?.id) }
    val shown = grid.layoutInfo.visibleItemsInfo
    val animRow = shown.firstOrNull { it.key == animClip }?.row
    val animating = shown.filter { it.row == animRow }.map { it.index }.toSet()

    Column(
        Modifier.fillMaxSize().background(Kit.Sheet)
            .pointerInput(Unit) { detectTapGestures { } }
            .systemBarsPadding()
    ) {
        val subtitle = if (sceneTab == 0) "${scenes.size} cortes · toque para ir até lá"
            else "${vm.markers.size} marcadores · toque para ir até lá"
        KHeader("Cenas", subtitle, onClose = onClose, trailing = {
            if (sceneTab == 0) {
                Text("Animar", color = Kit.Dim, fontSize = 13.sp, modifier = Modifier.padding(end = 8.dp))
                KToggle(animate) {
                    animate = it
                    // Ligar depois de rolar: anima a primeira fileira visível se a escolhida saiu da tela.
                    if (it && animRow == null) animClip = shown.firstOrNull()?.key as? Long
                }
                Spacer(Modifier.width(6.dp))
            }
        })
        KTabs(listOf("Cenas", "Marcadores"), sceneTab) { sceneTab = it }
        if (sceneTab == 1) MarkerList(vm, onClose) else {
        SearchBox(query, "Buscar nome ou tag") { query = it }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(100.dp),
            modifier = Modifier.fillMaxSize(),
            state = grid,
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(scenes, key = { _, s -> s.clip.id }) { index, s ->
                SceneCell(
                    vm, s, index,
                    animate && index in animating,
                    grid.isScrollInProgress,
                    if (index in animating) tick else 0, current >= 0 && scenes[current].clip.id == s.clip.id,
                    onLabelBounds = {},
                    onLabelSlide = { animClip = s.clip.id; animate = true },
                    onClose, onDragStart, onDrag, onDragEnd,
                )
            }
        }
        }
    }
}

@Composable
private fun SceneCell(
    vm: EditorViewModel,
    s: Scene,
    index: Int,
    animated: Boolean,
    gridScrolling: Boolean,
    tick: Int,
    here: Boolean,
    onLabelBounds: (Rect) -> Unit,
    onLabelSlide: (Offset) -> Unit,
    onClose: () -> Unit,
    onDragStart: (Clip, Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
) {
    val c = s.clip
    val haptics = LocalHapticFeedback.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    var labelOrigin by remember { mutableStateOf(Offset.Zero) }
    var scrubFrac by remember { mutableStateOf<Float?>(null) }
    val lastFrame = remember { arrayOfNulls<androidx.compose.ui.graphics.ImageBitmap>(1) }
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier
            .onGloballyPositioned { origin = it.positionInRoot() }
            .pointerInput(c.id, gridScrolling) {
                if (gridScrolling) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Segurar parado arrasta para a timeline; qualquer movimento de verdade antes
                    // do tempo é rolagem da grade ou scrub — sem isso, rolar devagar fechava a grade.
                    val heldChange = awaitLongPressOrCancellation(down.id)
                    if (heldChange == null || (heldChange.position - down.position).getDistance() > 10.dp.toPx()) return@awaitEachGesture
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onDragStart(c, origin + down.position)
                    var last = down.position
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) break
                            ch.consume()
                            onDrag(ch.position - last)
                            last = ch.position
                        }
                    } finally {
                        onDragEnd()
                    }
                }
            }
            .clickable {
                vm.seek(c.startUs + c.durationUs / 2)
                vm.selectScene(c.id)
                onClose()
            }
    ) {
        // Slide across the thumbnail to scrub the cut, like the media box; vertical is the grid's scroll,
        // holding still is the drag to the timeline.
        val scrubMod = if (s.asset.isImage) Modifier else Modifier.pointerInput(c.id) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                var active = false
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) break
                    if (!active) {
                        if (ch.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                        val dx = ch.position.x - down.position.x
                        val dy = ch.position.y - down.position.y
                        val slop = viewConfiguration.touchSlop
                        if (kotlin.math.abs(dy) > slop && kotlin.math.abs(dy) > kotlin.math.abs(dx)) break
                        if (kotlin.math.abs(dx) > slop) active = true else continue
                    }
                    ch.consume()
                    scrubFrac = (ch.position.x / size.width).coerceIn(0f, 1f)
                }
                scrubFrac = null
            }
        }
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(shape).background(Color.Black)
                .border(if (here) 1.5.dp else 1.dp, if (here) Kit.Accent else Kit.Hair, shape)
                .then(scrubMod)
        ) {
            val sf = scrubFrac
            val time = when {
                s.asset.isImage -> 0L
                // 48 posições fixas, como na mídia: os quadros se repetem e ficam no cache.
                sf != null -> c.srcAt(c.durationUs * (2 * (sf * 48).toInt().coerceIn(0, 47) + 1) / 96)
                animated -> {
                    // Um ponto a cada 2 s do corte: no mínimo 4, no máximo 24.
                    val n = (c.durationUs / 2_000_000L).toInt().coerceIn(4, 24)
                    c.srcAt(c.durationUs * (2 * ((tick + index) % n) + 1) / (2 * n))
                }
                else -> c.srcAt(c.durationUs / 2)
            }
            vm.thumbs.version
            val frame = vm.thumbs.get(s.asset, time, vm.proxies[s.asset.id])
            if (frame != null) lastFrame[0] = frame
            // Enquanto o quadro novo não chega, fica o último mostrado (sem piscar).
            (frame ?: lastFrame[0])?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            sf?.let { f ->
                Canvas(Modifier.fillMaxSize()) {
                    drawLine(Color.White, Offset(size.width * f, 0f), Offset(size.width * f, size.height), 2.dp.toPx())
                }
            }
            // Seta: insere este corte na timeline, na posição do playhead.
            Box(
                Modifier.align(Alignment.TopStart).padding(4.dp).size(28.dp).clip(CircleShape).background(Color(0xA6000000))
                    .pointerInput(c) {
                        // onLongPress vazio: segurar não insere ao soltar.
                        detectTapGestures(onLongPress = {}, onTap = {
                            vm.insertScene(c)
                            onClose()
                        })
                    },
                contentAlignment = Alignment.Center,
            ) { Icon(Lucide.InsertRight, "Inserir na timeline", tint = Color.White, modifier = Modifier.size(16.dp)) }
        }
        // Deslizar o dedo sobre a faixa do tempo/layer ativa a animação daquela fileira (três de cada vez).
        Box(
            Modifier.fillMaxWidth().padding(top = 3.dp).heightIn(min = 28.dp)
                .onGloballyPositioned { labelOrigin = it.positionInRoot(); onLabelBounds(it.boundsInRoot()) }
                .pointerInput(c.id) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var active = false
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) break
                            if (!active) {
                                val dx = ch.position.x - down.position.x
                                val dy = ch.position.y - down.position.y
                                val slop = viewConfiguration.touchSlop
                                if (kotlin.math.abs(dy) > slop && kotlin.math.abs(dy) > kotlin.math.abs(dx)) break
                                if (kotlin.math.abs(dx) > slop) active = true else continue
                            }
                            ch.consume()
                            onLabelSlide(labelOrigin + ch.position)
                        }
                    }
                }
        ) {
            Text(
                timecode(c.startUs, vm.meta.fps) + "  " + s.lane,
                color = if (here) Kit.Accent else Kit.Dim, fontSize = 11.sp, maxLines = 1,
            )
        }
    }
}
