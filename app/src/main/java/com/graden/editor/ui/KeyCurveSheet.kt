package com.graden.editor.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.CurveProp
import com.graden.editor.EditorViewModel
import com.graden.editor.KCurve
import com.graden.editor.KeyCurves
import com.graden.editor.KeyCurves.YHI
import com.graden.editor.KeyCurves.YLO
import kotlin.math.abs
import kotlin.math.hypot

private val Warm = Brush.verticalGradient(listOf(Color(0xFF3A2918), Color(0xFF261A10)))

/**
 * The curve between two keyframes. First a grid of ready-made curves (Original is the keyframe's own, Custom is shaped
 * by hand); tapping the lit one again opens it as points to drag, add and take away, with the playhead running through.
 * Everything shows on the picture as it is picked; ✕ puts it all back, ✓ keeps it as one undo step.
 */
@Composable
internal fun ColumnScope.CurveDock(vm: EditorViewModel, embedded: Boolean = false) {
    val seg = vm.curveEditing()
    LaunchedEffect(vm.curveKeySrc, seg == null) {
        if (seg == null && !embedded && vm.curveKeySrc != null) vm.closeCurve()
        // Embutida, o trecho pode sumir debaixo dela (desfazer um preset troca os tempos): reprepara sozinha.
        else if (seg == null && embedded) vm.prepareTransformCurve()
    }
    var last by remember { mutableStateOf(seg) }
    if (seg != null) last = seg
    val (a, _) = last ?: return
    var editing by remember { mutableStateOf(false) }
    // What the picked property's own curve was as the editor opened (null: it followed the stretch), for ✕ and reset.
    var editStart by remember { mutableStateOf<KCurve?>(null) }
    var editReset by remember { mutableStateOf<KCurve?>(null) }
    fun arm(prop: CurveProp, key: com.graden.editor.Key) {
        editStart = key.curveFor(prop)
        editReset = key.effectiveCurve(prop) ?: KeyCurves.of(key)
    }
    val edit = { arm(vm.curveProp, a); if (editStart == null) vm.setCurve(editReset); editing = true }
    // Another stretch of the same clip, without shutting the sheet: its own preset, its own custom shape.
    val switch: (Int) -> Unit = { direction ->
        vm.gotoCurveSegment(direction)
        vm.curveEditing()?.first?.let { arm(vm.curveProp, it) }
    }
    val pickProp = { prop: CurveProp ->
        vm.curveProp = prop
        arm(prop, a)
        if (editing && editStart == null) vm.setCurve(editReset)
    }
    // O trecho pode trocar por baixo do gráfico aberto (preset aplicado/desfeito): rearma cancelar/reset
    // a partir do trecho novo, senão o ✕ escreveria a curva do trecho antigo no keyframe novo.
    LaunchedEffect(vm.curveKeySrc) { if (editing) vm.curveEditing()?.first?.let { arm(vm.curveProp, it) } }
    if (!editing) Presets(vm, a, embedded, onEdit = edit, onSwitch = switch, onProp = pickProp)
    else key(vm.curveKeySrc, vm.curveProp) {
        PointEditor(vm, a, editStart, editReset, onBack = { editing = false }, onSwitch = switch, onProp = pickProp)
    }
}

/** All, or one property of the stretch: a dot marks a property with a curve of its own. */
@Composable
private fun PropertyBar(vm: EditorViewModel, a: com.graden.editor.Key, onProp: (CurveProp) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        for (prop in CurveProp.entries) {
            val on = vm.curveProp == prop
            val own = prop != CurveProp.ALL && a.curveFor(prop) != null
            Row(
                Modifier.clip(CircleShape)
                    .background(if (on) SolidColor(Palette.Accent.copy(alpha = 0.22f)) else Kit.RaisedFill)
                    .border(1.dp, if (on) SolidColor(Palette.Accent) else Kit.Rim, CircleShape)
                    .clickable { onProp(prop) }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(prop.label, color = if (on) Palette.Text else Palette.TextDim, fontSize = 12.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                if (own) Box(Modifier.size(5.dp).clip(CircleShape).background(Palette.Accent))
            }
        }
    }
}

@Composable
private fun BottomBar(vararg items: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        items.forEach { it() }
    }
}

/** Which stretch of the clip the sheet is on, with a step to the one before or after it. */
@Composable
private fun SegmentBar(vm: EditorViewModel, onSwitch: (Int) -> Unit) {
    val spans = vm.curveSegmentSpans()
    val i = vm.curveSegmentIndex()
    if (spans.size < 2 || i !in spans.indices) return
    fun fmt(us: Long): String {
        val tenths = (us / 100_000L).coerceAtLeast(0L)
        return "%d:%02d.%d".format(tenths / 600, (tenths / 10) % 60, tenths % 10)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        BarKey(Lucide.ChevronLeft, "Previous segment", 36.dp, enabled = i > 0) { onSwitch(-1) }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Segment ${i + 1} of ${spans.size}", color = Palette.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text("${fmt(spans[i].first)} – ${fmt(spans[i].second)}", color = Palette.TextDim, fontSize = 11.sp)
        }
        BarKey(Lucide.ChevronRight, "Next segment", 36.dp, enabled = i < spans.lastIndex) { onSwitch(1) }
    }
}

// ---- the grid -------------------------------------------------------------------------------------------------------

@Composable
private fun ColumnScope.Presets(
    vm: EditorViewModel, a: com.graden.editor.Key, embedded: Boolean,
    onEdit: () -> Unit, onSwitch: (Int) -> Unit, onProp: (CurveProp) -> Unit,
) {
    val own = a.curveFor(vm.curveProp)
    val cur = a.effectiveCurve(vm.curveProp)
    // Em All, curva própria de alguma propriedade também conta: Original só acende sem nenhuma, e limpa todas.
    val anyCurve = a.curve != null || a.posCurve != null || a.scaleCurve != null || a.rotCurve != null || a.opacityCurve != null
    val originalOn = if (vm.curveProp == CurveProp.ALL) !anyCurve else own == null
    val name = cur?.let(KeyCurves::nameOf)
    val tiles = buildList<@Composable () -> Unit> {
        // Original: the property back to the stretch's curve, the stretch back to the keyframe's own ease.
        add { Tile("Original", KeyCurves.of(a.copy(curve = null)), on = originalOn) { if (!originalOn) { vm.setCurve(null); vm.previewCurve(fromStart = true) } } }
        add { Tile("Custom", null, on = cur != null && (name == null || name == "Bezier")) { onEdit() } }
        KeyCurves.PRESETS.forEach { (n, c) ->
            add { Tile(n, c, on = name == n) { if (name == n) onEdit() else { vm.setCurve(c); vm.previewCurve(fromStart = true) } } }
        }
    }
    val half = (tiles.size + 1) / 2
    if (!embedded) DockHeader(
        "Curve", "${vm.curveProp.label} · ${name ?: if (cur == null) "Original" else "Custom"}",
        onCancel = { vm.closeCurve(keep = false) }, onDone = { vm.closeCurve(keep = true) },
    )
    SegmentBar(vm, onSwitch)
    PropertyBar(vm, a, onProp)
    Column(
        Modifier.fillMaxWidth().weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
    ) {
        for (row in listOf(tiles.take(half), tiles.drop(half))) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { row.forEach { it() } }
    }
}

@Composable
private fun Tile(name: String, c: KCurve?, on: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(64.dp, 56.dp).clip(shape).background(if (on) Warm else Kit.RaisedFill)
                .border(if (on) 1.5.dp else 1.dp, if (on) Brush.verticalGradient(listOf(Palette.Accent, Palette.Accent.copy(alpha = 0.6f))) else Kit.Rim, shape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (c != null) Canvas(Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 12.dp)) {
                val w = size.width; val h = size.height
                // 0..1 fills the tile.
                fun y(v: Float) = h - v * h
                val p = Path()
                for (i in 0..48) { val t = i / 48f; val o = Offset(t * w, y(c.at(t))); if (i == 0) p.moveTo(o.x, o.y) else p.lineTo(o.x, o.y) }
                val ink = Palette.Accent.copy(alpha = if (on) 0.45f else 1f)
                drawPath(p, ink, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                drawCircle(ink, 2.2.dp.toPx(), Offset(0f, y(0f)))
                drawCircle(ink, 2.2.dp.toPx(), Offset(w, y(1f)))
            }
            if (c == null || on) Sliders(if (on) Palette.Text else Palette.Accent)
        }
        Text(name, color = if (on) Palette.Text else Palette.TextDim, fontSize = 11.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, softWrap = false, modifier = Modifier.padding(top = 5.dp))
    }
}

/** Three sliders: "shape it by hand". */
@Composable
private fun Sliders(ink: Color) {
    Canvas(Modifier.size(30.dp, 22.dp)) {
        val s = 1.5.dp.toPx()
        for ((i, k) in listOf(0.7f, 0.35f, 0.6f).withIndex()) {
            val y = size.height * (0.15f + 0.35f * i)
            drawLine(ink, Offset(0f, y), Offset(size.width, y), s, StrokeCap.Round)
            drawCircle(Color(0xFF16171D), 3.5.dp.toPx(), Offset(size.width * k, y))
            drawCircle(ink, 3.5.dp.toPx(), Offset(size.width * k, y), style = Stroke(s))
        }
    }
}

// ---- the points -----------------------------------------------------------------------------------------------------

@Composable
private fun ColumnScope.PointEditor(
    vm: EditorViewModel, a: com.graden.editor.Key, editStart: KCurve?, editReset: KCurve?,
    onBack: () -> Unit, onSwitch: (Int) -> Unit, onProp: (CurveProp) -> Unit,
) {
    val curve = a.effectiveCurve(vm.curveProp) ?: KeyCurves.of(a)
    var bezierMode by remember { mutableStateOf(curve.bezier?.size == 4) }
    var sel by remember { mutableIntStateOf(-1) }
    if (sel >= curve.pts.size - 1) sel = -1
    val span = vm.curveSpan()
    val at = span?.let { (f, t) -> if (vm.playheadUs in f..t && t > f) (vm.playheadUs - f).toFloat() / (t - f) else null }
    // While the graph is open, Transform hides its timeline so the graph gets the height.
    DisposableEffect(Unit) {
        vm.curveGraphOpen = true
        onDispose { vm.curveGraphOpen = false }
    }
    SegmentBar(vm, onSwitch)
    PropertyBar(vm, a, onProp)
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        // The same stretch shaped by points, or by two cubic bezier handles as in AbsentMotion.
        KSegmented(listOf("Points", "Bezier"), if (bezierMode) 1 else 0, Modifier.width(152.dp)) { pick ->
            if (pick == 1 && !bezierMode) {
                val b = KeyCurves.bezierOf(curve)
                vm.setCurve(KeyCurves.fromBezier(b[0], b[1], b[2], b[3]))
                bezierMode = true
            } else if (pick == 0 && bezierMode) {
                vm.setCurve(KCurve(curve.pts))
                bezierMode = false
            }
        }
        Spacer(Modifier.weight(1f))
        // Add a point at the playhead (or in the widest gap); with a point picked, take it away.
        val removing = sel > 0
        if (!bezierMode) Box(Modifier.size(44.dp).clip(CircleShape).clickable {
            val p = curve.pts
            if (removing) { vm.setCurve(KCurve(p.filterIndexed { i, _ -> i != sel })); sel = -1 }
            else {
                val x = at?.takeIf { t -> p.none { abs(it.first - t) < 0.03f } }
                    ?: p.zipWithNext().maxBy { it.second.first - it.first.first }.let { (l, r) -> (l.first + r.first) / 2 }
                val np = (p + (x to curve.at(x))).sortedBy { it.first }
                vm.setCurve(KCurve(np)); sel = np.indexOfFirst { it.first == x }
            }
        }, contentAlignment = Alignment.Center) { PointGlyph(add = !removing) }
        Spacer(Modifier.width(6.dp))
        Row(
            Modifier.clip(RoundedCornerShape(10.dp)).background(Kit.RaisedFill).border(1.dp, Kit.Rim, RoundedCornerShape(10.dp))
                .clickable(onClick = onBack).padding(start = 12.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(KeyCurves.nameOf(curve) ?: "Custom", color = Palette.Text, fontSize = 14.sp)
            Icon(Lucide.ChevronDown, "Curves", tint = Palette.TextDim, modifier = Modifier.padding(start = 4.dp).size(18.dp))
        }
    }
    if (bezierMode) BezierGraph(vm, curve, at, Modifier.fillMaxWidth().weight(1f).heightIn(min = 140.dp).padding(horizontal = 16.dp, vertical = 10.dp))
    else Graph(vm, curve, at, sel, { sel = it }, Modifier.fillMaxWidth().weight(1f).heightIn(min = 140.dp).padding(horizontal = 16.dp, vertical = 10.dp))
    val start = editReset ?: KeyCurves.of(a.copy(curve = null))
    BottomBar(
        { BarKey(Lucide.X, "Cancel", 40.dp) { vm.setCurve(editStart); onBack() } },
        { BarKey(Lucide.RotateCcw, "Reset", 40.dp, enabled = !curve.near(start)) { vm.setCurve(start); sel = -1 } },
        { PlayKey(vm.isPlaying, 46.dp) { vm.previewCurve() } },
        { DockButton(Lucide.Check, "Done", on = true, onClick = onBack) },
    )
}

/** A point with a plus (add) or minus (take away) beside it. */
@Composable
private fun PointGlyph(add: Boolean) {
    Canvas(Modifier.size(26.dp)) {
        val s = 1.8.dp.toPx()
        val c = Offset(size.width * 0.42f, size.height * 0.58f)
        drawCircle(Palette.Text, size.width * 0.3f, c, style = Stroke(s))
        val m = Offset(size.width * 0.8f, size.height * 0.2f); val r = size.width * 0.15f
        drawLine(Palette.Text, m - Offset(r, 0f), m + Offset(r, 0f), s, StrokeCap.Round)
        if (add) drawLine(Palette.Text, m - Offset(0f, r), m + Offset(0f, r), s, StrokeCap.Round)
    }
}

/**
 * The curve with its points. Time runs left to right, how far along bottom to top; the dashed lines are the start, half
 * way and the end. Drag a point (it catches lightly on those lines, with a tick); drag or tap anywhere else to move the
 * playhead through the stretch. The two end points stay on the keyframes.
 */
@Composable
private fun Graph(vm: EditorViewModel, curve: KCurve, at: Float?, sel: Int, onSel: (Int) -> Unit, modifier: Modifier) {
    val haptics = LocalHapticFeedback.current
    val cur by rememberUpdatedState(curve)
    val onSelNow by rememberUpdatedState(onSel)
    Box(modifier) {
        Canvas(
            Modifier.fillMaxSize()
                .pointerInput(Unit) {
                    val pad = 14.dp.toPx(); val padY = 14.dp.toPx()
                    val reach = 30.dp.toPx()
                    fun toX(v: Float) = pad + v * (size.width - 2 * pad)
                    fun toY(v: Float) = size.height - padY - (v - YLO) / (YHI - YLO) * (size.height - 2 * padY)
                    detectTapGestures { o ->
                        val p = cur.pts
                        val i = p.indices.minBy { hypot(o.x - toX(p[it].first), o.y - toY(p[it].second)) }
                        if (i in 1 until p.size - 1 && hypot(o.x - toX(p[i].first), o.y - toY(p[i].second)) < reach) onSelNow(i)
                        else { onSelNow(-1); vm.seekCurve((o.x - pad) / (size.width - 2 * pad)) }
                    }
                }
                .pointerInput(Unit) {
                    val pad = 14.dp.toPx(); val padY = 14.dp.toPx()
                    val reach = 30.dp.toPx()
                    fun toX(v: Float) = pad + v * (size.width - 2 * pad)
                    fun toY(v: Float) = size.height - padY - (v - YLO) / (YHI - YLO) * (size.height - 2 * padY)
                    fun fromX(px: Float) = ((px - pad) / (size.width - 2 * pad)).coerceIn(0f, 1f)
                    fun fromY(py: Float) = (YLO + (size.height - padY - py) / (size.height - 2 * padY) * (YHI - YLO)).coerceIn(YLO, YHI)
                    var held = -1
                    var caught = false
                    detectDragGestures(
                        onDragStart = { o ->
                            val p = cur.pts
                            val i = (1 until p.size - 1).minByOrNull { hypot(o.x - toX(p[it].first), o.y - toY(p[it].second)) }
                            held = if (i != null && hypot(o.x - toX(p[i].first), o.y - toY(p[i].second)) < reach) i else -1
                            onSelNow(held)
                            if (held < 0) vm.seekCurve(fromX(o.x))
                        },
                        onDragEnd = { held = -1 }, onDragCancel = { held = -1 },
                    ) { ch, _ ->
                        ch.consume()
                        if (held < 0) { vm.seekCurve(fromX(ch.position.x)); return@detectDragGestures }
                        val p = cur.pts
                        if (held >= p.size - 1) return@detectDragGestures
                        val x = fromX(ch.position.x).coerceIn(p[held - 1].first + 0.02f, p[held + 1].first - 0.02f)
                        var y = fromY(ch.position.y)
                        val hit = floatArrayOf(0f, 0.5f, 1f).firstOrNull { abs(y - it) < 0.035f }
                        if (hit != null) y = hit
                        if (hit != null && !caught) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        caught = hit != null
                        vm.setCurve(KCurve(p.mapIndexed { i, q -> if (i == held) x to y else q }))
                    }
                }
        ) {
            val pad = 14.dp.toPx(); val padY = 14.dp.toPx()
            fun toX(v: Float) = pad + v * (size.width - 2 * pad)
            fun toY(v: Float) = size.height - padY - (v - YLO) / (YHI - YLO) * (size.height - 2 * padY)
            drawRect(Color(0xFF0C0D11))
            drawRect(Color.White.copy(alpha = 0.10f), style = Stroke(1.dp.toPx()))
            val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()))
            for (v in floatArrayOf(0f, 0.5f, 1f)) drawLine(Color.White.copy(alpha = 0.16f), Offset(0f, toY(v)), Offset(size.width, toY(v)), 1.dp.toPx(), pathEffect = dash)
            curveLine(curve, ::toX, ::toY)
            at?.let { t -> drawLine(Color.White, Offset(toX(t), 0f), Offset(toX(t), size.height), 1.5.dp.toPx()) }
            curve.pts.forEachIndexed { i, (x, y) ->
                val o = Offset(toX(x), toY(y))
                drawCircle(Color.Black.copy(alpha = 0.35f), 12.dp.toPx(), o + Offset(0f, 1.5.dp.toPx()))
                drawCircle(Color.White, 11.dp.toPx(), o)
                if (i == sel) drawCircle(Palette.Accent, 6.dp.toPx(), o)
            }
        }
    }
}

/**
 * The stretch as a cubic bezier: two handles, one out of each keyframe, dragged as in AbsentMotion. Drag or tap
 * anywhere else to move the playhead through the stretch.
 */
@Composable
private fun BezierGraph(vm: EditorViewModel, curve: KCurve, at: Float?, modifier: Modifier) {
    val haptics = LocalHapticFeedback.current
    val cur by rememberUpdatedState(curve)
    Box(modifier) {
        Canvas(
            Modifier.fillMaxSize()
                .pointerInput(Unit) {
                    val pad = 14.dp.toPx(); val padY = 14.dp.toPx()
                    val reach = 34.dp.toPx()
                    fun toX(v: Float) = pad + v * (size.width - 2 * pad)
                    fun toY(v: Float) = size.height - padY - (v - YLO) / (YHI - YLO) * (size.height - 2 * padY)
                    fun fromX(px: Float) = ((px - pad) / (size.width - 2 * pad)).coerceIn(0f, 1f)
                    fun fromY(py: Float) = (YLO + (size.height - padY - py) / (size.height - 2 * padY) * (YHI - YLO)).coerceIn(YLO, YHI)
                    var held = -1
                    var caught = false
                    detectDragGestures(
                        onDragStart = { o ->
                            val b = KeyCurves.bezierOf(cur)
                            val ends = listOf(Offset(toX(b[0]), toY(b[1])), Offset(toX(b[2]), toY(b[3])))
                            val i = ends.indices.minByOrNull { hypot(o.x - ends[it].x, o.y - ends[it].y) }
                            held = if (i != null && hypot(o.x - ends[i].x, o.y - ends[i].y) < reach) i else -1
                            if (held < 0) vm.seekCurve(fromX(o.x))
                        },
                        onDragEnd = { held = -1 }, onDragCancel = { held = -1 },
                    ) { ch, _ ->
                        ch.consume()
                        if (held < 0) { vm.seekCurve(fromX(ch.position.x)); return@detectDragGestures }
                        var x = fromX(ch.position.x)
                        var y = fromY(ch.position.y)
                        val hitX = floatArrayOf(0f, 0.5f, 1f).firstOrNull { abs(x - it) < 0.035f }
                        val hitY = floatArrayOf(0f, 0.5f, 1f).firstOrNull { abs(y - it) < 0.035f }
                        if (hitX != null) x = hitX
                        if (hitY != null) y = hitY
                        val hit = hitX != null || hitY != null
                        if (hit && !caught) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        caught = hit
                        val b = KeyCurves.bezierOf(cur).toMutableList()
                        b[held * 2] = x
                        b[held * 2 + 1] = y
                        vm.setCurve(KeyCurves.fromBezier(b[0], b[1], b[2], b[3]))
                    }
                }
        ) {
            val pad = 14.dp.toPx(); val padY = 14.dp.toPx()
            fun toX(v: Float) = pad + v * (size.width - 2 * pad)
            fun toY(v: Float) = size.height - padY - (v - YLO) / (YHI - YLO) * (size.height - 2 * padY)
            drawRect(Color(0xFF0C0D11))
            drawRect(Color.White.copy(alpha = 0.10f), style = Stroke(1.dp.toPx()))
            val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()))
            for (v in floatArrayOf(0f, 0.5f, 1f)) drawLine(Color.White.copy(alpha = 0.16f), Offset(0f, toY(v)), Offset(size.width, toY(v)), 1.dp.toPx(), pathEffect = dash)
            curveLine(curve, ::toX, ::toY)
            at?.let { t -> drawLine(Color.White, Offset(toX(t), 0f), Offset(toX(t), size.height), 1.5.dp.toPx()) }
            val b = KeyCurves.bezierOf(curve)
            val starts = listOf(Offset(toX(0f), toY(0f)), Offset(toX(1f), toY(1f)))
            val ends = listOf(Offset(toX(b[0]), toY(b[1])), Offset(toX(b[2]), toY(b[3])))
            for (i in 0..1) {
                drawLine(Palette.Accent.copy(alpha = 0.55f), starts[i], ends[i], 1.5.dp.toPx())
                drawCircle(Color.White, 5.dp.toPx(), starts[i])
                drawCircle(Color.Black.copy(alpha = 0.35f), 12.dp.toPx(), ends[i] + Offset(0f, 1.5.dp.toPx()))
                drawCircle(Color.White, 11.dp.toPx(), ends[i])
                drawCircle(Palette.Accent, 6.dp.toPx(), ends[i])
            }
        }
    }
}

private fun DrawScope.curveLine(c: KCurve, toX: (Float) -> Float, toY: (Float) -> Float) {
    val p = Path()
    for (i in 0..160) { val t = i / 160f; val x = toX(t); val y = toY(c.at(t)); if (i == 0) p.moveTo(x, y) else p.lineTo(x, y) }
    drawPath(p, Palette.Accent, style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}
