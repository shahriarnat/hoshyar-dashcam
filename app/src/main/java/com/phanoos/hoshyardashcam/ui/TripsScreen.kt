package com.phanoos.hoshyardashcam.ui

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.cam.timeFromFileName
import com.phanoos.hoshyardashcam.data.DayTimeline
import com.phanoos.hoshyardashcam.data.LocalFile
import com.phanoos.hoshyardashcam.data.Trip
import com.phanoos.hoshyardashcam.data.TripSum
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun startOf(f: LocalFile) = timeFromFileName(f.name).takeIf { it > 0 } ?: f.time

/** Where the car went on a day, how far and how fast, from the GPS data in the videos on the phone. */
@Composable
fun TripsScreen(vm: AppViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val files by vm.localFiles.collectAsStateWithLifecycle()
    val days = remember(files) {
        files.filter { it.isVideo && !it.isClip }.groupBy { DayTimeline.dayOf(startOf(it)) }.toSortedMap(reverseOrder()).toList()
    }
    if (days.isEmpty()) {
        Column(Modifier.fillMaxSize()) {
            TopBar(stringResource(R.string.trips), { vm.back() })
            Message(stringResource(R.string.gallery_empty), null) {}
        }
        return
    }
    var day by rememberSaveable { mutableLongStateOf(days.first().first) }
    val videos = days.firstOrNull { it.first == day }?.second ?: days.first().also { day = it.first }.second
    var trips by remember { mutableStateOf<List<Trip>?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var picked by remember { mutableStateOf<Trip?>(null) }
    LaunchedEffect(videos) {
        trips = null
        picked = null
        progress = 0f
        trips = withContext(Dispatchers.IO) {
            Trip.of(videos.mapIndexed { i, f ->
                ensureActive()
                val track = runCatching { vm.tracks.of(f.file) }.getOrDefault(emptyList())
                progress = (i + 1f) / videos.size
                startOf(f) to track
            })
        }
    }
    val list = trips
    val shown = remember(list, picked) { picked?.let { listOf(it) } ?: list.orEmpty() }
    val title = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(day))
    val sum = remember(shown) { TripSum(shown) }
    val numbers = listOf(
        stringResource(R.string.distance) to km(sum.meters),
        stringResource(R.string.driving_time) to duration(sum.drivingMs),
        stringResource(R.string.average_speed) to kmh(sum.averageSpeed),
        stringResource(R.string.top_speed) to kmh(sum.topSpeed.toDouble()),
    )

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        TopBar(stringResource(R.string.trips), { vm.back() }, title) {
            if (shown.isNotEmpty()) {
                IconButton(onClick = {
                    val text = (listOf(title + (picked?.let { " " + ltr(times(it)) } ?: "")) + numbers.map { (k, v) -> "$k: $v" }).joinToString("\n")
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
                }) { Icon(Icons.Filled.Share, stringResource(R.string.share)) }
                IconButton(onClick = {
                    val name = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(day))
                    scope.launch { shareGpx(context, "route_$name", name, shown.map { it.points }) }
                }) { Icon(Icons.Filled.Route, stringResource(R.string.export_gpx)) }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            days.forEach { (d, _) ->
                FilterChip(selected = d == day, onClick = { day = d }, label = { Text(DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(d))) })
            }
        }
        if (list == null) {
            Text(stringResource(R.string.reading_gps), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            return@Column
        }
        if (list.isEmpty()) {
            Message(stringResource(R.string.no_trips), null) {}
            return@Column
        }
        Card(Modifier.fillMaxWidth().padding(12.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                numbers.forEach { (k, v) ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(v, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Amber)
                        Text(k, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        RouteMap(vm, remember(shown) { shown.map { it.points } }, null, null, Modifier.fillMaxWidth().weight(1f))
        LazyColumn(Modifier.heightIn(max = 220.dp)) {
            itemsIndexed(list) { i, t ->
                val selected = t === picked
                ListItem(
                    headlineContent = { Text(stringResource(R.string.trip_n, i + 1) + "  " + ltr(times(t))) },
                    supportingContent = { Text(listOf(km(t.meters), duration(t.drivingMs), kmh(TripSum(listOf(t)).averageSpeed)).joinToString(" · ")) },
                    colors = ListItemDefaults.colors(containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.background),
                    // A second tap shows the whole day again.
                    modifier = Modifier.clickable { picked = if (selected) null else t },
                )
            }
        }
    }
}

private fun times(t: Trip): String {
    val f = SimpleDateFormat("HH:mm", Locale.getDefault())
    return f.format(Date(t.start)) + " – " + f.format(Date(t.end))
}

private fun km(meters: Double) = ltr(String.format(Locale.getDefault(), "%.1f km", meters / 1000))
private fun kmh(v: Double) = ltr(String.format(Locale.getDefault(), "%.0f km/h", v))
private fun duration(ms: Long): String = ltr(String.format(Locale.getDefault(), "%d:%02d", ms / 3_600_000, ms / 60_000 % 60))
