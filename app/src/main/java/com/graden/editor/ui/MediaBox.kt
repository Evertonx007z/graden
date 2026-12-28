package com.graden.editor.ui

import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.EditorViewModel
import com.graden.editor.MediaAsset
import com.graden.editor.MediaFolder
import com.graden.editor.timecode
import kotlin.math.min

private val Ok = Color(0xFF4CC38A)

/**
 * The media pool, a sheet that rises over the editor from the folder button. Imports land here, not on the timeline.
 * Tabs sort it into all, video, text, images, GIFs, audio and (once there is a RAW recording) MCRAW, in an order chosen
 * at the top (newest first unless changed); below this project's files are the other projects' files, to use here
 * too. A file or a text goes on the timeline by holding it and dragging it there (the sheet gets out of the way); a
 * text can also be tapped to add it at the playhead, and a file tapped for what else can be done with it.
 */
@Composable
fun MediaWindow(
    vm: EditorViewModel,
    dragging: Boolean,
    onImport: () -> Unit,
    onDragStart: (MediaAsset, Offset) -> Unit,
    onTextDragStart: (com.graden.editor.Caption, Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    docked: Boolean = false,
) {
    com.graden.editor.RecomposeProbe.hit("MediaWindow")
    // Docked (tablets and open foldables): always open in its own column, never sliding or fading.
    val shown = docked || (vm.mediaBoxOpen && !dragging)
    val p by animateFloatAsState(if (shown) 1f else 0f, spring(dampingRatio = 0.86f, stiffness = 420f), label = "media sheet")
    androidx.compose.runtime.LaunchedEffect(vm.mediaBoxOpen, docked) { if (vm.mediaBoxOpen || docked) vm.loadOtherMedia() }
    androidx.compose.runtime.LaunchedEffect(vm.mediaBoxOpen) { if (!vm.mediaBoxOpen && !docked) { vm.stopSelecting(); vm.mediaReveal = null } }
    // Stay composed during a drag even though invisible: the drag gesture lives in a card of this sheet.
    if (p < 0.004f && !shown && !dragging) return
    // Reversed copies belong to the clips that use them, not to the pool.
    val pool = vm.assets.values.filter { !it.isReversed }
    val tabs = buildList {
        addAll(listOf("All", "Video", "Text", "Images", "GIFs", "Audio"))
        if (pool.any { it.isRaw } || vm.otherMedia.any { it.second.isRaw }) add("MCRAW")
    }
    val tab = vm.mediaTab.takeIf { it in tabs } ?: "All"
    // The built-in black picture (for gaps and fades) is a tool, not one of the user's files: always last, not counted.
    val assets = vm.sortMedia(pool.filter { vm.inMediaTab(it, tab) && vm.inMediaFolder(it) && vm.matches(it, vm.mediaSearch) }) { it }.sortedBy { vm.isBuiltIn(it) }
    // The other projects' files have no folder here: they show only in "All folders".
    val others = if (vm.mediaFolder != EditorViewModel.FOLDER_ALL) emptyList() else vm.sortMedia(vm.otherMedia.filter { vm.inMediaTab(it.second, tab) && vm.matches(it.second, vm.mediaSearch) }) { it.second }
    // Docked in a narrow column (a phone on its side): small tiles without names, so many fit. In a wide panel (a
    // tablet), the usual tiles with their names.
    var narrow by remember { mutableStateOf(true) }
    val dense = docked && narrow
    val picked = vm.picked
    val dens = androidx.compose.ui.platform.LocalDensity.current
    Box(Modifier.fillMaxSize().onSizeChanged { narrow = with(dens) { it.width.toDp() } < 380.dp }) {
        vm.previewAsset?.let { SourcePreviewDialog(vm, it) { vm.previewAsset = null } }
        if (shown && !docked) Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f * p.coerceIn(0f, 1f)))
                .pointerInput(Unit) { detectTapGestures { vm.mediaBoxOpen = false } }
        )
        Column(
            if (docked) Modifier.fillMaxSize().background(Kit.Sheet) else Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(0.86f)
                .graphicsLayer {
                    // Never moved during a drag: the gesture is measured in this sheet's own coordinates. It only fades then.
                    translationY = if (dragging) 0f else (1f - p) * size.height
                    alpha = if (dragging) 0f else 1f
                    shape = SheetShape
                    clip = true
                }
                .background(Kit.Sheet).border(1.dp, Kit.Hair, SheetShape)
                .pointerInput(Unit) { detectTapGestures { } } // taps inside must not fall through to the scrim
                .navigationBarsPadding()
        ) {
            if (!docked) KGrabber()
            val busy = vm.importQueue.count { !it.failed }
            val optimizing = pool.count { !vm.statusOf(it).ready }
            if (docked) {
                // Docked beside the picture: one slim line, the tabs as small chips, import as a round button, so the
                // files get the room.
                Row(Modifier.fillMaxWidth().height(40.dp).padding(start = 12.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Media", color = Kit.Text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(8.dp))
                    // The chips scroll when they don't fit; a soft fade at each cut edge shows there is more, so a
                    // chip never looks clipped mid-word.
                    val chips = rememberScrollState()
                    Box(Modifier.weight(1f)) {
                        Row(Modifier.horizontalScroll(chips), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (t in tabs) {
                                val on = t == tab
                                Text(t, color = if (on) Kit.Ink else Kit.Dim, fontSize = 11.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1,
                                    modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(if (on) Kit.Accent else Color(0xFF22232A)).clickable { vm.mediaTab = t }
                                        .padding(horizontal = 9.dp, vertical = 4.dp))
                            }
                        }
                        if (chips.canScrollForward) Box(Modifier.align(Alignment.CenterEnd).width(28.dp).height(24.dp)
                            .background(Brush.horizontalGradient(listOf(Color.Transparent, Kit.Sheet))))
                        if (chips.canScrollBackward) Box(Modifier.align(Alignment.CenterStart).width(28.dp).height(24.dp)
                            .background(Brush.horizontalGradient(listOf(Kit.Sheet, Color.Transparent))))
                    }
                    Spacer(Modifier.width(6.dp))
                    Box(
                        Modifier.size(30.dp).clip(CircleShape).background(Kit.Primary).clickable(onClick = onImport), contentAlignment = Alignment.Center,
                    ) { Icon(Lucide.Plus, "Import", tint = Kit.Ink, modifier = Modifier.size(16.dp)) }
                }
            } else {
                KHeader(
                    "Media",
                    when {
                        busy > 0 -> "Analysing $busy…"
                        optimizing > 0 -> "Optimising $optimizing for smooth editing…"
                        pool.isEmpty() -> "Import videos, pictures and sound"
                        else -> "Hold and drag onto the timeline"
                    },
                    onClose = if (docked) null else ({ vm.mediaBoxOpen = false }),
                    trailing = {
                        Row(
                            Modifier.padding(end = 8.dp).height(40.dp).shadow(8.dp, CircleShape, ambientColor = Kit.Accent, spotColor = Kit.Accent).clip(CircleShape)
                                .background(Kit.Primary).border(1.dp, Kit.PrimaryRim, CircleShape).clickable(onClick = onImport).padding(start = 12.dp, end = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Lucide.Plus, null, tint = Kit.Ink, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Import", color = Kit.Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                    },
                )
                KTabs(tabs, tabs.indexOf(tab)) { vm.mediaTab = tabs[it] }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Kit.Hair))
            if (vm.relinkable.isNotEmpty() && tab != "Text") {
                val pickFiles = rememberRelinker(vm)
                val pickFolder = rememberFolderRelinker(vm)
                val shape = RoundedCornerShape(16.dp)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                        .clip(shape).background(Color(0x0DFFFFFF)).border(1.dp, Kit.Hair, shape)
                        .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Lucide.Folder, null, tint = Kit.Bad, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (vm.relinkBusy) "Working…" else "${vm.relinkable.size} media offline",
                        color = Kit.Text, fontSize = 13.sp, maxLines = 2, modifier = Modifier.weight(1f),
                    )
                    RelinkChip(Lucide.Film, "Select files") { pickFiles(null) }
                    Spacer(Modifier.width(6.dp))
                    RelinkChip(Lucide.Folder, "Select folder") { pickFolder() }
                }
            }
            RelinkDialogs(vm)
            if (tab != "Text") FolderBar(vm)
            if (tab != "Text") SearchBox(vm.mediaSearch, "Search name or tag") { vm.mediaSearch = it }
            if (tab != "Text" && vm.selecting) SelectionBar(vm, assets.filter { !vm.isBuiltIn(it) })
            val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
            androidx.compose.runtime.LaunchedEffect(vm.mediaReveal) {
                val i = assets.indexOfFirst { it.id == vm.mediaReveal }
                val before = 1 + if (tab == "All" && !vm.mediaList) vm.importQueue.size else 0
                if (i >= 0) gridState.scrollToItem(before + i)
            }
            if (tab == "Text") TextSection(vm, onTextDragStart, onDrag, onDragEnd)
            else LazyVerticalGrid(
                // About three across on a phone; fewer in a narrow docked column, more in a wide one.
                (if (vm.mediaList) GridCells.Fixed(1) else if (!docked) GridCells.Fixed(3) else GridCells.Adaptive(96.dp)), Modifier.fillMaxSize(),
                state = gridState,
                contentPadding = if (docked) PaddingValues(start = 8.dp, end = 8.dp, top = 2.dp, bottom = 10.dp) else PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(if (docked) 5.dp else 10.dp), verticalArrangement = Arrangement.spacedBy(if (docked) 5.dp else 14.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        val n = assets.count { !vm.isBuiltIn(it) }
                        Text(if (n == 1) "1 file" else "$n files", color = Kit.Dim, fontSize = if (docked) 11.sp else 13.sp, modifier = Modifier.weight(1f))
                        MediaTools(vm)
                        SortMenu(vm)
                    }
                }
                if (tab == "All" && !vm.mediaList) items(vm.importQueue, key = { "q" + it.key }) { q ->
                    Column {
                        Box(Tile.clickable(enabled = q.failed) { vm.dismissFailed(q.key) }, contentAlignment = Alignment.Center) {
                            if (q.failed) Icon(Lucide.Ban, null, tint = Kit.Bad)
                            else CircularProgressIndicator(Modifier.size(22.dp), color = Kit.Accent, strokeWidth = 2.dp)
                        }
                        Label(q.name)
                        Text(if (q.failed) "Can't open · tap to dismiss" else "Analysing…", color = if (q.failed) Kit.Bad else Kit.Accent,
                            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (assets.isEmpty() && (tab != "All" || vm.importQueue.isEmpty())) item(span = { GridItemSpan(maxLineSpan) }) {
                    Empty(
                        if (vm.mediaSearch.isNotBlank()) "Nothing found" else if (pool.isEmpty()) "Nothing here yet" else if (vm.mediaFolder != EditorViewModel.FOLDER_ALL) "Nothing in this folder" else "No ${tab.lowercase()} in this project",
                        if (pool.isEmpty()) onImport else null,
                    )
                }
                items(assets, key = { it.id }) { a ->
                    Box(if (vm.mediaReveal == a.id) Modifier.border(3.dp, Kit.Accent, TileShape) else Modifier) {
                        androidx.compose.runtime.CompositionLocalProvider(LocalCompact provides (dense && !vm.mediaList)) {
                            // Selecting: a tap ticks, and holding does not start a drag to the timeline.
                            val off = vm.selecting
                            AssetCard(
                                vm, a, null, if (off) NoStart else onDragStart, if (off) NoDrag else onDrag, if (off) NoEnd else onDragEnd,
                                list = vm.mediaList, selecting = off && !vm.isBuiltIn(a), checked = a.id in picked, onToggle = { vm.toggleSelected(a.id) },
                            )
                        }
                    }
                }
                if (others.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(Modifier.padding(top = 18.dp)) {
                            Box(Modifier.fillMaxWidth().height(1.dp).background(Kit.Hair))
                            Text("From other projects", color = Kit.Text, fontSize = if (docked) 12.sp else 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = if (docked) 8.dp else 16.dp))
                            Text("Drag one in to use it here too", color = Kit.Dim, fontSize = 12.sp)
                        }
                    }
                    items(others, key = { "o" + it.first + it.second.uri }) { (from, a) -> androidx.compose.runtime.CompositionLocalProvider(LocalCompact provides (dense && !vm.mediaList)) { AssetCard(vm, a, from, onDragStart, onDrag, onDragEnd, list = vm.mediaList) } }
                }
            }
        }
    }
}

private val SheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
/** True inside the docked media column, where everything is drawn smaller so more fits. */
private val LocalCompact = androidx.compose.runtime.compositionLocalOf { false }
private val SmallTileShape = RoundedCornerShape(8.dp)

private val TileShape = RoundedCornerShape(14.dp)
private val Tile = Modifier.fillMaxWidth().aspectRatio(16f / 9f).shadow(6.dp, TileShape, ambientColor = Color.Black, spotColor = Color.Black)
    .clip(TileShape).background(Color(0xFF0B0B0E)).border(1.dp, Kit.Rim, TileShape)

@Composable
private fun Empty(text: String, onImport: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth().padding(vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(64.dp).clip(CircleShape).background(Kit.Group), contentAlignment = Alignment.Center) {
            Icon(Lucide.Folder, null, tint = Kit.Dim, modifier = Modifier.size(26.dp))
        }
        Text(text, color = Kit.Text, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 14.dp))
        if (onImport != null) Text("Import", color = Kit.Accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 10.dp).clip(CircleShape).clickable(onClick = onImport).padding(horizontal = 16.dp, vertical = 8.dp))
    }
}

@Composable
private fun SortMenu(vm: EditorViewModel) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.clip(CircleShape).clickable { open = true }.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Lucide.ArrowUpDown, null, tint = Kit.Dim, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text(EditorViewModel.MEDIA_SORTS[vm.mediaSort], color = Kit.Text, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
        androidx.compose.material3.MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme(surface = Kit.Raised, surfaceContainer = Kit.Raised)) {
            androidx.compose.material3.DropdownMenu(open, { open = false }) {
                Text("Sort by", color = Kit.Dim, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                for ((i, n) in EditorViewModel.MEDIA_SORTS.withIndex()) androidx.compose.material3.DropdownMenuItem(
                    { Text(n, color = if (i == vm.mediaSort) Kit.Accent else Kit.Text, fontSize = 15.sp, fontWeight = if (i == vm.mediaSort) FontWeight.SemiBold else FontWeight.Normal) },
                    { open = false; vm.chooseMediaSort(i) },
                    trailingIcon = { if (i == vm.mediaSort) Icon(Lucide.Check, null, tint = Kit.Accent, modifier = Modifier.size(16.dp)) },
                )
            }
        }
    }
}

/**
 * Texts to add: a heading, subheading and body to start from, then groups of ready styles. Tap one to add it at the
 * playhead, or hold and drag it onto the timeline.
 */
@Composable
private fun TextSection(vm: EditorViewModel, onDragStart: (com.graden.editor.Caption, Offset) -> Unit, onDrag: (Offset) -> Unit, onDragEnd: () -> Unit) {
    // Adjustment layers are added by frames, as Premiere tutorials count them: 8 to start.
    var adjFrames by remember { mutableIntStateOf(8) }
    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp)) {
        item {
            Text("Adjustment layer", color = Kit.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 4.dp))
            Text("Transforms everything below it. Added at the playhead, exactly this many frames long.",
                color = Kit.Dim, fontSize = 13.sp, modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 10.dp))
            KGroup {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Adjustment layer", color = Kit.Text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("$adjFrames frames · ${vm.meta.fpsLabel} fps", color = Kit.Dim, fontSize = 12.sp)
                    }
                    Text("−", color = Kit.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(CircleShape).background(Kit.Group)
                            .clickable { adjFrames = (adjFrames - 1).coerceAtLeast(1) }
                            .padding(horizontal = 14.dp, vertical = 6.dp))
                    Text("${adjFrames}f", color = Kit.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp))
                    Text("+", color = Kit.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(CircleShape).background(Kit.Group)
                            .clickable { adjFrames = (adjFrames + 1).coerceAtMost(600) }
                            .padding(horizontal = 14.dp, vertical = 6.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Add", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(CircleShape).background(Kit.Accent)
                            .clickable { vm.addAdjustment(adjFrames) }
                            .padding(horizontal = 16.dp, vertical = 9.dp))
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (n in listOf(4, 8, 12, 16, 24)) Text("${n}f",
                        color = if (adjFrames == n) Color.White else Kit.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(CircleShape)
                            .background(if (adjFrames == n) Kit.Accent else Kit.Group)
                            .clickable { adjFrames = n }
                            .padding(horizontal = 14.dp, vertical = 7.dp))
                }
            }
        }
        item {
            Text("Tap to add at the playhead, or hold and drag", color = Kit.Dim, fontSize = 13.sp, modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 10.dp))
            KGroup {
                for ((i, pr) in com.graden.editor.TextPresets.QUICK.withIndex()) {
                    if (i > 0) KDivider()
                    val (size, weight) = when (i) { 0 -> 26.sp to FontWeight.ExtraBold; 1 -> 19.sp to FontWeight.SemiBold; else -> 15.sp to FontWeight.Normal }
                    Draggable(pr.cap, onDragStart, onDrag, onDragEnd, onTap = { vm.addText(pr.cap) }) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(pr.name, color = Kit.Text, fontSize = size, fontWeight = weight, maxLines = 1, modifier = Modifier.weight(1f))
                            Icon(Lucide.Plus, null, tint = Kit.Dim, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        for (g in com.graden.editor.TextPresets.GROUPS) {
            item(key = g.name) {
                Column {
                    Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 10.dp), verticalAlignment = Alignment.Bottom) {
                        Text(g.name, color = Kit.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text("  ${g.presets.size}", color = Kit.Faint, fontSize = 13.sp)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (pr in g.presets) Draggable(pr.cap, onDragStart, onDrag, onDragEnd, onTap = { vm.addText(pr.cap) }) {
                            Column {
                                TextTile(pr.cap, Modifier.width(164.dp).height(96.dp))
                                Text(pr.name, color = Kit.Dim, fontSize = 12.sp, maxLines = 1, modifier = Modifier.padding(top = 6.dp, start = 2.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Something that is tapped, or held and dragged onto the timeline. */
@Composable
private fun Draggable(
    cap: com.graden.editor.Caption, onDragStart: (com.graden.editor.Caption, Offset) -> Unit, onDrag: (Offset) -> Unit, onDragEnd: () -> Unit,
    onTap: () -> Unit, content: @Composable () -> Unit,
) {
    val start by rememberUpdatedState(onDragStart)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onDragEnd)
    val tap by rememberUpdatedState(onTap)
    val haptics = LocalHapticFeedback.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier.onGloballyPositioned { origin = it.positionInRoot() }
            .pointerInput(cap) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { o -> haptics.performHapticFeedback(HapticFeedbackType.LongPress); start(cap, origin + o) },
                    onDrag = { change, d -> change.consume(); drag(d) },
                    onDragEnd = { end() }, onDragCancel = { end() },
                )
            }
            .clickable { tap() }
    ) { content() }
}

/** Tempo (µs) mostrado com o dedo em [frac] (0..1) da miniatura: 48 posições ao longo do clipe, para os quadros se repetirem no cache. */
private fun scrubTime(a: MediaAsset, frac: Float): Long {
    val steps = 48
    val i = (frac * steps).toInt().coerceIn(0, steps - 1)
    return a.durationUs * (2L * i + 1) / (2L * steps)
}

@Composable
private fun Label(text: String) {
    val small = LocalCompact.current
    Text(text, color = Kit.Text, fontSize = if (small) 10.5.sp else 12.5.sp, fontWeight = FontWeight.Medium, maxLines = if (small) 1 else 2, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = if (small) 3.dp else 7.dp))
}

@Composable
private fun AssetCard(
    vm: EditorViewModel,
    a: MediaAsset,
    /** The other project it is from; null: this one's. */
    from: String?,
    onDragStart: (MediaAsset, Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    list: Boolean = false,
    selecting: Boolean = false,
    checked: Boolean = false,
    onToggle: () -> Unit = {},
) {
    val start by rememberUpdatedState(onDragStart)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onDragEnd)
    val haptics = LocalHapticFeedback.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    var confirmDelete by remember { mutableStateOf(false) }
    var tagging by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var scrubFrac by remember { mutableStateOf<Float?>(null) }
    val lastFrame = remember { arrayOfNulls<androidx.compose.ui.graphics.ImageBitmap>(1) }
    val status = if (from == null) vm.statusOf(a) else null
    val relink = if (a.offline) rememberRelinker(vm) else null
    CardSlot(
        list,
        Modifier
            .onGloballyPositioned { origin = it.positionInRoot() }
            .pointerInput(a.id, from, a.offline) {
                if (!a.offline) detectDragGesturesAfterLongPress(
                    onDragStart = { o ->
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        start(a, origin + o)
                    },
                    onDrag = { change, d ->
                        change.consume()
                        drag(d)
                    },
                    onDragEnd = { end() },
                    onDragCancel = { end() },
                )
            }
            .clickable { if (selecting) onToggle() else menu = true }
    ) {
        val small = LocalCompact.current
        val canScrub = from == null && !list && !selecting && !a.offline && !a.isAudio && !a.isImage && !vm.isBuiltIn(a)
        val scrubMod = if (!canScrub) Modifier else Modifier.pointerInput(a.id) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                var active = false
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) break
                    if (!active) {
                        // Segurou: é o "arrastar para a timeline" (o card cuida). Foi para cima/baixo: é a rolagem da lista.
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
        Box((if (list) ListTile else Tile).then(scrubMod)) {
            if (a.isAudio) Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF1C3D32), Color(0xFF11211C)))), contentAlignment = Alignment.Center) {
                Icon(Lucide.Music, null, tint = Palette.AudioLabel, modifier = Modifier.size(if (small) 16.dp else 28.dp))
            } else {
                vm.thumbs.version // recompose when the thumbnail arrives
                val sf = scrubFrac
                val proxyPath = if (from == null) vm.proxies[a.id] else null
                val frame = vm.thumbs.get(a, if (sf == null) 0L else scrubTime(a, sf), proxyPath)
                if (frame != null) lastFrame[0] = frame
                // Enquanto o quadro novo não chega, fica o último mostrado (sem piscar).
                (frame ?: if (sf != null) lastFrame[0] else null)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            }
            // A soft fade at the foot, so the labels on it always read.
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(0.42f).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000)))))
            // What it is (video, picture, sound), its special kind, and how long.
            if (!a.isAudio && !small) Box(
                Modifier.align(Alignment.BottomStart).padding(6.dp).size(20.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xA6000000)),
                contentAlignment = Alignment.Center,
            ) { Icon(if (a.isImage && !a.isGif) Lucide.Image else Lucide.Film, null, tint = Color.White, modifier = Modifier.size(12.dp)) }
            val canPreview = from == null && !list && !selecting && !a.offline && !a.isAudio && !a.isImage && !vm.isBuiltIn(a)
            if (canPreview) PreviewButton(Modifier.align(Alignment.TopStart).padding(4.dp)) { vm.openPreview(a) }
            val uses = if (from == null && !selecting && !vm.isBuiltIn(a)) vm.clipsOf(a.id).size else 0
            if (uses > 0) Tag("×$uses", Modifier.align(Alignment.TopEnd).padding(if (small) 2.dp else 6.dp), small = small)
            val kind = when { a.isRaw -> "RAW"; a.isGif -> "GIF"; a.hdr -> "HDR"; else -> null }
            kind?.let {
                val c = when (it) { "RAW" -> Color(0xFFFF6B6B); "GIF" -> Color(0xFFB794F6); else -> Color(0xFFFFC857) }
                Text(
                    it, color = Kit.Ink, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.5.sp,
                    modifier = Modifier.align(Alignment.TopStart).padding(start = if (canPreview) 36.dp else if (small) 3.dp else 6.dp, top = if (canPreview) 11.dp else if (small) 3.dp else 6.dp).clip(RoundedCornerShape(6.dp)).background(c).padding(horizontal = 4.dp, vertical = 0.dp),
                )
            }
            if (!a.isImage) Tag(clipLength(scrubFrac?.let { scrubTime(a, it) } ?: a.durationUs), Modifier.align(Alignment.BottomEnd).padding(if (small) 2.dp else 6.dp), mono = true, small = small)
            scrubFrac?.let { f ->
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                    drawLine(Color.White, Offset(size.width * f, 0f), Offset(size.width * f, size.height), 2.dp.toPx())
                }
            }
            if (a.offline) Box(Modifier.fillMaxSize().background(Color(0xB3000000)), contentAlignment = Alignment.Center) {
                Text("OFFLINE", color = Kit.Bad, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.5.sp)
            }
            if (selecting) {
                if (checked) Box(Modifier.fillMaxSize().background(Kit.Accent.copy(alpha = 0.22f)).border(2.dp, Kit.Accent, if (list) SmallTileShape else TileShape))
                Box(
                    Modifier.align(Alignment.TopStart).padding(if (small) 3.dp else 6.dp).size(if (small) 16.dp else 20.dp).clip(CircleShape)
                        .background(if (checked) Kit.Accent else Color(0x99000000)).border(1.5.dp, if (checked) Kit.Accent else Color.White, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { if (checked) Icon(Lucide.Check, null, tint = Kit.Ink, modifier = Modifier.size(if (small) 10.dp else 13.dp)) }
            }
            if (status?.percent != null) Box(
                Modifier.align(Alignment.BottomStart).fillMaxWidth(status.percent / 100f).height(3.dp).background(Kit.Accent)
            )
            if (status != null && !status.ready && status.percent == null) Box(
                Modifier.align(Alignment.TopEnd).padding(7.dp).size(8.dp).clip(CircleShape).background(Kit.Accent)
            )
            androidx.compose.material3.MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme(surface = Kit.Raised, surfaceContainer = Kit.Raised)) {
                androidx.compose.material3.DropdownMenu(menu, { menu = false }) {
                    Text(a.name, color = Kit.Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).width(200.dp))
                    Text("Hold and drag it onto the timeline", color = Kit.Faint, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 6.dp))
                    if (from == null && relink != null) androidx.compose.material3.DropdownMenuItem(
                        { Text("Relink file…", color = Kit.Text, fontSize = 15.sp) }, { menu = false; relink(a.id) },
                        leadingIcon = { Icon(Lucide.Folder, null, tint = Kit.Text, modifier = Modifier.size(16.dp)) },
                    )
                    if (from == null && !a.offline) androidx.compose.material3.DropdownMenuItem(
                        { Text("Add to timeline", color = Kit.Text, fontSize = 15.sp) }, { menu = false; vm.addAsset(a) },
                        leadingIcon = { Icon(Lucide.Plus, null, tint = Kit.Text, modifier = Modifier.size(16.dp)) },
                    )
                    if (from == null && !vm.isBuiltIn(a)) androidx.compose.material3.DropdownMenuItem(
                        { Text("Move to folder…", color = Kit.Text, fontSize = 15.sp) }, { menu = false; moving = true },
                        leadingIcon = { Icon(Lucide.Folder, null, tint = Kit.Text, modifier = Modifier.size(16.dp)) },
                    )
                    if (uses > 0) androidx.compose.material3.DropdownMenuItem(
                        { Text("Show in timeline", color = Kit.Text, fontSize = 15.sp) }, { menu = false; vm.showInTimeline(a.id) },
                        leadingIcon = { Icon(Lucide.Film, null, tint = Kit.Text, modifier = Modifier.size(16.dp)) },
                    )
                    if (from == null && !vm.isBuiltIn(a)) androidx.compose.material3.DropdownMenuItem(
                        { Text("Tags…", color = Kit.Text, fontSize = 15.sp) }, { menu = false; tagging = true },
                        leadingIcon = { Icon(Lucide.Pencil, null, tint = Kit.Text, modifier = Modifier.size(16.dp)) },
                    )
                    if (from != null) androidx.compose.material3.DropdownMenuItem(
                        { Text("Add to this project", color = Kit.Text, fontSize = 15.sp) }, { menu = false; vm.adopt(a) },
                        leadingIcon = { Icon(Lucide.Plus, null, tint = Kit.Text, modifier = Modifier.size(16.dp)) },
                    )
                    else if (!vm.isBuiltIn(a)) androidx.compose.material3.DropdownMenuItem(
                        { Text("Remove from project", color = Kit.Bad, fontSize = 15.sp) }, { menu = false; confirmDelete = true },
                        leadingIcon = { Icon(Lucide.Trash, null, tint = Kit.Bad, modifier = Modifier.size(16.dp)) },
                    )
                }
            }
        }
        // Docked, the tiles stand alone (the name is in the tap menu), so many more fit for quick dragging.
        InfoSlot(list) {
            Label(a.name)
            if (a.tags.isNotEmpty() && !LocalCompact.current) Text(a.tags, color = Kit.Accent, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (list || !LocalCompact.current) Text(
                if (from != null) "From $from" else if (a.offline) "Offline · tap to relink" else if (status != null && !status.ready) status.text
                else if (vm.isBuiltIn(a)) "Built in · for gaps and fades" else specs(a),
                color = if (from != null) Palette.VideoLabel else if (a.offline) Kit.Bad else if (status != null && !status.ready) Kit.Accent else Kit.Dim,
                fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (moving) FolderPicker(vm, a) { moving = false }
    if (tagging) TagDialog(vm, setOf(a.id)) { tagging = false }
    if (confirmDelete) {
        val used = vm.clipsUsing(a)
        Confirm(
            title = "Remove ${a.name}?",
            text = if (used > 0 && !a.offline) "It is used by $used clip${if (used == 1) "" else "s"} on the timeline. They stay there, offline, until you import the file again."
            else if (used > 0) "It is already offline. Its $used clip${if (used == 1) "" else "s"} will be removed from the timeline, and this can't be undone."
            else "It is removed from this project. The file on your phone is not touched.",
            yes = "Remove", no = "Keep",
            onYes = { confirmDelete = false; vm.removeAsset(a) }, onNo = { confirmDelete = false },
        )
    }
}

/** Botão pequeno de play no canto da miniatura: abre a pré-visualização rápida. */
@Composable
private fun PreviewButton(modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.size(28.dp).clip(CircleShape).background(Color(0xA6000000)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Canvas(Modifier.size(12.dp)) {
            val p = androidx.compose.ui.graphics.Path().apply {
                moveTo(size.width * 0.15f, 0f)
                lineTo(size.width, size.height / 2f)
                lineTo(size.width * 0.15f, size.height)
                close()
            }
            drawPath(p, Color.White)
        }
    }
}

@Composable
private fun Tag(text: String, modifier: Modifier, mono: Boolean = false, small: Boolean = false) {
    Text(
        text, color = Color.White, fontSize = if (small) 8.sp else 10.sp, fontWeight = FontWeight.SemiBold, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
        modifier = modifier.clip(RoundedCornerShape(6.dp)).background(Color(0xA6000000)).padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

@Composable
private fun Confirm(title: String, text: String, yes: String, no: String, onYes: () -> Unit, onNo: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onNo,
        containerColor = Kit.Raised,
        title = { Text(title, color = Palette.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
        text = { Text(text, color = Palette.TextDim, fontSize = 14.sp) },
        confirmButton = {
            Text(yes, color = Palette.Danger, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onYes).padding(horizontal = 14.dp, vertical = 10.dp))
        },
        dismissButton = {
            Text(no, color = Palette.Text, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onNo).padding(horizontal = 14.dp, vertical = 10.dp))
        },
    )
}

/**
 * The import window, like VN's: the clips picked in one go are prepared one after another. It shows the clip being
 * prepared, large, with its progress, and a strip of all of them. It closes by itself when every clip is ready, and
 * the media box opens to drag them onto the timeline. Closing it early cancels the clips not yet ready, after a warning.
 */
@Composable
fun ImportWindow(vm: EditorViewModel) {
    val open = vm.importOpen
    val p by animateFloatAsState(if (open) 1f else 0f, spring(dampingRatio = 0.8f, stiffness = 380f), label = "import window")
    if (!open && p < 0.004f) return
    var confirmClose by remember { mutableStateOf(false) }
    val finished = vm.importFinished
    androidx.compose.runtime.LaunchedEffect(finished, open) {
        if (finished && open) {
            kotlinx.coroutines.delay(700)
            vm.finishImport()
        }
    }
    if (open) androidx.activity.compose.BackHandler { confirmClose = true }
    val clips = vm.importSession.mapNotNull { vm.assets[it] }
    val reading = vm.importQueue.filter { !it.failed }
    val unreadable = vm.importQueue.count { it.failed }
    val total = clips.size + reading.size
    val progress = clips.map { vm.importProgress(it) }
    val current = clips.indices.firstOrNull { progress[it] < 1f }
    val doneCount = progress.count { it >= 1f }
    // A RAW recording is developed before it joins the clips: that counts as its first half.
    val developing = vm.rawProgress
    val overall by animateFloatAsState(if (total == 0) 0f else (progress.sum() + developing.values.sum() * 0.5f) / total, spring(stiffness = 120f), label = "overall")
    Box(
        Modifier.fillMaxSize().graphicsLayer { alpha = p.coerceIn(0f, 1f) }.background(Color(0xD9000000))
            .pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(horizontal = 22.dp).fillMaxWidth()
                .graphicsLayer { val s = 0.9f + 0.1f * p; scaleX = s; scaleY = s }
                .clip(RoundedCornerShape(28.dp)).background(Kit.Sheet).border(1.dp, Kit.Hair, RoundedCornerShape(28.dp))
                .padding(22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (finished) "All set" else "Importing", color = Kit.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp)
                    Text(
                        when {
                            finished -> "$doneCount clip${if (doneCount == 1) "" else "s"} ready to edit"
                            current != null -> "Clip ${current + 1} of $total"
                            developing.isNotEmpty() -> "Developing RAW  ${(developing.values.first() * 100).toInt()}%"
                            else -> "Getting your clips…"
                        },
                        color = Kit.Dim, fontSize = 13.sp,
                    )
                }
                Icon(
                    Lucide.X, "Cancel import", tint = Palette.TextDim,
                    modifier = Modifier.size(40.dp).clip(CircleShape).background(Kit.Raised).clickable { confirmClose = true }.padding(10.dp),
                )
            }
            Spacer(Modifier.height(18.dp))
            // The clip being prepared now.
            val hero = current?.let { clips[it] } ?: clips.lastOrNull()
            androidx.compose.runtime.key(hero?.id) {
            val heroP by animateFloatAsState(current?.let { progress[it] } ?: if (finished) 1f else 0f, spring(stiffness = 140f), label = "clip")
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(20.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                if (hero != null && !hero.isAudio) {
                    vm.thumbs.version
                    vm.thumbs.get(hero, 0L, vm.proxies[hero.id])?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                } else if (hero != null) Icon(Lucide.Music, null, tint = Palette.AudioLabel, modifier = Modifier.size(40.dp))
                Box(Modifier.fillMaxSize().background(Color(0x73000000)))
                Box(contentAlignment = Alignment.Center) {
                    androidx.compose.material3.CircularProgressIndicator(
                        progress = { heroP }, modifier = Modifier.size(84.dp), color = if (finished) Ok else Palette.Accent,
                        trackColor = Color(0x33FFFFFF), strokeWidth = 5.dp,
                    )
                    if (finished) Icon(Lucide.Check, null, tint = Ok, modifier = Modifier.size(34.dp))
                    else Text("${(heroP * 100).toInt()}%", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                }
                if (hero != null) Text(
                    hero.name, color = Color.White, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(12.dp),
                )
            }
            }
            // Every clip of this import, in order.
            if (total > 1) {
                Spacer(Modifier.height(14.dp))
                androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(clips.size, key = { clips[it].id }) { i ->
                        val a = clips[i]
                        val done = progress[i] >= 1f
                        val now = i == current
                        Box(
                            Modifier.width(64.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Color.Black)
                                .then(if (now) Modifier.border(2.dp, Palette.Accent, RoundedCornerShape(8.dp)) else Modifier)
                                .graphicsLayer { alpha = if (done || now) 1f else 0.4f },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (!a.isAudio) {
                                vm.thumbs.version
                                vm.thumbs.get(a, 0L, vm.proxies[a.id])?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                            } else Icon(Lucide.Music, null, tint = Palette.AudioLabel, modifier = Modifier.size(16.dp))
                            if (done) Box(
                                Modifier.align(Alignment.TopEnd).padding(3.dp).size(15.dp).clip(CircleShape).background(Ok),
                                contentAlignment = Alignment.Center,
                            ) { Icon(Lucide.Check, null, tint = Color.Black, modifier = Modifier.size(10.dp)) }
                        }
                    }
                    items(reading.size) {
                        Box(
                            Modifier.width(64.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Kit.Raised),
                            contentAlignment = Alignment.Center,
                        ) { CircularProgressIndicator(Modifier.size(14.dp), color = Palette.TextDim, strokeWidth = 1.5.dp) }
                    }
                }
            }
            // Several files: they can go straight onto the timeline, in the order they were picked.
            if (total > 1) Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Add to the timeline in this order", color = Kit.Text, fontSize = 14.sp)
                }
                KToggle(vm.importToTimeline) { vm.chooseImportToTimeline(it) }
            }
            Spacer(Modifier.height(16.dp))
            Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(Kit.Raised)) {
                Box(Modifier.fillMaxWidth(if (finished) 1f else overall).height(8.dp).clip(CircleShape).background(if (finished) SolidColor(Ok) else Kit.Primary))
            }
            Spacer(Modifier.height(10.dp))
            Text(
                if (unreadable > 0) "$unreadable file${if (unreadable == 1) "" else "s"} couldn't be opened and ${if (unreadable == 1) "was" else "were"} skipped."
                else "Keep Graden open while your clips get ready.",
                color = if (unreadable > 0) Kit.Bad else Kit.Dim, fontSize = 12.sp,
            )
        }
    }
    if (confirmClose) Confirm(
        title = "Cancel import?",
        text = "Clips that aren't ready yet won't be imported. Clips that are ready stay in your media.",
        yes = "Cancel import", no = "Keep importing",
        onYes = { confirmClose = false; vm.cancelImport() }, onNo = { confirmClose = false },
    )
}

/**
 * The folder chips above the files: All folders, Root (files in no folder), each folder, and "+ Folder". Tapping the
 * chosen folder again opens its menu (rename, delete).
 */
@Composable
private fun FolderBar(vm: EditorViewModel) {
    var creating by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<MediaFolder?>(null) }
    var deleting by remember { mutableStateOf<MediaFolder?>(null) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        FolderChip("All folders", null, vm.mediaFolder == EditorViewModel.FOLDER_ALL) { vm.mediaFolder = EditorViewModel.FOLDER_ALL }
        FolderChip("Root", null, vm.mediaFolder == EditorViewModel.FOLDER_ROOT) { vm.mediaFolder = EditorViewModel.FOLDER_ROOT }
        for (f in vm.folders) Box {
            val on = vm.mediaFolder == f.id
            FolderChip(f.name, Lucide.Folder, on, trailing = if (on) Lucide.MoreVertical else null) { if (on) menuFor = f.id else vm.mediaFolder = f.id }
            androidx.compose.material3.MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme(surface = Kit.Raised, surfaceContainer = Kit.Raised)) {
                androidx.compose.material3.DropdownMenu(menuFor == f.id, { menuFor = null }) {
                    androidx.compose.material3.DropdownMenuItem(
                        { Text("Rename", color = Kit.Text, fontSize = 15.sp) }, { menuFor = null; renaming = f },
                        leadingIcon = { Icon(Lucide.Pencil, null, tint = Kit.Text, modifier = Modifier.size(16.dp)) },
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        { Text("Delete folder", color = Kit.Bad, fontSize = 15.sp) }, { menuFor = null; deleting = f },
                        leadingIcon = { Icon(Lucide.Trash, null, tint = Kit.Bad, modifier = Modifier.size(16.dp)) },
                    )
                }
            }
        }
        FolderChip("Folder", Lucide.Plus, false, outlined = true) { creating = true }
    }
    if (creating) NameDialog("New folder", "", "Create", onYes = { creating = false; vm.createFolder(it) }, onNo = { creating = false })
    renaming?.let { f ->
        NameDialog("Rename folder", f.name, "Rename", onYes = { renaming = null; vm.renameFolder(f.id, it) }, onNo = { renaming = null })
    }
    deleting?.let { f ->
        Confirm(
            title = "Delete folder ${f.name}?",
            text = "Only the folder goes. Its files stay in the project and move back to Root.",
            yes = "Delete", no = "Keep",
            onYes = { deleting = null; vm.deleteFolder(f.id) }, onNo = { deleting = null },
        )
    }
}

@Composable
private fun FolderChip(
    label: String, icon: androidx.compose.ui.graphics.vector.ImageVector?, on: Boolean, outlined: Boolean = false,
    trailing: androidx.compose.ui.graphics.vector.ImageVector? = null, onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val ink = if (on || outlined) Kit.Accent else Kit.Dim
    Row(
        Modifier.clip(shape).background(if (on) Kit.AccentSoft else Kit.Group).border(1.dp, if (on || outlined) Kit.Accent else Kit.Hair, shape)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, tint = ink, modifier = Modifier.size(13.dp)); Spacer(Modifier.width(5.dp)) }
        Text(label, color = ink, fontSize = 12.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
        if (trailing != null) { Spacer(Modifier.width(3.dp)); Icon(trailing, null, tint = ink, modifier = Modifier.size(13.dp)) }
    }
}

/** A small box asking for a name (a new folder, or a folder's new name). */
@Composable
private fun NameDialog(title: String, initial: String, yes: String, onYes: (String) -> Unit, onNo: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onNo,
        containerColor = Kit.Raised,
        title = { Text(title, color = Palette.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = text, onValueChange = { text = it.take(40) }, singleLine = true,
                placeholder = { Text("e.g. B-roll, Music", color = Kit.Faint) },
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Kit.Text, unfocusedTextColor = Kit.Text,
                    focusedBorderColor = Kit.Accent, unfocusedBorderColor = Kit.Hair, cursorColor = Kit.Accent,
                ),
            )
        },
        confirmButton = {
            Text(yes, color = if (text.isBlank()) Kit.Faint else Kit.Accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = text.isNotBlank()) { onYes(text) }.padding(horizontal = 14.dp, vertical = 10.dp))
        },
        dismissButton = {
            Text("Cancel", color = Palette.Text, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onNo).padding(horizontal = 14.dp, vertical = 10.dp))
        },
    )
}

/** Where to file one file: Root or one of the folders. */
@Composable
private fun FolderPicker(vm: EditorViewModel, a: MediaAsset, onDone: () -> Unit) {
    @Composable fun row(label: String, here: Boolean, target: String?) = Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { vm.moveToFolder(setOf(a.id), target); onDone() }.padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Lucide.Folder, null, tint = if (here) Kit.Accent else Kit.Dim, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, color = if (here) Kit.Accent else Kit.Text, fontSize = 15.sp, fontWeight = if (here) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, modifier = Modifier.weight(1f))
        if (here) Icon(Lucide.Check, null, tint = Kit.Accent, modifier = Modifier.size(16.dp))
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDone,
        containerColor = Kit.Raised,
        title = { Text("Move ${a.name}", color = Palette.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                row("Root (no folder)", a.folderId == null, null)
                for (f in vm.folders) row(f.name, a.folderId == f.id, f.id)
                if (vm.folders.isEmpty()) Text("No folders yet. Make one with \u201c+ Folder\u201d.", color = Kit.Dim, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        },
        confirmButton = {
            Text("Cancel", color = Palette.Text, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDone).padding(horizontal = 14.dp, vertical = 10.dp))
        },
    )
}

private val ListTile = Modifier.width(72.dp).aspectRatio(1.6f).clip(SmallTileShape).background(Color(0xFF0B0B0E)).border(1.dp, Color(0xFF26282F), SmallTileShape)
private val NoStart: (MediaAsset, Offset) -> Unit = { _, _ -> }
private val NoDrag: (Offset) -> Unit = {}
private val NoEnd: () -> Unit = {}

/** A file's card: a column (tile, then name and details) in the grid, a row (small picture, then name and details) in the list. */
@Composable
private fun CardSlot(list: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    if (list) Row(modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) { content() }
    else Column(modifier) { content() }
}

@Composable
private fun InfoSlot(list: Boolean, content: @Composable () -> Unit) {
    if (list) Column(Modifier.padding(start = 12.dp, end = 4.dp)) { content() } else content()
}

/** Select, and the grid / list switch, in the line of the file count (the icon shows what a tap switches to). */
@Composable
private fun MediaTools(vm: EditorViewModel) {
    val on = vm.selecting
    Text(
        if (on) "Cancel" else "Select", color = if (on) Kit.Accent else Kit.Text, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
        modifier = Modifier.clip(CircleShape).clickable { if (on) vm.stopSelecting() else vm.startSelecting() }.padding(horizontal = 10.dp, vertical = 6.dp),
    )
    Box(Modifier.size(32.dp).clip(CircleShape).clickable { vm.chooseMediaList(!vm.mediaList) }, contentAlignment = Alignment.Center) {
        ViewIcon(showList = !vm.mediaList, tint = Kit.Dim)
    }
}

/** A tiny drawn icon: four squares (grid) or three lines (list). */
@Composable
private fun ViewIcon(showList: Boolean, tint: Color) {
    androidx.compose.foundation.Canvas(Modifier.size(16.dp)) {
        val r = androidx.compose.ui.geometry.CornerRadius(1.5.dp.toPx())
        if (showList) {
            val h = size.height * 0.16f
            for (i in 0..2) {
                val y = size.height * (0.2f + 0.3f * i) - h / 2
                drawRoundRect(color = tint, topLeft = androidx.compose.ui.geometry.Offset(0f, y), size = androidx.compose.ui.geometry.Size(size.width * 0.18f, h), cornerRadius = r)
                drawRoundRect(color = tint, topLeft = androidx.compose.ui.geometry.Offset(size.width * 0.3f, y), size = androidx.compose.ui.geometry.Size(size.width * 0.7f, h), cornerRadius = r)
            }
        } else {
            val s = size.width * 0.44f
            for (i in 0..1) for (j in 0..1) drawRoundRect(
                color = tint, topLeft = androidx.compose.ui.geometry.Offset(i * (size.width - s), j * (size.height - s)),
                size = androidx.compose.ui.geometry.Size(s, s), cornerRadius = r,
            )
        }
    }
}

/** The bar while files are being ticked: how many, All / None, Move, Delete and Done. Stays put while the files scroll. */
@Composable
private fun SelectionBar(vm: EditorViewModel, visible: List<MediaAsset>) {
    var moving by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var tagging by remember { mutableStateOf(false) }
    val picked = vm.picked
    val allOn = visible.isNotEmpty() && visible.all { it.id in picked }
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(shape).background(Kit.Raised).border(1.dp, Kit.Accent.copy(alpha = 0.6f), shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(if (picked.isEmpty()) "Tap files to select them" else "${picked.size} selected", color = Kit.Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Row(Modifier.padding(top = 6.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            BarAction(if (allOn) "None" else "All", null, Kit.Text) { vm.selectOnly(if (allOn) emptySet() else visible.map { it.id }.toSet()) }
            if (picked.isNotEmpty()) {
                BarAction("Move", Lucide.Folder, Kit.Text) { moving = true }
                BarAction("Tags", null, Kit.Text) { tagging = true }
                BarAction("Delete", Lucide.Trash, Kit.Bad) { confirm = true }
            }
            BarAction("Done", null, Kit.Accent) { vm.stopSelecting() }
        }
    }
    if (moving) MoveManyDialog(vm, picked) { moving = false }
    if (tagging) TagDialog(vm, picked) { tagging = false }
    if (confirm) {
        val used = picked.sumOf { id -> vm.assets[id]?.let { vm.clipsUsing(it) } ?: 0 }
        Confirm(
            title = if (picked.size == 1) "Remove 1 file?" else "Remove ${picked.size} files?",
            text = if (used > 0) "They are used by $used clip${if (used == 1) "" else "s"} on the timeline. Clips stay there, offline, until you import the files again. Files that were already offline are removed with their clips."
            else "They are removed from this project. The files on your phone are not touched.",
            yes = "Remove", no = "Keep",
            onYes = { confirm = false; vm.removeSelected() }, onNo = { confirm = false },
        )
    }
}

@Composable
private fun BarAction(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector?, color: Color, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(10.dp)).background(Kit.Group).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, tint = color, modifier = Modifier.size(14.dp)); Spacer(Modifier.width(5.dp)) }
        Text(label, color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** Where to file all the ticked files: Root or one of the folders. */
@Composable
private fun MoveManyDialog(vm: EditorViewModel, ids: Set<Int>, onDone: () -> Unit) {
    @Composable fun row(label: String, target: String?) = Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { vm.moveToFolder(ids, target); vm.stopSelecting(); onDone() }.padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Lucide.Folder, null, tint = if (target == null) Kit.Dim else Kit.Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, color = Kit.Text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDone,
        containerColor = Kit.Raised,
        title = { Text(if (ids.size == 1) "Move 1 file" else "Move ${ids.size} files", color = Palette.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column {
                row("Root (no folder)", null)
                for (f in vm.folders) row(f.name, f.id)
                if (vm.folders.isEmpty()) Text("No folders yet. Make one with \u201c+ Folder\u201d.", color = Kit.Dim, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        },
        confirmButton = {
            Text("Cancel", color = Palette.Text, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDone).padding(horizontal = 14.dp, vertical = 10.dp))
        },
    )
}

/** A clip's length as people read it: 0:08, 12:40, 1:02:03 (not a timecode, where 08:00 looks like eight minutes). */
internal fun clipLength(us: Long): String {
    val s = ((us + 500_000L) / 1_000_000L).coerceAtLeast(if (us > 0) 1 else 0)
    val h = s / 3600; val m = (s / 60) % 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

private fun specs(a: MediaAsset): String {
    if (a.isAudio) return "Audio · " + a.mime.substringAfter('/').uppercase()
    if (a.isGif) return "GIF · ${a.width}×${a.height}"
    if (a.isImage) return "Picture · ${a.width}×${a.height}"
    val short = min(a.width, a.height)
    val res = if (short >= 2160) "4K" else "${short}p"
    val codec = when (a.mime) {
        "video/avc" -> "H.264"
        "video/hevc" -> "H.265"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/av01" -> "AV1"
        else -> a.mime.substringAfter('/').uppercase()
    }
    return "$res · ${a.fps.roundToIntSafe()} fps · $codec"
}

private fun Float.roundToIntSafe() = kotlin.math.round(this).toInt()

/** O resultado da busca por pasta (achadas e não achadas, com marca em cada uma) e a oferta de mesclar duplicatas. */
@Composable
fun RelinkDialogs(vm: EditorViewModel) {
    val plan = vm.relinkPlan
    if (plan != null) {
        val pickFiles = rememberRelinker(vm)
        val pickFolder = rememberFolderRelinker(vm)
        val chosen = plan.matches.count { it.asset.id !in vm.relinkSkip }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { vm.cancelRelinkPlan() },
            containerColor = Kit.Raised,
            title = { Text("${plan.matches.size} of ${plan.total} media found", color = Kit.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    if (plan.matches.isNotEmpty()) Text("Untick any you don't want to relink.", color = Kit.Dim, fontSize = 13.sp)
                    for (m in plan.matches) {
                        val on = m.asset.id !in vm.relinkSkip
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { vm.toggleRelink(m.asset.id) }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(20.dp).clip(CircleShape).background(if (on) Kit.Accent else Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
                                if (on) Icon(Lucide.Check, null, tint = Kit.Ink, modifier = Modifier.size(13.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(m.asset.name, color = Kit.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "→ ${m.file.name}" + if (m.twins.isNotEmpty()) "  ·  +${m.twins.size} identical" else "",
                                    color = Kit.Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (plan.missing.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text("${plan.missing.size} not found", color = Kit.Bad, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        for (a in plan.missing) Text(a.name, color = Kit.Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(10.dp))
                        Text("Try another folder, or pick the files by hand.", color = Kit.Faint, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            KSecondary("Another folder", Modifier.weight(1f)) { vm.cancelRelinkPlan(); pickFolder() }
                            KSecondary("Pick files", Modifier.weight(1f)) { vm.cancelRelinkPlan(); pickFiles(null) }
                        }
                    }
                }
            },
            confirmButton = {
                Text(
                    "Relink ($chosen)", color = if (chosen > 0) Kit.Accent else Kit.Faint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = chosen > 0) { vm.applyRelink() }.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            },
            dismissButton = {
                Text("Cancel", color = Kit.Text, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { vm.cancelRelinkPlan() }.padding(horizontal = 14.dp, vertical = 10.dp))
            },
        )
    }
    val dups = vm.dupGroups
    if (dups.isNotEmpty()) androidx.compose.material3.AlertDialog(
        onDismissRequest = { vm.keepDuplicates() },
        containerColor = Kit.Raised,
        title = { Text("Merge duplicate media?", color = Kit.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                Text(
                    "The same file is in this project more than once. Merging keeps one, and the clips that used the extra copies will use it.",
                    color = Kit.Dim, fontSize = 14.sp,
                )
                Spacer(Modifier.height(10.dp))
                for (g in dups) Text("${g.first().name}  ×${g.size}", color = Kit.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        confirmButton = {
            Text("Merge", color = Kit.Accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { vm.mergeDuplicates() }.padding(horizontal = 14.dp, vertical = 10.dp))
        },
        dismissButton = {
            Text("Keep both", color = Kit.Text, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { vm.keepDuplicates() }.padding(horizontal = 14.dp, vertical = 10.dp))
        },
    )
}

/** Botão pequeno da faixa de mídia offline: ícone e texto numa linha. */
@Composable
private fun RelinkChip(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.clip(shape).background(Kit.Raised).border(1.dp, Kit.Hair, shape).clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Kit.Text, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(5.dp))
        Text(label, color = Kit.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
