package com.phanoos.hoshyardashcam.ui

import android.content.Intent
import android.graphics.Color as AColor
import android.net.Uri
import android.view.LayoutInflater
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.rememberUpdatedState
import com.phanoos.hoshyardashcam.media.Area
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.ClipText
import com.phanoos.hoshyardashcam.ClipWork
import com.phanoos.hoshyardashcam.Overlay
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.cam.timeFromFileName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/** Length of the part that is selected at first. */
private const val DEFAULT_MS = 30_000L
private const val MIN_MS = 1_000L

/** Cuts a part out of a video on the phone, e.g. the seconds around an accident, to send it to someone. */
@OptIn(UnstableApi::class)
@Composable
fun TrimScreen(vm: AppViewModel, o: Overlay.Trim) {
    val context = LocalContext.current
    val work by vm.clipWork.collectAsStateWithLifecycle()
    var length by rememberSaveable { mutableLongStateOf(0L) }
    var from by rememberSaveable { mutableLongStateOf(0L) }
    var to by rememberSaveable { mutableLongStateOf(0L) }
    var testing by remember { mutableStateOf(false) }
    val hasTime = remember(o.file) { timeFromFileName(o.file.name) > 0 }
    var hasGps by remember { mutableStateOf(false) }
    var withTime by rememberSaveable { mutableStateOf(false) }
    var withSpeed by rememberSaveable { mutableStateOf(false) }
    var withPosition by rememberSaveable { mutableStateOf(false) }
    var withPlate by rememberSaveable { mutableStateOf(false) }
    var plate by remember { mutableStateOf(vm.prefs.plate) }
    var editPlate by remember { mutableStateOf(false) }
    var hiding by rememberSaveable { mutableStateOf(false) }
    // Left, top, right, bottom of the hidden part, 0..1.
    var hide by rememberSaveable { mutableStateOf<FloatArray?>(null) }
    var picture by remember { mutableStateOf(16f / 9f) }

    val player = remember(o.file) {
        videoPlayer(context).apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(o.file)), o.positionMs)
            setSeekParameters(SeekParameters.EXACT)
            prepare()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LaunchedEffect(o.file) {
        hasGps = withContext(Dispatchers.IO) { runCatching { vm.tracks.of(o.file).isNotEmpty() }.getOrDefault(false) }
    }
    LaunchedEffect(player) {
        while (true) {
            val d = player.duration
            player.videoSize.let { if (it.width > 0 && it.height > 0) picture = it.width * it.pixelWidthHeightRatio / it.height }
            if (length == 0L && d > 0) {
                length = d
                from = (o.positionMs - DEFAULT_MS / 2).coerceIn(0, (d - DEFAULT_MS).coerceAtLeast(0))
                to = (from + DEFAULT_MS).coerceAtMost(d)
            }
            if (testing && (player.currentPosition >= to || !player.playWhenReady)) {
                player.pause()
                testing = false
            }
            delay(50)
        }
    }
    val running = work as? ClipWork.Running
    // The phone may not have enough video decoders for the preview and the work at the same time.
    LaunchedEffect(running != null) { if (running != null) player.stop() else player.prepare() }
    LaunchedEffect(work) {
        val done = work as? ClipWork.Done ?: return@LaunchedEffect
        vm.clipWork.value = null
        if (done.share) context.startActivity(Intent.createChooser(vm.media.shareIntent(listOf(done.file)), null))
        vm.back()
    }
    DisposableEffect(Unit) {
        // Leaving the screen stops the work, turning the phone does not.
        onDispose { if ((context as? android.app.Activity)?.isChangingConfigurations != true) vm.cancelClip() }
    }

    if (editPlate) TextDialog(stringResource(R.string.plate), stringResource(R.string.plate_hint), plate, KeyboardType.Text, { editPlate = false }) {
        plate = it
        vm.prefs.plate = it
        withPlate = it.isNotBlank()
    }

    fun setPart(a: Long, b: Long, show: Long) {
        from = a.coerceIn(0, (length - MIN_MS).coerceAtLeast(0))
        to = b.coerceIn((from + MIN_MS).coerceAtMost(length), length)
        testing = false
        player.pause()
        player.seekTo(show.coerceIn(0, length))
    }

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        TopBar(stringResource(R.string.trim), { vm.back() }, ltr(o.file.name))
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { ctx ->
                (LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as PlayerView).also {
                    it.player = player
                    it.setBackgroundColor(AColor.BLACK)
                }
            },
            update = { it.player = player },
            modifier = Modifier.fillMaxSize(),
        )
        if (hiding && running == null) MarkArea(hide, Modifier.aspectRatio(picture, matchHeightConstraintsFirst = picture < 16f / 9f)) { hide = it }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            if (running != null) {
                Text(stringResource(R.string.clip_working))
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator({ running.progress }, Modifier.fillMaxWidth())
                TextButton(onClick = { vm.cancelClip() }) { Text(stringResource(R.string.cancel)) }
                return@Column
            }
            // With nothing marked yet, a clip would show what was meant to be hidden.
            val ready = length > 0
            val complete = ready && (!hiding || hide != null)
            ForceLtr {
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(clock(from), style = MaterialTheme.typography.titleMedium)
                        Text(clock(to - from), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                        Text(clock(to), style = MaterialTheme.typography.titleMedium)
                    }
                    RangeSlider(
                        value = from.toFloat()..to.toFloat(),
                        onValueChange = { r ->
                            val a = r.start.toLong()
                            val b = r.endInclusive.toLong()
                            if (a != from) setPart(a, maxOf(b, a + MIN_MS), a) else if (b != to) setPart(minOf(a, b - MIN_MS), b, b)
                        },
                        valueRange = 0f..maxOf(length, 1L).toFloat(),
                        enabled = ready,
                    )
                    // The slider alone is too coarse for a long video.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Row {
                            TextButton(enabled = ready, onClick = { setPart(from - 1000, to, from - 1000) }) { Text("−1 s") }
                            TextButton(enabled = ready, onClick = { setPart(from + 1000, to, from + 1000) }) { Text("+1 s") }
                        }
                        Row {
                            TextButton(enabled = ready, onClick = { setPart(from, to - 1000, to - 1000) }) { Text("−1 s") }
                            TextButton(enabled = ready, onClick = { setPart(from, to + 1000, to + 1000) }) { Text("+1 s") }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(enabled = ready, onClick = { val p = player.currentPosition; setPart(p, maxOf(to, p + MIN_MS), p) }) { Text(stringResource(R.string.start_here)) }
                        TextButton(enabled = ready, onClick = { player.seekTo(from); player.play(); testing = true }) { Icon(Icons.Filled.PlayArrow, stringResource(R.string.play_pause)) }
                        OutlinedButton(enabled = ready, onClick = { val p = player.currentPosition; setPart(minOf(from, p - MIN_MS), p, p) }) { Text(stringResource(R.string.end_here)) }
                    }
                }
            }
            SectionTitle(stringResource(R.string.write_on_picture))
            if (hasTime) SwitchRow(stringResource(R.string.write_time), null, withTime) { withTime = it }
            if (hasGps) {
                SwitchRow(stringResource(R.string.write_speed), null, withSpeed) { withSpeed = it }
                SwitchRow(stringResource(R.string.write_position), null, withPosition) { withPosition = it }
            }
            SwitchRow(stringResource(R.string.plate), plate.ifBlank { null }, withPlate && plate.isNotBlank()) { if (it && plate.isBlank()) editPlate = true else withPlate = it }
            SwitchRow(stringResource(R.string.hide_part), stringResource(R.string.hide_part_desc), hiding) { hiding = it }
            val area = hide.takeIf { hiding }?.let { Area(it[0], it[1], it[2], it[3]) }
            val text = ClipText(withTime && hasTime, withSpeed && hasGps, withPosition && hasGps, if (withPlate) plate else "", area)
            Text(
                stringResource(if (!hasTime && !hasGps && !text.any) R.string.write_nothing_known else if (text.any) R.string.clip_reencoded else R.string.clip_lossless),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(enabled = complete, onClick = { player.pause(); vm.makeClip(o.file, from, to, text, share = true) }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.Share, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.share))
                }
                OutlinedButton(enabled = complete, onClick = { player.pause(); vm.makeClip(o.file, from, to, text, share = false) }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.SaveAlt, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.save))
                }
            }
        }
    }
}

/** Lies on the picture; a finger draws the part that is to be hidden. */
@Composable
private fun MarkArea(area: FloatArray?, modifier: Modifier, onChange: (FloatArray?) -> Unit) {
    val change by rememberUpdatedState(onChange)
    var start by remember { mutableStateOf(Offset.Zero) }
    Canvas(
        modifier.pointerInput(Unit) {
            detectDragGestures(onDragStart = { start = it }) { e, _ ->
                e.consume()
                val x = e.position.x.coerceIn(0f, size.width.toFloat())
                val y = e.position.y.coerceIn(0f, size.height.toFloat())
                val r = floatArrayOf(minOf(start.x, x) / size.width, minOf(start.y, y) / size.height, maxOf(start.x, x) / size.width, maxOf(start.y, y) / size.height)
                // Too small to hide anything: a slip of the finger.
                change(r.takeIf { r[2] - r[0] > .01f && r[3] - r[1] > .01f })
            }
        },
    ) {
        val a = area
        if (a == null) drawRect(Color.White.copy(alpha = .8f), style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 14f))))
        else {
            val at = Offset(a[0] * size.width, a[1] * size.height)
            val by = Size((a[2] - a[0]) * size.width, (a[3] - a[1]) * size.height)
            drawRect(Color(0xCC303030), at, by)
            drawRect(Amber, at, by, style = Stroke(2.dp.toPx()))
        }
    }
}

private fun clock(ms: Long): String {
    val t = ms.coerceAtLeast(0) / 100
    return String.format(Locale.getDefault(), "%d:%02d.%d", t / 600, t / 10 % 60, t % 10)
}
