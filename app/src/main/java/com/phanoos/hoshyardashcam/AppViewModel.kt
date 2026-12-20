package com.phanoos.hoshyardashcam

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.phanoos.hoshyardashcam.cam.CamFile
import com.phanoos.hoshyardashcam.cam.CamSetting
import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.cam.DashCam
import com.phanoos.hoshyardashcam.cam.Detector
import com.phanoos.hoshyardashcam.cam.DeviceInfo
import com.phanoos.hoshyardashcam.cam.LiveSource
import com.phanoos.hoshyardashcam.cam.SdInfo
import com.phanoos.hoshyardashcam.data.LocalFile
import com.phanoos.hoshyardashcam.net.Net
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface Conn {
    data object Idle : Conn
    data class Working(val message: String) : Conn
    data class Connected(val info: DeviceInfo) : Conn
    data class Failed(val message: String) : Conn
}

enum class Tab { LIVE, FILES, GALLERY, SETTINGS }

sealed interface Overlay {
    /** Play a local file or a remote URL. */
    data class Player(val uri: String, val title: String, val local: File?) : Overlay
    data class Photo(val uri: String, val title: String, val local: File?) : Overlay
    data object CamSettings : Overlay
    data object Debug : Overlay
    data object Downloads : Overlay
    data object About : Overlay
    data object OfflineMaps : Overlay
    /** Day timeline of downloaded files ([local]) or of the camera's SD card; opens at [startUri] if given. */
    data class Timeline(val local: Boolean, val startUri: String? = null) : Overlay
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val hApp = app as HoshyarApp
    val prefs = hApp.prefs
    val media = hApp.media
    val maps = hApp.maps
    val downloads = hApp.downloads
    private val wifi = hApp.wifi

    private fun s(id: Int, vararg args: Any) = getApplication<Application>().getString(id, *args)

    val conn = MutableStateFlow<Conn>(Conn.Idle)
    var cam: DashCam? = null
        private set

    val tab = MutableStateFlow(Tab.LIVE)
    val overlays = MutableStateFlow<List<Overlay>>(emptyList())

    val liveSources = MutableStateFlow<List<LiveSource>>(emptyList())
    val liveEpoch = MutableStateFlow(0) // bump to restart the player
    val recording = MutableStateFlow<Boolean?>(null)

    val files = MutableStateFlow<List<CamFile>>(emptyList())
    val filesLoading = MutableStateFlow(false)
    val filesError = MutableStateFlow<String?>(null)

    val camSettings = MutableStateFlow<List<CamSetting>>(emptyList())
    val settingsLoading = MutableStateFlow(false)
    val sdInfo = MutableStateFlow<SdInfo?>(null)

    val localFiles = MutableStateFlow<List<LocalFile>>(emptyList())

    val log = MutableStateFlow<List<String>>(emptyList())
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages

    private val camLock = Mutex()
    private var heartbeatJob: Job? = null
    private var browseMode = false
    private var settingsMode = false

    init {
        downloads.onFinished = { _, _ -> refreshLocal() }
        refreshLocal()
        wifi.onBoundNetworkLost = {
            viewModelScope.launch {
                if (conn.value is Conn.Connected) {
                    addLog("Camera Wi-Fi lost")
                    connectionLost()
                }
            }
        }
    }

    fun toast(msg: String) {
        _messages.tryEmit(msg)
    }

    fun addLog(line: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        log.update { (it + "$t  $line").takeLast(400) }
    }

    // ---------------- Navigation ----------------

    fun open(o: Overlay) {
        overlays.update { it + o }
        if (o == Overlay.CamSettings) loadSettings()
    }

    fun back(): Boolean {
        val cur = overlays.value
        if (cur.isEmpty()) {
            if (tab.value != Tab.LIVE) {
                selectTab(Tab.LIVE); return true
            }
            return false
        }
        val top = cur.last()
        overlays.value = cur.dropLast(1)
        if (top == Overlay.CamSettings) leaveSettings()
        return true
    }

    fun selectTab(t: Tab) {
        val prev = tab.value
        if (prev == t) return
        tab.value = t
        val c = cam ?: return
        viewModelScope.launch {
            when {
                t == Tab.FILES -> refreshFiles()
                prev == Tab.FILES && browseMode -> camLock.withLock {
                    runCatching { c.exitBrowse(); c.startLive() }
                    browseMode = false
                    liveEpoch.update { it + 1 }
                }
            }
        }
    }

    // ---------------- Connection ----------------

    fun connect() {
        if (conn.value is Conn.Working) return
        viewModelScope.launch {
            conn.value = Conn.Working(s(R.string.status_searching_wifi))
            val h = prefs.customHost
            if (h.startsWith("127.") || h.startsWith("localhost")) {
                // Test setups (emulator + adb reverse): loopback must not be bound to Wi-Fi.
                wifi.unbind()
                detectAndConnect()
                return@launch
            }
            var network = wifi.bindToWifi()
            if (network == null && prefs.wifiSsid.isNotBlank()) {
                conn.value = Conn.Working(s(R.string.status_joining_wifi, prefs.wifiSsid))
                network = wifi.connectToSsid(prefs.wifiSsid, prefs.wifiPass)
            }
            if (network == null) {
                conn.value = Conn.Failed(s(R.string.err_no_wifi))
                return@launch
            }
            detectAndConnect()
        }
    }

    /** Join the camera hotspot by SSID/password from inside the app (Android 10+). */
    fun connectWifi(ssid: String, pass: String) {
        prefs.wifiSsid = ssid
        prefs.wifiPass = pass
        viewModelScope.launch {
            conn.value = Conn.Working(s(R.string.status_joining_wifi, ssid))
            val n = wifi.connectToSsid(ssid, pass)
            if (n == null) {
                conn.value = Conn.Failed(s(R.string.err_join_failed, ssid))
                return@launch
            }
            delay(800) // let DHCP settle
            detectAndConnect()
        }
    }

    private suspend fun detectAndConnect() {
        val gw = wifi.gatewayIp()
        addLog("Wi-Fi: ${wifi.currentSsid() ?: "?"}  gateway=${gw ?: "?"}  phone=${wifi.phoneIp() ?: "?"}")
        conn.value = Conn.Working(s(R.string.status_detecting))
        val detector = Detector({ wifi.phoneIp() }, ::addLog)
        val r = detector.detect(gw, prefs.customHost, prefs.protocol, prefs.customLiveUrl)
        if (r == null) {
            wifi.release()
            conn.value = Conn.Failed(s(R.string.err_no_camera))
            return
        }
        val c = r.cam
        cam = c
        prefs.lastHost = c.host
        prefs.lastProtocol = c.protocolId
        addLog("Connected: ${c.protocolName} @ ${c.host}")
        camLock.withLock {
            runCatching { c.onConnected() }
            if (prefs.autoSyncTime) runCatching { if (c.syncTime()) addLog("Time synced") }
            runCatching { c.startLive() }
        }
        // A user-supplied live URL always comes first, then the protocol's own candidates.
        val custom = prefs.customLiveUrl.takeIf { it.isNotBlank() }?.let {
            LiveSource(it, if (it.startsWith("rtsp", true)) com.phanoos.hoshyardashcam.cam.LiveType.RTSP else com.phanoos.hoshyardashcam.cam.LiveType.MJPEG)
        }
        liveSources.value = (listOfNotNull(custom) + runCatching { c.liveSources() }.getOrDefault(emptyList())).distinctBy { it.url }
        recording.value = runCatching { c.isRecording() }.getOrNull()
        conn.value = Conn.Connected(r.info)
        liveEpoch.update { it + 1 }
        startHeartbeat()
        if (tab.value == Tab.FILES) refreshFiles()
    }

    fun disconnect() {
        heartbeatJob?.cancel()
        val c = cam
        cam = null
        viewModelScope.launch {
            if (c != null && browseMode) runCatching { c.exitBrowse() }
            browseMode = false
            wifi.release()
        }
        files.value = emptyList()
        liveSources.value = emptyList()
        recording.value = null
        sdInfo.value = null
        conn.value = Conn.Idle
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = viewModelScope.launch {
            var fails = 0
            while (isActive) {
                delay(5000)
                val c = cam ?: break
                if (filesLoading.value || settingsLoading.value) continue
                val ok = runCatching { c.heartbeat() }.getOrDefault(false)
                fails = if (ok) 0 else fails + 1
                if (fails >= 3) {
                    addLog("Heartbeat lost")
                    connectionLost()
                    break
                }
            }
        }
    }

    /** Camera gone: drop the Wi-Fi binding so the rest of the app (maps, reconnect) has network again. */
    private fun connectionLost() {
        heartbeatJob?.cancel()
        cam = null
        browseMode = false
        wifi.release()
        liveSources.value = emptyList()
        recording.value = null
        conn.value = Conn.Failed(s(R.string.err_lost))
    }

    // ---------------- Live / remote control ----------------

    fun toggleRecord() {
        val c = cam ?: return
        viewModelScope.launch {
            val target = recording.value != true
            val ok = camLock.withLock { runCatching { c.setRecording(target) }.getOrDefault(false) }
            if (ok) {
                recording.value = target
                toast(s(if (target) R.string.msg_rec_started else R.string.msg_rec_stopped))
            } else toast(s(R.string.err_command))
            liveEpoch.update { it + 1 }
        }
    }

    fun remotePhoto() {
        val c = cam ?: return
        viewModelScope.launch {
            val ok = camLock.withLock { runCatching { c.takePhoto() }.getOrDefault(false) }
            toast(s(if (ok) R.string.msg_photo_taken else R.string.err_command))
        }
    }

    /** Saves a frame grabbed from the live view or the player as a JPEG in the gallery. */
    fun saveSnapshot(bmp: android.graphics.Bitmap?) {
        if (bmp == null) {
            toast(s(R.string.err_snapshot)); return
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val f = File(media.snapshotsDir(), "SNAP_$ts.jpg")
            val ok = runCatching { f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) } }.getOrDefault(false)
            if (ok && prefs.saveToGallery) media.exportToGallery(f)
            refreshLocal()
            toast(s(if (ok) R.string.msg_snapshot_saved else R.string.err_snapshot))
        }
    }

    // ---------------- Files ----------------

    fun refreshFiles() {
        val c = cam ?: return
        if (filesLoading.value) return
        viewModelScope.launch {
            filesLoading.value = true
            filesError.value = null
            try {
                camLock.withLock {
                    if (!browseMode) {
                        runCatching { c.enterBrowse() }
                        browseMode = true
                    }
                    val list = c.listFiles()
                    files.value = list
                    addLog("Files: ${list.size}")
                }
                if (prefs.autoDownloadEvents) {
                    val ev = files.value.filter { it.category == Category.EVENT && !media.exists(it.category, it.name, it.size) }
                    if (ev.isNotEmpty()) {
                        downloads.enqueue(ev)
                        toast(s(R.string.msg_auto_dl, ev.size))
                    }
                }
                sdInfo.value = runCatching { c.sdInfo() }.getOrNull()
            } catch (e: Exception) {
                filesError.value = e.message ?: e.toString()
                addLog("List error: ${e.message}")
            } finally {
                filesLoading.value = false
            }
        }
    }

    fun download(list: List<CamFile>) {
        downloads.enqueue(list)
        toast(s(R.string.msg_dl_queued, list.size))
    }

    fun deleteRemote(list: List<CamFile>) {
        val c = cam ?: return
        viewModelScope.launch {
            var ok = 0
            camLock.withLock {
                for (f in list) if (runCatching { c.delete(f) }.getOrDefault(false)) ok++
            }
            files.update { cur -> cur.filterNot { f -> list.any { it.path == f.path } } }
            toast(s(R.string.msg_deleted, ok, list.size))
        }
    }

    // ---------------- Local gallery ----------------

    fun refreshLocal() {
        viewModelScope.launch { localFiles.value = media.list() }
    }

    fun deleteLocal(list: List<File>) {
        viewModelScope.launch {
            list.forEach { it.delete() }
            refreshLocal()
        }
    }

    fun exportLocal(list: List<File>) {
        viewModelScope.launch {
            val ok = list.count { media.exportToGallery(it) }
            toast(s(R.string.msg_exported, ok))
        }
    }

    // ---------------- Camera settings ----------------

    fun loadSettings() {
        val c = cam ?: return
        viewModelScope.launch {
            settingsLoading.value = true
            camLock.withLock {
                if (!settingsMode) {
                    runCatching { c.enterSettings() }
                    settingsMode = true
                }
                camSettings.value = runCatching { c.settings() }.getOrDefault(emptyList())
                sdInfo.value = runCatching { c.sdInfo() }.getOrNull() ?: sdInfo.value
            }
            settingsLoading.value = false
        }
    }

    private fun leaveSettings() {
        val c = cam ?: return
        if (!settingsMode) return
        viewModelScope.launch {
            camLock.withLock {
                runCatching { c.exitSettings() }
                settingsMode = false
                recording.value = runCatching { c.isRecording() }.getOrNull() ?: recording.value
            }
            liveEpoch.update { it + 1 }
        }
    }

    fun applySetting(key: String, value: String) {
        val c = cam ?: return
        viewModelScope.launch {
            val ok = camLock.withLock { runCatching { c.applySetting(key, value) }.getOrDefault(false) }
            if (ok) {
                camSettings.update { l -> l.map { if (it.key == key) it.copy(current = value) else it } }
                toast(s(R.string.msg_saved))
            } else toast(s(R.string.err_command))
        }
    }

    fun syncTime() {
        val c = cam ?: return
        viewModelScope.launch {
            val ok = camLock.withLock { runCatching { c.syncTime() }.getOrDefault(false) }
            toast(s(if (ok) R.string.msg_time_synced else R.string.err_command))
        }
    }

    fun formatSd() {
        val c = cam ?: return
        viewModelScope.launch {
            val ok = camLock.withLock { runCatching { c.formatSd() }.getOrDefault(false) }
            toast(s(if (ok) R.string.msg_formatted else R.string.err_command))
            if (ok) {
                files.value = emptyList()
                recording.value = false
            }
        }
    }

    // ---------------- Diagnostics ----------------

    suspend fun rawGet(url: String): String = try {
        val r = Net.get(url)
        "HTTP ${r.code}\n\n${r.body.take(20000)}"
    } catch (e: Exception) {
        "ERROR: ${e.javaClass.simpleName}: ${e.message}"
    }

    fun currentHost(): String = cam?.host ?: prefs.customHost.ifBlank { prefs.lastHost.ifBlank { "192.168.1.254" } }

    override fun onCleared() {
        heartbeatJob?.cancel()
        super.onCleared()
    }
}
