package com.phanoos.hoshyardashcam.ui

import android.graphics.Color as AColor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.LayoutInflater
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.NotificationImportant
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.Overlay
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.cam.lensFromName
import com.phanoos.hoshyardashcam.cam.timeFromFileName
import com.phanoos.hoshyardashcam.data.DayTimeline
import com.phanoos.hoshyardashcam.data.LENS_FRONT
import com.phanoos.hoshyardashcam.data.TimelineClip
import com.phanoos.hoshyardashcam.gps.GpsPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val TL_SPEEDS = listOf(0.5f, 1f, 2f, 4f, 8f)

/** Real lengths of local clips, read once per file (keyed by uri). */
private val durationCache = java.util.concurrent.ConcurrentHashMap<String, Long>()

/** Failed clips skipped in a row before playback stops and waits for the user. */
private const val MAX_SKIPS = 3

/**
 * Dashcam-style timeline player: all clips of a day on one time axis, played back to back.
 * Scrub on the timeline to jump to any moment; gaps are skipped.
 */
@OptIn(UnstableApi::class)
@Composable
fun TimelineScreen(vm: AppViewModel, o: Overlay.Timeline) {
    val context = LocalContext.current
    val localFiles by vm.localFiles.collectAsStateWithLifecycle()
    val camFiles by vm.files.collectAsStateWithLifecycle()
    val durations = remember { mutableStateMapOf<String, Long>().apply { putAll(durationCache) } }

    // ---- Clips (all days, all lenses) ----
    val allClips = remember(o.local, localFiles, camFiles) {
        if (o.local) {
            localFiles.filter { it.isVideo && !it.isClip }.map { f ->
                TimelineClip(
                    uri = Uri.fromFile(f.file).toString(), name = f.name,
                    start = timeFromFileName(f.name).takeIf { it > 0 } ?: f.time,
                    category = f.category, lens = lensFromName(f.name), local = f.file,
                )
            }
        } else {
            camFiles.filter { it.isVideo }.map { f ->
                TimelineClip(
                    uri = f.url, name = f.name,
                    start = timeFromFileName(f.name).takeIf { it > 0 } ?: f.time,
                    category = if (f.locked && f.category == Category.NORMAL) Category.EVENT else f.category,
                    lens = f.lens ?: lensFromName(f.name), camFile = f,
                )
            }
        }
    }
    val photoTimes = remember(o.local, localFiles, camFiles) {
        if (o.local) localFiles.filter { it.isPhoto }.map { timeFromFileName(it.name).takeIf { t -> t > 0 } ?: it.time }
        else camFiles.filter { it.isPhoto }.map { timeFromFileName(it.name).takeIf { t -> t > 0 } ?: it.time }
    }
    val days = remember(allClips) { DayTimeline.groupByDay(allClips) }
    if (days.isEmpty()) {
        Column(Modifier.fillMaxSize()) {
            TopBar(stringResource(R.string.timeline), { vm.back() })
            Message(stringResource(R.string.timeline_empty), null) {}
        }
        return
    }
    val startClip = remember(allClips) { allClips.firstOrNull { it.uri == o.startUri } }
    var day by rememberSaveable { mutableLongStateOf(startClip?.let { DayTimeline.dayOf(it.start) } ?: days.first().first) }
    if (days.none { it.first == day }) day = days.first().first
    val clipsOfDay = days.first { it.first == day }.second
    val lenses = remember(clipsOfDay) { clipsOfDay.map { it.lensKey }.distinct().sortedBy { if (it == LENS_FRONT) "" else it } }
    var lens by rememberSaveable { mutableStateOf(startClip?.lensKey ?: LENS_FRONT) }
    val activeLens = if (lens in lenses) lens else lenses.first()
    val dayClips = remember(clipsOfDay, activeLens) { clipsOfDay.filter { it.lensKey == activeLens } }
    val dayPhotos = remember(photoTimes, day) { photoTimes.filter { DayTimeline.dayOf(it) == day } }
    val timeline = remember(dayClips, dayPhotos, durations.toMap()) {
        DayTimeline(dayClips.map { c -> durations[c.uri]?.let { c.copy(durationMs = it) } ?: c }, dayPhotos)
    }
    val uris = remember(timeline.clips) { timeline.clips.map { it.uri } }

    // Real lengths of local clips (cheap header read); camera clips get theirs while playing.
    LaunchedEffect(dayClips) {
        val probed = withContext(Dispatchers.IO) {
            dayClips.filter { it.local != null && !durationCache.containsKey(it.uri) }.mapNotNull { c ->
                val d = runCatching {
                    MediaMetadataRetriever().run {
                        try {
                            setDataSource(c.local!!.path)
                            extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                        } finally {
                            release()
                        }
                    }
                }.getOrNull()
                d?.takeIf { it > 0 }?.let { c.uri to it }
            }
        }
        probed.forEach { (u, d) -> durationCache[u] = d; durations[u] = d }
    }

    // ---- Player ----
    var speed by rememberSaveable { mutableFloatStateOf(1f) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var showMap by rememberSaveable { mutableStateOf(true) }
    var playerView by remember { mutableStateOf<PlayerView?>(null) }
    var index by remember { mutableIntStateOf(0) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(true) }
    var scrubTime by remember { mutableStateOf<Long?>(null) }
    var pendingStart by remember { mutableStateOf(startClip?.uri) }

    val player = remember {
        videoPlayer(context).apply {
            // Camera clips stream over HTTP: snap to key frames so every seek is one cheap request.
            setSeekParameters(if (o.local) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
            playWhenReady = true
        }
    }
    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = player.playWhenReady
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                playing = playWhenReady
            }

            // Failures in a row since the last clip that actually started; reset once one is ready.
            var failures = 0

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) failures = 0
            }

            // A damaged clip (e.g. the last one of a drive, cut by the ignition) must not stop the day:
            // report it and carry on with the next clip. But never race through the whole day when
            // everything fails (camera unreachable / busy recording): stay put on network errors and
            // after a few failures in a row, with a single message.
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                val name = player.currentMediaItem?.mediaId?.let { Uri.parse(it).lastPathSegment } ?: ""
                failures++
                val network = !o.local && error.errorCode in setOf(
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                )
                if (!network && failures <= MAX_SKIPS && player.hasNextMediaItem()) {
                    if (failures == 1) vm.toast(context.getString(R.string.clip_skipped, name))
                    player.seekToNextMediaItem()
                    player.prepare()
                } else {
                    vm.toast(context.getString(R.string.clip_error, name))
                }
            }
        }
        player.addListener(l)
        onDispose { player.removeListener(l); player.release() }
    }
    LaunchedEffect(uris) {
        if (uris.isEmpty()) return@LaunchedEffect
        val startIndex = pendingStart?.let { uris.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        pendingStart = null
        player.setMediaItems(uris.map { MediaItem.Builder().setUri(it).setMediaId(it).build() }, startIndex, 0L)
        player.prepare()
    }
    LaunchedEffect(speed) { player.playbackParameters = PlaybackParameters(speed) }
    LaunchedEffect(player) {
        while (true) {
            index = player.currentMediaItemIndex
            positionMs = player.currentPosition
            val id = player.currentMediaItem?.mediaId
            val d = player.duration
            if (id != null && d > 0 && durations[id] != d) {
                durationCache[id] = d
                durations[id] = d
            }
            delay(200)
        }
    }
    val current = if (index < timeline.clips.size) timeline.timeAt(index, positionMs) else timeline.firstStart
    val currentClip = timeline.clips.getOrNull(index)

    // After a playback error the player is idle: any manual action must prepare it again.
    val revive = { if (player.playbackState == Player.STATE_IDLE) player.prepare() }
    val seekTo = { t: Long ->
        val (i, off) = timeline.locate(t)
        if (i < player.mediaItemCount) { player.seekTo(i, off); revive() }
    }
    val nextEvent: () -> Unit = {
        timeline.clips.firstOrNull { it.category == Category.EVENT && it.start > current + 1000 }?.let { seekTo(it.start) }
    }

    // GPS of the current local clip.
    var track by remember { mutableStateOf<List<GpsPoint>>(emptyList()) }
    LaunchedEffect(currentClip?.uri) {
        val f = currentClip?.local
        track = if (f == null) emptyList() else withContext(Dispatchers.IO) { runCatching { vm.tracks.of(f) }.getOrDefault(emptyList()) }
    }

    val night by vm.nightVision.collectAsStateWithLifecycle()
    LaunchedEffect(playerView, night) { (playerView?.videoSurfaceView as? TextureView)?.let { NightVision.show(it, night) } }

    ImmersiveMode(fullscreen)
    // Back leaves fullscreen first instead of closing the timeline.
    androidx.activity.compose.BackHandler(enabled = fullscreen) { fullscreen = false }

    val video: @Composable (Modifier) -> Unit = { m ->
        Box(m.background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as PlayerView).also {
                        it.player = player
                        it.useController = false
                        it.setBackgroundColor(AColor.BLACK)
                        playerView = it
                    }
                },
                update = { it.player = player },
                modifier = Modifier.fillMaxSize(),
            )
            Column(Modifier.align(Alignment.BottomStart).padding(8.dp)) {
                if (currentClip?.category == Category.EVENT) {
                    Text(
                        categoryLabel(Category.EVENT), color = Color.Black, style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.background(EventOrange, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    ltr(clockLabel(scrubTime ?: current)),
                    color = Color.White, fontWeight = FontWeight.Bold,
                    modifier = Modifier.background(Color.Black.copy(alpha = .55f), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            if (track.isNotEmpty()) SpeedBadge(track, positionMs, Modifier.align(Alignment.TopStart).padding(8.dp))
            Row(Modifier.align(Alignment.TopEnd).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                NightButton(vm)
                if (fullscreen) IconButton(onClick = { fullscreen = false }) { Icon(Icons.Filled.FullscreenExit, null, tint = Color.White) }
            }
        }
    }
    val bar: @Composable (Modifier) -> Unit = { m ->
        TimelineBar(timeline, day, current, onSeek = { seekTo(it) }, onScrub = { scrubTime = it }, modifier = m)
    }

    if (fullscreen) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            video(Modifier.fillMaxSize())
            bar(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(84.dp))
        }
        return
    }

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        TopBar(stringResource(R.string.timeline), { vm.back() }, currentClip?.let { ltr(it.name) })
        // Days and lenses.
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            days.forEach { (d, list) ->
                FilterChip(
                    selected = d == day,
                    onClick = { if (d != day) { day = d; player.stop() } },
                    label = { Text(dayLabel(d) + " · " + String.format(Locale.getDefault(), "%d", list.size)) },
                )
            }
            if (lenses.size > 1) {
                Spacer(Modifier.width(8.dp))
                lenses.forEach { l ->
                    FilterChip(
                        selected = l == activeLens,
                        onClick = {
                            if (l != activeLens) {
                                // Keep the same moment when switching between front and rear.
                                pendingStart = clipsOfDay.filter { it.lensKey == l }.minByOrNull { kotlin.math.abs(it.start - (currentClip?.start ?: 0)) }?.uri
                                lens = l
                            }
                        },
                        label = { Text(lensLabel(l).ifBlank { l }) },
                    )
                }
            }
        }
        video(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
        bar(Modifier.fillMaxWidth().height(96.dp))
        ForceLtr {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem() else player.seekTo(0); revive() }) {
                        Icon(Icons.Filled.SkipPrevious, stringResource(R.string.prev_clip))
                    }
                    IconButton(onClick = { seekTo(current - 10_000) }) { Icon(Icons.Filled.Replay10, stringResource(R.string.back_10s)) }
                    FilledIconButton(onClick = { if (player.playWhenReady && player.playbackState != Player.STATE_IDLE) player.pause() else { player.play(); revive() } }, modifier = Modifier.size(52.dp)) {
                        Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, stringResource(R.string.play_pause))
                    }
                    IconButton(onClick = { seekTo(current + 10_000) }) { Icon(Icons.Filled.Forward10, stringResource(R.string.fwd_10s)) }
                    IconButton(onClick = { if (player.hasNextMediaItem()) { player.seekToNextMediaItem(); revive() } }) {
                        Icon(Icons.Filled.SkipNext, stringResource(R.string.next_clip))
                    }
                    IconButton(
                        onClick = nextEvent,
                        enabled = timeline.clips.any { it.category == Category.EVENT && it.start > current + 1000 },
                    ) { Icon(Icons.Filled.NotificationImportant, stringResource(R.string.next_event), tint = EventOrange) }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TL_SPEEDS.forEach { s ->
                            FilterChip(selected = speed == s, onClick = { speed = s }, label = { Text("${if (s % 1f == 0f) s.toInt() else s}×") })
                        }
                    }
                    currentClip?.local?.let { f ->
                        IconButton(onClick = { vm.open(Overlay.Trim(f, player.currentPosition)) }) { Icon(Icons.Filled.ContentCut, stringResource(R.string.trim)) }
                    }
                    IconButton(onClick = { vm.saveSnapshot((playerView?.videoSurfaceView as? TextureView)?.let { NightVision.grab(it, night) }) }) {
                        Icon(Icons.Filled.PhotoCamera, stringResource(R.string.snapshot), tint = Amber)
                    }
                    if (track.isNotEmpty()) IconButton(onClick = { showMap = !showMap }) { Icon(Icons.Filled.Map, stringResource(R.string.map)) }
                    IconButton(onClick = { fullscreen = true }) { Icon(Icons.Filled.Fullscreen, stringResource(R.string.fullscreen)) }
                }
                Legend()
            }
        }
        if (track.isNotEmpty() && showMap) {
            TrackMap(vm, track, positionMs, Modifier.fillMaxWidth().weight(1f).padding(top = 6.dp))
        }
    }
}

@Composable
private fun Legend() {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        listOf(Category.NORMAL to Amber, Category.EVENT to EventOrange, Category.PARKING to Color(0xFF4FC3F7)).forEach { (c, col) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(col, RoundedCornerShape(2.dp)))
                Spacer(Modifier.width(4.dp))
                Text(categoryLabel(c), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun dayLabel(day: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(day))

private fun clockLabel(t: Long): String {
    val c = Calendar.getInstance().apply { timeInMillis = t }
    return String.format(Locale.getDefault(), "%02d:%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND))
}
