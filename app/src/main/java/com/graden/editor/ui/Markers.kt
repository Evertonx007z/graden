package com.graden.editor.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.EditorViewModel
import com.graden.editor.timecode
import kotlin.math.abs

/** As bandeiras da timeline em botões: toque vai até lá, segure para dar nome ou remover. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MarkerRow(vm: EditorViewModel, onGo: () -> Unit) {
    var naming by remember { mutableStateOf<Long?>(null) }
    val pill = Modifier.clip(CircleShape).background(Kit.Raised)
    LazyRow(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item {
            Text(
                "+ Marcar aqui", color = Kit.Accent, fontSize = 13.sp,
                modifier = pill.clickable {
                    val tol = (1_000_000f / vm.meta.fps).toLong()
                    fun here() = vm.markers.firstOrNull { abs(it - vm.playheadUs) <= tol }
                    if (here() == null) vm.toggleMarker()
                    naming = here()
                }.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        // O número é o mesmo da bandeira na timeline.
        itemsIndexed(vm.markers) { i, m ->
            Text(
                "${i + 1}  " + (vm.markerNames[m] ?: timecode(m, vm.meta.fps)), color = Kit.Text, fontSize = 13.sp, maxLines = 1,
                modifier = pill.border(1.dp, FlagBlue, CircleShape)
                    .combinedClickable(onClick = { vm.seek(m); onGo() }, onLongClick = { naming = m })
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
    naming?.let { m ->
        var text by remember(m) { mutableStateOf(vm.markerNames[m].orEmpty()) }
        AlertDialog(
            onDismissRequest = { naming = null },
            containerColor = Kit.Raised,
            title = { Text("Nome da bandeira", color = Kit.Text, fontSize = 17.sp) },
            text = {
                OutlinedTextField(
                    value = text, onValueChange = { text = it.take(40) }, singleLine = true,
                    placeholder = { Text("ex.: luta no porto", color = Kit.Faint) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Kit.Text, unfocusedTextColor = Kit.Text,
                        focusedBorderColor = Kit.Accent, unfocusedBorderColor = Kit.Hair, cursorColor = Kit.Accent,
                    ),
                )
            },
            confirmButton = {
                Text("Salvar", color = Kit.Accent, fontSize = 14.sp,
                    modifier = Modifier.clickable { vm.nameMarker(m, text); naming = null }.padding(horizontal = 14.dp, vertical = 10.dp))
            },
            dismissButton = {
                Text("Remover bandeira", color = Kit.Bad, fontSize = 14.sp,
                    modifier = Modifier.clickable { vm.removeMarker(m); naming = null }.padding(horizontal = 14.dp, vertical = 10.dp))
            },
        )
    }
}
