package com.phanoos.hoshyardashcam.ui

import android.content.Intent
import android.graphics.Color as AColor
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ViewTimeline
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
import com.phanoos.hoshyardashcam.gps.GpsExtractor
import com.phanoos.hoshyardashcam.data.Trip
import com.phanoos.hoshyardashcam.gps.GpsPoint
import com.phanoos.hoshyardashcam.gps.pointAt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.io.File
import java.util.Locale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.Public
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import com.phanoos.hoshyardashcam.Conn
import com.phanoos.hoshyardashcam.data.OfflineMaps
import org.osmdroid.mapsforge.MapsForgeTileProvider
import org.osmdroid.mapsforge.MapsForgeTileSource
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver

private val SPEEDS = listOf(0.25f, 0.5f, 1f, 1.5f, 2f, 4f, 8f)

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(vm: AppViewModel, o: Overlay.Player) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var speed by rememberSaveable { mutableFloatStateOf(1f) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var track by remember { mutableStateOf<List<GpsPoint>>(emptyList()) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var showMap by rememberSaveable { mutableStateOf(true) }
    var playerView by remember { mutableStateOf<PlayerView?>(null) }

    val player = remember(o.uri) {
        videoPlayer(context).apply {
            setMediaItem(MediaItem.fromUri(o.uri))
            setSeekParameters(SeekParameters.EXACT)
            playWhenReady = true
            prepare()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LaunchedEffect(speed) { player.playbackParameters = PlaybackParameters(speed) }
    LaunchedEffect(player) {
        while (true) {
            positionMs = player.currentPosition
            delay(250)
        }
    }
    LaunchedEffect(o.local) {
        val f = o.local ?: return@LaunchedEffect
        track = withContext(Dispatchers.IO) { runCatching { vm.tracks.of(f) }.getOrDefault(emptyList()) }
    }
    ImmersiveMode(fullscreen)

    val video: @Composable (Modifier) -> Unit = { m ->
        AndroidView(
            factory = { ctx ->
                (LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as PlayerView).also {
                    it.player = player
                    it.setBackgroundColor(AColor.BLACK)
                    playerView = it
                }
            },
            update = { it.player = player },
            modifier = m.background(Color.Black),
        )
    }

    val night by vm.nightVision.collectAsState()
    LaunchedEffect(playerView, night) { (playerView?.videoSurfaceView as? TextureView)?.let { NightVision.show(it, night) } }
    val grabFrame = {
        val tv = playerView?.videoSurfaceView as? TextureView
        vm.saveSnapshot(tv?.let { NightVision.grab(it, night) })
    }

    if (fullscreen) {
        Box(Modifier.fillMaxSize()) {
            video(Modifier.fillMaxSize())
            Row(Modifier.align(Alignment.TopEnd).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                NightButton(vm)
                IconButton(onClick = { fullscreen = false }) { Icon(Icons.Filled.FullscreenExit, null, tint = Color.White) }
            }
            if (track.isNotEmpty()) SpeedBadge(vm, track, positionMs, Modifier.align(Alignment.TopStart).padding(12.dp))
        }
        return
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(ltr(o.title), { vm.back() }, o.local?.let { fmtDateTime(it.lastModified()) + " · " + fmtSize(it.length()) }) {
            // Open this clip in the day timeline (plays the following clips too).
            if (o.local == null || !vm.media.isClip(o.local)) {
                IconButton(onClick = { player.pause(); vm.open(Overlay.Timeline(local = o.local != null, startUri = o.uri)) }) {
                    Icon(Icons.Filled.ViewTimeline, stringResource(R.string.timeline))
                }
            }
            if (o.local != null) {
                IconButton(onClick = { vm.open(Overlay.Trim(o.local, player.currentPosition)) }) {
                    Icon(Icons.Filled.ContentCut, stringResource(R.string.trim))
                }
                IconButton(onClick = { context.startActivity(Intent.createChooser(vm.media.shareIntent(listOf(o.local)), null)) }) {
                    Icon(Icons.Filled.Share, stringResource(R.string.share))
                }
            } else {
                IconButton(onClick = {
                    vm.files.value.firstOrNull { it.url == o.uri }?.let { vm.download(listOf(it)) }
                }) { Icon(Icons.Filled.Download, stringResource(R.string.download)) }
            }
        }
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
            video(Modifier.fillMaxSize())
            if (track.isNotEmpty()) SpeedBadge(vm, track, positionMs, Modifier.align(Alignment.TopStart).padding(8.dp))
            NightButton(vm, Modifier.align(Alignment.TopEnd).padding(8.dp))
        }
        ForceLtr { Column {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { player.pause(); player.seekTo((player.currentPosition - 33).coerceAtLeast(0)) }) {
                Icon(Icons.Filled.SkipPrevious, stringResource(R.string.frame_back))
            }
            IconButton(onClick = { player.pause(); player.seekTo(player.currentPosition + 33) }) {
                Icon(Icons.Filled.SkipNext, stringResource(R.string.frame_forward))
            }
            IconButton(onClick = grabFrame) { Icon(Icons.Filled.PhotoCamera, stringResource(R.string.snapshot), tint = MaterialTheme.colorScheme.primary) }
            if (track.isNotEmpty()) {
                IconButton(onClick = { showMap = !showMap }) { Icon(Icons.Filled.Map, stringResource(R.string.map)) }
                IconButton(onClick = {
                    scope.launch { shareGpx(context, o.local?.nameWithoutExtension ?: "track", o.title, listOf(track)) }
                }) { Icon(Icons.Filled.Route, stringResource(R.string.export_gpx)) }
            }
            IconButton(onClick = { fullscreen = true }) { Icon(Icons.Filled.Fullscreen, stringResource(R.string.fullscreen)) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SPEEDS.forEach { s ->
                FilterChip(selected = speed == s, onClick = { speed = s }, label = { Text("${if (s % 1f == 0f) s.toInt() else s}×") })
            }
        }
        } }
        Spacer(Modifier.height(8.dp))
        when {
            track.isNotEmpty() && showMap -> TrackMap(vm, track, positionMs, Modifier.fillMaxWidth().weight(1f))
            o.local != null && track.isEmpty() -> Text(
                stringResource(R.string.no_gps),
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            o.local == null -> Text(
                stringResource(R.string.streaming_hint),
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}


internal suspend fun shareGpx(context: android.content.Context, fileName: String, title: String, parts: List<List<GpsPoint>>) {
    val f = withContext(Dispatchers.IO) { File(context.cacheDir, "$fileName.gpx").apply { writeText(GpsExtractor.routeToGpx(title, parts)) } }
    val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", f)
    val send = Intent(Intent.ACTION_SEND).setType("application/gpx+xml").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, null))
}

@Composable
internal fun SpeedBadge(vm: AppViewModel, track: List<GpsPoint>, positionMs: Long, modifier: Modifier) {
    val p = pointAt(track, positionMs)
    Column(
        modifier.background(Color.Black.copy(alpha = .55f), androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(ltr(fmtSpeed(p.speed.toDouble())), color = if (vm.prefs.speedLimit in 1 until p.speed.toInt()) Color(0xFFFF8A80) else Color.White, fontWeight = FontWeight.Bold)
        Text(ltr(String.format(Locale.US, "%.5f, %.5f", p.lat, p.lon)), color = Color.White.copy(alpha = .75f), style = MaterialTheme.typography.labelSmall)
    }
}

/** The route of a video with the car at [positionMs]. */
@Composable
internal fun TrackMap(vm: AppViewModel, track: List<GpsPoint>, positionMs: Long, modifier: Modifier) {
    val label = remember(track) {
        val t = Trip(track, 0)
        fmtDistance(t.meters, 2) + " · max " + fmtSpeed(t.topSpeed.toDouble())
    }
    RouteMap(vm, remember(track) { listOf(track) }, label, positionMs, modifier)
}

/** One or more routes on a map; [positionMs] null = without the car. */
@Composable
internal fun RouteMap(vm: AppViewModel, parts: List<List<GpsPoint>>, label: String?, positionMs: Long?, modifier: Modifier) {
    val track = remember(parts) { parts.flatten() }
    val offlineFiles by vm.maps.files.collectAsState()
    val conn by vm.conn.collectAsState()
    val cameraConnected = conn is Conn.Connected
    // Is there an installed offline map that covers this track?
    val offlineCovers = remember(offlineFiles, track) {
        val src = vm.maps.createTileSource(null)
        val ok = OfflineMaps.covers(src?.boundsOsmdroid, track.map { it.lat to it.lon })
        runCatching { src?.dispose() }
        ok
    }
    val mode = vm.prefs.mapMode
    val wantOffline = mode == "offline" || (mode == "auto" && (cameraConnected || !vm.maps.hasInternet()))
    var useOffline by remember(offlineCovers) { mutableStateOf(offlineCovers && wantOffline) }

    Box(modifier) {
        key(useOffline) {
            MapCanvas(vm, parts, positionMs, offline = useOffline, useNetwork = !cameraConnected, Modifier.fillMaxSize())
        }
        Text(
            stringResource(R.string.map_attribution),
            Modifier.align(Alignment.BottomEnd).background(Color.Black.copy(alpha = .5f)).padding(horizontal = 6.dp, vertical = 2.dp),
            color = Color.White, style = MaterialTheme.typography.labelSmall,
        )
        Column(Modifier.align(Alignment.TopStart).padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (label != null) Text(
                ltr(label),
                Modifier.background(Color.Black.copy(alpha = .55f)).padding(horizontal = 8.dp, vertical = 4.dp),
                color = Color.White, style = MaterialTheme.typography.labelMedium,
            )
            // Which map is shown; tap to switch when an offline map covers this track.
            val mapLabel = when {
                useOffline -> stringResource(R.string.map_offline)
                cameraConnected -> stringResource(R.string.map_online_cache)
                else -> stringResource(R.string.map_online)
            }
            Row(
                Modifier
                    .background(if (useOffline) Amber else Color.Black.copy(alpha = .55f), androidx.compose.foundation.shape.RoundedCornerShape(50))
                    .then(if (offlineCovers) Modifier.clickable { useOffline = !useOffline } else Modifier)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (useOffline) Icons.Filled.OfflinePin else Icons.Filled.Public, null,
                    Modifier.size(14.dp), tint = if (useOffline) Color.Black else Color.White,
                )
                Spacer(Modifier.width(4.dp))
                Text(mapLabel, color = if (useOffline) Color.Black else Color.White, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** One MapView; rebuilt (via key) when switching between the offline and online map. */
@Composable
private fun MapCanvas(vm: AppViewModel, parts: List<List<GpsPoint>>, positionMs: Long?, offline: Boolean, useNetwork: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    // Own tile source per MapView: the Mapsforge provider registers itself on the source.
    val offlineSource = remember(offline) { if (offline) vm.maps.createTileSource(Locale.getDefault().language) else null }
    val map = remember(offlineSource) {
        MapView(context).apply {
            if (offlineSource != null) {
                tileProvider = MapsForgeTileProvider(SimpleRegisterReceiver(context), offlineSource, null)
                setTileSource(offlineSource)
                maxZoomLevel = MapsForgeTileSource.MAX_ZOOM.toDouble()
            } else {
                setTileSource(TileSourceFactory.MAPNIK)
            }
            // Mapsforge already scales symbols/text by screen density; scaling tiles again would double it.
            setMultiTouchControls(true)
            zoomController.setVisibility(org.osmdroid.views.CustomZoomButtonsController.Visibility.NEVER)
        }
    }
    LaunchedEffect(map, useNetwork) { if (offlineSource == null) map.setUseDataConnection(useNetwork) }
    val marker = remember(map) {
        Marker(map).apply {
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            icon = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_car_marker)
            setInfoWindow(null)
        }
    }
    DisposableEffect(map) {
        map.onResume()
        onDispose {
            map.onPause()
            map.onDetach()
            runCatching { offlineSource?.dispose() }
        }
    }
    val hasCar = positionMs != null
    LaunchedEffect(map, parts, hasCar) {
        map.overlays.clear()
        val lines = parts.map { part -> part.map { GeoPoint(it.lat, it.lon) } }
        lines.forEach { line ->
            map.overlays.add(Polyline(map).apply {
                setPoints(line)
                outlinePaint.color = AColor.rgb(255, 179, 0)
                outlinePaint.strokeWidth = 10f
            })
        }
        if (hasCar) map.overlays.add(marker)
        val pts = lines.flatten()
        map.post {
            val box = BoundingBox.fromGeoPointsSafe(pts)
            if (pts.size > 1) map.zoomToBoundingBox(box.increaseByScale(1.3f), false) else {
                map.controller.setZoom(16.0); map.controller.setCenter(pts.first())
            }
        }
    }
    LaunchedEffect(map, positionMs, parts) {
        val p = pointAt(parts.first(), positionMs ?: return@LaunchedEffect)
        marker.position = GeoPoint(p.lat, p.lon)
        // osmdroid's Marker.rotation turns the icon the same way as compass bearing (checked on the emulator).
        marker.rotation = p.bearing
        map.invalidate()
    }
    // Compose does not clip Android views: without this the map draws over the video player.
    AndroidView({ map }, modifier.clipToBounds())
}


@Composable
fun PhotoScreen(vm: AppViewModel, o: Overlay.Photo) {
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Column(Modifier.fillMaxSize()) {
        TopBar(ltr(o.title), { vm.back() }) {
            if (o.local != null) {
                IconButton(onClick = { context.startActivity(Intent.createChooser(vm.media.shareIntent(listOf(o.local)), null)) }) {
                    Icon(Icons.Filled.Share, stringResource(R.string.share))
                }
                IconButton(onClick = { vm.exportLocal(listOf(o.local)) }) {
                    Icon(androidx.compose.material.icons.Icons.Filled.Download, stringResource(R.string.save_to_gallery))
                }
            }
        }
        Box(
            Modifier.fillMaxSize().background(Color.Black)
                .pointerInput(Unit) { detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 6f)
                    offset = if (scale == 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
                } },
            contentAlignment = Alignment.Center,
        ) {
            coil3.compose.AsyncImage(
                model = o.local ?: o.uri, contentDescription = null,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale; scaleY = scale
                    translationX = offset.x; translationY = offset.y
                },
            )
        }
    }
}

