package com.phanoos.hoshyardashcam.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.BuildConfig
import com.phanoos.hoshyardashcam.Conn
import com.phanoos.hoshyardashcam.Overlay
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.cam.CamSetting
import com.phanoos.hoshyardashcam.cam.Detector
import com.phanoos.hoshyardashcam.cam.Feature
import com.phanoos.hoshyardashcam.data.Downloads
import com.phanoos.hoshyardashcam.net.hostOnly
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun SettingsScreen(vm: AppViewModel) {
    val p = vm.prefs
    val conn by vm.conn.collectAsStateWithLifecycle()
    var protocol by remember { mutableStateOf(p.protocol) }
    var host by remember { mutableStateOf(p.customHost) }
    var live by remember { mutableStateOf(p.customLiveUrl) }
    var tcp by remember { mutableStateOf(p.rtspTcp) }
    var lowLat by remember { mutableStateOf(p.lowLatency) }
    var autoTime by remember { mutableStateOf(p.autoSyncTime) }
    var autoDl by remember { mutableStateOf(p.autoDownloadEvents) }
    var keepOn by remember { mutableStateOf(p.keepScreenOn) }
    var toGallery by remember { mutableStateOf(p.saveToGallery) }
    var showProtocol by remember { mutableStateOf(false) }
    var showLang by remember { mutableStateOf(false) }
    var showWifi by remember { mutableStateOf(false) }
    var autoConnect by remember { mutableStateOf(p.autoConnect) }
    val night by vm.nightVision.collectAsStateWithLifecycle()
    val localFiles by vm.localFiles.collectAsStateWithLifecycle()
    var showNight by remember { mutableStateOf(false) }
    var limit by remember { mutableStateOf(p.storageLimitGb) }
    var showLimit by remember { mutableStateOf(false) }
    // A new limit that would delete files right away: ask first.
    var newLimit by remember { mutableStateOf<Pair<Int, List<File>>?>(null) }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.tab_settings), null)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SectionTitle(stringResource(R.string.sec_camera))
            NavRow(Icons.Filled.Tune, stringResource(R.string.cam_settings), stringResource(R.string.cam_settings_desc), enabled = conn is Conn.Connected) {
                vm.open(Overlay.CamSettings)
            }
            NavRow(Icons.Filled.DownloadForOffline, stringResource(R.string.downloads), null) { vm.open(Overlay.Downloads) }
            NavRow(Icons.Filled.BugReport, stringResource(R.string.diagnostics), stringResource(R.string.diagnostics_desc)) { vm.open(Overlay.Debug) }

            SectionTitle(stringResource(R.string.sec_connection))
            NavRow(Icons.Filled.Videocam, stringResource(R.string.saved_cameras), stringResource(R.string.saved_cameras_desc)) { vm.open(Overlay.Profiles) }
            ListItem(
                headlineContent = { Text(stringResource(R.string.protocol)) },
                supportingContent = { Text(protocolLabel(protocol)) },
                modifier = Modifier.clickable { showProtocol = true },
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.camera_wifi)) },
                supportingContent = { Text(p.wifiSsid.ifBlank { stringResource(R.string.not_set) }) },
                modifier = Modifier.clickable { showWifi = true },
            )
            SwitchRow(stringResource(R.string.auto_connect), stringResource(R.string.auto_connect_desc), autoConnect) { autoConnect = it; p.autoConnect = it }
            Column(Modifier.padding(horizontal = 16.dp)) {
                OutlinedTextField(
                    host, { host = it; p.customHost = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.custom_ip)) }, placeholder = { Text(stringResource(R.string.custom_ip_hint)) }, singleLine = true,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    live, { live = it; p.customLiveUrl = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.custom_live)) }, placeholder = { Text("rtsp://192.168.1.254/xxx.mov") }, singleLine = true,
                )
            }
            SwitchRow(stringResource(R.string.rtsp_tcp), stringResource(R.string.rtsp_tcp_desc), tcp) { tcp = it; p.rtspTcp = it }
            SwitchRow(stringResource(R.string.low_latency), stringResource(R.string.low_latency_desc), lowLat) { lowLat = it; p.lowLatency = it }

            SectionTitle(stringResource(R.string.sec_behavior))
            ListItem(
                headlineContent = { Text(stringResource(R.string.night_vision)) },
                supportingContent = { Text(nightLabel(night) + "\n" + stringResource(R.string.night_vision_desc)) },
                modifier = Modifier.clickable { showNight = true },
            )
            PictureSettings(vm)
            SwitchRow(stringResource(R.string.auto_time), stringResource(R.string.auto_time_desc), autoTime) { autoTime = it; p.autoSyncTime = it }
            SwitchRow(stringResource(R.string.auto_dl_events), stringResource(R.string.auto_dl_events_desc), autoDl) { autoDl = it; p.autoDownloadEvents = it }
            SwitchRow(stringResource(R.string.save_gallery_auto), stringResource(R.string.save_gallery_auto_desc), toGallery) { toGallery = it; p.saveToGallery = it }
            SwitchRow(stringResource(R.string.keep_screen_on), null, keepOn) { keepOn = it; p.keepScreenOn = it }

            SafetySettings(vm)
            PrivacySettings(vm)

            SectionTitle(stringResource(R.string.sec_app))
            NavRow(Icons.Filled.Map, stringResource(R.string.offline_maps), stringResource(R.string.offline_maps_desc)) { vm.open(Overlay.OfflineMaps) }
            ListItem(
                headlineContent = { Text(stringResource(R.string.language)) },
                supportingContent = { Text(currentLanguageLabel()) },
                modifier = Modifier.clickable { showLang = true },
            )
            LookSettings(vm)
            ListItem(
                headlineContent = { Text(stringResource(R.string.storage)) },
                supportingContent = { Text(ltr(vm.media.root.absolutePath) + " · " + fmtSize(remember(localFiles) { vm.media.usedBytes() })) },
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.storage_limit)) },
                supportingContent = { Text(limitLabel(limit) + "\n" + stringResource(R.string.storage_limit_desc)) },
                modifier = Modifier.clickable { showLimit = true },
            )
            KeepDaysSetting(vm)
            HelpSettings(vm)
            NavRow(Icons.Filled.Info, stringResource(R.string.about), "v${BuildConfig.VERSION_NAME}") { vm.open(Overlay.About) }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (showProtocol) ChoiceDialog(
        stringResource(R.string.protocol),
        Detector.PROTOCOLS.map { it to protocolLabel(it) },
        protocol,
        onDismiss = { showProtocol = false },
    ) { protocol = it; p.protocol = it }

    if (showNight) ChoiceDialog(
        stringResource(R.string.night_vision),
        (0..NightVision.MAX).map { "$it" to nightLabel(it) },
        "$night",
        onDismiss = { showNight = false },
    ) { vm.setNightVision(it.toInt()) }

    if (showLimit) ChoiceDialog(
        stringResource(R.string.storage_limit),
        listOf(0, 2, 5, 10, 20, 50, 100).map { "$it" to limitLabel(it) },
        "$limit",
        onDismiss = { showLimit = false },
    ) { choice ->
        val gb = choice.toInt()
        scope.launch {
            val surplus = vm.media.surplus(gb * Downloads.GB)
            if (surplus.isEmpty()) { limit = gb; vm.setStorageLimit(gb, surplus) } else newLimit = gb to surplus
        }
    }
    newLimit?.let { (gb, surplus) ->
        ConfirmDialog(
            stringResource(R.string.storage_limit),
            stringResource(R.string.storage_limit_confirm, surplus.size, ltr(fmtSize(surplus.sumOf { it.length() }))),
            stringResource(R.string.delete),
            onConfirm = { limit = gb; vm.setStorageLimit(gb, surplus) },
            onDismiss = { newLimit = null },
        )
    }

    if (showLang) ChoiceDialog(
        stringResource(R.string.language),
        listOf("" to stringResource(R.string.lang_system), "fa" to "فارسی", "en" to "English"),
        AppCompatDelegate.getApplicationLocales().toLanguageTags().substringBefore('-'),
        onDismiss = { showLang = false },
    ) { tag ->
        AppCompatDelegate.setApplicationLocales(if (tag.isEmpty()) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(tag))
    }

    if (showWifi) JoinWifiDialog(p.wifiSsid, p.wifiPass, onDismiss = { showWifi = false }) { s, pw ->
        showWifi = false
        vm.connectWifi(s, pw)
        vm.selectTab(com.phanoos.hoshyardashcam.Tab.LIVE)
    }
}

@Composable
private fun nightLabel(level: Int): String =
    stringResource(listOf(R.string.off, R.string.night_low, R.string.night_medium, R.string.night_high)[level.coerceIn(0, NightVision.MAX)])

@Composable
private fun limitLabel(gb: Int): String = if (gb <= 0) stringResource(R.string.no_limit) else stringResource(R.string.n_gigabytes, gb)

@Composable
private fun currentLanguageLabel(): String = when (AppCompatDelegate.getApplicationLocales().toLanguageTags().substringBefore('-')) {
    "fa" -> "فارسی"
    "en" -> "English"
    else -> stringResource(R.string.lang_system)
}

@Composable
fun protocolLabel(id: String): String = when (id) {
    "auto" -> stringResource(R.string.proto_auto)
    "novatek" -> "Novatek (192.168.1.254)"
    "appapi" -> "Viidure / App API (192.168.169.1, 192.168.0.1)"
    "hisilicon" -> "HiSilicon HiDvr (192.168.0.1)"
    "mstar" -> "MStar / SigmaStar (192.72.1.1)"
    "allwinner" -> "Allwinner (192.168.10.1)"
    "jieli" -> "JieLi (192.168.1.1)"
    "goplus" -> "GoPlus / GeneralPlus (192.168.25.1)"
    "icatch" -> "iCatch (192.168.1.1)"
    "ambarella" -> "Ambarella (192.168.42.1)"
    else -> stringResource(R.string.proto_generic)
}

@Composable
fun SwitchRow(title: String, desc: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = desc?.let { { Text(it) } },
        trailingContent = { Switch(checked, onChange) },
        modifier = Modifier.clickable { onChange(!checked) },
    )
}

@Composable
private fun NavRow(icon: ImageVector, title: String, desc: String?, enabled: Boolean = true, onClick: () -> Unit) {
    ListItem(
        leadingContent = { Icon(icon, null, tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline) },
        headlineContent = { Text(title, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline) },
        supportingContent = desc?.let { { Text(it) } },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
fun ChoiceDialog(
    title: String,
    options: List<Pair<String, String>>,
    current: String?,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn {
                items(options) { (value, label) ->
                    Row(
                        Modifier.fillMaxWidth().selectable(value == current) { onPick(value); onDismiss() }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(value == current, null)
                        Spacer(Modifier.width(8.dp))
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

// ---------------- Camera settings ----------------

@Composable
fun CamSettingsScreen(vm: AppViewModel) {
    val settings by vm.camSettings.collectAsStateWithLifecycle()
    val loading by vm.settingsLoading.collectAsStateWithLifecycle()
    val conn by vm.conn.collectAsStateWithLifecycle()
    val sd by vm.sdInfo.collectAsStateWithLifecycle()
    val features = vm.cam?.features.orEmpty()
    var editing by remember { mutableStateOf<CamSetting?>(null) }
    var formatStep by remember { mutableStateOf(0) }
    val info = (conn as? Conn.Connected)?.info

    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.cam_settings), { vm.back() }, info?.let { "${it.model} · ${it.protocol}" }) {
            IconButton(onClick = { vm.loadSettings() }, enabled = !loading) { Icon(Icons.Filled.Refresh, stringResource(R.string.refresh)) }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Card(Modifier.fillMaxWidth().padding(16.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                    Column(Modifier.padding(16.dp)) {
                        InfoLine(stringResource(R.string.model), info?.model)
                        InfoLine(stringResource(R.string.firmware), info?.firmware)
                        InfoLine(stringResource(R.string.protocol), info?.protocol)
                        InfoLine("IP", info?.host)
                        sd?.let { s ->
                            InfoLine(stringResource(R.string.sd_free), s.freeBytes?.let { fmtSize(it) })
                            InfoLine(stringResource(R.string.sd_total), s.totalBytes?.let { fmtSize(it) })
                        }
                        info?.extra?.filterKeys { it !in setOf("model", "softver") }?.entries?.take(8)?.forEach { InfoLine(it.key, it.value) }
                    }
                }
            }
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (Feature.TIME_SYNC in features) Button(onClick = { vm.syncTime() }) {
                        Icon(Icons.Filled.AccessTime, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.sync_time))
                    }
                    if (Feature.FORMAT in features) Button(
                        onClick = { formatStep = 1 },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Icons.Filled.SdCard, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.format_sd))
                    }
                }
            }
            if (!loading && settings.isEmpty()) item {
                Text(stringResource(R.string.no_cam_settings), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (settings.isNotEmpty()) item { SectionTitle(stringResource(R.string.recording_settings)) }
            items(settings, key = { it.key }) { s ->
                ListItem(
                    headlineContent = { Text(settingTitle(s.title)) },
                    supportingContent = { Text(optionLabel(s.options.firstOrNull { it.value == s.current }?.label ?: s.current ?: "—")) },
                    modifier = Modifier.clickable { editing = s },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            item { Spacer(Modifier.height(32.dp)) }
        }
    }

    editing?.let { s ->
        ChoiceDialog(settingTitle(s.title), s.options.map { it.value to optionLabel(it.label) }, s.current, onDismiss = { editing = null }) { v ->
            vm.applySetting(s.key, v)
        }
    }
    if (formatStep == 1) ConfirmDialog(
        stringResource(R.string.format_sd), stringResource(R.string.format_warn1), stringResource(R.string.continue_),
        onConfirm = { formatStep = 2 }, onDismiss = { if (formatStep == 1) formatStep = 0 },
    )
    if (formatStep == 2) ConfirmDialog(
        stringResource(R.string.format_sd), stringResource(R.string.format_warn2), stringResource(R.string.format_now),
        onConfirm = { formatStep = 0; vm.formatSd() }, onDismiss = { formatStep = 0 },
    )
}

@Composable
private fun optionLabel(label: String): String = when (label.trim().lowercase()) {
    "on" -> stringResource(R.string.on)
    "off" -> stringResource(R.string.off)
    else -> label
}

/** Protocols report well-known setting names in English; show them in the UI language. */
@Composable
private fun settingTitle(title: String): String {
    val id = when (title) {
        "Video resolution" -> R.string.set_resolution
        "Loop recording" -> R.string.set_loop
        "WDR / HDR" -> R.string.set_wdr
        "Exposure (EV)" -> R.string.set_ev
        "Motion detection" -> R.string.set_motion
        "Audio recording" -> R.string.set_audio
        "Date stamp" -> R.string.set_datestamp
        "G-sensor sensitivity" -> R.string.set_gsensor
        "Parking G-sensor" -> R.string.set_park_gsensor
        "Parking mode" -> R.string.set_parking
        "TV format" -> R.string.set_tvformat
        "Speaker volume" -> R.string.set_speaker
        "Light frequency" -> R.string.set_light_freq
        "Time-lapse" -> R.string.set_timelapse
        "Screen saver" -> R.string.set_screensaver
        "Language" -> R.string.language
        "Video format" -> R.string.set_format
        "Mirror picture" -> R.string.mirror_picture
        "Turn picture over" -> R.string.turn_picture
        "Speed stamp" -> R.string.set_speedstamp
        "Position stamp" -> R.string.set_gpsstamp
        "Button sounds" -> R.string.set_keytone
        "Start-up sound" -> R.string.set_bootsound
        "Voice control" -> R.string.set_voice
        "Time-lapse duration" -> R.string.set_timelapse_time
        "Time-lapse interval" -> R.string.set_timelapse_interval
        "Driver assistance" -> R.string.set_adas
        "Speed unit" -> R.string.speed_unit
        else -> null
    }
    return if (id != null) stringResource(id) else title
}

@Composable
private fun InfoLine(k: String, v: String?) {
    if (v.isNullOrBlank()) return
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(k, Modifier.weight(0.4f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(v, Modifier.weight(0.6f), style = MaterialTheme.typography.bodySmall)
    }
}

// ---------------- Diagnostics ----------------

@Composable
fun DebugScreen(vm: AppViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val log by vm.log.collectAsStateWithLifecycle()
    val host = vm.currentHost()
    var url by remember { mutableStateOf("http://$host/") }
    var result by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val logState = rememberLazyListState()
    LaunchedEffect(log.size) { if (log.isNotEmpty()) logState.scrollToItem(log.lastIndex) }

    val presets = listOf(
        "Novatek ver" to "http://$host/?custom=1&cmd=3012",
        "Novatek status" to "http://$host/?custom=1&cmd=3014",
        "Novatek files" to "http://$host/?custom=1&cmd=3015",
        "Novatek menu" to "http://$host/?custom=1&cmd=3031&str=all",
        "App info" to "http://$host/app/getproductinfo",
        "App attr" to "http://$host/app/getdeviceattr",
        "App media" to "http://$host/app/getmediainfo",
        "App params" to "http://$host/app/getparamitems?param=all",
        "App files" to "http://$host/app/getfilelist?folder=loop&start=0&end=20",
        "App attr 8083" to "http://${hostOnly(host)}:8083/app/getdeviceattr",
        "HiDvr attr" to "http://$host/cgi-bin/hisnet/getdeviceattr.cgi?",
        "MStar" to "http://$host/cgi-bin/Config.cgi?action=get&property=Net.WIFI_AP.SSID",
        "Allwinner" to "http://${hostOnly(host)}:8082/api/getdeviceinfo/?custom=1&cmd=2001",
        "JieLi" to "http://${hostOnly(host)}:8080/mnt/spiflash/res/dev_desc.txt",
        "Root" to "http://$host/",
    )

    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.diagnostics), { vm.back() }) {
            IconButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("log", log.joinToString("\n") + "\n\n" + url + "\n" + result))
                vm.toast(context.getString(R.string.copied))
            }) { Icon(Icons.Filled.ContentCopy, stringResource(R.string.copy)) }
        }
        Text(stringResource(R.string.diagnostics_help), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(url, { url = it }, Modifier.weight(1f), singleLine = true, label = { Text("URL") })
            Spacer(Modifier.width(8.dp))
            Button(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    vm.addLog("GET $url")
                    result = vm.rawGet(url)
                    busy = false
                }
            }) { Text("GET") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            presets.forEach { (label, u) -> SuggestionChip(onClick = { url = u }, label = { Text(label) }) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        Card(Modifier.fillMaxWidth().weight(1f).padding(12.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            SelectionContainer {
                Text(
                    result.ifBlank { "—" }, Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp),
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Text(stringResource(R.string.log), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Card(Modifier.fillMaxWidth().weight(0.7f).padding(12.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            SelectionContainer {
                LazyColumn(Modifier.fillMaxSize().padding(8.dp), state = logState) {
                    items(log) { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall) }
                }
            }
        }
    }
}

// ---------------- About ----------------

private const val GITHUB_USER = "shahriarnat"
internal const val GITHUB_REPO = "shahriarnat/hoshyar-dashcam"

@Composable
fun AboutScreen(vm: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.about), { vm.back() })
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
            Text("v${BuildConfig.VERSION_NAME}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.about_text), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.features_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.features_list), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            val uri = androidx.compose.ui.platform.LocalUriHandler.current
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.developer), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        ltr("github.com/$GITHUB_USER"),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { uri.openUri("https://github.com/$GITHUB_USER") }.padding(vertical = 4.dp),
                    )
                    Text(
                        ltr("github.com/$GITHUB_REPO"),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { uri.openUri("https://github.com/$GITHUB_REPO") }.padding(vertical = 4.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.report_bug_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { uri.openUri("https://github.com/$GITHUB_REPO/issues/new") }) {
                        Icon(Icons.Filled.BugReport, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.report_bug))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.licenses_text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
