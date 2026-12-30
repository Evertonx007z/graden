package com.graden.editor.ui

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.Clip
import com.graden.editor.Efx
import com.graden.editor.EditorViewModel
import com.graden.editor.Mirror
import com.graden.editor.FX_BLUR
import com.graden.editor.FX_CROP
import com.graden.editor.FX_MIRROR
import com.graden.editor.FX_MOTION
import com.graden.editor.FX_SPLIT
import com.graden.editor.isNeutral
import com.graden.editor.isOff
import com.graden.editor.Tf
import com.graden.editor.TransformPreset
import kotlin.math.abs

/**
 * The Effects panel of the selected clip: each effect is a section that opens and closes, one at a time. Curve and
 * Presets take the whole panel, with a way back. Changes apply at once; undo takes them back.
 */
@Composable
internal fun ColumnScope.TransformControls(vm: EditorViewModel, onClose: () -> Unit) {
    val clip = vm.transformClip()
    LaunchedEffect(vm.transformClipId, clip == null) { if (vm.transformClipId != null && clip == null) vm.closeTransform(keep = true) }
    LaunchedEffect(vm.selectedClipId) { vm.followSelectionInEffects() }
    var last by remember { mutableStateOf(clip) }
    if (clip != null) last = clip
    val c = last ?: return
    var view by remember(vm.transformClipId) { mutableIntStateOf(VIEW_LIST) }
    var open by remember { mutableStateOf("Motion") }
    var expandedFolders by remember(vm.transformClipId) { mutableStateOf(setOf(MY_PRESETS)) }
    val tf = vm.shownTf(c)
    val inside = vm.playheadUs >= c.startUs && vm.playheadUs < c.endUs
    val locked = vm.locate(c.id)?.trackId in vm.lockedTracks
    val enabled = !locked
    androidx.activity.compose.BackHandler(enabled = view != VIEW_LIST) { view = VIEW_LIST }

    val main = view == VIEW_LIST || view == VIEW_TIMELINE
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (main) {
            PanelTab("This clip", view == VIEW_LIST) { view = VIEW_LIST }
            Spacer(Modifier.width(6.dp))
            PanelTab("Timeline", view == VIEW_TIMELINE) { view = VIEW_TIMELINE }
            Spacer(Modifier.weight(1f))
            PanelTab("+ Add", false) { view = VIEW_ADD }
        } else {
            BarKey(Lucide.ChevronLeft, "Back to effects", 32.dp) { view = VIEW_LIST }
            Text(if (view == VIEW_CURVE) "Curve" else "Add", color = Palette.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 8.dp).weight(1f))
            if (view != VIEW_CURVE) {
                PanelTab("Effects", view == VIEW_ADD) { view = VIEW_ADD }
                Spacer(Modifier.width(6.dp))
                PanelTab("Presets", view == VIEW_PRESETS) { view = VIEW_PRESETS }
            }
        }
        Spacer(Modifier.width(8.dp))
        BarKey(Lucide.X, "Close effects", 32.dp) { onClose() }
    }

    when (view) {
        VIEW_CURVE -> CurveTab(vm, c, enabled)
        VIEW_PRESETS -> PresetPanel(vm, Modifier.weight(1f), expandedFolders) { expandedFolders = it }
        VIEW_ADD -> AddContent(vm, c, Modifier.weight(1f)) { name -> vm.addEffect(name); open = name; view = VIEW_LIST }
        VIEW_TIMELINE -> TimelineContent(vm, c.id, Modifier.weight(1f)) { view = VIEW_LIST }
        else -> Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
            if (!inside) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Playhead is outside this clip", color = Palette.TextDim, fontSize = 12.sp, modifier = Modifier.weight(1f))
                PanelChip("Go to clip", true) { vm.seek(c.startUs) }
            }
            fun toggle(name: String) { open = if (open == name) "" else name }

            Text(
                (when { c.isAdjustment -> "Adjustment layer"; c.isCaption -> "Text"; else -> "Clip" }) + if (locked) " · Layer locked" else "",
                color = Palette.TextDim, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            // The switch shows once there is something to switch.
            fun switchOf(fx: String): Boolean? = if (c.isOff(fx)) false else if (c.isNeutral(fx)) null else true

            @Composable
            fun effect(name: String, fx: String, note: String, content: @Composable () -> Unit) {
                val on = switchOf(fx)
                EffectSection(name, if (on == false) "" else note, open == name, { toggle(name) }, on, { if (enabled) vm.setEffectOn(fx, it) }) {
                    if (on == false) OffNote() else content()
                }
            }

            effect("Motion", FX_MOTION, if (c.keys.isNotEmpty()) "◆ ${c.keys.size}" else "") {
                MotionContent(vm, c, tf, inside && enabled, locked) { view = VIEW_CURVE; vm.prepareTransformCurve() }
            }
            // Crop and Motion Blur do not draw on text.
            if (!c.isCaption) {
                effect("Crop", FX_CROP, "") { CropContent(vm, c, enabled) }
                effect("Motion Blur", FX_BLUR, "") { BlurContent(vm, c, enabled) }
            }
            if (c.isAdjustment) {
                if (c.mirrors.isNotEmpty() || c.isOff(FX_MIRROR)) effect("Mirror", FX_MIRROR, "${c.mirrors.size}") {
                    Column(Modifier.padding(horizontal = 16.dp)) { c.mirrors.forEachIndexed { i, m -> MirrorControls(vm, i, m, enabled) } }
                }
                EffectSection("Deep Glow", "", open == "Deep Glow", { toggle("Deep Glow") }, c.efx.glow, { on -> if (enabled) vm.setEfx { it.copy(glow = on) } }) {
                    if (c.efx.glow) GlowContent(vm, c, enabled) else OffNote()
                }
                effect("RGB Split", FX_SPLIT, "") { SplitContent(vm, c, enabled) }
            }
            AppliedElsewhere(vm, c)
        }
    }
}

private const val VIEW_LIST = 0
private const val VIEW_CURVE = 1
private const val VIEW_PRESETS = 2
private const val VIEW_ADD = 3
private const val VIEW_TIMELINE = 4

@Composable
private fun PanelTab(label: String, on: Boolean, onClick: () -> Unit) {
    Text(
        label, color = if (on) Color.White else Palette.Text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false,
        modifier = Modifier.clip(CircleShape).background(if (on) SolidColor(Palette.Accent) else Kit.RaisedFill)
            .border(1.dp, Kit.Rim, CircleShape).clickable { onClick() }.padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun OffNote() {
    Text("Turned off. Switch it on to edit.", color = Palette.TextDim, fontSize = 12.sp, modifier = Modifier.padding(start = 40.dp, end = 16.dp, bottom = 12.dp))
}

/** The effects this clip can take, and the tools with a page of their own. */
@Composable
private fun AddContent(vm: EditorViewModel, c: Clip, modifier: Modifier, onPick: (String) -> Unit) {
    val names = buildList {
        add("Motion")
        if (!c.isCaption) { add("Crop"); add("Motion Blur") }
        if (c.isAdjustment) { add("Mirror"); add("Deep Glow"); add("RGB Split") }
    }
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in names.chunked(3)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (name in row) AddTile(name, Modifier.weight(1f)) { onPick(name) }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
        if (!c.isCaption && !c.isAdjustment) {
            Text("Other tools", color = Palette.TextDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            val tools = listOf<Pair<String, () -> Unit>>(
                "Color" to { vm.openColor() },
                "Blend" to { vm.openBlend() },
                "Animation" to { vm.openFx(c.id, EditorViewModel.FxSlot.IN) },
                "Stabilize" to { vm.openStab(); Unit },
                "Cinema DOF" to { vm.openCinema(); Unit },
                "Sound" to { vm.openSound(); Unit },
            )
            for (row in tools.chunked(3)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((name, go) in row) AddTile(name, Modifier.weight(1f)) { vm.leaveEffects(); go() }
            }
            Text("Mirror, Deep Glow and RGB Split work on adjustment layers.", color = Palette.TextDim, fontSize = 11.sp)
        }
    }
}

@Composable
private fun AddTile(name: String, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(10.dp)).background(Kit.RaisedFill).border(1.dp, Kit.Rim, RoundedCornerShape(10.dp))
            .clickable { onClick() }.padding(vertical = 14.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) { Text(name, color = Palette.Text, fontSize = 12.5.sp, maxLines = 1) }
}

/** What a clip has applied, in words; empty: nothing. */
private fun appliedTo(c: Clip): String = buildList {
    fun fx(key: String, name: String) { if (c.isOff(key)) add("$name (off)") else if (!c.isNeutral(key)) add(name) }
    fx(FX_MOTION, if (c.keys.isNotEmpty()) "Motion ◆" else "Motion")
    fx(FX_CROP, "Crop")
    fx(FX_BLUR, "Motion Blur")
    fx(FX_MIRROR, "Mirror")
    if (c.efx.glow) add("Deep Glow")
    fx(FX_SPLIT, "RGB Split")
    if (!c.grade.isIdentity) add("Color")
    if (c.speed != 1f || c.ramp.isNotEmpty()) add("Speed")
    if (!c.snd.isDefault) add("Sound")
    if (c.stab != null) add("Stabilize")
    if (c.cinema != null) add("Cinema DOF")
    if (c.blend != com.graden.editor.Blend.NORMAL) add("Blend")
    if (c.transition != null) add("Transition")
    if (c.animIn != null) add("Animation in")
    if (c.animOut != null) add("Animation out")
}.joinToString(" · ")

/** Every clip, text and adjustment layer with what it has applied; a tap goes to it. */
@Composable
private fun TimelineContent(vm: EditorViewModel, current: Long, modifier: Modifier, onShow: () -> Unit) {
    LazyColumn(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (t in vm.tracks) {
            // Sound lanes list only the clips whose sound was changed.
            val clips = t.clips.filter { t.video || !it.snd.isDefault }.sortedBy { it.startUs }
            if (clips.isEmpty()) continue
            item(key = "t${t.id}") {
                val kind = if (t.adjustment) "Adjustment" else if (t.captions) "Text" else if (t.video) "Video" else "Sound"
                Text("${t.name} · $kind", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
            }
            itemsIndexed(clips, key = { _, c -> "c${c.id}" }) { _, c ->
                val title = c.caption?.text?.replace('\n', ' ') ?: if (c.isAdjustment) "Adjustment" else vm.assets[c.assetId]?.name ?: "Clip"
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Kit.RaisedFill)
                        .border(1.dp, if (c.id == current) SolidColor(Palette.Accent) else Kit.Rim, RoundedCornerShape(12.dp))
                        .clickable { if (t.video) { vm.showInEffects(c.id); onShow() } else vm.showInSound(c.id) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Row(Modifier.fillMaxWidth()) {
                        Text(title, color = Palette.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(vm.tc(c.startUs), color = Palette.TextDim, fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(start = 8.dp))
                    }
                    Text(appliedTo(c).ifEmpty { "No effects" }, color = Palette.TextDim, fontSize = 11.5.sp)
                }
            }
        }
    }
}

/** A small rounded button of the panel. */
@Composable
private fun PanelChip(label: String, enabled: Boolean, onClick: () -> Unit) {
    Text(
        label, color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.alpha(if (enabled) 1f else 0.45f).clip(CircleShape).background(Kit.RaisedFill)
            .border(1.dp, Kit.Rim, CircleShape).clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

/** One effect: its header row and, when open, its controls. */
@Composable
private fun EffectSection(
    name: String, note: String, open: Boolean, onToggle: () -> Unit,
    on: Boolean?, onSwitch: (Boolean) -> Unit, content: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
    Row(
        Modifier.fillMaxWidth().clickable { onToggle() }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (open) Lucide.ChevronDown else Lucide.ChevronRight, null, tint = Palette.TextDim, modifier = Modifier.size(16.dp))
        Text(name, color = Palette.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 8.dp).weight(1f))
        Text(note, color = Palette.Accent, fontSize = 11.5.sp)
        if (on != null) Text(
            if (on) "ON" else "OFF", color = if (on) Color.White else Palette.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(start = 10.dp).width(46.dp).clip(CircleShape)
                .background(if (on) SolidColor(Palette.Accent) else Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable { onSwitch(!on) }.padding(vertical = 6.dp),
        )
    }
    if (open) content()
}

/** What the clip has applied from the tools that keep their own page, each a tap away. */
@Composable
private fun AppliedElsewhere(vm: EditorViewModel, c: Clip) {
    val items = ArrayList<Pair<String, () -> Unit>>()
    if (c.isCaption) items += "Text" to { vm.openText(c.id, 0) }
    if (!c.isCaption && !c.isAdjustment) {
        if (!c.grade.isIdentity) items += "Color" to { vm.openColor() }
        if (c.speed != 1f || c.ramp.isNotEmpty()) items += "Speed" to { vm.openTrim(bySpeed = true); Unit }
        if (!c.snd.isDefault) items += "Sound" to { vm.openSound(); Unit }
        if (c.stab != null) items += "Stabilize" to { vm.openStab(); Unit }
        if (c.cinema != null) items += "Cinema DOF" to { vm.openCinema(); Unit }
        if (c.blend != com.graden.editor.Blend.NORMAL) items += "Blend" to { vm.openBlend() }
    }
    if (c.transition != null) items += "Transition" to { vm.openFx(c.id, EditorViewModel.FxSlot.TRANSITION) }
    if (c.animIn != null) items += "Animation in" to { vm.openFx(c.id, EditorViewModel.FxSlot.IN) }
    if (c.animOut != null) items += "Animation out" to { vm.openFx(c.id, EditorViewModel.FxSlot.OUT) }
    for ((name, go) in items) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
        Row(
            Modifier.fillMaxWidth().clickable { vm.leaveEffects(); go() }.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(name, color = Palette.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 24.dp).weight(1f))
            Text("Open", color = Palette.TextDim, fontSize = 12.sp)
            Icon(Lucide.ChevronRight, null, tint = Palette.TextDim, modifier = Modifier.size(16.dp))
        }
    }
}

private const val MY_PRESETS = "My Presets"

/** One folder of the preset library: a Premiere bin path, or the user's own saved presets. */
private class PresetFolder(val name: String, val path: String) {
    val folders = LinkedHashMap<String, PresetFolder>()
    val presets = ArrayList<TransformPreset>()
    val count: Int get() = presets.size + folders.values.sumOf { it.count }
}

/**
 * The preset library as a tab: compact search and save rows, then the library in collapsible
 * folders — the user's own first, then each imported pack by its Premiere bin path. Searching
 * flattens the folders and shows each match's path. Tapping a preset applies it and stays here,
 * so several can be tried in a row; ✕ still takes the whole visit back.
 */
@Composable
private fun PresetPanel(
    vm: EditorViewModel, modifier: Modifier,
    expanded: Set<String>, onExpanded: (Set<String>) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var deleteFolder by remember { mutableStateOf<PresetFolder?>(null) }
    var deletePreset by remember { mutableStateOf<TransformPreset?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.importTransformPresets(uris)
    }
    val searching = query.isNotBlank()
    val shown = vm.transformPresets.filter { p ->
        !searching || p.name.contains(query, true) || p.summary.contains(query, true) ||
            p.ignored.any { it.contains(query, true) }
    }
    // The folder tree: own presets under My Presets, imported ones under their bin path.
    val roots = LinkedHashMap<String, PresetFolder>()
    fun root(name: String) = roots.getOrPut(name) { PresetFolder(name, name) }
    for (p in vm.transformPresets) {
        val parts = p.name.split(" ▸ ")
        var folder = if (!p.imported) root(MY_PRESETS)
            else if (parts.size > 1) root(parts.first())
            else root("Imported")
        if (p.imported) for (segment in parts.drop(1).dropLast(1))
            folder = folder.folders.getOrPut(segment) { PresetFolder(segment, folder.path + " ▸ " + segment) }
        folder.presets += p
    }
    val orderedRoots = listOfNotNull(roots.remove(MY_PRESETS)) + roots.values
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CompactField(query, { query = it }, "Search presets", Modifier.weight(1f))
            Text(
                "Import", color = Color.White, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Palette.Accent)
                    .clickable { picker.launch(arrayOf("*/*")) }.padding(horizontal = 14.dp, vertical = 11.dp),
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CompactField(name, { name = it }, "Name (optional)", Modifier.weight(1f))
            Text(
                "Save current", color = Palette.Accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Kit.RaisedFill)
                    .border(1.dp, Kit.Rim, RoundedCornerShape(10.dp))
                    .clickable { vm.saveTransformPreset(name.trim()); name = "" }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            )
        }
        vm.presetImportReport?.let { report ->
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(12.dp))
                    .background(Kit.RaisedFill).border(1.dp, Kit.Rim, RoundedCornerShape(12.dp))
                    .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(report, color = Palette.TextDim, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f))
                Text(
                    "Dismiss", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(CircleShape).clickable { vm.clearPresetImportReport() }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 6.dp)) {
            if (shown.isEmpty()) item {
                Text(
                    if (vm.transformPresets.isEmpty()) "No presets yet. Import a .prfpset or save the current clip."
                    else "No preset matches the search.",
                    color = Palette.TextDim, fontSize = 12.5.sp,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else if (searching) {
                itemsIndexed(shown, key = { i, p -> "s$i-${p.name}" }) { _, p ->
                    PresetRow(vm, p, depth = 0, showPath = true, onDelete = { deletePreset = p }) { vm.applyTransformPreset(p) }
                }
            } else {
                for (folder in orderedRoots) folderItems(vm, folder, 0, expanded, onExpanded, { deletePreset = it }) { deleteFolder = it }
            }
        }
    }
    deletePreset?.let { preset ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { deletePreset = null },
            title = { Text("Delete preset?") },
            text = { Text("Delete \"${preset.name.split(" ▸ ").last()}\"? This cannot be undone.") },
            confirmButton = {
                Text("Delete", color = Palette.Accent, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { vm.deleteTransformPreset(preset.name); deletePreset = null }
                        .padding(horizontal = 12.dp, vertical = 8.dp))
            },
            dismissButton = {
                Text("Cancel", color = Palette.TextDim,
                    modifier = Modifier.clickable { deletePreset = null }.padding(horizontal = 12.dp, vertical = 8.dp))
            },
        )
    }
    deleteFolder?.let { folder ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { deleteFolder = null },
            title = { Text("Delete folder?") },
            text = { Text("Delete \"${folder.name}\" and its ${folder.count} presets? This cannot be undone.") },
            confirmButton = {
                Text("Delete", color = Palette.Accent, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { vm.deleteTransformPresetFolder(folder.path); deleteFolder = null }
                        .padding(horizontal = 12.dp, vertical = 8.dp))
            },
            dismissButton = {
                Text("Cancel", color = Palette.TextDim,
                    modifier = Modifier.clickable { deleteFolder = null }.padding(horizontal = 12.dp, vertical = 8.dp))
            },
        )
    }
}

/** A folder row and, when open, its subfolders and presets, indented by depth. */
private fun androidx.compose.foundation.lazy.LazyListScope.folderItems(
    vm: EditorViewModel, folder: PresetFolder, depth: Int,
    expanded: Set<String>, onExpanded: (Set<String>) -> Unit,
    onDeletePreset: (TransformPreset) -> Unit,
    onDeleteFolder: (PresetFolder) -> Unit,
) {
    val open = folder.path in expanded
    item(key = "f-${folder.path}") {
        Row(
            Modifier.fillMaxWidth()
                .clickable { onExpanded(if (open) expanded - folder.path else expanded + folder.path) }
                .padding(start = (depth * 16).dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (open) Lucide.ChevronDown else Lucide.ChevronRight, null,
                tint = Palette.TextDim, modifier = Modifier.size(16.dp),
            )
            Icon(Lucide.Folder, null, tint = Palette.Accent, modifier = Modifier.padding(start = 4.dp).size(17.dp))
            Text(
                folder.name, color = Palette.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 8.dp).weight(1f),
            )
            Text("${folder.count}", color = Palette.TextDim, fontSize = 12.sp)
            Icon(
                Lucide.Trash, "Delete folder", tint = Palette.TextDim,
                modifier = Modifier.padding(start = 10.dp).size(16.dp).clickable { onDeleteFolder(folder) },
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
    }
    if (open) {
        for (sub in folder.folders.values) folderItems(vm, sub, depth + 1, expanded, onExpanded, onDeletePreset, onDeleteFolder)
        itemsIndexed(folder.presets, key = { i, p -> "${folder.path}-$i-${p.name}" }) { _, p ->
            PresetRow(vm, p, depth = depth + 1, showPath = false, onDelete = { onDeletePreset(p) }) { vm.applyTransformPreset(p) }
        }
    }
}

/** A one-line text field, compact enough to leave the list its room. */
@Composable
private fun CompactField(value: String, onValue: (String) -> Unit, placeholder: String, modifier: Modifier) {
    Box(
        modifier.height(40.dp).clip(RoundedCornerShape(10.dp)).background(Kit.RaisedFill)
            .border(1.dp, Kit.Rim, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) Text(placeholder, color = Palette.TextDim, fontSize = 13.sp)
        BasicTextField(
            value, onValue, singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(color = Palette.Text, fontSize = 13.sp),
            cursorBrush = SolidColor(Palette.Accent),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun PresetRow(vm: EditorViewModel, p: TransformPreset, depth: Int, showPath: Boolean, onDelete: () -> Unit, onApply: () -> Unit) {
    val parts = p.name.split(" ▸ ")
    val mode = when (p.anchorMode) {
        TransformPreset.ANCHOR_IN -> "Anchor in"
        TransformPreset.ANCHOR_OUT -> "Anchor out"
        else -> if (p.durationUs > 0L) "Scale to clip" else "Saved"
    }
    val duration = if (p.durationUs > 0L) " · %.2fs".format(p.durationUs / 1_000_000.0) else ""
    val summary = p.summary.ifBlank { if (p.imported) "Imported" else "Transform" }
    Column {
        Row(
            Modifier.fillMaxWidth().clickable { onApply() }
                .padding(start = (depth * 16).dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(parts.last(), color = Palette.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (showPath && parts.size > 1) Text(
                    parts.dropLast(1).joinToString(" ▸ "), color = Palette.TextDim, fontSize = 11.sp,
                )
                Text("$summary · $mode$duration", color = Palette.TextDim, fontSize = 11.5.sp)
                if (p.ignored.isNotEmpty()) Text(
                    "Ignored: ${p.ignored.take(3).joinToString(", ")}",
                    color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                if (p.ignored.isNotEmpty()) Text(
                    "Partial", color = Palette.Accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(CircleShape).border(1.dp, Palette.Accent, CircleShape)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
                Text(
                    "Delete", color = Palette.TextDim, fontSize = 12.sp,
                    modifier = Modifier.clip(CircleShape).clickable { onDelete() }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
    }
}

/** Crop values; the visual Crop page is one tap away for the frame itself. */
@Composable
private fun CropContent(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ValueSlider("Left", c.tf.cropL * 100f, 0f, 95f, "%.0f%%", enabled, 0f, 95f) { v ->
            vm.setTransformCrop { it.copy(cropL = (v.coerceAtMost((0.98f - c.tf.cropR) * 100f) / 100f).coerceAtLeast(0f)) }
        }
        ValueSlider("Right", c.tf.cropR * 100f, 0f, 95f, "%.0f%%", enabled, 0f, 95f) { v ->
            vm.setTransformCrop { it.copy(cropR = (v.coerceAtMost((0.98f - c.tf.cropL) * 100f) / 100f).coerceAtLeast(0f)) }
        }
        ValueSlider("Top", c.tf.cropT * 100f, 0f, 95f, "%.0f%%", enabled, 0f, 95f) { v ->
            vm.setTransformCrop { it.copy(cropT = (v.coerceAtMost((0.98f - c.tf.cropB) * 100f) / 100f).coerceAtLeast(0f)) }
        }
        ValueSlider("Bottom", c.tf.cropB * 100f, 0f, 95f, "%.0f%%", enabled, 0f, 95f) { v ->
            vm.setTransformCrop { it.copy(cropB = (v.coerceAtMost((0.98f - c.tf.cropT) * 100f) / 100f).coerceAtLeast(0f)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!c.isAdjustment) PanelChip("Open Crop page", enabled) { vm.openCropFromTransform() }
            if (c.tf.cropped) PanelChip("Reset", enabled) { vm.setTransformCrop { it.copy(cropL = 0f, cropT = 0f, cropR = 0f, cropB = 0f) } }
        }
    }
}

@Composable
private fun GlowContent(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    val e = c.efx
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        // Only the glow: RGB split keeps its values.
        PanelChip("Reset", enabled) { vm.setEfx { Efx(glow = true, split = it.split, angle = it.angle) } }
        if (e.glow) {
            ValueSlider("Exposure", e.exposure, -6f, 6f, "%+.2f", enabled, -6f, 6f) { v -> vm.setEfx { it.copy(exposure = v) } }
            ValueSlider("Radius", e.radius * 100f, 0.5f, 30f, "%.1f%%", enabled, 0.5f, 50f) { v -> vm.setEfx { it.copy(radius = v / 100f) } }
            ValueSlider("Falloff", e.falloff * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setEfx { it.copy(falloff = v / 100f) } }
            ValueSlider("Threshold", e.threshold * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setEfx { it.copy(threshold = v / 100f) } }
            ValueSlider("Softness", e.softness * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setEfx { it.copy(softness = v / 100f) } }
            ValueSlider("Glow op.", e.glowOpacity * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setEfx { it.copy(glowOpacity = v / 100f) } }
            ValueSlider("Orig. op.", e.original * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setEfx { it.copy(original = v / 100f) } }
            ValueSlider("Outside", e.outside * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setEfx { it.copy(outside = v / 100f) } }
            ValueSlider("Saturation", e.saturation * 100f, -100f, 100f, "%+.0f%%", enabled, -100f, 100f) { v -> vm.setEfx { it.copy(saturation = v / 100f) } }
            ValueSlider("Vibrance", e.vibrance * 100f, -100f, 100f, "%+.0f%%", enabled, -100f, 100f) { v -> vm.setEfx { it.copy(vibrance = v / 100f) } }
            ValueSlider("Hue shift", e.hue, -360f, 360f, "%+.0f°", enabled, -360f, 360f) { v -> vm.setEfx { it.copy(hue = v) } }
            Text("Tint color", color = Palette.Text, fontSize = 12.sp)
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                for (argb in listOf(0xFFFF8A3D, 0xFFFF3B30, 0xFFFFD60A, 0xFF34C759, 0xFF32D7FF, 0xFF0A84FF, 0xFFBF5AF2, 0xFFFF375F, 0xFFFFFFFF)) {
                    val color = argb.toInt()
                    Box(
                        Modifier.size(26.dp).clip(CircleShape).background(Color(color))
                            .border(if (e.tintColor == color) 3.dp else 1.dp, if (e.tintColor == color) Palette.Accent else Palette.Line, CircleShape)
                            .clickable(enabled = enabled) { vm.setEfx { it.copy(tintColor = color, tint = if (it.tint == 0f) 0.5f else it.tint) } },
                    )
                }
            }
            ValueSlider("Tint", e.tint * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setEfx { it.copy(tint = v / 100f) } }
        }
    }
}

@Composable
private fun SplitContent(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    val e = c.efx
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        // In AbsentMotion's units: 1 moves red and blue an eighth of the picture.
        ValueSlider("RGB split", e.split * 8f, 0f, 2f, "%.2f", enabled, -8f, 8f) { v -> vm.setEfx { it.copy(split = v / 8f) } }
        ValueSlider("Angle", e.angle, -180f, 180f, "%+.0f°", enabled, -180f, 180f) { v -> vm.setEfx { it.copy(angle = v) } }
        PanelChip("Reset", enabled) { vm.setEfx { it.copy(split = 0f, angle = 0f) } }
    }
}

/** One Mirror effect of an adjustment layer (presets add them): its line's angle and centre, and Remove. */
@Composable
private fun MirrorControls(vm: EditorViewModel, index: Int, m: Mirror, enabled: Boolean) {
    fun change(f: (Mirror) -> Mirror) = vm.setMirrors { list -> list.mapIndexed { i, old -> if (i == index) f(old) else old } }
    // An imported angle may lie outside the slider: show the same direction within -180..180.
    val angle = if (m.angle in -180f..180f) m.angle else (m.angle + 180f).mod(360f) - 180f
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Mirror ${index + 1}", color = Palette.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(
                "Remove", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.alpha(if (enabled) 1f else 0.45f).clip(CircleShape).background(Kit.RaisedFill)
                    .border(1.dp, Kit.Rim, CircleShape)
                    .clickable(enabled = enabled) { vm.setMirrors { list -> list.filterIndexed { i, _ -> i != index } } }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
        ValueSlider("Angle", angle, -180f, 180f, "%+.0f°", enabled, -180f, 180f) { v -> change { it.copy(angle = v) } }
        ValueSlider("Center X", m.cx * 100f, 0f, 100f, "%.1f%%", enabled, -100f, 200f) { v -> change { it.copy(cx = v / 100f) } }
        ValueSlider("Center Y", m.cy * 100f, 0f, 100f, "%.1f%%", enabled, -100f, 200f) { v -> change { it.copy(cy = v / 100f) } }
    }
}

@Composable
private fun MotionContent(vm: EditorViewModel, c: Clip, tf: Tf, enabled: Boolean, locked: Boolean, onCurve: () -> Unit) {
    var anchor by remember(c.id) { mutableStateOf(false) }
    KeyBar(vm, c, !locked)
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 12.dp)) {
        MovePad(tf, enabled, c.id, Modifier.fillMaxWidth().height(140.dp)) { x, y -> vm.editTransform { it.copy(x = x, y = y) } }
        Spacer(Modifier.height(8.dp))
        ValueSlider("X", tf.x * 100f, -100f, 100f, "%+.1f%%", enabled, -300f, 300f) { v -> vm.editTransform { it.copy(x = v / 100f) } }
        ValueSlider("Y", tf.y * 100f, -100f, 100f, "%+.1f%%", enabled, -300f, 300f) { v -> vm.editTransform { it.copy(y = v / 100f) } }
        ValueSlider("Scale", tf.scale * 100f, 10f, 300f, "%.0f%%", enabled, 5f, 2000f) { v ->
            vm.editTransform { it.copy(scale = (v / 100f).coerceIn(0.05f, 20f)) }
        }
        ValueSlider("Rotation", tf.rot, -180f, 180f, "%+.0f°", enabled, -720f, 720f) { v -> vm.editTransform { it.copy(rot = v) } }
        ValueSlider("Opacity", vm.shownOpacity(c) * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setTransformOpacity(v / 100f) }
        // Skew is only drawn on adjustment layers.
        if (c.isAdjustment) {
            ValueSlider("Skew", tf.skew, -70f, 70f, "%+.1f°", enabled, -80f, 80f) { v -> vm.editTransform { it.copy(skew = v) } }
            ValueSlider("Skew axis", tf.skewAxis, -180f, 180f, "%+.0f°", enabled, -360f, 360f) { v -> vm.editTransform { it.copy(skewAxis = v) } }
        }
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelChip("Curve", !locked) { onCurve() }
            PanelChip(if (anchor) "Hide anchor point" else "Anchor point", true) { anchor = !anchor }
        }
        if (anchor) AnchorContent(vm, c, !locked)
    }
}

/** Keyframes from inside Transform: jump to the one before/after, add or remove the one at the playhead. */
@Composable
private fun KeyBar(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    val here = vm.transformKeyHere()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        BarKey(Lucide.ChevronLeft, "Previous keyframe", 32.dp, enabled = c.keys.isNotEmpty()) { vm.jumpTransformKey(false) }
        Row(
            Modifier.alpha(if (enabled) 1f else 0.45f).clip(CircleShape)
                .background(if (here) SolidColor(Palette.Accent.copy(alpha = 0.22f)) else Kit.RaisedFill)
                .border(1.dp, if (here) SolidColor(Palette.Accent) else Kit.Rim, CircleShape)
                .clickable(enabled = enabled) { vm.toggleTransformKey() }
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            KeyDiamond(if (here) Palette.Accent else Palette.Text, plus = !here)
            Text(
                if (here) "Remove" else "Keyframe",
                color = if (here) Palette.Accent else Palette.Text,
                fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
            )
        }
        BarKey(Lucide.ChevronRight, "Next keyframe", 32.dp, enabled = c.keys.isNotEmpty()) { vm.jumpTransformKey(true) }
        val tf = vm.shownTf(c)
        if (enabled && (tf.x != 0f || tf.y != 0f || tf.scale != 1f || tf.rot != 0f || tf.skew != 0f || tf.skewAxis != 0f || vm.shownOpacity(c) != 1f)) {
            Spacer(Modifier.weight(1f))
            Text(
                "Reset", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                    .clickable {
                        vm.editTransform { it.copy(x = 0f, y = 0f, scale = 1f, rot = 0f, skew = 0f, skewAxis = 0f) }
                        vm.setTransformOpacity(1f)
                    }.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

/** A keyframe: a diamond with a plus (add) or a minus (remove) inside, as in the clip pop-up. */
@Composable
private fun KeyDiamond(ink: Color, plus: Boolean) {
    Canvas(Modifier.size(18.dp)) {
        val cx = size.width / 2; val cy = size.height / 2
        val ry = size.height * 0.48f
        val rx = ry * 0.72f
        val stroke = 1.5.dp.toPx()
        val d = androidx.compose.ui.graphics.Path().apply {
            moveTo(cx, cy - ry); lineTo(cx + rx, cy); lineTo(cx, cy + ry); lineTo(cx - rx, cy); close()
        }
        drawPath(d, ink, style = Stroke(stroke, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        val a = rx * 0.48f
        drawLine(ink, Offset(cx - a, cy), Offset(cx + a, cy), stroke, androidx.compose.ui.graphics.StrokeCap.Round)
        if (plus) drawLine(ink, Offset(cx, cy - a), Offset(cx, cy + a), stroke, androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

/** The Curve dock inside Transform, or why there is no stretch to shape yet. */
@Composable
private fun ColumnScope.CurveTab(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    if (c.keys.size < 2) {
        Column(
            Modifier.fillMaxWidth().weight(1f).padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "A curve shapes the stretch between two keyframes. Add one at the playhead, move the playhead, add another, then pick how each property travels between them.",
                color = Palette.TextDim, fontSize = 12.5.sp, lineHeight = 17.sp, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                "◇ Add keyframe", color = Palette.Text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.alpha(if (enabled) 1f else 0.45f).clip(CircleShape).background(Kit.RaisedFill)
                    .border(1.dp, Kit.Rim, CircleShape)
                    .clickable(enabled = enabled) { vm.toggleTransformKey() }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    } else CurveDock(vm, embedded = true)
}

/** Motion Blur from the transform: Tune is the shutter in frames, as AbsentMotion's effect. */
@Composable
private fun BlurContent(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    val mb = c.motionBlur
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (c.keys.isEmpty()) "Add keyframes first: the blur follows the movement between them."
                    else "The picture smears along its keyframed movement, in the preview and the export.",
                    color = Palette.TextDim, fontSize = 11.5.sp, lineHeight = 15.sp,
                )
            }
            Switch(
                checked = mb.tune > 0f,
                onCheckedChange = { vm.setMotionBlur(mb.copy(tune = if (it) 1f else 0f)) },
                enabled = enabled,
                colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Palette.Accent),
            )
        }
        ValueSlider("Tune", mb.tune, 0f, 2f, "%.2f", enabled, 0f, 4f) { v ->
            vm.setMotionBlur(mb.copy(tune = v.coerceIn(0f, 4f)))
        }
        Text(
            "Tune 1.00 is a full frame of shutter. Higher smears further, past one frame.",
            color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp,
        )
        Spacer(Modifier.height(6.dp))
        BlurToggle("Position", mb.position, enabled) { vm.setMotionBlur(mb.copy(position = it)) }
        BlurToggle("Scale", mb.scale, enabled) { vm.setMotionBlur(mb.copy(scale = it)) }
        BlurToggle("Angle", mb.rotation, enabled) { vm.setMotionBlur(mb.copy(rotation = it)) }
    }
}

@Composable
private fun BlurToggle(label: String, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Kit.RaisedFill)
            .border(1.dp, Kit.Rim, RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Palette.Text, fontSize = 13.5.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = on, onCheckedChange = onChange, enabled = enabled,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Palette.Accent),
        )
    }
}

@Composable
private fun AnchorContent(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        PivotPad(c.tf, enabled, c.id, Modifier.fillMaxWidth().height(140.dp)) { x, y -> vm.setPivot(x, y) }
        Spacer(Modifier.height(8.dp))
        ValueSlider("Pivot X", c.tf.pivotX * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setPivot(v / 100f, c.tf.pivotY) }
        ValueSlider("Pivot Y", c.tf.pivotY * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v -> vm.setPivot(c.tf.pivotX, v / 100f) }
        // The nine anchor presets: corners, edges and centre of the whole picture.
        Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (py in listOf(0f, 0.5f, 1f)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (px in listOf(0f, 0.5f, 1f)) {
                    val on = abs(c.tf.pivotX - px) < 0.001f && abs(c.tf.pivotY - py) < 0.001f
                    Box(
                        Modifier.weight(1f).height(30.dp).alpha(if (enabled) 1f else 0.38f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (on) SolidColor(Palette.Accent.copy(alpha = 0.22f)) else Kit.RaisedFill)
                            .border(1.dp, if (on) SolidColor(Palette.Accent) else Kit.Rim, RoundedCornerShape(9.dp))
                            .clickable(enabled = enabled) { vm.setPivot(px, py) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(if (on) 8.dp else 6.dp).clip(CircleShape).background(if (on) Palette.Accent else Palette.TextDim))
                    }
                }
            }
        }
        Text(
            "Scale and rotation turn about this point, on the preview and in the export.",
            color = Palette.TextDim, fontSize = 10.5.sp, lineHeight = 14.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/** The Move drag pad: relative dragging, snapping X/Y to the canvas centre with a tick. */
@Composable
private fun MovePad(tf: Tf, enabled: Boolean, clipId: Long, modifier: Modifier, onMove: (Float, Float) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val now by rememberUpdatedState(tf)
    val move by rememberUpdatedState(onMove)
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier.alpha(if (enabled) 1f else 0.45f).clip(shape).background(Color(0xFF101115)).border(1.dp, Kit.Rim, shape)
            .pointerInput(enabled, clipId) {
                if (!enabled) return@pointerInput
                var rawX = 0f
                var rawY = 0f
                var snappedX = false
                var snappedY = false
                detectDragGestures(
                    onDragStart = {
                        rawX = now.x
                        rawY = now.y
                        snappedX = rawX == 0f
                        snappedY = rawY == 0f
                    },
                    onDrag = { change, drag ->
                        change.consume()
                        rawX += drag.x / size.width * 0.45f
                        rawY += drag.y / size.height * 0.45f
                        val sx = abs(rawX) < 0.004f
                        val sy = abs(rawY) < 0.004f
                        if ((sx && !snappedX) || (sy && !snappedY)) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        snappedX = sx
                        snappedY = sy
                        move(if (sx) 0f else rawX, if (sy) 0f else rawY)
                    },
                )
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val grid = Color.White.copy(alpha = 0.07f)
            for (f in listOf(1f / 3f, 2f / 3f)) {
                drawLine(grid, Offset(size.width * f, 0f), Offset(size.width * f, size.height), 1.dp.toPx())
                drawLine(grid, Offset(0f, size.height * f), Offset(size.width, size.height * f), 1.dp.toPx())
            }
            drawLine(Palette.Accent.copy(alpha = 0.35f), Offset(size.width / 2f, 0f), Offset(size.width / 2f, size.height), 1.dp.toPx())
            drawLine(Palette.Accent.copy(alpha = 0.35f), Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), 1.dp.toPx())
            val at = Offset(
                (tf.x.coerceIn(-0.5f, 0.5f) + 0.5f) * size.width,
                (tf.y.coerceIn(-0.5f, 0.5f) + 0.5f) * size.height,
            )
            drawCircle(Palette.Accent.copy(alpha = 0.25f), 13.dp.toPx(), at)
            drawCircle(Palette.Accent, 6.dp.toPx(), at)
            drawCircle(Color.White, 2.dp.toPx(), at)
        }
        Text(
            if (enabled) "Drag to move" else "Outside the clip",
            color = Palette.TextDim, fontSize = 10.5.sp,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }
}

/** The Pivot drag pad: relative dragging across the picture, snapping to the nine anchor points. */
@Composable
private fun PivotPad(tf: Tf, enabled: Boolean, clipId: Long, modifier: Modifier, onPivot: (Float, Float) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val now by rememberUpdatedState(tf)
    val pivot by rememberUpdatedState(onPivot)
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier.alpha(if (enabled) 1f else 0.45f).clip(shape).background(Color(0xFF101115)).border(1.dp, Kit.Rim, shape)
            .pointerInput(enabled, clipId) {
                if (!enabled) return@pointerInput
                var rawX = 0.5f
                var rawY = 0.5f
                var snappedX = false
                var snappedY = false
                fun snap(v: Float): Float {
                    val target = listOf(0f, 0.5f, 1f).minByOrNull { abs(v - it) } ?: v
                    return if (abs(v - target) < 0.025f) target else v
                }
                detectDragGestures(
                    onDragStart = {
                        rawX = now.pivotX
                        rawY = now.pivotY
                        snappedX = snap(rawX) == rawX
                        snappedY = snap(rawY) == rawY
                    },
                    onDrag = { change, drag ->
                        change.consume()
                        rawX = (rawX + drag.x / size.width).coerceIn(-0.05f, 1.05f)
                        rawY = (rawY + drag.y / size.height).coerceIn(-0.05f, 1.05f)
                        val x = snap(rawX.coerceIn(0f, 1f))
                        val y = snap(rawY.coerceIn(0f, 1f))
                        val sx = x == 0f || x == 0.5f || x == 1f
                        val sy = y == 0f || y == 0.5f || y == 1f
                        if ((sx && !snappedX) || (sy && !snappedY)) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        snappedX = sx
                        snappedY = sy
                        pivot(x, y)
                    },
                )
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val grid = Color.White.copy(alpha = 0.09f)
            for (f in listOf(0.5f)) {
                drawLine(grid, Offset(size.width * f, 0f), Offset(size.width * f, size.height), 1.dp.toPx())
                drawLine(grid, Offset(0f, size.height * f), Offset(size.width, size.height * f), 1.dp.toPx())
            }
            for (fx in listOf(0f, 0.5f, 1f)) for (fy in listOf(0f, 0.5f, 1f)) {
                val p = Offset(
                    fx * size.width + if (fx == 0f) 7.dp.toPx() else if (fx == 1f) -7.dp.toPx() else 0f,
                    fy * size.height + if (fy == 0f) 7.dp.toPx() else if (fy == 1f) -7.dp.toPx() else 0f,
                )
                drawCircle(Color.White.copy(alpha = 0.28f), 2.5.dp.toPx(), p)
            }
            val at = Offset(tf.pivotX * size.width, tf.pivotY * size.height)
            val arm = 11.dp.toPx()
            drawCircle(Palette.Accent.copy(alpha = 0.22f), 14.dp.toPx(), at)
            drawCircle(Palette.Accent, 7.dp.toPx(), at, style = Stroke(1.5.dp.toPx()))
            drawLine(Palette.Accent, Offset(at.x - arm, at.y), Offset(at.x + arm, at.y), 1.5.dp.toPx())
            drawLine(Palette.Accent, Offset(at.x, at.y - arm), Offset(at.x, at.y + arm), 1.5.dp.toPx())
            drawCircle(Color.White, 2.dp.toPx(), at)
        }
        Text(
            "Drag the anchor point",
            color = Palette.TextDim, fontSize = 10.5.sp,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }
}

/** One exact value: a slider for the common range, tap the number to type a wider one. */
@Composable
private fun ValueSlider(
    label: String,
    value: Float,
    min: Float,
    max: Float,
    format: String,
    enabled: Boolean,
    numericMin: Float,
    numericMax: Float,
    onChange: (Float) -> Unit,
) {
    var typing by remember(label) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().height(42.dp).alpha(if (enabled) 1f else 0.45f)) {
        Row(Modifier.fillMaxWidth().height(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Palette.Text, fontSize = 12.sp, modifier = Modifier.width(58.dp))
            Spacer(Modifier.weight(1f))
            Text(
                format.format(value), color = Palette.Accent, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(enabled = enabled) { typing = true }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Slider(
            value = value.coerceIn(min, max),
            onValueChange = { if (enabled) onChange(it) },
            valueRange = min..max,
            enabled = enabled,
            colors = SliderDefaults.colors(thumbColor = Palette.Accent, activeTrackColor = Palette.Accent, inactiveTrackColor = Palette.Line),
            modifier = Modifier.fillMaxWidth().height(24.dp),
        )
    }
    if (typing) NumberEntry(label, value, numericMin, numericMax, { typing = false }) { onChange(it) }
}
