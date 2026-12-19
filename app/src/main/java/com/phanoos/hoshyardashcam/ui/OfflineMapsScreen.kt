package com.phanoos.hoshyardashcam.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.Conn
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.data.MapJob
import com.phanoos.hoshyardashcam.data.MapJobError
import com.phanoos.hoshyardashcam.data.MapJobKind
import com.phanoos.hoshyardashcam.data.MapJobStatus
import com.phanoos.hoshyardashcam.data.MapRegion
import com.phanoos.hoshyardashcam.data.OfflineMaps
import java.io.File

// Mirror recommended by download.mapsforge.org (the main server is not meant for mass downloads).
private const val MAPSFORGE_DOWNLOADS = "https://ftp-stud.hs-esslingen.de/pub/Mirrors/download.mapsforge.org/maps/v5/"

@Composable
fun OfflineMapsScreen(vm: AppViewModel) {
    val maps = vm.maps
    val context = LocalContext.current
    val files by maps.files.collectAsStateWithLifecycle()
    val job by maps.currentJob.collectAsStateWithLifecycle()
    val conn by vm.conn.collectAsStateWithLifecycle()
    var mode by remember { mutableStateOf(vm.prefs.mapMode) }
    var toDelete by remember { mutableStateOf<File?>(null) }

    // .map files have no MIME type, so allow any file and check the Mapsforge header after copying.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) maps.import(uri)
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.offline_maps), { vm.back() })
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            Card(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Text(stringResource(R.string.offline_maps_info), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            }

            job?.let { JobCard(it, onClear = { maps.clearJob() }) }

            SectionTitle(stringResource(R.string.map_mode))
            listOf(
                Triple("auto", R.string.map_mode_auto, R.string.map_mode_auto_desc),
                Triple("online", R.string.map_mode_online, R.string.map_mode_online_desc),
                Triple("offline", R.string.map_mode_offline, R.string.map_mode_offline_desc),
            ).forEach { (id, title, desc) ->
                ListItem(
                    leadingContent = { RadioButton(mode == id, null) },
                    headlineContent = { Text(stringResource(title)) },
                    supportingContent = { Text(stringResource(desc)) },
                    modifier = Modifier.selectable(mode == id) { mode = id; vm.prefs.mapMode = id },
                )
            }

            SectionTitle(stringResource(R.string.map_download_section))
            OfflineMaps.REGIONS.forEach { r ->
                RegionRow(vm, r, job, files, cameraConnected = conn is Conn.Connected)
            }
            Text(
                stringResource(R.string.map_neighbors),
                Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OfflineMaps.NEIGHBORS.forEach { r ->
                RegionRow(vm, r, job, files, cameraConnected = conn is Conn.Connected)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !maps.isBusy()) {
                    Icon(Icons.Filled.FileOpen, null)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.map_import))
                }
            }
            ListItem(
                leadingContent = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null) },
                headlineContent = { Text(stringResource(R.string.map_more_regions)) },
                supportingContent = { Text(ltr("mapsforge.org")) },
                modifier = Modifier.clickable {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(MAPSFORGE_DOWNLOADS))) }
                },
            )

            SectionTitle(stringResource(R.string.map_installed_section))
            if (files.isEmpty()) {
                Text(
                    stringResource(R.string.map_none), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            files.forEach { f ->
                ListItem(
                    leadingContent = { Icon(Icons.Filled.Map, null, tint = MaterialTheme.colorScheme.primary) },
                    headlineContent = { Text(ltr(f.name)) },
                    supportingContent = { Text(ltr(fmtSize(f.length()))) },
                    trailingContent = {
                        IconButton(onClick = { toDelete = f }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
                    },
                )
            }
            Text(
                stringResource(R.string.map_credits), Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))
        }
    }

    toDelete?.let { f ->
        ConfirmDialog(
            stringResource(R.string.map_delete_title),
            stringResource(R.string.map_delete_text, ltr(f.name)),
            stringResource(R.string.delete),
            onConfirm = { maps.delete(f) },
            onDismiss = { toDelete = null },
        )
    }
}

@Composable
private fun RegionRow(vm: AppViewModel, r: MapRegion, job: MapJob?, files: List<File>, cameraConnected: Boolean) {
    val maps = vm.maps
    val installed = remember(files) { maps.isInstalled(r) }
    val running = job?.kind == MapJobKind.DOWNLOAD && job.name == r.id && job.status == MapJobStatus.RUNNING
    val partial = if (running) 0L else remember(job, files) { maps.partialBytes(r) }
    val title = regionTitle(r.id)
    ListItem(
        leadingContent = { Icon(Icons.Filled.Map, null, tint = MaterialTheme.colorScheme.primary) },
        headlineContent = { Text(title) },
        supportingContent = {
            Column {
                when {
                    running -> {
                        Text(ltr("${fmtSize(job!!.done)} / ${fmtSize(job.total)}"))
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
                    }
                    installed -> Text(stringResource(R.string.map_installed))
                    partial > 0 -> Text(stringResource(R.string.map_paused, ltr(fmtSize(partial)), ltr(fmtSize(r.approxBytes))))
                    else -> Text(ltr("≈ ${fmtSize(r.approxBytes)} · mapsforge.org"))
                }
            }
        },
        trailingContent = {
            when {
                running -> TextButton(onClick = { maps.cancel() }) { Text(stringResource(R.string.map_pause)) }
                installed -> {}
                else -> FilledTonalButton(
                    onClick = { maps.download(r, cameraConnected) },
                    enabled = !maps.isBusy(),
                ) { Text(stringResource(if (partial > 0) R.string.map_resume else R.string.map_download)) }
            }
        },
    )
}

@Composable
private fun regionTitle(id: String): String = when (id) {
    "iran" -> stringResource(R.string.map_region_iran)
    "turkey" -> stringResource(R.string.map_region_turkey)
    "iraq" -> stringResource(R.string.map_region_iraq)
    "armenia" -> stringResource(R.string.map_region_armenia)
    "azerbaijan" -> stringResource(R.string.map_region_azerbaijan)
    "turkmenistan" -> stringResource(R.string.map_region_turkmenistan)
    "afghanistan" -> stringResource(R.string.map_region_afghanistan)
    "pakistan" -> stringResource(R.string.map_region_pakistan)
    "gcc-states" -> stringResource(R.string.map_region_gcc)
    else -> ltr(id)
}

@Composable
private fun JobCard(job: MapJob, onClear: () -> Unit) {
    // Downloads are named by region id; imports by file name.
    val name = if (job.kind == MapJobKind.DOWNLOAD) regionTitle(job.name) else ltr(job.name)
    val text = when (job.status) {
        MapJobStatus.RUNNING -> if (job.kind == MapJobKind.IMPORT) stringResource(R.string.map_importing, name) else null
        MapJobStatus.DONE -> stringResource(R.string.map_done, name)
        MapJobStatus.PAUSED -> null
        MapJobStatus.FAILED -> when (job.error) {
            MapJobError.NO_SPACE -> stringResource(R.string.map_err_space)
            MapJobError.INVALID -> stringResource(R.string.map_err_invalid)
            MapJobError.CAMERA_CONNECTED -> stringResource(R.string.map_err_camera)
            else -> stringResource(R.string.map_err_network, job.detail ?: "")
        }
    } ?: return
    val error = job.status == MapJobStatus.FAILED
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            if (job.status == MapJobStatus.RUNNING) {
                Spacer(Modifier.height(6.dp))
                if (job.total > 0) LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                TextButton(onClick = onClear, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.close)) }
            }
        }
    }
}
