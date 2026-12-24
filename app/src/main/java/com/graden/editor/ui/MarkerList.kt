package com.graden.editor.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.EditorViewModel
import com.graden.editor.timecode
import kotlin.math.abs

private val MARKER_SORTS = listOf("Tempo", "A–Z", "Z–A")

/** A ordem escolhida, lembrada enquanto o app está aberto. */
private var markerSort by mutableIntStateOf(0)

/** A aba das bandeiras: toque vai até lá; o lápis (ou segurar) dá nome ou remove. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MarkerList(vm: EditorViewModel, onGo: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var naming by remember { mutableStateOf<Long?>(null) }
    var sortOpen by remember { mutableStateOf(false) }

    // Número da bandeira (o mesmo da timeline) e o tempo dela.
    val found = vm.markers.mapIndexed { i, m -> (i + 1) to m }
        .filter { (_, m) -> query.isBlank() || vm.markerNames[m].orEmpty().contains(query.trim(), ignoreCase = true) }
    val shown = if (markerSort == 0) found else {
        // Por nome; as sem nome vão para o fim, na ordem do tempo.
        val (named, unnamed) = found.partition { vm.markerNames[it.second] != null }
        val abc = java.text.Collator.getInstance()
        val sorted = named.sortedWith { a, b -> abc.compare(vm.markerNames[a.second].orEmpty(), vm.markerNames[b.second].orEmpty()) }
        (if (markerSort == 1) sorted else sorted.reversed()) + unnamed
    }

    Column(Modifier.fillMaxSize()) {
        SearchBox(query, "Buscar marcador") { query = it }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "+ Marcar aqui", color = Kit.Accent, fontSize = 13.sp,
                modifier = Modifier.clip(CircleShape).background(Kit.Raised).clickable {
                    val tol = (1_000_000f / vm.meta.fps).toLong()
                    fun here() = vm.markers.firstOrNull { abs(it - vm.playheadUs) <= tol }
                    if (here() == null) vm.toggleMarker()
                    naming = here()
                }.padding(horizontal = 12.dp, vertical = 8.dp),
            )
            Spacer(Modifier.weight(1f))
            Box {
                Row(
                    Modifier.clip(CircleShape).clickable { sortOpen = true }.padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Lucide.ArrowUpDown, null, tint = Kit.Dim, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(MARKER_SORTS[markerSort], color = Kit.Text, fontSize = 13.sp)
                }
                MaterialTheme(colorScheme = darkColorScheme(surface = Kit.Raised, surfaceContainer = Kit.Raised)) {
                    DropdownMenu(sortOpen, { sortOpen = false }) {
                        for ((i, n) in MARKER_SORTS.withIndex()) DropdownMenuItem(
                            { Text(n, color = if (i == markerSort) Kit.Accent else Kit.Text, fontSize = 15.sp) },
                            { sortOpen = false; markerSort = i },
                            trailingIcon = { if (i == markerSort) Icon(Lucide.Check, null, tint = Kit.Accent, modifier = Modifier.size(16.dp)) },
                        )
                    }
                }
            }
        }
        if (shown.isEmpty()) Text(
            if (vm.markers.isEmpty()) "Nenhum marcador ainda" else "Nada encontrado",
            color = Kit.Faint, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
        )
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(shown, key = { it.second }) { (n, m) ->
                val name = vm.markerNames[m]
                val shape = RoundedCornerShape(12.dp)
                Row(
                    Modifier.fillMaxWidth().clip(shape).background(Kit.Group)
                        .combinedClickable(onClick = { vm.seek(m); onGo() }, onLongClick = { naming = m })
                        .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("$n", color = FlagBlue, fontSize = 14.sp, modifier = Modifier.width(34.dp))
                    Text(
                        name ?: "Sem nome", color = if (name != null) Kit.Text else Kit.Faint, fontSize = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    Text(timecode(m, vm.meta.fps), color = Kit.Dim, fontSize = 12.sp)
                    Icon(
                        Lucide.Pencil, "Renomear", tint = Kit.Dim,
                        modifier = Modifier.padding(start = 4.dp).size(40.dp).clip(CircleShape).clickable { naming = m }.padding(12.dp),
                    )
                }
            }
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
