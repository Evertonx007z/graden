package com.graden.editor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graden.editor.Clip
import com.graden.editor.EditorViewModel
import com.graden.editor.MediaAsset
import com.graden.editor.timecode

private class Scene(val clip: Clip, val asset: MediaAsset, val lane: String)

/** A button that opens a grid with one picture per clip on the timeline; tap one to go there. */
@Composable
fun SceneMap(vm: EditorViewModel) {
    if (vm.page != Page.EDIT || vm.fullscreen) return
    var open by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        if (!open) {
            Row(
                Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 20.dp, bottom = 28.dp)
                    .clip(CircleShape).background(Kit.Primary)
                    .clickable { vm.pause(); open = true }
                    .padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Lucide.Film, null, tint = Kit.Ink, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Scenes", color = Kit.Ink, fontSize = 14.sp)
            }
        } else {
            SceneGrid(vm) { open = false }
        }
    }
}

@Composable
private fun SceneGrid(vm: EditorViewModel, onClose: () -> Unit) {
    BackHandler { onClose() }
    val scenes = vm.tracks
        .filter { it.pictures && it.id !in vm.hiddenTracks }
        .flatMap { track ->
            track.clips.mapNotNull { c ->
                val a = vm.assets[c.assetId]
                if (a == null || a.isAudio || vm.isBuiltIn(a)) null else Scene(c, a, track.name)
            }
        }
        .sortedBy { it.clip.startUs }
    val now = vm.playheadUs
    val current = scenes.indexOfLast { now >= it.clip.startUs && now < it.clip.endUs }
    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = current.coerceAtLeast(0))

    Column(
        Modifier.fillMaxSize().background(Kit.Sheet)
            .pointerInput(Unit) { detectTapGestures { } }
            .systemBarsPadding()
    ) {
        KHeader("Cenas", "${scenes.size} cortes · toque para ir até lá", onClose = onClose)
        LazyVerticalGrid(
            columns = GridCells.Adaptive(100.dp),
            modifier = Modifier.fillMaxSize(),
            state = grid,
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(scenes, key = { it.clip.id }) { s ->
                val c = s.clip
                val here = current >= 0 && scenes[current].clip.id == c.id
                val shape = RoundedCornerShape(10.dp)
                Column(
                    Modifier.clickable {
                        vm.seek(c.startUs + c.durationUs / 2)
                        vm.selectOnCanvas(c.id)
                        onClose()
                    }
                ) {
                    Box(
                        Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(shape).background(Color.Black)
                            .border(if (here) 3.dp else 1.dp, if (here) Kit.Accent else Kit.Hair, shape)
                    ) {
                        // The middle of the clip, so a fade from black at the start doesn't give a black picture.
                        val time = if (s.asset.isImage) 0L else c.srcAt(c.durationUs / 2)
                        vm.thumbs.version
                        vm.thumbs.get(s.asset, time, vm.proxies[s.asset.id])?.let {
                            Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        }
                    }
                    Text(
                        timecode(c.startUs, vm.meta.fps) + "  " + s.lane,
                        color = if (here) Kit.Accent else Kit.Dim, fontSize = 11.sp, maxLines = 1,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
            }
        }
    }
}
