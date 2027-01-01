package com.graden.editor.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.Clip
import com.graden.editor.Efx
import com.graden.editor.Shake
import com.graden.editor.EditorViewModel
import com.graden.editor.Tf
import com.graden.editor.TransformPreset
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * Effects, on a page of its own like Trim, laid out as Premiere's Effect Controls: one list of everything on the
 * clip, each with a header saying what it is doing that folds its controls away, so only the section being edited
 * is open at a time. The sections are Motion (a drag pad plus exact position, scale, rotation and opacity, with
 * keyframe add/remove and jumps), Anchor Point (the fixed point the picture scales and turns about), Crop, Motion
 * Blur (from the keyframed movement), Deep Glow, RGB Split and Chromatic Zoom Blur on picture and adjustment
 * clips alike, and any Mirror effects a preset brought an adjustment layer; a text also links to its own editor. Curve (the timing between keyframes) and Presets (the saved
 * and imported library in folders, including Premiere `.prfpset` import) are pages of their own within this one,
 * picked in the bar at the bottom. Move goes through the same path as dragging on the preview, so on a clip with
 * keyframes it sets the keyframe at the playhead; the anchor point is fixed for the whole clip and moving it
 * compensates position so the picture stays where it is. ✕ takes the visit back, Done keeps it as one undo step.
 */
@Composable
internal fun ColumnScope.TransformControls(vm: EditorViewModel) {
    val clip = vm.transformClip()
    LaunchedEffect(vm.transformClipId, clip == null) { if (vm.transformClipId != null && clip == null) vm.closeTransform(keep = true) }
    var last by remember { mutableStateOf(clip) }
    if (clip != null) last = clip
    val c = last ?: return
    var tab by remember(vm.transformClipId) { mutableIntStateOf(0) }
    var open by remember(vm.transformClipId) { mutableStateOf<Section?>(null) }
    var expandedFolders by remember(vm.transformClipId) { mutableStateOf(setOf(MY_PRESETS)) }
    val tf = vm.shownTf(c)
    val inside = vm.playheadUs >= c.startUs && vm.playheadUs < c.endUs
    val locked = vm.locate(c.id)?.trackId in vm.lockedTracks
    // The one standing line above the controls: a locked layer says so, since none of its controls answer.
    if (locked && !(tab == 1 && vm.curveGraphOpen)) Text(
        "Layer locked", color = Palette.TextDim, fontSize = 12.sp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
    // No length controls here: the length is picked when the layer is created and trimmed
    // by its handles on the timeline.
    when (tab) {
        0 -> ControlsList(vm, c, tf, inside, locked, open, Modifier.weight(1f)) { open = it }
        1 -> CurveTab(vm, c, !locked)
        else -> PresetPanel(vm, Modifier.weight(1f), expandedFolders) { expandedFolders = it }
    }
    TransformTabBar(tab) {
        tab = it
        if (it == 1) vm.prepareTransformCurve()
    }
}

/** The Effects tabs along the bottom: icon over label, the picked one lit. */
@Composable
private fun TransformTabBar(tab: Int, onPick: (Int) -> Unit) {
    val tabs = listOf(
        0 to (Lucide.Settings to "Controls"), 1 to (Lucide.Activity to "Curve"), 2 to (Lucide.Folder to "Presets"),
    )
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        tabs.forEach { (i, iconLabel) ->
            val (icon, label) = iconLabel
            val on = tab == i
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                    .background(if (on) SolidColor(Palette.Accent) else Kit.RaisedFill)
                    .border(1.dp, if (on) SolidColor(Palette.Accent) else Kit.Rim, RoundedCornerShape(12.dp))
                    .clickable { onPick(i) }.padding(vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(icon, label, tint = if (on) Color.White else Palette.TextDim, modifier = Modifier.size(18.dp))
                Text(
                    label, color = if (on) Color.White else Palette.TextDim, fontSize = 10.5.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

// ---- controls: everything on the clip, one collapsible section each -----------------------------------------------

/** The sections of the Controls list. */
private enum class Section { MOTION, ANCHOR, CROP, BLUR, GLOW, SPLIT, CHROMATIC, SHAKE, MIRROR }

/**
 * One section of the Controls list: what its header says, and the controls it folds away. [changed] lights the icon
 * when the section is doing something; [switched] is the on/off state of an effect that has one, turned over by
 * [onSwitch]; [body] the controls while the section is the open one.
 */
private class SectionHead(
    val section: Section,
    val icon: ImageVector,
    val title: String,
    /** What the section is doing now, in a few words. */
    val summary: String,
    val changed: Boolean,
    val onReset: () -> Unit,
    val canReset: Boolean = changed,
    val switched: Boolean? = null,
    val onSwitch: (() -> Unit)? = null,
    val body: @Composable () -> Unit,
)

/**
 * The Controls tab: everything on the clip as one list, as Premiere's Effect Controls. Each header shows whether its
 * section is doing anything (its icon lit when it is), its reset and, for the effects that switch, their switch.
 * Tapping a header opens that section's controls and folds the others away, so one set of controls is on screen at
 * a time; the list scrolls to the section that opened.
 */
@Composable
private fun ControlsList(
    vm: EditorViewModel, c: Clip, tf: Tf, inside: Boolean, locked: Boolean,
    open: Section?, modifier: Modifier, onOpen: (Section?) -> Unit,
) {
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val e = c.efx
    val mb = c.motionBlur
    val opacity = vm.shownOpacity(c)
    val keys = c.keys.size
    val motion = buildList<String> {
        if (keys > 0) add(if (keys == 1) "1 keyframe" else "$keys keyframes")
        if (tf.x != 0f || tf.y != 0f) add("moved")
        if (tf.scale != 1f) add("scale %.0f%%".format(tf.scale * 100f))
        if (tf.rot != 0f) add("%+.0f°".format(tf.rot))
        if (tf.skew != 0f) add("skew %+.0f°".format(tf.skew))
        if (opacity != 1f) add("opacity %.0f%%".format(opacity * 100f))
    }
    val pivotMoved = c.tf.pivotX != 0.5f || c.tf.pivotY != 0.5f
    val crop = buildList<String> {
        if (c.tf.cropL > 0f) add("L %.0f%%".format(c.tf.cropL * 100f))
        if (c.tf.cropT > 0f) add("T %.0f%%".format(c.tf.cropT * 100f))
        if (c.tf.cropR > 0f) add("R %.0f%%".format(c.tf.cropR * 100f))
        if (c.tf.cropB > 0f) add("B %.0f%%".format(c.tf.cropB * 100f))
    }
    val splitOn = e.splitOn && e.split != 0f
    val heads = buildList<SectionHead> {
        add(SectionHead(
            Section.MOTION, Lucide.Move, "Motion", motion.joinToString(" · ").ifEmpty { "No change" },
            changed = motion.isNotEmpty(),
            onReset = {
                vm.editTransform { it.copy(x = 0f, y = 0f, scale = 1f, rot = 0f, skew = 0f, skewAxis = 0f) }
                vm.setTransformOpacity(1f)
            },
            body = { MoveTab(vm, c, tf, inside && !locked, locked, Modifier.height(280.dp)) },
        ))
        add(SectionHead(
            Section.ANCHOR, Lucide.Gyro, "Anchor Point",
            if (pivotMoved) "%.0f%%, %.0f%%".format(c.tf.pivotX * 100f, c.tf.pivotY * 100f) else "Centre",
            changed = pivotMoved, onReset = { vm.setPivot(0.5f, 0.5f) },
            body = { PivotTab(vm, c, !locked, Modifier.height(224.dp)) },
        ))
        if (!c.isCaption) add(SectionHead(
            Section.CROP, Lucide.Crop, "Crop", crop.joinToString(" · ").ifEmpty { "None" },
            changed = crop.isNotEmpty(),
            onReset = { vm.setTransformCrop { it.copy(cropL = 0f, cropT = 0f, cropR = 0f, cropB = 0f) } },
            body = { CropBody(vm, c, !locked) },
        ))
        // Crop and Motion Blur do not draw on text, so a caption does not offer them.
        if (!c.isCaption) add(SectionHead(
            Section.BLUR, Lucide.Droplet, "Motion Blur", if (mb.tune > 0f) "On · shutter %.0f°".format(mb.tune * 360f) else "Off",
            changed = mb.tune > 0f, onReset = { vm.setMotionBlur(mb.copy(tune = 0f)) },
            switched = mb.tune > 0f,
            onSwitch = {
                vm.setMotionBlur(mb.copy(tune = if (mb.tune > 0f) 0f else 1f))
                if (mb.tune <= 0f) onOpen(Section.BLUR)
            },
            body = { BlurBody(vm, c, !locked) },
        ))
        if (!c.isCaption) add(SectionHead(
            Section.GLOW, Lucide.Sun, "Deep Glow", if (e.glow) "On" else "Off", changed = e.glow,
            onReset = {
                vm.setEfx {
                    it.copy(exposure = 0f, radius = 0.055f, falloff = 0.5f, threshold = 0.4f, softness = 0.3f, glowOpacity = 1f,
                        original = 1f, outside = 1f, saturation = 0f, vibrance = 0f, hue = 0f, tintColor = 0xFFFF8A3D.toInt(), tint = 0f)
                }
            },
            // The glow's own controls can differ from the defaults while it is off.
            canReset = e.copy(glow = false) != Efx(glow = false, split = e.split, angle = e.angle, splitOn = e.splitOn,
                czOn = e.czOn, czCenterX = e.czCenterX, czCenterY = e.czCenterY, czStrength = e.czStrength,
                czSampling = e.czSampling, czStyle = e.czStyle, shake = e.shake),
            switched = e.glow,
            onSwitch = {
                vm.setEfx { it.copy(glow = !it.glow) }
                if (!e.glow) onOpen(Section.GLOW)
            },
            body = { GlowBody(vm, e, !locked) },
        ))
        if (!c.isCaption) add(SectionHead(
            Section.SPLIT, Lucide.RgbSplit, "RGB Split",
            if (splitOn) "%.2f · %+.0f°".format(e.split * 8f, e.angle) else "Off",
            changed = splitOn,
            onReset = { vm.setEfx { it.copy(splitOn = true, split = 0f, angle = 0f) } },
            // The amount or angle can differ from the defaults while the split is switched off.
            canReset = e.split != 0f || e.angle != 0f || !e.splitOn,
            switched = splitOn,
            // Off keeps the amount; on brings it back, or an eighth of the picture (the slider's 1.00) if there was none.
            onSwitch = {
                if (splitOn) vm.setEfx { it.copy(splitOn = false) }
                else {
                    vm.setEfx { it.copy(splitOn = true, split = if (it.split != 0f) it.split else 0.125f) }
                    onOpen(Section.SPLIT)
                }
            },
            body = { SplitBody(vm, e, !locked) },
        ))
        if (!c.isCaption) add(SectionHead(
            Section.CHROMATIC, Lucide.Aperture, "Chromatic Zoom Blur",
            if (e.czOn) "%.2f · %s".format(e.czStrength, if (e.czSampling == 1) "Rays" else "Linear") else "Off",
            changed = e.czOn && e.czStrength > 0f,
            onReset = { vm.setEfx { it.copy(czOn = false, czCenterX = 0.5f, czCenterY = 0.5f, czStrength = 0.15f, czSampling = 0, czStyle = 1) } },
            // The centre, strength and choices can differ from the defaults while it is switched off.
            canReset = e.czOn || e.czCenterX != 0.5f || e.czCenterY != 0.5f || e.czStrength != 0.15f || e.czSampling != 0 || e.czStyle != 1,
            switched = e.czOn,
            onSwitch = {
                vm.setEfx { it.copy(czOn = !it.czOn) }
                if (!e.czOn) onOpen(Section.CHROMATIC)
            },
            body = { ChromaticBody(vm, e, !locked) },
        ))
        if (!c.isCaption) add(SectionHead(
            Section.SHAKE, Lucide.Gyro, "Shake",
            if (e.shake.on) listOf("Normal", "Twitchy", "Jumpy")[e.shake.mode] else "Off",
            changed = e.shake.active || (e.shake.on && e.shake.amp > 0f && e.shake.rgb > 0f),
            onReset = { vm.setEfx { it.copy(shake = Shake()) } },
            canReset = e.shake != Shake(),
            switched = e.shake.on,
            onSwitch = {
                vm.setEfx { it.copy(shake = it.shake.copy(on = !it.shake.on)) }
                if (!e.shake.on) onOpen(Section.SHAKE)
            },
            body = { ShakeBody(vm, e.shake, !locked) },
        ))
        if (c.isAdjustment && c.mirrors.isNotEmpty()) add(SectionHead(
            Section.MIRROR, Lucide.Flip, "Mirror",
            "${c.mirrors.size} effect${if (c.mirrors.size == 1) "" else "s"} · from a preset",
            changed = true, onReset = { vm.resetMirrors() },
            body = { MirrorBody(vm, c, !locked) },
        ))
    }
    // Where the first section sits in the list: after a text's link to its editor.
    val first = if (c.isCaption) 1 else 0
    LazyColumn(modifier = modifier.fillMaxWidth(), state = state) {
        if (!c.isAdjustment && !c.isCaption) item(key = "clip") { ClipHead(vm, c) }
        if (c.isCaption) item(key = "text") {
            NavRow(
                Lucide.TypeT, "Text", c.caption?.text?.lineSequence()?.firstOrNull()?.trim().orEmpty(), "Edit",
            ) { vm.openTextFromTransform() }
        }
        for (h in heads) item(key = h.section.name) {
            SectionRow(h, open = open == h.section, enabled = !locked) { onOpen(if (open == h.section) null else h.section) }
        }
        item(key = "end") { Spacer(Modifier.height(12.dp)) }
    }
    // The section that just opened is brought to the top, so its controls come into view.
    LaunchedEffect(open) {
        val i = heads.indexOfFirst { it.section == open }
        if (open != null && i >= 0) scope.launch { state.animateScrollToItem(first + i) }
    }
}

/** The file's name above the list; an adjustment layer or a text has no line of its own. */
@Composable
private fun ClipHead(vm: EditorViewModel, c: Clip) {
    Text(
        vm.assets[c.assetId]?.name ?: "Clip", color = Palette.TextDim, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
    )
}

/** A section's header, and its controls while it is the open one. */
@Composable
private fun SectionRow(h: SectionHead, open: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onToggle)
                .padding(start = 10.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (open) Lucide.ChevronDown else Lucide.ChevronRight, null, tint = Palette.TextDim, modifier = Modifier.size(16.dp))
            Icon(h.icon, null, tint = if (h.changed) Palette.Accent else Palette.TextDim, modifier = Modifier.padding(start = 8.dp).size(18.dp))
            Column(Modifier.weight(1f).padding(start = 10.dp, end = 6.dp)) {
                Text(h.title, color = Palette.Text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(h.summary, color = Palette.TextDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (h.switched != null) Switch(
                checked = h.switched, onCheckedChange = { h.onSwitch?.invoke() }, enabled = enabled,
                colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Palette.Accent),
            )
            if (h.canReset && enabled) Text(
                "Reset", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = if (h.switched != null) 4.dp else 0.dp).clip(CircleShape).background(Kit.RaisedFill)
                    .border(1.dp, Kit.Rim, CircleShape).clickable(onClick = h.onReset).padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Box(Modifier.fillMaxWidth()) { h.body() }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
    }
}

/** A row that leads somewhere else instead of folding open. */
@Composable
private fun NavRow(icon: ImageVector, title: String, note: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick).padding(start = 10.dp, end = 12.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Room where the sections have their chevron, so the icons line up.
        Icon(Lucide.ChevronRight, null, tint = Color.Transparent, modifier = Modifier.size(16.dp))
        Icon(icon, null, tint = Palette.TextDim, modifier = Modifier.padding(start = 8.dp).size(18.dp))
        Column(Modifier.weight(1f).padding(start = 10.dp, end = 6.dp)) {
            Text(title, color = Palette.Text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(note.ifEmpty { "Its words, font and look" }, color = Palette.TextDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            action, color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
}

/** A small name inside a section's controls, for a group of them. */
@Composable
private fun SubHead(text: String) {
    Text(text, color = Palette.TextDim, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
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
                "Paste JSON", color = Palette.Accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Kit.RaisedFill)
                    .border(1.dp, Kit.Rim, RoundedCornerShape(10.dp))
                    .clickable { vm.pasteTransformAnimation() }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            )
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
                    if (vm.transformPresets.isEmpty()) "No presets yet. Import a .prfpset or .json, paste a JSON, or save the current clip."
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
    val mode = when {
        p.anim != null -> "JSON"
        p.anchorMode == TransformPreset.ANCHOR_IN -> "Anchor in"
        p.anchorMode == TransformPreset.ANCHOR_OUT -> "Anchor out"
        p.durationUs > 0L -> "Scale to clip"
        else -> "Saved"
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
                    modifier = Modifier.clip(CircleShape).clickable { vm.deleteTransformPreset(p.name) }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
    }
}

// ---- the sections' controls ----------------------------------------------------------------------------------------

/** Crop values for the Transform clip; the visual Crop page is one tap away for the frame itself. */
@Composable
private fun CropBody(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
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

/** Deep Glow's controls, in two groups; they stay dim until the glow is switched on. */
@Composable
private fun GlowBody(vm: EditorViewModel, e: Efx, enabled: Boolean) {
    val on = enabled && e.glow
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
        if (!e.glow) Text(
            "Off. Switch it on beside the name to see the glow.",
            color = Palette.TextDim, fontSize = 11.5.sp, lineHeight = 15.sp,
        )
        SubHead("Glow")
        ValueSlider("Exposure", e.exposure, -6f, 6f, "%+.2f", on, -6f, 6f) { v -> vm.setEfx { it.copy(exposure = v) } }
        ValueSlider("Radius", e.radius * 100f, 0.5f, 30f, "%.1f%%", on, 0.5f, 50f) { v -> vm.setEfx { it.copy(radius = v / 100f) } }
        ValueSlider("Falloff", e.falloff * 100f, 0f, 100f, "%.0f%%", on, 0f, 100f) { v -> vm.setEfx { it.copy(falloff = v / 100f) } }
        ValueSlider("Threshold", e.threshold * 100f, 0f, 100f, "%.0f%%", on, 0f, 100f) { v -> vm.setEfx { it.copy(threshold = v / 100f) } }
        ValueSlider("Softness", e.softness * 100f, 0f, 100f, "%.0f%%", on, 0f, 100f) { v -> vm.setEfx { it.copy(softness = v / 100f) } }
        ValueSlider("Glow op.", e.glowOpacity * 100f, 0f, 100f, "%.0f%%", on, 0f, 100f) { v -> vm.setEfx { it.copy(glowOpacity = v / 100f) } }
        ValueSlider("Orig. op.", e.original * 100f, 0f, 100f, "%.0f%%", on, 0f, 100f) { v -> vm.setEfx { it.copy(original = v / 100f) } }
        ValueSlider("Outside", e.outside * 100f, 0f, 100f, "%.0f%%", on, 0f, 100f) { v -> vm.setEfx { it.copy(outside = v / 100f) } }
        SubHead("Colour")
        ValueSlider("Saturation", e.saturation * 100f, -100f, 100f, "%+.0f%%", on, -100f, 100f) { v -> vm.setEfx { it.copy(saturation = v / 100f) } }
        ValueSlider("Vibrance", e.vibrance * 100f, -100f, 100f, "%+.0f%%", on, -100f, 100f) { v -> vm.setEfx { it.copy(vibrance = v / 100f) } }
        ValueSlider("Hue shift", e.hue, -360f, 360f, "%+.0f°", on, -360f, 360f) { v -> vm.setEfx { it.copy(hue = v) } }
        Text("Tint color", color = Palette.Text, fontSize = 12.sp)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            for (argb in listOf(0xFFFF8A3D, 0xFFFF3B30, 0xFFFFD60A, 0xFF34C759, 0xFF32D7FF, 0xFF0A84FF, 0xFFBF5AF2, 0xFFFF375F, 0xFFFFFFFF)) {
                val color = argb.toInt()
                Box(
                    Modifier.size(26.dp).clip(CircleShape).background(Color(color))
                        .border(if (e.tintColor == color) 3.dp else 1.dp, if (e.tintColor == color) Palette.Accent else Palette.Line, CircleShape)
                        .clickable(enabled = on) { vm.setEfx { it.copy(tintColor = color, tint = if (it.tint == 0f) 0.5f else it.tint) } },
                )
            }
        }
        ValueSlider("Tint", e.tint * 100f, 0f, 100f, "%.0f%%", on, 0f, 100f) { v -> vm.setEfx { it.copy(tint = v / 100f) } }
    }
}

/** RGB Split's controls: how far red and blue slide apart, and which way; dim until the split is switched on. */
@Composable
private fun SplitBody(vm: EditorViewModel, e: Efx, enabled: Boolean) {
    val on = enabled && e.splitOn
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
        Text(
            "Red and blue slide apart, in the direction of the angle; the clip's opacity fades it.",
            color = Palette.TextDim, fontSize = 11.5.sp, lineHeight = 15.sp,
        )
        // In AbsentMotion's units: 1 moves red and blue an eighth of the picture.
        ValueSlider("RGB split", e.split * 8f, 0f, 2f, "%.2f", on, -8f, 8f) { v -> vm.setEfx { it.copy(split = v / 8f) } }
        ValueSlider("Angle", e.angle, -180f, 180f, "%+.0f°", on, -180f, 180f) { v -> vm.setEfx { it.copy(angle = v) } }
    }
}

/** Shake's controls; dim until switched on. */
@Composable
private fun ShakeBody(vm: EditorViewModel, s: Shake, enabled: Boolean) {
    val on = enabled && s.on
    fun set(change: (Shake) -> Shake) = vm.setEfx { it.copy(shake = change(it.shake)) }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
        Box(Modifier.fillMaxWidth().alpha(if (on) 1f else 0.45f)) {
            KSegmented(listOf("Normal", "Twitchy", "Jumpy"), s.mode, Modifier.fillMaxWidth()) { pick ->
                if (on) set { it.copy(mode = pick) }
            }
        }
        ValueSlider("Amplitude", s.amp, 0f, 3f, "%.2f", on, 0f, 5f) { v -> set { it.copy(amp = v) } }
        ValueSlider("Speed", s.speed, 1f, 30f, "%.1f", on, 0f, 60f) { v -> set { it.copy(speed = v) } }
        ValueSlider("Horizontal", s.x * 100f, 0f, 20f, "%.1f%%", on, 0f, 50f) { v -> set { it.copy(x = v / 100f) } }
        ValueSlider("Vertical", s.y * 100f, 0f, 20f, "%.1f%%", on, 0f, 50f) { v -> set { it.copy(y = v / 100f) } }
        ValueSlider("Zoom", s.zoom * 100f, 0f, 30f, "%.0f%%", on, 0f, 100f) { v -> set { it.copy(zoom = v / 100f) } }
        ValueSlider("Tilt", s.tilt, 0f, 15f, "%.1f°", on, 0f, 45f) { v -> set { it.copy(tilt = v) } }
        ValueSlider("Motion blur", s.blur, 0f, 2f, "%.2f", on, 0f, 4f) { v -> set { it.copy(blur = v) } }
        ValueSlider("RGB split", s.rgb * 100f, 0f, 5f, "%.1f%%", on, 0f, 15f) { v -> set { it.copy(rgb = v / 100f) } }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Edges", color = Palette.Text, fontSize = 12.sp, modifier = Modifier.width(82.dp))
            Box(Modifier.weight(1f).alpha(if (on) 1f else 0.45f)) {
                KSegmented(listOf("Hide", "Show"), if (s.hideEdges) 0 else 1, Modifier.fillMaxWidth()) { pick ->
                    if (on) set { it.copy(hideEdges = pick == 0) }
                }
            }
        }
    }
}

/** Chromatic Zoom Blur's controls, AbsentMotion's: centre, strength, sampling and style; dim until switched on. */
@Composable
private fun ChromaticBody(vm: EditorViewModel, e: Efx, enabled: Boolean) {
    val on = enabled && e.czOn
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
        if (!e.czOn) Text(
            "Off. Switch it on beside the name to see the zoom blur.",
            color = Palette.TextDim, fontSize = 11.5.sp, lineHeight = 15.sp,
        )
        ValueSlider("Center X", e.czCenterX, 0f, 1f, "%.2f", on, 0f, 1f) { v -> vm.setEfx { it.copy(czCenterX = v) } }
        ValueSlider("Center Y", e.czCenterY, 0f, 1f, "%.2f", on, 0f, 1f) { v -> vm.setEfx { it.copy(czCenterY = v) } }
        ValueSlider("Strength", e.czStrength, 0f, 1.9f, "%.2f", on, 0f, 1.9f) { v -> vm.setEfx { it.copy(czStrength = v) } }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Sampling", color = Palette.Text, fontSize = 12.sp, modifier = Modifier.width(82.dp))
            Box(Modifier.weight(1f).alpha(if (on) 1f else 0.45f)) {
                KSegmented(listOf("Linear", "Rays"), e.czSampling, Modifier.fillMaxWidth()) { pick ->
                    if (on) vm.setEfx { it.copy(czSampling = pick) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Style", color = Palette.Text, fontSize = 12.sp, modifier = Modifier.width(82.dp))
            Box(Modifier.weight(1f).alpha(if (on) 1f else 0.45f)) {
                KSegmented(listOf("Classic", "Standard"), e.czStyle, Modifier.fillMaxWidth()) { pick ->
                    if (on) vm.setEfx { it.copy(czStyle = pick) }
                }
            }
        }
        if (e.czStyle == 1) Text(
            "Sampling only changes the Classic style.",
            color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** The Mirror effects a preset left on the adjustment layer: this build only lists them and can take them away. */
@Composable
private fun MirrorBody(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
        Text(
            "Each one folds the picture across a line, in order. They arrive with imported Premiere presets; " +
                "there are no controls for them here yet, apart from taking them all away.",
            color = Palette.TextDim, fontSize = 11.5.sp, lineHeight = 15.sp,
        )
        if (enabled) Text(
            "Remove all", color = Palette.Text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(top = 4.dp).clip(CircleShape).background(Kit.RaisedFill)
                .border(1.dp, Kit.Rim, CircleShape).clickable { vm.resetMirrors() }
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
                // Premiere Transform's Skew and Skew Axis; text does not draw them.
                if (!c.isCaption) {
                    ValueSlider("Skew", tf.skew, -80f, 80f, "%+.0f°", enabled, -80f, 80f) { v ->
                        vm.editTransform { it.copy(skew = v.coerceIn(-80f, 80f)) }
                    }
                    ValueSlider("Skew Axis", tf.skewAxis, -180f, 180f, "%+.0f°", enabled, -180f, 180f) { v ->
                        vm.editTransform { it.copy(skewAxis = v) }
                    }
                }
                ValueSlider("Opacity", vm.shownOpacity(c) * 100f, 0f, 100f, "%.0f%%", enabled, 0f, 100f) { v ->
                    vm.setTransformOpacity(v / 100f)
                }
            }
        }
    }
}

/** Keyframes from inside Effects: jump to the one before/after, add or remove the one at the playhead. */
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

/** The Curve dock inside Effects, or why there is no stretch to shape yet. */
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

/**
 * Motion Blur's controls; its on switch is on the section's header. Tune is the shutter in frames, as
 * AbsentMotion's effect; Shutter Angle is the same shutter as Premiere's Transform shows it (360° is a
 * full frame, so angle = tune × 360), and either slider moves the other.
 */
@Composable
private fun BlurBody(vm: EditorViewModel, c: Clip, enabled: Boolean) {
    val mb = c.motionBlur
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp)) {
        ValueSlider("Tune", mb.tune, 0f, 2f, "%.2f", enabled, 0f, 4f) { v ->
            vm.setMotionBlur(mb.copy(tune = v.coerceIn(0f, 4f)))
        }
        ValueSlider("Shutter Angle", mb.tune * 360f, 0f, 720f, "%.0f°", enabled, 0f, 1440f) { v ->
            vm.setMotionBlur(mb.copy(tune = (v / 360f).coerceIn(0f, 4f)))
        }
        Text(
            "Tune 1.00 is a full frame of shutter (360°). Higher smears further, past one frame.",
            color = Palette.TextDim, fontSize = 11.sp, lineHeight = 14.sp,
        )
        // Which parts of the movement smear: three small keys side by side, each lit while its part blurs.
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BlurKey("Position", mb.position, enabled) { vm.setMotionBlur(mb.copy(position = it)) }
            BlurKey("Scale", mb.scale, enabled) { vm.setMotionBlur(mb.copy(scale = it)) }
            BlurKey("Angle", mb.rotation, enabled) { vm.setMotionBlur(mb.copy(rotation = it)) }
        }
    }
}

/** One of Motion Blur's parts (position, scale, angle): a small key that lights while that part smears. */
@Composable
private fun RowScope.BlurKey(label: String, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Text(
        label, color = if (on) Palette.Text else Palette.TextDim, fontSize = 12.5.sp,
        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, textAlign = TextAlign.Center,
        modifier = Modifier.weight(1f).alpha(if (enabled) 1f else 0.45f).clip(shape)
            .background(if (on) SolidColor(Palette.Accent.copy(alpha = 0.22f)) else Kit.RaisedFill)
            .border(1.dp, if (on) SolidColor(Palette.Accent) else Kit.Rim, shape)
            .clickable(enabled = enabled) { onChange(!on) }
            .padding(vertical = 9.dp),
    )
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
            Text(label, color = Palette.Text, fontSize = 12.sp, maxLines = 1, modifier = Modifier.width(82.dp))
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
