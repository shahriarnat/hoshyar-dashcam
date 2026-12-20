package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.Net
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One dashcam Wi-Fi protocol family. Each implementation talks to the camera over HTTP
 * on its own Wi-Fi network.
 */
interface DashCam {
    val protocolId: String
    val protocolName: String
    val host: String
    val features: Set<Feature>

    /** Returns device info if the camera at [host] speaks this protocol, else null. */
    suspend fun probe(): DeviceInfo?

    /** Called once after a successful probe. */
    suspend fun onConnected() {}

    /** Prepare the camera for live view (switch to recording mode etc.). */
    suspend fun startLive() {}

    /** Live stream candidates, best first. */
    suspend fun liveSources(): List<LiveSource>

    /** Switch the camera into playback/file mode before listing files. */
    suspend fun enterBrowse() {}

    /** Return the camera to recording mode. */
    suspend fun exitBrowse() {}

    suspend fun listFiles(): List<CamFile>

    suspend fun delete(file: CamFile): Boolean = false

    /** Returns null if the camera cannot report it. */
    suspend fun isRecording(): Boolean? = null

    suspend fun setRecording(on: Boolean): Boolean = false

    suspend fun takePhoto(): Boolean = false

    suspend fun enterSettings() {}
    suspend fun exitSettings() {}
    suspend fun settings(): List<CamSetting> = emptyList()
    suspend fun applySetting(key: String, value: String): Boolean = false

    suspend fun syncTime(): Boolean = false
    suspend fun formatSd(): Boolean = false
    suspend fun sdInfo(): SdInfo? = null

    /** Keep-alive. Returns false if the camera stopped answering. */
    suspend fun heartbeat(): Boolean
}

/** Helpers shared by the HTTP based protocols. */
abstract class HttpCam(final override val host: String) : DashCam {
    protected val base = "http://$host"
    @Volatile
    var probing = false

    protected val http: OkHttpClient get() = if (probing) Net.probeClient else Net.client

    protected suspend fun text(pathAndQuery: String): String = Net.getText(base + pathAndQuery, http)
    protected suspend fun textOrNull(pathAndQuery: String): String? = Net.getOrNull(base + pathAndQuery, http)

    protected fun now(pattern: String): String = SimpleDateFormat(pattern, Locale.US).format(Date())

    protected fun parseDate(s: String?, vararg patterns: String): Long {
        if (s.isNullOrBlank()) return 0
        for (p in patterns) {
            try {
                return SimpleDateFormat(p, Locale.US).parse(s.trim())?.time ?: continue
            } catch (_: Exception) {
            }
        }
        return 0
    }

    /** Extracts a timestamp from a file name like 2024_0131_235959 or 20240131235959. */
    protected fun timeFromName(name: String): Long = timeFromFileName(name)
}
