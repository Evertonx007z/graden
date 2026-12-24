package com.graden.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.EditorViewModel

/** Caixa de busca, com um X para limpar. */
@Composable
internal fun SearchBox(value: String, hint: String, onChange: (String) -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).height(38.dp)
            .clip(shape).background(Kit.Group).border(1.dp, Kit.Hair, shape).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(hint, color = Kit.Faint, fontSize = 14.sp)
            BasicTextField(
                value = value, onValueChange = onChange, singleLine = true,
                textStyle = TextStyle(color = Kit.Text, fontSize = 14.sp), cursorBrush = SolidColor(Kit.Accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) Icon(
            Lucide.X, "Clear", tint = Kit.Dim,
            modifier = Modifier.size(32.dp).clip(CircleShape).clickable { onChange("") }.padding(8.dp),
        )
    }
}

/** Editar as tags de um arquivo, ou somar tags a vários de uma vez. */
@Composable
internal fun TagDialog(vm: EditorViewModel, ids: Set<Int>, onDone: () -> Unit) {
    if (ids.isEmpty()) return
    val single = ids.size == 1
    var text by remember { mutableStateOf(if (single) vm.assets[ids.first()]?.tags.orEmpty() else "") }
    AlertDialog(
        onDismissRequest = onDone,
        containerColor = Kit.Raised,
        title = { Text(if (single) "Tags" else "Add tags to ${ids.size} files", color = Kit.Text, fontSize = 17.sp) },
        text = {
            Column {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, singleLine = true,
                    placeholder = { Text("e.g. Watson, fight", color = Kit.Faint) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Kit.Text, unfocusedTextColor = Kit.Text,
                        focusedBorderColor = Kit.Accent, unfocusedBorderColor = Kit.Hair, cursorColor = Kit.Accent,
                    ),
                )
                // As tags já usadas: um toque põe ou tira.
                Row(
                    Modifier.padding(top = 10.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (t in vm.allTags) {
                        val on = vm.tagList(text).any { it.equals(t, ignoreCase = true) }
                        Text(
                            t, color = if (on) Kit.Ink else Kit.Text, fontSize = 13.sp,
                            modifier = Modifier.clip(CircleShape).background(if (on) Kit.Accent else Kit.Group)
                                .clickable {
                                    val now = vm.tagList(text)
                                    text = (if (on) now.filterNot { it.equals(t, ignoreCase = true) } else now + t).joinToString(", ")
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Text("Save", color = Kit.Accent, fontSize = 14.sp,
                modifier = Modifier.clickable { vm.setTags(ids, text, replace = single); onDone() }.padding(horizontal = 14.dp, vertical = 10.dp))
        },
        dismissButton = {
            Text("Cancel", color = Kit.Text, fontSize = 14.sp, modifier = Modifier.clickable(onClick = onDone).padding(horizontal = 14.dp, vertical = 10.dp))
        },
    )
}
