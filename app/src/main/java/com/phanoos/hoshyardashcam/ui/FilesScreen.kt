package com.phanoos.hoshyardashcam.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ViewTimeline
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.SubcomposeAsyncImage
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.Conn
import com.phanoos.hoshyardashcam.Overlay
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.Tab
import com.phanoos.hoshyardashcam.cam.CamFile
import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.cam.Feature
import com.phanoos.hoshyardashcam.data.DlItem
import com.phanoos.hoshyardashcam.data.DlStatus
import com.phanoos.hoshyardashcam.data.sameSize

@Composable
fun categoryLabel(c: Category?): String = stringResource(
    when (c) {
        null -> R.string.cat_all
        Category.NORMAL -> R.string.cat_normal
        Category.EVENT -> R.string.cat_event
        Category.PARKING -> R.string.cat_parking
        Category.PHOTO -> R.string.cat_photo
    },
)

@OptIn(ExperimentalFoundationApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(vm: AppViewModel) {
    val conn by vm.conn.collectAsStateWithLifecycle()
    val files by vm.files.collectAsStateWithLifecycle()
    val loading by vm.filesLoading.collectAsStateWithLifecycle()
    val error by vm.filesError.collectAsStateWithLifecycle()
    val dl by vm.downloads.items.collectAsStateWithLifecycle()
    val sd by vm.sdInfo.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf<Category?>(null) }
    val selected = remember { mutableStateListOf<String>() }
    var confirmDelete by remember { mutableStateOf<List<CamFile>?>(null) }
    val features = vm.cam?.features.orEmpty()

    if (conn !is Conn.Connected) {
        NotConnected(vm)
        return
    }

    val shown = remember(files, filter) { if (filter == null) files else files.filter { it.category == filter } }
    val selecting = selected.isNotEmpty()
    LaunchedEffect(files) { selected.retainAll(files.map { it.path }.toSet()) }

    Column(Modifier.fillMaxSize()) {
        if (selecting) {
            TopBar(stringResource(R.string.n_selected, selected.size), onBack = { selected.clear() }) {
                IconButton(onClick = { selected.clear(); selected.addAll(shown.map { it.path }) }) { Icon(Icons.Filled.SelectAll, null) }
                IconButton(onClick = {
                    vm.download(files.filter { it.path in selected }); selected.clear()
                }) { Icon(Icons.Filled.Download, stringResource(R.string.download)) }
                if (Feature.DELETE in features) IconButton(onClick = { confirmDelete = files.filter { it.path in selected } }) {
                    Icon(Icons.Filled.Delete, stringResource(R.string.delete))
                }
            }
        } else {
            TopBar(
                stringResource(R.string.tab_files),
                null,
                buildString {
                    append(stringResource(R.string.n_files, files.size))
                    sd?.freeBytes?.let { append(" · ").append(stringResource(R.string.sd_free)).append(' ').append(fmtSize(it)) }
                },
            ) {
                IconButton(onClick = { vm.open(Overlay.Timeline(local = false)) }, enabled = files.any { it.isVideo }) {
                    Icon(Icons.Filled.ViewTimeline, stringResource(R.string.timeline))
                }
                IconButton(onClick = { vm.open(Overlay.Downloads) }) { Icon(Icons.Filled.DownloadForOffline, stringResource(R.string.downloads)) }
                IconButton(onClick = { vm.refreshFiles() }, enabled = !loading) { Icon(Icons.Filled.Refresh, stringResource(R.string.refresh)) }
            }
        }

        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(null, Category.NORMAL, Category.EVENT, Category.PARKING, Category.PHOTO).forEach { c ->
                val n = if (c == null) files.size else files.count { it.category == c }
                if (c == null || n > 0) FilterChip(
                    selected = filter == c, onClick = { filter = c },
                    label = { Text("${categoryLabel(c)} ($n)") },
                )
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))

        PullToRefreshBox(isRefreshing = false, onRefresh = { vm.refreshFiles() }, modifier = Modifier.fillMaxSize()) {
            when {
                error != null && files.isEmpty() -> Message(stringResource(R.string.err_list, error ?: ""), stringResource(R.string.retry)) { vm.refreshFiles() }
                !loading && files.isEmpty() -> Message(stringResource(R.string.no_files), stringResource(R.string.refresh)) { vm.refreshFiles() }
                else -> {
                    val groups = remember(shown) { shown.groupBy { fmtDate(it.time) } }
                    LazyColumn(Modifier.fillMaxSize()) {
                        groups.forEach { (day, list) ->
                            item(key = "h_$day") {
                                Text(
                                    day.ifBlank { stringResource(R.string.unknown_date) },
                                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 16.dp, vertical = 8.dp),
                                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            items(list, key = { it.path }) { f ->
                                CamFileRow(
                                    f, dl[f.url], f.path in selected, selecting, Feature.THUMBNAILS in features, Feature.DELETE in features,
                                    onClick = {
                                        if (selecting) {
                                            if (f.path in selected) selected.remove(f.path) else selected.add(f.path)
                                        } else openRemote(vm, f)
                                    },
                                    onLongClick = { if (f.path !in selected) selected.add(f.path) },
                                    onDownload = { vm.download(listOf(f)) },
                                    onDelete = { confirmDelete = listOf(f) },
                                )
                            }
                        }
                        item { Spacer(Modifier.height(24.dp)) }
                    }
                }
            }
        }
    }

    confirmDelete?.let { list ->
        ConfirmDialog(
            stringResource(R.string.delete_from_camera),
            stringResource(R.string.delete_from_camera_text, list.size),
            stringResource(R.string.delete),
            onConfirm = { vm.deleteRemote(list); selected.clear() },
            onDismiss = { confirmDelete = null },
        )
    }
}

private fun openRemote(vm: AppViewModel, f: CamFile) {
    val local = vm.media.targetFor(f.category, f.name).takeIf { it.exists() && sameSize(it.length(), f.size) }
    val uri = local?.let { android.net.Uri.fromFile(it).toString() } ?: f.url
    if (f.isPhoto) vm.open(Overlay.Photo(uri, f.name, local)) else vm.open(Overlay.Player(uri, f.name, local))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CamFileRow(
    f: CamFile,
    dl: DlItem?,
    checked: Boolean,
    selecting: Boolean,
    thumbs: Boolean,
    canDelete: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .background(if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .35f) else Color.Transparent)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) Checkbox(checked, { onClick() })
        Box(
            Modifier.size(width = 104.dp, height = 60.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            val placeholder: @Composable () -> Unit = {
                Icon(if (f.isPhoto) Icons.Filled.Image else Icons.Filled.Movie, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (thumbs && f.thumbUrl != null) {
                SubcomposeAsyncImage(
                    model = f.thumbUrl, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(), loading = { placeholder() }, error = { placeholder() },
                )
            } else placeholder()
            if (f.isVideo) Icon(Icons.Filled.PlayArrow, null, Modifier.size(22.dp), tint = Color.White.copy(alpha = .85f))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(ltr(f.name), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (f.locked || f.category == Category.EVENT) {
                    Icon(Icons.Filled.Lock, null, Modifier.size(14.dp), tint = EventOrange)
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    listOf(fmtTime(f.time), fmtSize(f.size), lensLabel(f.lens)).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when (dl?.status) {
                DlStatus.RUNNING -> {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator({ dl.progress }, Modifier.fillMaxWidth())
                }
                DlStatus.QUEUED -> Text(stringResource(R.string.dl_queued), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                DlStatus.FAILED -> Text(stringResource(R.string.dl_failed), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                else -> {}
            }
        }
        if (!selecting) {
            if (dl?.status == DlStatus.DONE) Icon(Icons.Filled.CheckCircle, stringResource(R.string.downloaded), tint = OkGreen, modifier = Modifier.padding(8.dp))
            else if (dl?.status == DlStatus.RUNNING || dl?.status == DlStatus.QUEUED) CircularProgressIndicator(Modifier.size(22.dp).padding(2.dp), strokeWidth = 2.dp)
            else IconButton(onClick = onDownload) { Icon(Icons.Filled.Download, stringResource(R.string.download)) }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, null) }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(if (f.isPhoto) R.string.view else R.string.play_stream)) }, onClick = { menu = false; onClick() }, leadingIcon = { Icon(Icons.Filled.PlayArrow, null) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.download)) }, onClick = { menu = false; onDownload() }, leadingIcon = { Icon(Icons.Filled.Download, null) })
                    if (canDelete) DropdownMenuItem(text = { Text(stringResource(R.string.delete)) }, onClick = { menu = false; onDelete() }, leadingIcon = { Icon(Icons.Filled.Delete, null) })
                }
            }
        }
    }
}

@Composable
fun lensLabel(lens: String?): String = when (lens) {
    "front" -> stringResource(R.string.lens_front)
    "rear" -> stringResource(R.string.lens_rear)
    "inside" -> stringResource(R.string.lens_inside)
    else -> ""
}

@Composable
fun Message(text: String, action: String?, onAction: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (action != null) {
            Spacer(Modifier.height(16.dp))
            Button(onClick = onAction) { Text(action) }
        }
    }
}

@Composable
private fun NotConnected(vm: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.tab_files), null) {
            IconButton(onClick = { vm.open(Overlay.Downloads) }) { Icon(Icons.Filled.DownloadForOffline, stringResource(R.string.downloads)) }
        }
        Message(stringResource(R.string.files_need_connection), stringResource(R.string.connect_camera)) {
            vm.selectTab(Tab.LIVE); vm.connect()
        }
    }
}

@Composable
fun DownloadsScreen(vm: AppViewModel) {
    val dl by vm.downloads.items.collectAsStateWithLifecycle()
    val list = dl.values.toList().sortedBy { it.status.ordinal }
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.downloads), { vm.back() }) {
            if (list.any { it.status == DlStatus.FAILED }) {
                IconButton(onClick = { vm.downloads.retryFailed() }) { Icon(Icons.Filled.Refresh, stringResource(R.string.retry_failed)) }
            }
            IconButton(onClick = { vm.downloads.cancelAll() }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel_all)) }
            IconButton(onClick = { vm.downloads.clearFinished() }) { Icon(Icons.Filled.Delete, stringResource(R.string.clear_finished)) }
        }
        if (list.isEmpty()) {
            Message(stringResource(R.string.no_downloads), null) {}
            return
        }
        LazyColumn {
            items(list, key = { it.file.url }) { d ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(ltr(d.file.name), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val status = when (d.status) {
                            DlStatus.QUEUED -> stringResource(R.string.dl_queued)
                            DlStatus.RUNNING -> if (d.waiting) stringResource(R.string.dl_waiting) else ltr("${fmtSize(d.done)} / ${fmtSize(d.total)} · ${fmtSize(d.bytesPerSec)}/s")
                            DlStatus.DONE -> stringResource(R.string.downloaded)
                            DlStatus.FAILED -> stringResource(R.string.dl_failed) + (d.error?.let { ": $it" } ?: "")
                            DlStatus.CANCELED -> stringResource(R.string.dl_canceled)
                        }
                        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (d.status == DlStatus.RUNNING) LinearProgressIndicator({ d.progress }, Modifier.fillMaxWidth().padding(top = 4.dp))
                    }
                    when (d.status) {
                        DlStatus.QUEUED, DlStatus.RUNNING -> IconButton(onClick = { vm.downloads.cancel(d.file.url) }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) }
                        DlStatus.FAILED, DlStatus.CANCELED -> IconButton(onClick = { vm.downloads.enqueue(listOf(d.file)) }) { Icon(Icons.Filled.Refresh, stringResource(R.string.retry)) }
                        DlStatus.DONE -> Icon(Icons.Filled.CheckCircle, null, tint = OkGreen)
                    }
                }
            }
        }
    }
}
