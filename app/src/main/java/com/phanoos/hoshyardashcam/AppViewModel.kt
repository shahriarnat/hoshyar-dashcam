package com.phanoos.hoshyardashcam

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Network
import android.os.Build
import android.os.SystemClock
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
import com.phanoos.hoshyardashcam.data.CameraProfile
import com.phanoos.hoshyardashcam.cam.timeFromFileName
import com.phanoos.hoshyardashcam.data.DriveWatch
import com.phanoos.hoshyardashcam.data.LocalFile
import com.phanoos.hoshyardashcam.data.profileForWifi
import com.phanoos.hoshyardashcam.gps.GpsExtractor
import com.phanoos.hoshyardashcam.gps.pointAt
import com.phanoos.hoshyardashcam.media.ClipExporter
import com.phanoos.hoshyardashcam.net.CameraAddress
import com.phanoos.hoshyardashcam.net.Net
import com.phanoos.hoshyardashcam.net.hostOnly
import com.phanoos.hoshyardashcam.media.Area
import com.phanoos.hoshyardashcam.ui.Look
import com.phanoos.hoshyardashcam.ui.speedText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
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
    /** Saved camera profiles (list, edit, delete). */
    data object Profiles : Overlay
    /** Add ([id] null, optionally prefilled from [draft]) or edit a camera profile. */
    data class ProfileEdit(val id: String?, val draft: CameraProfile? = null) : Overlay
    /** Cut a part out of a video on the phone; [positionMs] is what was on the screen. */
    data class Trim(val file: File, val positionMs: Long) : Overlay
    data object Trips : Overlay
}

/** Work on a clip cut out of a video. */
sealed interface ClipWork {
    data class Running(val progress: Float) : ClipWork
    data class Done(val file: File, val share: Boolean) : ClipWork
}

/** What is written on the pictures of a clip ([own]: number plate or any text) and the part of them made unrecognizable. */
data class ClipText(val time: Boolean, val speed: Boolean, val position: Boolean, val own: String = "", val hide: Area? = null) {
    val any get() = time || speed || position || own.isNotEmpty() || hide != null
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val hApp = app as HoshyarApp
    val prefs = hApp.prefs
    val profiles = hApp.profiles
    /** Profile used for the current / last connection attempt; null = automatic settings. */
    val activeProfile = MutableStateFlow<CameraProfile?>(null)
    val media = hApp.media
    val maps = hApp.maps
    val tracks = hApp.tracks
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
        downloads.onCleanedUp = { toast(s(R.string.msg_cleaned_up, it)); refreshLocal() }
        // Never clean up what is being watched or cut.
        media.isInUse = { f ->
            overlays.value.any { (it is Overlay.Player && it.local == f) || (it is Overlay.Trim && it.file == f) || (it is Overlay.Timeline && it.local) }
        }
        refreshLocal()
        downloads.cleanUpExpired()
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

    // ---------------- App lock, heat ----------------

    val driveWatch = DriveWatch()

    /** The owner of the phone has to identify before anything is shown. */
    val locked = MutableStateFlow(prefs.appLock)
    private var hiddenAt: Long? = null

    fun unlock() {
        hiddenAt = null
        locked.value = false
    }

    fun onHidden() {
        hiddenAt = SystemClock.elapsedRealtime()
    }

    fun onShown() {
        val away = hiddenAt?.let { SystemClock.elapsedRealtime() - it } ?: return
        hiddenAt = null
        // Sharing a clip or reading a message is no reason to lock; a clip in the making would be lost.
        if (prefs.appLock && away > 30_000 && clipWork.value == null) locked.value = true
    }

    private var hot = false

    fun onHeat(status: Int) {
        val now = status >= 3 // PowerManager.THERMAL_STATUS_SEVERE
        if (now && !hot) toast(s(R.string.msg_phone_hot))
        hot = now
    }

    /** Settings of a new installation; the activity has to be created again afterwards. */
    fun resetSettings() {
        prefs.reset()
        Look.load(prefs)
        nightVision.value = prefs.nightVision
    }

    // ---------------- Navigation ----------------

    fun open(o: Overlay) {
        overlays.update { it + o }
        if (o == Overlay.CamSettings) loadSettings()
    }

    /** Opens [o] unless it is on top already (e.g. a second tap on a notification). */
    fun openOnce(o: Overlay) {
        if (overlays.value.lastOrNull() != o) open(o)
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

    // Connection settings: from the selected profile, otherwise the general settings.
    // The last address the camera was found at is tried first; the protocol is never forced
    // from history (a "generic" fallback would otherwise always look connected).
    private val cHost get() = activeProfile.value?.host ?: prefs.customHost
    private val cLastHost get() = activeProfile.value?.lastHost ?: prefs.lastHost
    private val cProtocol get() = activeProfile.value?.protocol ?: prefs.protocol
    private val cLive get() = activeProfile.value?.liveUrl ?: prefs.customLiveUrl
    private val cSsid get() = activeProfile.value?.wifiSsid ?: prefs.wifiSsid
    private val cWifiPass get() = activeProfile.value?.wifiPass ?: prefs.wifiPass
    val rtspTcp get() = activeProfile.value?.rtspTcp ?: prefs.rtspTcp

    /** Camera login of the active profile (user to password), for RTSP streams. */
    val camLogin: Pair<String, String>? get() = activeProfile.value?.takeIf { it.user.isNotBlank() }?.let { it.user to it.pass }

    /** Wi-Fi this app joined itself; the system may hide the current SSID without location access. */
    private var joinedSsid: String? = null

    /** Connect with a saved camera profile (no typing needed). */
    fun connectProfile(p: CameraProfile) {
        if (conn.value is Conn.Working) return
        activeProfile.value = p
        connect()
    }

    /** Connect with the general settings (automatic detection), not with a profile. */
    fun connectAuto() {
        if (conn.value is Conn.Working) return
        activeProfile.value = null
        connect()
    }

    /** (Re)connect with the current choice: the profile used last, or the general settings. */
    fun connect() {
        if (conn.value is Conn.Working) return
        val h = CameraAddress.normalize(cHost)
        val loopback = h.startsWith("127.") || h.startsWith("localhost")
        if (!loopback && askForLocalNetwork { connect() }) return
        viewModelScope.launch {
            conn.value = Conn.Working(s(R.string.status_searching_wifi))
            if (loopback) {
                // Test setups (emulator + adb reverse): loopback must not be bound to Wi-Fi.
                wifi.unbind()
                if (!detectAndConnect()) conn.value = Conn.Failed(s(R.string.err_no_camera))
                return@launch
            }
            val here = wifi.currentSsid()
            val ssid = cSsid
            // Can the app switch to the camera's Wi-Fi, and is the phone not known to be on it already?
            val canJoin = Build.VERSION.SDK_INT >= 29 && ssid.isNotBlank() && here != ssid
            // A profile names its own Wi-Fi: if the phone is on another one (home, office), go straight to
            // the camera's instead of searching the wrong network.
            val onOtherWifi = canJoin && activeProfile.value != null && here != null
            val searched = !onOtherWifi && wifi.bindToWifi() != null
            // While the camera's own Wi-Fi can still be joined, a home router's web page must not pass as the camera.
            if (searched && detectAndConnect(allowGeneric = !canJoin)) return@launch
            if (canJoin) {
                if (joinAndDetect(ssid, cWifiPass)) return@launch
                // The saved Wi-Fi name may be mistyped or outdated while the phone is already on the
                // camera's Wi-Fi: search the current one too before giving up.
                val allowGeneric = activeProfile.value == null || here == null
                if ((!searched || allowGeneric) && wifi.bindToWifi() != null && detectAndConnect(allowGeneric)) return@launch
                conn.value = Conn.Failed(s(R.string.err_join_failed, ssid))
                return@launch
            }
            conn.value = Conn.Failed(if (searched) noCameraMessage(here) else s(R.string.err_no_wifi))
        }
    }

    /** False if the Wi-Fi could not be joined; otherwise [conn] says whether a camera was found on it. */
    private suspend fun joinAndDetect(ssid: String, pass: String): Boolean {
        conn.value = Conn.Working(s(R.string.status_joining_wifi, ssid))
        if (wifi.connectToSsid(ssid, pass) == null) return false
        joinedSsid = ssid
        delay(800) // let DHCP settle
        if (!detectAndConnect()) conn.value = Conn.Failed(noCameraMessage(ssid))
        return true
    }

    private fun noCameraMessage(ssid: String?) =
        s(R.string.err_no_camera) + (ssid?.let { "\n" + s(R.string.searched_wifi, "\u2066$it\u2069") } ?: "")

    // ---------------- Connecting without a tap ----------------

    /** The Wi-Fi that was dealt with: connected (or tried) once, or left by hand. */
    private var handledWifi: Network? = null

    /** Connects when the phone is on, or joins, the Wi-Fi of a saved camera; runs while the app is on the screen. */
    suspend fun connectToKnownWifi() = callbackFlow {
        val stop = wifi.watchJoins { trySend(it) }
        awaitClose { stop() }
    }.collectLatest { network ->
        if (network == handledWifi) return@collectLatest
        // Android may tell the name of the network a moment later.
        repeat(8) {
            if (!prefs.autoConnect || !localNetworkAllowed() || maps.isBusy()) return@collectLatest
            if (conn.value is Conn.Working || conn.value is Conn.Connected) {
                handledWifi = network
                return@collectLatest
            }
            val ssid = wifi.currentSsid()
            if (ssid != null) {
                val profile = profileForWifi(ssid, profiles.list.value) ?: return@collectLatest
                handledWifi = network
                addLog("On the Wi-Fi of ${profile.name}: connecting")
                connectProfile(profile)
                return@collectLatest
            }
            delay(700)
        }
    }

    // ---------------- Local network permission (Android 17+) ----------------

    private val _localNetworkRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** The activity shows the system permission dialog and answers with [onLocalNetworkAnswer]. */
    val localNetworkRequests: SharedFlow<Unit> = _localNetworkRequests
    private var afterPermission: (() -> Unit)? = null

    private fun localNetworkAllowed() = Build.VERSION.SDK_INT < 37 ||
        getApplication<Application>().checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    /**
     * Without this permission Android 17+ silently drops everything sent to the camera, which looks
     * exactly like "no camera". Returns true if it had to be asked for; [retry] runs once it is granted.
     */
    private fun askForLocalNetwork(retry: () -> Unit): Boolean {
        if (localNetworkAllowed()) return false
        afterPermission = retry
        _localNetworkRequests.tryEmit(Unit)
        return true
    }

    fun onLocalNetworkAnswer(granted: Boolean) {
        val retry = afterPermission ?: return
        afterPermission = null
        if (granted) retry() else conn.value = Conn.Failed(s(R.string.err_local_network))
    }

    /** Join the camera hotspot by SSID/password from inside the app (Android 10+). */
    fun connectWifi(ssid: String, pass: String) {
        if (conn.value is Conn.Working) return
        prefs.wifiSsid = ssid
        prefs.wifiPass = pass
        activeProfile.value = null // typed by hand: use the general settings, not an old profile
        if (askForLocalNetwork { connectWifi(ssid, pass) }) return
        viewModelScope.launch {
            if (!joinAndDetect(ssid, pass)) conn.value = Conn.Failed(s(R.string.err_join_failed, ssid))
        }
    }

    /** Looks for the camera on the bound network and connects. False if there is none (the network is released). */
    private suspend fun detectAndConnect(allowGeneric: Boolean = true): Boolean {
        // Kept-alive sockets from an earlier session may be dead (camera idle timeout, Wi-Fi rebound);
        // a stale one could make the camera look absent.
        withContext(Dispatchers.IO) { Net.client.connectionPool.evictAll() }
        val gw = wifi.gatewayIp()
        addLog("Wi-Fi: ${wifi.currentSsid() ?: "?"}  gateway=${gw ?: "?"}  phone=${wifi.phoneIp() ?: "?"}")
        addLog("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), app ${BuildConfig.VERSION_NAME}, local network access: ${if (localNetworkAllowed()) "allowed" else "BLOCKED"}")
        conn.value = Conn.Working(s(R.string.status_detecting))
        val detector = Detector({ wifi.phoneIp() }, ::addLog, onScan = { conn.value = Conn.Working(s(R.string.status_scanning)) })
        // The profile's login may be needed while probing: allow it for the candidate camera addresses only.
        val login = activeProfile.value?.takeIf { it.user.isNotBlank() }
        Net.camLogin = login?.let {
            Net.CamLogin(it.user, it.pass, (listOfNotNull(CameraAddress.expand(cHost).singleOrNull(), cLastHost.takeIf { h -> h.isNotBlank() }, gw) + Detector.DEFAULT_HOSTS).map(::hostOnly).toSet())
        }
        val r = detector.detect(gw, cHost, cProtocol, cLive, cLastHost, allowGeneric)
        if (r == null) {
            Net.camLogin = null
            wifi.release()
            return false
        }
        val c = r.cam
        cam?.close()
        cam = c
        Net.camLogin = login?.let { Net.CamLogin(it.user, it.pass, setOf(hostOnly(c.host))) }
        prefs.lastHost = c.host
        prefs.lastProtocol = c.protocolId
        activeProfile.value?.let { profiles.markConnected(it.id, c.host, c.protocolId); activeProfile.value = profiles.get(it.id) ?: it }
        addLog("Connected: ${c.protocolName} @ ${c.host}" + (activeProfile.value?.let { " (profile ${it.name})" } ?: ""))
        camLock.withLock {
            runCatching { c.onConnected() }
            if (prefs.autoSyncTime) runCatching { if (c.syncTime()) addLog("Time synced") }
            runCatching { c.startLive() }
        }
        // A user-supplied live URL always comes first, then the protocol's own candidates.
        val custom = cLive.takeIf { it.isNotBlank() }?.let {
            LiveSource(it, if (it.startsWith("rtsp", true)) com.phanoos.hoshyardashcam.cam.LiveType.RTSP else com.phanoos.hoshyardashcam.cam.LiveType.MJPEG)
        }
        liveSources.value = (listOfNotNull(custom) + runCatching { c.liveSources() }.getOrDefault(emptyList())).distinctBy { it.url }
        recording.value = runCatching { c.isRecording() }.getOrNull()
        conn.value = Conn.Connected(r.info)
        liveEpoch.update { it + 1 }
        startHeartbeat()
        if (tab.value == Tab.FILES) refreshFiles()
        // These cameras answer this question at any time; others would have to leave the live picture for it.
        else if (c.protocolId in setOf("novatek", "appapi", "hisilicon")) viewModelScope.launch {
            sdInfo.value = camLock.withLock { runCatching { c.sdInfo() }.getOrNull() }
        }
        return true
    }

    fun disconnect() {
        heartbeatJob?.cancel()
        handledWifi = wifi.boundNetwork ?: handledWifi
        val c = cam
        cam = null
        viewModelScope.launch {
            if (c != null && browseMode) runCatching { c.exitBrowse() }
            browseMode = false
            c?.close()
            wifi.release()
        }
        Net.camLogin = null
        files.value = emptyList()
        liveSources.value = emptyList()
        recording.value = null
        sdInfo.value = null
        conn.value = Conn.Idle
    }

    // ---------------- Camera profiles ----------------

    /** [adoptForConnection]: "Save this camera" — the running connection now belongs to [p]. */
    fun saveProfile(p: CameraProfile, adoptForConnection: Boolean = false) {
        profiles.upsert(p)
        val c = cam
        if (adoptForConnection && c != null) {
            profiles.markConnected(p.id, c.host, c.protocolId)
            activeProfile.value = profiles.get(p.id)
        } else if (activeProfile.value?.id == p.id) {
            // Keep the running connection in step with edits to its profile.
            activeProfile.value = profiles.get(p.id)
        }
        toast(s(R.string.msg_profile_saved, p.name))
    }

    fun deleteProfile(p: CameraProfile) {
        profiles.delete(p.id)
        if (activeProfile.value?.id == p.id) activeProfile.value = null
        toast(s(R.string.msg_profile_deleted, p.name))
    }

    /** A new profile filled in from the camera the app is connected to now, for "Save this camera". */
    fun draftFromConnection(): CameraProfile {
        val c = cam
        val info = (conn.value as? Conn.Connected)?.info
        val ssid = joinedSsid ?: wifi.currentSsid() ?: prefs.wifiSsid
        return CameraProfile(
            name = info?.model?.takeIf { it.isNotBlank() && it != "Generic" } ?: ssid.ifBlank { s(R.string.profile_default_name) },
            protocol = c?.protocolId ?: prefs.protocol,
            wifiSsid = ssid,
            wifiPass = if (ssid.isNotBlank() && ssid == prefs.wifiSsid) prefs.wifiPass else "",
            host = c?.host ?: prefs.customHost,
            liveUrl = prefs.customLiveUrl,
            rtspTcp = prefs.rtspTcp,
        )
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
                // Keep sending while downloading (some cameras close the Wi-Fi without it), but a camera
                // busy with a file may not answer; the download itself notices if it is gone.
                fails = if (ok || downloads.isBusy()) 0 else fails + 1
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
        cam?.close()
        cam = null
        Net.camLogin = null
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
                withContext(Dispatchers.IO) { media.markLocked(files.value) }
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
        viewModelScope.launch {
            withContext(Dispatchers.IO) { downloads.forgetDeleted() }
            localFiles.value = media.list()
        }
    }

    fun deleteLocal(list: List<File>) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { list.forEach { media.delete(it) } }
            refreshLocal()
        }
    }

    /** Sets the storage limit and deletes [surplus], which the user has agreed to. */
    fun setStorageLimit(gb: Int, surplus: List<File>) {
        prefs.storageLimitGb = gb
        if (surplus.isNotEmpty()) deleteLocal(surplus)
    }

    /** Sets how long videos are kept and deletes [expired], which the user has agreed to. */
    fun setKeepDays(days: Int, expired: List<File>) {
        prefs.keepDays = days
        if (expired.isNotEmpty()) deleteLocal(expired)
    }

    fun exportLocal(list: List<File>) {
        viewModelScope.launch {
            val ok = list.count { media.exportToGallery(it) }
            toast(s(R.string.msg_exported, ok))
        }
    }

    // ---------------- Night vision ----------------

    val nightVision = MutableStateFlow(prefs.nightVision)

    fun setNightVision(level: Int) {
        prefs.nightVision = level
        nightVision.value = level
    }

    // ---------------- Clips ----------------

    val clipWork = MutableStateFlow<ClipWork?>(null)
    private var clipJob: Job? = null

    /** Saves the part [fromMs]..[toMs] of a video as a new file, with [text] written on the pictures if wanted. */
    fun makeClip(source: File, fromMs: Long, toMs: Long, text: ClipText, share: Boolean) {
        if (clipJob?.isActive == true) return
        clipWork.value = ClipWork.Running(0f)
        clipJob = viewModelScope.launch(Dispatchers.IO) {
            val recorded = timeFromFileName(source.name)
            val part = File(media.clipsDir(), "clip.part")
            try {
                val track = runCatching { tracks.of(source) }.getOrDefault(emptyList())
                val exporter = ClipExporter(source, { clipWork.value = ClipWork.Running(it.coerceIn(0f, 1f)) }, { ensureActive() })
                val clip = if (text.any) {
                    val time = Look.stampFormat()
                    exporter.stamp(fromMs, toMs, part, text.hide) { position ->
                        val p = if (track.isEmpty()) null else pointAt(track, position)
                        listOfNotNull(
                            text.own.ifEmpty { null },
                            if (text.time && recorded > 0) time(recorded + position) else null,
                            listOfNotNull(
                                p?.takeIf { text.speed }?.let { speedText(it.speed.toDouble(), Look.miles, Locale.US) },
                                p?.takeIf { text.position }?.let { String.format(Locale.US, "%.5f, %.5f", it.lat, it.lon) },
                            ).joinToString("   ").ifEmpty { null },
                        )
                    }
                } else exporter.copy(fromMs, toMs, part)
                val start = if (recorded > 0) recorded + clip.startMs else 0
                val target = media.newClip(source, start)
                if (!part.renameTo(target)) throw java.io.IOException("rename failed")
                if (start > 0) target.setLastModified(start)
                // The route of this part goes along, so the clip has its own map in the player.
                if (track.isNotEmpty()) {
                    val zero = track.first().timeMs
                    val route = track.filter { it.timeMs - zero in clip.startMs - 1000..toMs }
                    if (route.isNotEmpty()) File(target.path.removeSuffix(".mp4") + ".NMEA").writeText(GpsExtractor.toNmea(route))
                }
                if (prefs.saveToGallery) media.exportToGallery(target)
                refreshLocal()
                toast(s(if (clip.soundLost) R.string.msg_clip_no_sound else R.string.msg_clip_saved))
                clipWork.value = ClipWork.Done(target, share)
            } catch (e: Exception) {
                part.delete()
                clipWork.value = null
                if (e is kotlinx.coroutines.CancellationException) throw e
                addLog("Clip of ${source.name} failed: ${e.javaClass.simpleName}: ${e.message}")
                toast(s(R.string.err_clip))
            }
        }
    }

    fun cancelClip() {
        clipJob?.cancel()
        // Finished just now, but nobody is there to share it.
        clipWork.update { if (it is ClipWork.Done) null else it }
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

    fun currentHost(): String = cam?.host ?: CameraAddress.expand(cHost).singleOrNull() ?: cLastHost.ifBlank { wifi.gatewayIp() ?: "192.168.1.254" }

    override fun onCleared() {
        heartbeatJob?.cancel()
        media.isInUse = { false }
        downloads.onCleanedUp = null
        super.onCleared()
    }
}
