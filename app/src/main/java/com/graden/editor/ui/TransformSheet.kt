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
import com.graden.editor.Tf
import com.graden.editor.TransformPreset
import kotlin.math.abs

/**
 * Transform, on a page of its own like Trim: Move (a drag pad plus exact position, scale, rotation and
 * opacity, with keyframe add/remove and jumps), Pivot (the fixed anchor point the picture scales and turns
 * about), Crop, Curve (the stretch's timing, per property if picked) and Blur (Motion Blur from the keyframed
 * movement). Presets is a tab of its own, with the saved and imported library in folders, including
 * Premiere `.prfpset` import; the tabs sit in a bar at the bottom. Move goes through the same path as dragging on the preview, so on a clip with keyframes
 * it sets the keyframe at the playhead; the pivot is fixed for the whole clip and moving it compensates
 * position so the picture stays where it is. ✕ takes the visit back, Done keeps it as one undo step.
 */
@Composable
internal fun ColumnScope.TransformControls(vm: EditorViewModel) {
    val clip = vm.transformClip()
    LaunchedEffect(vm.transformClipId, clip == null) { if (vm.transformClipId != null && clip == null) vm.closeTransform(keep = true) }
    var last by remember { mutableStateOf(clip) }
    if (clip != null) last = clip
    val c = last ?: return
    var tab by remember(vm.transformClipId) { mutableIntStateOf(-1) }
    var page by remember(vm.transformClipId) { mutableIntStateOf(0) }
    var expandedFolders by remember(vm.transformClipId) { mutableStateOf(setOf(MY_PRESETS)) }
    val tf = vm.shownTf(c)
    val inside = vm.playheadUs >= c.startUs && vm.playheadUs < c.endUs
    val locked = vm.locate(c.id)?.trackId in vm.lockedTracks
    // No standing explanation for adjustment layers or presets: the row only appears when
    // there is something to say, or a Reset to offer at the top right.
    val note = when {
        locked -> "Layer locked"
        tab == 5 || tab == 6 || tab == 8 -> null
        c.isAdjustment && tab == 0 -> null
        !inside -> "Playhead is outside this clip"
        else -> null
    }
    val changed = when (tab) {
        0 -> tf.x != 0f || tf.y != 0f || tf.scale != 1f || tf.rot != 0f || tf.skew != 0f || vm.shownOpacity(c) != 1f
        1 -> c.tf.pivotX != 0.5f || c.tf.pivotY != 0.5f
        2 -> c.tf.cropped
        4 -> c.motionBlur.tune > 0f
        6 -> c.efx.copy(split = Efx().split, angle = Efx().angle) != Efx()
        8 -> c.efx.split != Efx().split || c.efx.angle != Efx().angle
        else -> false
    }
    if (!(tab == 3 && vm.curveGraphOpen) && (note != null || (changed && !locked && tab != 0 && tab != 5))) Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (note != null) Text(note, color = Palette.TextDim, fontSize = 12.sp, modifier = Modifier.weight(1f))
        else Spacer(Modifier.weight(1f))
        if (changed && !locked && tab != 0 && tab != 5) Text(
            "Reset", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable {
                    when (tab) {
                        0 -> {
                            vm.editTransform { it.copy(x = 0f, y = 0f, scale = 1f, rot = 0f, skew = 0f, skewAxis = 0f) }
                            vm.setTransformOpacity(1f)
                        }
                        1 -> vm.setPivot(0.5f, 0.5f)
                        2 -> vm.setTransformCrop { it.copy(cropL = 0f, cropT = 0f, cropR = 0f, cropB = 0f) }
                        6 -> vm.setEfx { Efx().copy(split = it.split, angle = it.angle) }
                        8 -> vm.setEfx { it.copy(split = Efx().split, angle = Efx().angle) }
                        else -> vm.setMotionBlur(c.motionBlur.copy(tune = 0f))
                    }
                }.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
    // No length controls here: the length is picked when the layer is created and trimmed
    // by its handles on the timeline.
    // A list of blocks; an open one takes the whole space, and tapping its title goes back to the list.
    val graph = tab == 3 && vm.curveGraphOpen
    val blocks = listOfNotNull(
        0 to "Motion",
        if (c.isCaption) null else 2 to "Crop",
        if (c.isCaption) null else 4 to "Motion Blur",
        if (c.isAdjustment) 6 to "Deep Glow" else null,
        if (c.isAdjustment) 8 to "RGB Split" else null,
        if (c.isAdjustment) 7 to "Mirror & Skew" else null,
    )
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        for ((i, label) in listOf(0 to "Applied Effects", 1 to "Presets", 2 to "Curves")) Column(
            Modifier.clip(RoundedCornerShape(8.dp)).clickable {
                page = i
                if (i == 2) { tab = 3; vm.prepareTransformCurve() } else if (tab == 3) tab = -1
            }.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(label, color = if (page == i) Palette.Text else Palette.TextDim, fontSize = 13.sp,
                fontWeight = if (page == i) FontWeight.SemiBold else FontWeight.Normal)
            Box(Modifier.padding(top = 4.dp).width(56.dp).height(2.dp)
                .background(if (page == i) SolidColor(Palette.Accent) else SolidColor(Color.Transparent)))
        }
    }
    if (page == 1) {
        PresetPanel(vm, Modifier.weight(1f), expandedFolders) { expandedFolders = it }
        return
    }
    Column(Modifier.weight(1f).fillMaxWidth().then(if (tab == -1) Modifier.verticalScroll(rememberScrollState()) else Modifier)) {
    for ((id, title) in blocks) {
        val open = tab == id || (id == 0 && (tab == 1 || tab == 3))
        if (tab != -1 && !open) continue
        if (!graph) Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp).clip(RoundedCornerShape(10.dp))
                .background(Kit.RaisedFill).clickable { tab = if (open) -1 else id }.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (open) Lucide.ChevronDown else Lucide.ChevronRight, null, tint = Palette.TextDim, modifier = Modifier.size(16.dp))
            Text(title, color = if (open) Palette.Accent else Palette.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 8.dp).weight(1f))
            if (id == 6 || id == 8) {
                Text("fx", color = Palette.TextDim, fontSize = 12.sp, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic)
                Switch(
                    checked = if (id == 6) c.efx.glow else c.efx.split != 0f,
                    onCheckedChange = { on ->
                        if (id == 6) vm.setEfx { it.copy(glow = on) }
                        else vm.setEfx { it.copy(split = if (on) 0.125f else 0f) }
                    },
                    colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Palette.Accent),
                    modifier = Modifier.padding(start = 4.dp).alpha(0.9f),
                )
            }
            if (c.keys.isNotEmpty()) Text("◆", color = Palette.Accent, fontSize = 12.sp, modifier = Modifier.padding(start = 6.dp))
            if (open && id == 0) for ((sub, label) in listOf(0 to "Move", 1 to "Pivot", 3 to "Curve")) Text(
                label, color = if (tab == sub) Color.White else Palette.TextDim, fontSize = 11.5.sp,
                modifier = Modifier.padding(start = 6.dp).clip(CircleShape).background(if (tab == sub) SolidColor(Palette.Accent) else Kit.RaisedFill)
                    .clickable { tab = sub; if (sub == 3) vm.prepareTransformCurve() }.padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        if (!open) continue
    when (tab) {
            0 -> MoveTab(vm, c, tf, inside && !locked, locked, Modifier.weight(1f))
            1 -> PivotTab(vm, c, !locked, Modifier.weight(1f))
            2 -> CropTab(vm, c, !locked, Modifier.weight(1f))
            3 -> CurveTab(vm, c, !locked)
            4 -> BlurTab(vm, c, !locked, Modifier.weight(1f))
            6 -> EffectsTab(vm, c, !locked, Modifier.weight(1f))
            8 -> SplitTab(vm, c, !locked, Modifier.weight(1f))
            7 -> MirrorSkewTab(vm, c, tf, !locked, inside && !locked, Modifier.weight(1f))
            else -> PresetPanel(vm, Modifier.weight(1f), expandedFolders) { expandedFolders = it }
        }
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
                    PresetRow(vm, p, depth = 0, showPath = true) { vm.applyTransformPreset(p) }
                }
            } else {
                for (folder in orderedRoots) folderItems(vm, folder, 0, expanded, onExpanded) { deleteFolder = it }
            }
        }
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
        for (sub in folder.folders.values) folderItems(vm, sub, depth + 1, expanded, onExpanded, onDeleteFolder)
        itemsIndexed(folder.presets, key = { i, p -> "${folder.path}-$i-${p.name}" }) { _, p ->
            PresetRow(vm, p, depth = depth + 1, showPath = false) { vm.applyTransformPreset(p) }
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
private fun PresetRow(vm: EditorViewModel, p: TransformPreset, depth: Int, showPath: Boolean, onApply: () -> Unit) {
    val parts = p.name.split(" ▸ ")
    var confirm by remember { mutableStateOf(false) }
    if (confirm) androidx.compose.material3.AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Delete preset?") },
        text = { Text("Delete \"${parts.last()}\"? This cannot be undone.") },
        confirmButton = {
            Text("Delete", color = Palette.Accent, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { confirm = false; vm.deleteTransformPreset(p.name) }.padding(12.dp))
        },
        dismissButton = {
            Text("Cancel", color = Palette.TextDim, modifier = Modifier.clickable { confirm = false }.padding(12.dp))
        },
    )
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
                    modifier = Modifier.clip(CircleShape).clickable { confirm = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
    }
}

/** Crop values for the Transform clip; the visual Crop page is one tap away for the frame itself. */
@Composable
private fun CropTab(vm: EditorViewModel, c: Clip, enabled: Boolean, modifier: Modifier) {
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Crop", color = Palette.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "Percent of the picture cut off each side. Imported Crop presets land here.",
            color = Palette.TextDim, fontSize = 11.5.sp, lineHeight = 15.sp,
        )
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
        Spacer(Modifier.height(4.dp))
        if (!c.isAdjustment) Text(
            "Open Crop page", color = Palette.Text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.alpha(if (enabled) 1f else 0.45f).clip(CircleShape).background(Kit.RaisedFill)
                .border(1.dp, Kit.Rim, CircleShape)
                .clickable(enabled = enabled) { vm.openCropFromTransform() }
                .padding(horizontal = 14.dp, vertical = 9.dp),
        )
    }
}

@Composable
private fun EffectsTab(vm: EditorViewModel, c: Clip, enabled: Boolean, modifier: Modifier) {
    val e = c.efx
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            if (e.glow) "Deep Glow: On" else "Deep Glow: Off",
            color = if (e.glow) Palette.Accent else Palette.Text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable(enabled = enabled) { vm.setEfx { it.copy(glow = !it.glow) } }
                .padding(horizontal = 14.dp, vertical = 9.dp),
        )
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
private fun SplitTab(vm: EditorViewModel, c: Clip, enabled: Boolean, modifier: Modifier) {
    val e = c.efx
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        // In AbsentMotion's units: 1 moves red and blue an eighth of the picture.
        ValueSlider("RGB split", e.split * 8f, 0f, 2f, "%.2f", enabled, -8f, 8f) { v -> vm.setEfx { it.copy(split = v / 8f) } }
        ValueSlider("Angle", e.angle, -180f, 180f, "%+.0f°", enabled, -180f, 180f) { v -> vm.setEfx { it.copy(angle = v) } }
    }
}

/** Mirror and Skew, which presets can apply. */
@Composable
private fun MirrorSkewTab(vm: EditorViewModel, c: Clip, tf: Tf, unlocked: Boolean, enabled: Boolean, modifier: Modifier) {
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("Mirrors applied: ${c.mirrors.size}", color = Palette.Text, fontSize = 13.sp)
        if (c.mirrors.isNotEmpty()) Text(
            "Remove mirrors", color = Palette.Accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable(enabled = unlocked) { vm.removeMirrors() }.padding(vertical = 10.dp),
        )
        ValueSlider("Skew", tf.skew, -70f, 70f, "%+.1f°", enabled, -89f, 89f) { v -> vm.editTransform { it.copy(skew = v) } }
        ValueSlider("Skew axis", tf.skewAxis, -180f, 180f, "%+.0f°", enabled, -360f, 360f) { v -> vm.editTransform { it.copy(skewAxis = v) } }
    }
}

@Composable
private fun MoveTab(vm: EditorViewModel, c: Clip, tf: Tf, enabled: Boolean, locked: Boolean, modifier: Modifier) {
    Column(modifier.fillMaxWidth()) {
        KeyBar(vm, c, !locked)
        Row(
            Modifier.fillMaxWidth().weight(1f).padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
        MovePad(tf, enabled, c.id, Modifier.weight(1.05f).fillMaxHeight()) { x, y ->
            vm.editTransform { it.copy(x = x, y = y) }
        }
        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
            if (!enabled) Text(
                "Go to clip", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                    .clickable { vm.seek(c.startUs) }.padding(horizontal = 12.dp, vertical = 7.dp),
            )
            ValueSlider("X", tf.x * 100f, -100f, 100f, "%+.1f%%", enabled, -300f, 300f) { v ->
                vm.editTransform { it.copy(x = v / 100f) }
            }
            ValueSlider("Y", tf.y * 100f, -100f, 100f, "%+.1f%%", enabled, -300f, 300f) { v ->
                vm.editTransform { it.copy(y = v / 100f) }
            }
            ValueSlider("Scale", tf.scale * 100f, 10f, 300f, "%.0f%%", enabled, 5f, 2000f) { v ->
                vm.editTransform { it.copy(scale = (v / 100f).coerceIn(0.05f, 20f)) }
            }
            ValueSlider("Rotation", tf.rot, -180f, 180f, "%+.0f°", enabled, -720f, 720f) { v ->
                vm.editTransform { it.copy(rot = v) }
            }
            ValueSlider("Opacity", vm.shownOpacity(c) * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v ->
                vm.setTransformOpacity(v / 100f)
            }
            Text(
                if (c.keys.isNotEmpty()) "Curve still shapes the stretch between keyframes." else "Add a keyframe, then Move writes the next one at the playhead.",
                color = Palette.TextDim, fontSize = 10.5.sp, lineHeight = 14.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        }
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
        if (enabled && (tf.x != 0f || tf.y != 0f || tf.scale != 1f || tf.rot != 0f || tf.skew != 0f || vm.shownOpacity(c) != 1f)) {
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
private fun BlurTab(vm: EditorViewModel, c: Clip, enabled: Boolean, modifier: Modifier) {
    val mb = c.motionBlur
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Motion Blur", color = Palette.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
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
private fun PivotTab(vm: EditorViewModel, c: Clip, enabled: Boolean, modifier: Modifier) {
    Row(modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        PivotPad(c.tf, enabled, c.id, Modifier.weight(1.05f).fillMaxHeight()) { x, y -> vm.setPivot(x, y) }
        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
            ValueSlider("Pivot X", c.tf.pivotX * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v ->
                vm.setPivot(v / 100f, c.tf.pivotY)
            }
            ValueSlider("Pivot Y", c.tf.pivotY * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v ->
                vm.setPivot(c.tf.pivotX, v / 100f)
            }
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
