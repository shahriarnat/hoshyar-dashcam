package com.phanoos.hoshyardashcam.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ViewTimeline
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.Overlay
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.data.LocalFile

private enum class GalleryFilter { ALL, VIDEO, PHOTO, EVENT, CLIP }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(vm: AppViewModel) {
    val context = LocalContext.current
    val files by vm.localFiles.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(GalleryFilter.ALL) }
    val selected = remember { mutableStateListOf<String>() }
    var confirmDelete by remember { mutableStateOf<List<LocalFile>?>(null) }
    LaunchedEffect(Unit) { vm.refreshLocal() }

    val shown = remember(files, filter) {
        when (filter) {
            GalleryFilter.ALL -> files
            GalleryFilter.VIDEO -> files.filter { it.isVideo }
            GalleryFilter.PHOTO -> files.filter { it.isPhoto }
            GalleryFilter.EVENT -> files.filter { it.category == Category.EVENT }
            GalleryFilter.CLIP -> files.filter { it.isClip }
        }
    }
    val selecting = selected.isNotEmpty()
    val selFiles = { files.filter { it.file.path in selected } }

    Column(Modifier.fillMaxSize()) {
        if (selecting) {
            TopBar(stringResource(R.string.n_selected, selected.size), { selected.clear() }) {
                IconButton(onClick = { selected.clear(); selected.addAll(shown.map { it.file.path }) }) { Icon(Icons.Filled.SelectAll, null) }
                IconButton(onClick = {
                    context.startActivity(Intent.createChooser(vm.media.shareIntent(selFiles().map { it.file }), null))
                }) { Icon(Icons.Filled.Share, stringResource(R.string.share)) }
                IconButton(onClick = { vm.exportLocal(selFiles().map { it.file }); selected.clear() }) {
                    Icon(Icons.Filled.SaveAlt, stringResource(R.string.save_to_gallery))
                }
                IconButton(onClick = { confirmDelete = selFiles() }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
            }
        } else {
            TopBar(
                stringResource(R.string.tab_gallery), null,
                stringResource(R.string.n_files, files.size) + " · " + fmtSize(files.sumOf { it.size }),
            ) {
                val hasVideos = files.any { it.isVideo && !it.isClip }
                IconButton(onClick = { vm.open(Overlay.Trips) }, enabled = hasVideos) { Icon(Icons.Filled.Route, stringResource(R.string.trips)) }
                IconButton(onClick = { vm.open(Overlay.Timeline(local = true)) }, enabled = hasVideos) {
                    Icon(Icons.Filled.ViewTimeline, stringResource(R.string.timeline))
                }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GalleryFilter.entries.forEach { f ->
                FilterChip(
                    selected = filter == f, onClick = { filter = f },
                    label = {
                        Text(
                            stringResource(
                                when (f) {
                                    GalleryFilter.ALL -> R.string.cat_all
                                    GalleryFilter.VIDEO -> R.string.videos
                                    GalleryFilter.PHOTO -> R.string.photos
                                    GalleryFilter.EVENT -> R.string.cat_event
                                    GalleryFilter.CLIP -> R.string.clips
                                },
                            ),
                        )
                    },
                )
            }
        }
        if (shown.isEmpty()) {
            Message(stringResource(R.string.gallery_empty), null) {}
            return@Column
        }
        LazyVerticalGrid(GridCells.Adaptive(160.dp), Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp)) {
            items(shown, key = { it.file.path }) { f ->
                val checked = f.file.path in selected
                Box(
                    Modifier.padding(4.dp).fillMaxWidth().aspectRatio(16f / 10f).clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .then(if (checked) Modifier.border(3.dp, Amber, RoundedCornerShape(10.dp)) else Modifier)
                        .combinedClickable(
                            onClick = {
                                if (selecting) {
                                    if (checked) selected.remove(f.file.path) else selected.add(f.file.path)
                                } else openLocal(vm, f)
                            },
                            onLongClick = { if (!checked) selected.add(f.file.path) },
                        ),
                ) {
                    AsyncImage(f.file, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    Box(
                        Modifier.fillMaxSize().background(Brush.verticalGradient(0.55f to Color.Transparent, 1f to Color.Black.copy(alpha = .8f))),
                    )
                    if (f.isVideo) Icon(Icons.Filled.PlayCircle, null, Modifier.align(Alignment.Center).size(36.dp), tint = Color.White.copy(alpha = .8f))
                    if (f.category == Category.EVENT) Icon(Icons.Filled.Lock, null, Modifier.align(Alignment.TopStart).padding(6.dp).size(16.dp), tint = EventOrange)
                    if (f.isClip) Icon(Icons.Filled.ContentCut, null, Modifier.align(Alignment.TopStart).padding(6.dp).size(16.dp), tint = Amber)
                    if (checked) Icon(Icons.Filled.CheckCircle, null, Modifier.align(Alignment.TopEnd).padding(6.dp), tint = Amber)
                    Column(Modifier.align(Alignment.BottomStart).padding(8.dp)) {
                        Text(ltr(f.name), color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(fmtDateTime(f.time) + " · " + fmtSize(f.size), color = Color.White.copy(alpha = .7f), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            }
        }
    }

    confirmDelete?.let { list ->
        ConfirmDialog(
            stringResource(R.string.delete_local),
            stringResource(R.string.delete_local_text, list.size),
            stringResource(R.string.delete),
            onConfirm = { vm.deleteLocal(list.map { it.file }); selected.clear() },
            onDismiss = { confirmDelete = null },
        )
    }
}

private fun openLocal(vm: AppViewModel, f: LocalFile) {
    val uri = Uri.fromFile(f.file).toString()
    if (f.isPhoto) vm.open(Overlay.Photo(uri, f.name, f.file)) else vm.open(Overlay.Player(uri, f.name, f.file))
}
