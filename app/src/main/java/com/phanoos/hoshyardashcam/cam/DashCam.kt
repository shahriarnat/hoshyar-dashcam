package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.Net
import com.phanoos.hoshyardashcam.net.hostOnly
import com.phanoos.hoshyardashcam.net.previewForLog
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.URLEncoder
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

    /** The app is done with this camera: close what is still open. Must not wait for the camera. */
    fun close() {}
}

/** A camera that can be asked with short time limits and tells what it answered, while searching for it. */
interface Probed {
    var probing: Boolean

    /** Set while probing: is told what the camera answered to each request (for the diagnostics log). */
    var trace: ((String) -> Unit)?
}

/** Helpers shared by the HTTP based protocols. */
abstract class HttpCam(final override val host: String) : DashCam, Probed {
    protected val base = "http://$host"

    /** [host] without a port: video and other services of the camera have ports of their own. */
    protected val ip = hostOnly(host)

    @Volatile
    override var probing = false

    @Volatile
    override var trace: ((String) -> Unit)? = null

    protected val http: OkHttpClient get() = if (probing) Net.probeClient else Net.client

    /** The answer whatever its HTTP status is; throws if there is none. */
    protected suspend fun fetch(pathAndQuery: String): Net.Response {
        val log = trace
        try {
            val r = Net.get(base + pathAndQuery, http)
            log?.invoke("  $host$pathAndQuery → ${r.code} ${previewForLog(r.body)}")
            return r
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.invoke("  $host$pathAndQuery → ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    protected suspend fun fetchOrNull(pathAndQuery: String): Net.Response? =
        try {
            fetch(pathAndQuery)
        } catch (_: Exception) {
            null
        }

    /** The body of a successful (2xx) answer. */
    protected suspend fun text(pathAndQuery: String): String {
        val r = fetch(pathAndQuery)
        if (r.code !in 200..299) throw IOException("HTTP ${r.code}")
        return r.body
    }

    protected suspend fun textOrNull(pathAndQuery: String): String? = fetchOrNull(pathAndQuery)?.takeIf { it.code in 200..299 }?.body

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

/** A file path as a parameter. The slashes stay: simple camera web servers do not decode %2F. */
internal fun queryPath(path: String): String =
    URLEncoder.encode(path, "UTF-8").replace("+", "%20").replace("%2F", "/")
