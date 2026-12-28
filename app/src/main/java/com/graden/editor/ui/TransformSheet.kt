package com.graden.editor.ui

import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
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
import com.graden.editor.EditorViewModel
import com.graden.editor.Tf
import com.graden.editor.TransformPreset
import kotlin.math.abs

/**
 * Transform, on a page of its own like Trim: Move (a drag pad plus exact position, scale, rotation and
 * opacity, with keyframe add/remove and jumps), Pivot (the fixed anchor point the picture scales and turns
 * about), Crop, Curve (the stretch's timing, per property if picked) and Blur (Motion Blur from the keyframed
 * movement). Presets opens a panel over the controls with the saved and imported library, including Premiere
 * `.prfpset` import. Move goes through the same path as dragging on the preview, so on a clip with keyframes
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
    var tab by remember(vm.transformClipId) { mutableIntStateOf(0) }
    var presets by remember(vm.transformClipId) { mutableStateOf(false) }
    val tf = vm.shownTf(c)
    val inside = vm.playheadUs >= c.startUs && vm.playheadUs < c.endUs
    val locked = vm.locate(c.id)?.trackId in vm.lockedTracks
    val note = when {
        locked -> "Layer locked"
        presets && c.isAdjustment -> "Adjustment layer · ${vm.framesOf(c)}f · applying keeps its length"
        presets -> "Tap a preset to apply it to this clip"
        c.isAdjustment -> "Adjustment layer · transforms everything below it"
        tab == 1 -> "Fixed for the whole clip · the picture stays put"
        tab == 2 -> "Cut the picture's edges, in percent"
        tab == 3 -> "Timing between keyframes, per property if picked"
        tab == 4 -> "The shutter smears the keyframed movement"
        !inside -> "Playhead is outside this clip"
        c.keys.isNotEmpty() -> "◆ Sets the keyframe at the playhead"
        else -> "Drag the pad, or set exact values"
    }
    if (!(tab == 3 && vm.curveGraphOpen && !presets)) Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(note, color = Palette.TextDim, fontSize = 12.sp, modifier = Modifier.weight(1f))
        val changed = when (tab) {
            0 -> tf.x != 0f || tf.y != 0f || tf.scale != 1f || tf.rot != 0f || vm.shownOpacity(c) != 1f
            1 -> c.tf.pivotX != 0.5f || c.tf.pivotY != 0.5f
            2 -> c.tf.cropped
            4 -> c.motionBlur.tune > 0f
            else -> false
        }
        Text(
            if (presets) "Close" else "Presets", color = Palette.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(end = 8.dp).clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable { presets = !presets }.padding(horizontal = 12.dp, vertical = 8.dp),
        )
        if (changed && !locked && !presets) Text(
            "Reset", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable {
                    when (tab) {
                        0 -> {
                            vm.editTransform { it.copy(x = 0f, y = 0f, scale = 1f, rot = 0f) }
                            vm.setTransformOpacity(1f)
                        }
                        1 -> vm.setPivot(0.5f, 0.5f)
                        2 -> vm.setTransformCrop { it.copy(cropL = 0f, cropT = 0f, cropR = 0f, cropB = 0f) }
                        else -> vm.setMotionBlur(c.motionBlur.copy(tune = 0f))
                    }
                }.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
    if (c.isAdjustment && !presets) Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Length", color = Palette.TextDim, fontSize = 12.sp, modifier = Modifier.weight(1f))
        for (n in listOf(8, 16)) Text(
            "${n}f", color = if (vm.framesOf(c) == n.toLong()) Color.White else Palette.Text,
            fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(CircleShape)
                .background(if (vm.framesOf(c) == n.toLong()) SolidColor(Palette.Accent) else Kit.RaisedFill)
                .border(1.dp, Kit.Rim, CircleShape)
                .clickable(enabled = !locked) { vm.setAdjustmentFrames(n) }
                .padding(horizontal = 12.dp, vertical = 7.dp),
        )
        Text("−", color = Palette.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable(enabled = !locked) { vm.setAdjustmentFrames((vm.framesOf(c) - 1).toInt().coerceAtLeast(1)) }
                .padding(horizontal = 12.dp, vertical = 5.dp))
        Text("${vm.framesOf(c)}f", color = Palette.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Text("+", color = Palette.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable(enabled = !locked) { vm.setAdjustmentFrames((vm.framesOf(c) + 1).toInt()) }
                .padding(horizontal = 12.dp, vertical = 5.dp))
    }
    if (presets) {
        PresetPanel(vm, Modifier.weight(1f)) { presets = false }
    } else {
        KSegmented(listOf("Move", "Pivot", "Crop", "Curve", "Blur"), tab, Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            tab = it
            if (it == 3) vm.prepareTransformCurve()
        }
        when (tab) {
            0 -> MoveTab(vm, c, tf, inside && !locked, locked, Modifier.weight(1f))
            1 -> PivotTab(vm, c, !locked, Modifier.weight(1f))
            2 -> CropTab(vm, c, !locked, Modifier.weight(1f))
            3 -> CurveTab(vm, c, !locked)
            else -> BlurTab(vm, c, !locked, Modifier.weight(1f))
        }
    }
}

/**
 * The preset library over the Transform controls: search, save the current clip, import Premiere
 * `.prfpset` files, and tap a preset to apply it. Imported presets keep their Premiere folder path,
 * summary, anchor mode and a Partial marker for anything this build could not reproduce.
 */
@Composable
private fun PresetPanel(vm: EditorViewModel, modifier: Modifier, onClose: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.importTransformPresets(uris)
    }
    val shown = vm.transformPresets.filter { p ->
        query.isBlank() || p.name.contains(query, true) || p.summary.contains(query, true) ||
            p.ignored.any { it.contains(query, true) }
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Transform presets", color = Palette.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                "Import .prfpset", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(CircleShape).background(Palette.Accent)
                    .clickable { picker.launch(arrayOf("*/*")) }.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        OutlinedTextField(
            query, { query = it }, label = { Text("Search presets") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                name, { name = it }, label = { Text("Name (optional)") }, singleLine = true,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { vm.saveTransformPreset(name.trim()); name = "" }) {
                Text("Save current", color = Palette.Accent)
            }
        }
        vm.presetImportReport?.let { report ->
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(12.dp))
                    .background(Kit.RaisedFill).border(1.dp, Kit.Rim, RoundedCornerShape(12.dp))
                    .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(report, color = Palette.TextDim, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.clearPresetImportReport() }) { Text("Dismiss", color = Palette.Accent) }
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            if (shown.isEmpty()) item {
                Text(
                    if (vm.transformPresets.isEmpty()) "No presets yet. Import a .prfpset or save the current clip."
                    else "No preset matches the search.",
                    color = Palette.TextDim, fontSize = 12.5.sp,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            }
            itemsIndexed(shown, key = { i, p -> "$i-${p.name}" }) { _, p ->
                PresetRow(vm, p) { vm.applyTransformPreset(p); onClose() }
            }
        }
    }
}

@Composable
private fun PresetRow(vm: EditorViewModel, p: TransformPreset, onApply: () -> Unit) {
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
            Modifier.fillMaxWidth().clickable { onApply() }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(parts.last(), color = Palette.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (parts.size > 1) Text(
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
                TextButton(onClick = { vm.deleteTransformPreset(p.name) }) {
                    Text("Delete", color = Palette.TextDim, fontSize = 12.sp)
                }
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
        BarKey(Lucide.ChevronLeft, "Previous keyframe", 36.dp, enabled = c.keys.isNotEmpty()) { vm.jumpTransformKey(false) }
        Text(
            if (here) "◆ Remove keyframe" else "◇ Add keyframe",
            color = if (here) Palette.Accent else Palette.Text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f).alpha(if (enabled) 1f else 0.45f).clip(CircleShape)
                .background(if (here) SolidColor(Palette.Accent.copy(alpha = 0.22f)) else Kit.RaisedFill)
                .border(1.dp, if (here) SolidColor(Palette.Accent) else Kit.Rim, CircleShape)
                .clickable(enabled = enabled) { vm.toggleTransformKey() }
                .padding(horizontal = 12.dp, vertical = 9.dp),
        )
        BarKey(Lucide.ChevronRight, "Next keyframe", 36.dp, enabled = c.keys.isNotEmpty()) { vm.jumpTransformKey(true) }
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
