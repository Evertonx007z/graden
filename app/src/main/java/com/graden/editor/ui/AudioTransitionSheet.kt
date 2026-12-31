package com.graden.editor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.AudioFade
import com.graden.editor.EditorViewModel

private val LeavingInk = Color(0xFF8AA6FF)
private val ArrivingInk = Color(0xFF6FD9A6)

/** O painel de transições de áudio: abre pelo "+" de um corte numa faixa de áudio. */
@Composable
internal fun ColumnScope.AudioFxDock(vm: EditorViewModel, t: EditorViewModel.FxTarget) {
    val current = vm.fxOf(t)
    val picked = AudioFade.of(current)
    DockHeader("Audio transition", picked?.label ?: "None", onCancel = null, onDone = { vm.closeFx() }) {
        if (current != null) Text(
            "Apply to all", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1,
            modifier = Modifier.clip(CircleShape).background(Kit.RaisedFill).border(1.dp, Kit.Rim, CircleShape)
                .clickable { vm.applyFxToAllCuts() }.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
    Column(
        Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FadeTile("None", picked == null, null, Modifier.weight(1f)) { vm.setFx(null) }
            for (fade in AudioFade.values()) FadeTile(fade.label, picked == fade, fade, Modifier.weight(1f)) { vm.setFx(fade.id) }
        }
        Text(picked?.about ?: "Pick how the sound crosses this cut.", color = Palette.TextDim, fontSize = 12.sp)
        vm.audioFxNote(t)?.let { Text(it, color = Palette.Accent, fontSize = 11.5.sp) }
    }
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 16.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Duration", color = Palette.TextDim, fontSize = 12.sp)
        val min = vm.fxMinUs(t).toFloat()
        val max = vm.fxMaxUs(t).toFloat().coerceAtLeast(min + 1f)
        Slider(
            value = (current?.durationUs ?: 1_000_000L).toFloat().coerceIn(min, max),
            onValueChange = { vm.setFxDuration(it.toLong()) },
            onValueChangeFinished = { vm.previewFx() },
            valueRange = min..max,
            enabled = current != null,
            colors = SliderDefaults.colors(thumbColor = Palette.Accent, activeTrackColor = Palette.Accent, inactiveTrackColor = Palette.Line),
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
        )
        Text(
            if (current == null) "–" else "%.2fs".format(current.durationUs / 1e6), color = Palette.Text, fontSize = 12.sp,
            fontFamily = FontFamily.Monospace, textAlign = TextAlign.End, modifier = Modifier.width(44.dp),
        )
    }
}

@Composable
private fun FadeTile(name: String, selected: Boolean, fade: AudioFade?, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.25f).clip(RoundedCornerShape(8.dp)).background(Color(0xFF0E0F13))
                .border(if (selected) 2.dp else 1.dp, if (selected) Palette.Accent else Palette.Line, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (fade == null) Icon(Lucide.Ban, null, tint = Palette.TextDim, modifier = Modifier.size(20.dp))
            else Canvas(Modifier.fillMaxSize().padding(9.dp)) {
                curve(fade, rising = false, color = LeavingInk)
                curve(fade, rising = true, color = ArrivingInk)
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            name, color = if (selected) Palette.Accent else Palette.TextDim, fontSize = 10.sp, lineHeight = 12.sp,
            maxLines = 2, textAlign = TextAlign.Center,
        )
    }
}

/** A curva de volume de um dos lados: azul saindo, verde entrando. */
private fun DrawScope.curve(fade: AudioFade, rising: Boolean, color: Color) {
    val path = Path()
    val steps = 24
    for (i in 0..steps) {
        val p = i / steps.toFloat()
        val gain = if (rising) fade.rise(p) else fade.fall(p)
        val x = p * size.width
        val y = size.height * (1f - gain)
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
}
