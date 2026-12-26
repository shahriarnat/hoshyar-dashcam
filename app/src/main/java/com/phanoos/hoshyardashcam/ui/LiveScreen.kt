package com.phanoos.hoshyardashcam.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.BuildConfig
import com.phanoos.hoshyardashcam.Conn
import com.phanoos.hoshyardashcam.Overlay
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.cam.Feature
import com.phanoos.hoshyardashcam.cam.LiveSource
import com.phanoos.hoshyardashcam.cam.LiveType
import com.phanoos.hoshyardashcam.net.hostOnly
import kotlinx.coroutines.delay

@Composable
fun LiveScreen(vm: AppViewModel, fullscreen: Boolean, setFullscreen: (Boolean) -> Unit) {
    val conn by vm.conn.collectAsStateWithLifecycle()
    ImmersiveMode(fullscreen && conn is Conn.Connected)

    when (val c = conn) {
        is Conn.Connected -> ConnectedLive(vm, c, fullscreen, setFullscreen)
        else -> {
            LaunchedEffect(fullscreen) { if (fullscreen) setFullscreen(false) }
            ConnectPanel(vm, c)
        }
    }
}

@Composable
private fun ConnectPanel(vm: AppViewModel, conn: Conn) {
    val context = LocalContext.current
    var showJoin by remember { mutableStateOf(false) }
    val profiles by vm.profiles.list.collectAsStateWithLifecycle()
    val hasProfiles = profiles.isNotEmpty()
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.app_name), null, stringResource(R.string.tagline)) {
            SosButton(vm)
            IconButton(onClick = { vm.open(Overlay.Debug) }) { Icon(Icons.Filled.BugReport, stringResource(R.string.diagnostics)) }
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier.size(132.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                if (conn is Conn.Working) CircularProgressIndicator(Modifier.size(132.dp), strokeWidth = 3.dp)
                Icon(Icons.Filled.CameraAlt, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(24.dp))
            Text(
                when (conn) {
                    is Conn.Working -> conn.message
                    is Conn.Failed -> conn.message
                    else -> stringResource(R.string.connect_hint)
                },
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyLarge,
                color = if (conn is Conn.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(24.dp))
            // Saved cameras first: one tap connects with their Wi-Fi, IP, protocol and login.
            SavedCamerasCard(vm, conn)
            if (hasProfiles) Spacer(Modifier.height(16.dp))
            Button(
                onClick = { vm.connectAuto() },
                enabled = conn !is Conn.Working,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Icon(Icons.Filled.WifiFind, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (hasProfiles) R.string.connect_auto else R.string.connect_camera))
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { showJoin = true }, enabled = conn !is Conn.Working, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Wifi, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.join_wifi))
            }
            OutlinedButton(onClick = { vm.open(Overlay.ProfileEdit(null)) }, enabled = conn !is Conn.Working, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Add, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.add_camera))
            }
            TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }) {
                Text(stringResource(R.string.open_wifi_settings))
            }
            Spacer(Modifier.height(16.dp))
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Text(stringResource(R.string.connect_steps), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (showJoin) JoinWifiDialog(vm.prefs.wifiSsid, vm.prefs.wifiPass, onDismiss = { showJoin = false }) { s, p ->
        showJoin = false
        vm.connectWifi(s, p)
    }
}

@Composable
fun JoinWifiDialog(ssid0: String, pass0: String, onDismiss: () -> Unit, onJoin: (String, String) -> Unit) {
    var ssid by remember { mutableStateOf(ssid0) }
    var pass by remember { mutableStateOf(pass0) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.join_wifi)) },
        text = {
            Column {
                Text(stringResource(R.string.join_wifi_hint), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(ssid, { ssid = it }, label = { Text(stringResource(R.string.wifi_ssid)) }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    pass, { pass = it }, label = { Text(stringResource(R.string.wifi_password)) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = { TextButton(enabled = ssid.isNotBlank(), onClick = { onJoin(ssid.trim(), pass) }) { Text(stringResource(R.string.connect)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ConnectedLive(vm: AppViewModel, conn: Conn.Connected, fullscreen: Boolean, setFullscreen: (Boolean) -> Unit) {
    val sources by vm.liveSources.collectAsStateWithLifecycle()
    val epoch by vm.liveEpoch.collectAsStateWithLifecycle()
    val recording by vm.recording.collectAsStateWithLifecycle()
    val night by vm.nightVision.collectAsStateWithLifecycle()
    val grabber = remember { FrameGrabber() }
    var srcIdx by rememberSaveable(sources) { mutableIntStateOf(0) }
    var liveState by remember { mutableStateOf<LiveState>(LiveState.Loading) }
    var muted by rememberSaveable { mutableStateOf(true) }
    var localEpoch by remember { mutableIntStateOf(0) }
    val features = vm.cam?.features.orEmpty()
    val profile by vm.activeProfile.collectAsStateWithLifecycle()
    val sd by vm.sdInfo.collectAsStateWithLifecycle()

    /** Why the sources tried so far show nothing, by their place in the list. */
    val failures = remember(sources) { mutableStateMapOf<Int, String>() }
    /** The source has shown something, so it is worth starting again when it breaks off. */
    var played by remember(sources) { mutableStateOf(false) }
    fun show(i: Int) {
        failures.clear()
        played = false
        srcIdx = i
        localEpoch++
    }

    // A reload begins with the first source again, unless one has been found that works.
    remember(epoch) {
        if (failures.isNotEmpty()) {
            failures.clear()
            srcIdx = 0
        }
    }

    // Automatically fall through the candidate stream URLs until one plays.
    val error = liveState as? LiveState.Error
    LaunchedEffect(error) {
        if (error == null) return@LaunchedEffect
        vm.addLog("Live failed (${sources.getOrNull(srcIdx)?.url?.let(::shortUrl)}): ${error.message}")
        if (played) {
            delay(1000)
            played = false
            localEpoch++
            return@LaunchedEffect
        }
        failures[srcIdx] = error.message
        if (srcIdx < sources.lastIndex) {
            delay(400)
            srcIdx++
        }
    }

    val video: @Composable (Modifier) -> Unit = { m ->
        Box(m.background(Color.Black), contentAlignment = Alignment.Center) {
            val src = sources.getOrNull(srcIdx)
            if (src != null) {
                LiveStreamView(
                    source = src, epoch = epoch * 1000 + localEpoch,
                    forceTcp = vm.rtspTcp, lowLatency = vm.prefs.lowLatency, muted = muted,
                    grabber = grabber, modifier = Modifier.fillMaxSize(),
                    onState = { st ->
                        // Noted here, because the composition can miss it: at the start this changes several times within a frame.
                        if (st == LiveState.Playing) {
                            played = true
                            failures.clear()
                        }
                        liveState = st
                    },
                    // The camera login only goes to the camera itself, not to a custom stream elsewhere.
                    login = vm.camLogin?.takeIf { vm.cam?.host?.let(::hostOnly) == hostOnly(src.url) },
                    night = night,
                    onSdp = { vm.addLog("Stream description:\n" + it.trim()) },
                    onNote = vm::addLog,
                )
            }
            when (val st = liveState) {
                LiveState.Loading -> CircularProgressIndicator(color = Amber)
                is LiveState.Error -> if (srcIdx < sources.lastIndex || played) CircularProgressIndicator(color = Amber) else Column(
                    // Dark, because the last picture of a stream that broke off is still behind it.
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = .75f)).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // With the version: a screenshot of this is what gets reported.
                    Text("${stringResource(R.string.live_failed)} (${ltr("v" + BuildConfig.VERSION_NAME)})", color = Color.White, textAlign = TextAlign.Center)
                    Text(
                        reasons(sources, failures.ifEmpty { mapOf(srcIdx to st.message) }),
                        color = Color.White.copy(alpha = .6f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                    )
                    TextButton(onClick = { show(0) }) { Text(stringResource(R.string.retry), color = Amber) }
                }
                else -> {}
            }
            if (recording == true) RecBadge(Modifier.align(Alignment.TopStart).padding(10.dp))
            NightButton(vm, Modifier.align(Alignment.TopEnd).padding(8.dp))
            DriveAlerts(vm, Modifier.align(Alignment.TopCenter).padding(8.dp))
            if (fullscreen) {
                Row(Modifier.align(Alignment.BottomCenter).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ControlButtons(vm, features, recording, grabber, muted, { muted = it }, fullscreen, setFullscreen, compact = true)
                }
            }
        }
    }

    if (fullscreen) {
        video(Modifier.fillMaxSize())
        return
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(
            conn.info.model.ifBlank { stringResource(R.string.app_name) },
            null,
            (profile?.let { "${it.name} · " } ?: "") +
                ltr("${conn.info.protocol} · ${conn.info.host}" + if (conn.info.firmware.isNotBlank()) " · ${conn.info.firmware}" else ""),
        ) {
            SosButton(vm)
            if (Feature.SETTINGS in features || Feature.TIME_SYNC in features) {
                IconButton(onClick = { vm.open(Overlay.CamSettings) }) { Icon(Icons.Filled.Tune, stringResource(R.string.cam_settings)) }
            }
            IconButton(onClick = { vm.open(Overlay.Debug) }) { Icon(Icons.Filled.BugReport, stringResource(R.string.diagnostics)) }
            IconButton(onClick = { vm.disconnect() }) { Icon(Icons.Filled.LinkOff, stringResource(R.string.disconnect)) }
        }
        video(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 20.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ControlButtons(vm, features, recording, grabber, muted, { muted = it }, fullscreen, setFullscreen, compact = false)
            }
            if (sd?.noCard == true) Card(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            ) { Text(stringResource(R.string.no_sd_card), Modifier.padding(14.dp), color = MaterialTheme.colorScheme.onErrorContainer) }
            if (profile == null) SaveThisCameraCard(vm, Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp))
            if (sources.size > 1) {
                SectionTitle(stringResource(R.string.stream_source))
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    sources.forEachIndexed { i, s ->
                        FilterChip(
                            selected = i == srcIdx,
                            onClick = { show(i) },
                            label = {
                                Text(
                                    (if (s.type == LiveType.MJPEG) "MJPEG " else "") + shortUrl(s.url), maxLines = 1,
                                    style = androidx.compose.material3.LocalTextStyle.current.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr),
                                )
                            },
                        )
                    }
                }
            }
            Card(
                Modifier.fillMaxWidth().padding(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Text(stringResource(R.string.live_tip), Modifier.padding(14.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Every reason once, behind the streams it is about. */
private fun reasons(sources: List<LiveSource>, failures: Map<Int, String>): String =
    failures.entries.sortedBy { it.key }.groupBy({ it.value }, { e -> sources.getOrNull(e.key)?.url?.let(::shortUrl).orEmpty().let { it.substringAfter('/', it) } })
        .map { (why, where) -> ltr(where.joinToString(", ") + ": " + why) }.joinToString("\n")

/** Addresses of the bridge inside the app say nothing but the name of the stream. */
private fun shortUrl(url: String) = if (url.startsWith("http://127.0.0.1:")) url.substringAfterLast('/') else url.substringAfter("://")

@Composable
private fun ControlButtons(
    vm: AppViewModel,
    features: Set<Feature>,
    recording: Boolean?,
    grabber: FrameGrabber,
    muted: Boolean,
    setMuted: (Boolean) -> Unit,
    fullscreen: Boolean,
    setFullscreen: (Boolean) -> Unit,
    compact: Boolean,
) {
    if (Feature.RECORD in features) {
        RoundAction(
            if (recording == true) Icons.Filled.Stop else Icons.Filled.FiberManualRecord,
            stringResource(if (recording == true) R.string.stop_rec else R.string.start_rec),
            RecRed, compact,
        ) { vm.toggleRecord() }
    }
    if (Feature.PHOTO in features) {
        RoundAction(Icons.Filled.CameraAlt, stringResource(R.string.cam_photo), MaterialTheme.colorScheme.secondary, compact) { vm.remotePhoto() }
    }
    RoundAction(Icons.Filled.PhotoCamera, stringResource(R.string.snapshot), if (compact) Amber else MaterialTheme.colorScheme.primary, compact) { vm.saveSnapshot(grabber.grab?.invoke()) }
    RoundAction(
        if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
        stringResource(R.string.audio), MaterialTheme.colorScheme.onSurfaceVariant, compact,
    ) { setMuted(!muted) }
    RoundAction(
        if (fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
        stringResource(R.string.fullscreen), MaterialTheme.colorScheme.onSurfaceVariant, compact,
    ) { setFullscreen(!fullscreen) }
    if (!compact) {
        RoundAction(Icons.Filled.Refresh, stringResource(R.string.reload), MaterialTheme.colorScheme.onSurfaceVariant, false) {
            vm.liveEpoch.value = vm.liveEpoch.value + 1
        }
    }
}

@Composable
private fun RoundAction(icon: ImageVector, label: String, tint: Color, compact: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconButton(
            onClick = onClick,
            modifier = Modifier.size(if (compact) 44.dp else 54.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = if (compact) Color.Black.copy(alpha = .55f) else MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = tint,
            ),
        ) { Icon(icon, label) }
        if (!compact) {
            Spacer(Modifier.height(4.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun RecBadge(modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "rec")
    val a by t.animateFloat(1f, 0.2f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "a")
    Row(
        modifier.clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = .55f)).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).alpha(a).clip(CircleShape).background(RecRed))
        Spacer(Modifier.width(6.dp))
        Text("REC", color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
    }
}
