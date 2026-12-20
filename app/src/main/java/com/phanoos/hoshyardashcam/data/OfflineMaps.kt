package com.phanoos.hoshyardashcam.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.PowerManager
import android.provider.OpenableColumns
import com.phanoos.hoshyardashcam.net.Net
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.mapsforge.map.rendertheme.InternalRenderTheme
import org.osmdroid.mapsforge.MapsForgeTileSource
import org.osmdroid.util.BoundingBox
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A Mapsforge vector map that can be downloaded in the app. */
/** [urls]: mirror first; download.mapsforge.org asks not to be used for mass downloads. */
data class MapRegion(val id: String, val urls: List<String>, val approxBytes: Long)

enum class MapJobKind { DOWNLOAD, IMPORT }
enum class MapJobStatus { RUNNING, PAUSED, FAILED, DONE }
enum class MapJobError { NO_SPACE, NETWORK, INVALID, CAMERA_CONNECTED }

data class MapJob(
    val kind: MapJobKind,
    val name: String,
    val status: MapJobStatus,
    val done: Long = 0,
    val total: Long = 0,
    val error: MapJobError? = null,
    val detail: String? = null,
) {
    val progress: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * Offline maps: Mapsforge v5 ".map" vector files rendered on the phone, so the GPS map works
 * without internet — including while the app is bound to the dashcam's Wi-Fi.
 * (Bulk-downloading OpenStreetMap's raster tiles is not allowed by its usage policy.)
 */
class OfflineMaps(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    val dir: File = (context.getExternalFilesDir(null) ?: context.filesDir).resolve("maps").apply { mkdirs() }

    private val _files = MutableStateFlow(scan())
    val files: StateFlow<List<File>> = _files

    private val _job = MutableStateFlow<MapJob?>(null)
    val currentJob: StateFlow<MapJob?> = _job

    private val wakeLock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hoshyar:maps").apply { setReferenceCounted(false) }

    private fun scan(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".map", true) }?.sortedBy { it.name.lowercase() } ?: emptyList()

    fun refresh() {
        _files.value = scan()
    }

    fun partFile(region: MapRegion) = File(dir, region.id + ".map.part")

    /** Bytes of an interrupted download that can be resumed, or 0. */
    fun partialBytes(region: MapRegion): Long = partFile(region).takeIf { it.exists() }?.length() ?: 0L

    fun isInstalled(region: MapRegion) = File(dir, region.id + ".map").exists()

    fun delete(f: File) {
        f.delete()
        refresh()
    }

    fun deletePartial(region: MapRegion) {
        partFile(region).delete()
        if (_job.value?.name == region.id && _job.value?.status != MapJobStatus.RUNNING) _job.value = null
    }

    fun isBusy() = job?.isActive == true

    @Volatile private var call: okhttp3.Call? = null

    fun cancel() {
        job?.cancel()
        call?.cancel() // unblock a stalled read right away
    }

    fun clearJob() {
        if (!isBusy()) _job.value = null
    }

    // ---------------- Download ----------------

    fun download(region: MapRegion, cameraConnected: Boolean) {
        if (isBusy()) return
        if (cameraConnected) {
            // The whole app is bound to the camera's Wi-Fi, which has no internet.
            _job.value = MapJob(MapJobKind.DOWNLOAD, region.id, MapJobStatus.FAILED, error = MapJobError.CAMERA_CONNECTED)
            return
        }
        job = scope.launch {
            val part = partFile(region)
            val have = partialBytes(region)
            _job.value = MapJob(MapJobKind.DOWNLOAD, region.id, MapJobStatus.RUNNING, have, region.approxBytes)
            if (dir.usableSpace < region.approxBytes - have + SPACE_MARGIN) {
                _job.value = MapJob(MapJobKind.DOWNLOAD, region.id, MapJobStatus.FAILED, have, region.approxBytes, MapJobError.NO_SPACE)
                return@launch
            }
            wakeLock.acquire(3 * 60 * 60 * 1000L)
            try {
                var attempt = 0
                while (true) {
                    try {
                        fetch(region.urls[attempt % region.urls.size], region, part)
                        break
                    } catch (e: IOException) {
                        ensureActive()
                        if (++attempt >= 4) throw e
                        kotlinx.coroutines.delay(2000L * attempt)
                    }
                }
                if (!isMapsforgeFile(part)) {
                    part.delete()
                    _job.value = MapJob(MapJobKind.DOWNLOAD, region.id, MapJobStatus.FAILED, error = MapJobError.INVALID)
                    return@launch
                }
                val target = File(dir, region.id + ".map")
                target.delete()
                if (!part.renameTo(target)) throw IOException("rename failed")
                refresh()
                _job.value = MapJob(MapJobKind.DOWNLOAD, region.id, MapJobStatus.DONE, target.length(), target.length())
            } catch (e: CancellationException) {
                // Keep the .part file so the download can be resumed later.
                _job.value = MapJob(MapJobKind.DOWNLOAD, region.id, MapJobStatus.PAUSED, part.length(), region.approxBytes)
            } catch (e: Exception) {
                _job.value = MapJob(MapJobKind.DOWNLOAD, region.id, MapJobStatus.FAILED, part.length(), region.approxBytes,
                    MapJobError.NETWORK, e.message ?: e.javaClass.simpleName)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private suspend fun fetch(url: String, region: MapRegion, part: File) = withContext(Dispatchers.IO) {
        val have = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        val c = Net.streamClient.newCall(req).also { call = it }
        c.execute().use { resp ->
            if (resp.code == 416 && have > 0) return@withContext // already complete
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            val append = have > 0 && resp.code == 206
            val start = if (append) have else 0L
            val total = body.contentLength().let { if (it > 0) it + start else region.approxBytes }
            var done = start
            var lastTick = 0L
            FileOutputStream(part, append).use { out ->
                val buf = ByteArray(256 * 1024)
                val input = body.byteStream()
                while (true) {
                    ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - lastTick >= 300) {
                        lastTick = now
                        _job.value = MapJob(MapJobKind.DOWNLOAD, region.id, MapJobStatus.RUNNING, done, total)
                    }
                }
            }
            if (total > 0 && done < total) throw IOException("incomplete $done/$total")
        }
    }

    // ---------------- Import ----------------

    /** Copies a user-picked file (content:// Uri) into the maps folder. Mapsforge needs a real File. */
    fun import(uri: Uri) {
        if (isBusy()) return
        job = scope.launch {
            val cr = context.contentResolver
            var name = "map"
            var size = -1L
            runCatching {
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.let { name = it }
                        if (!c.isNull(1)) size = c.getLong(1)
                    }
                }
            }
            val base = name.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}_.-]+"), "_").ifBlank { "map" }
            _job.value = MapJob(MapJobKind.IMPORT, base, MapJobStatus.RUNNING, 0, size)
            if (size > 0 && dir.usableSpace < size + SPACE_MARGIN) {
                _job.value = MapJob(MapJobKind.IMPORT, base, MapJobStatus.FAILED, error = MapJobError.NO_SPACE)
                return@launch
            }
            val tmp = File(dir, "$base.map.import")
            try {
                (cr.openInputStream(uri) ?: throw IOException("cannot open")).use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var done = 0L
                        var lastTick = 0L
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastTick >= 300) {
                                lastTick = now
                                _job.value = MapJob(MapJobKind.IMPORT, base, MapJobStatus.RUNNING, done, size)
                            }
                        }
                    }
                }
                if (!isMapsforgeFile(tmp)) {
                    tmp.delete()
                    _job.value = MapJob(MapJobKind.IMPORT, base, MapJobStatus.FAILED, error = MapJobError.INVALID)
                    return@launch
                }
                var target = File(dir, "$base.map")
                var i = 2
                while (target.exists()) target = File(dir, "$base-${i++}.map")
                if (!tmp.renameTo(target)) throw IOException("rename failed")
                refresh()
                _job.value = MapJob(MapJobKind.IMPORT, target.nameWithoutExtension, MapJobStatus.DONE, target.length(), target.length())
            } catch (e: CancellationException) {
                tmp.delete()
                _job.value = null
            } catch (e: Exception) {
                tmp.delete()
                _job.value = MapJob(MapJobKind.IMPORT, base, MapJobStatus.FAILED, error = MapJobError.NETWORK, detail = e.message)
            }
        }
    }

    // ---------------- Rendering ----------------

    /**
     * Builds a tile source over every installed map, or null when there is none or it cannot be
     * opened. [language] picks the label language where the map has it (e.g. "fa", "en").
     */
    fun createTileSource(language: String?): MapsForgeTileSource? {
        val maps = files.value.filter { it.exists() }
        if (maps.isEmpty()) return null
        // The name is also the key of osmdroid's tile cache: change it whenever the rendering would change.
        val key = maps.joinToString("|") { it.name + ":" + it.length() + ":" + it.lastModified() }.hashCode()
        val name = "mapsforge-r1-${language ?: "local"}-${Integer.toHexString(key)}"
        return runCatching {
            MapsForgeTileSource.createFromFiles(maps.toTypedArray(), InternalRenderTheme.DEFAULT, name, language)
        }.onFailure { android.util.Log.w("OfflineMaps", "cannot open offline maps", it) }.getOrNull()
    }

    /** True when the phone has a validated internet connection (not the dashcam's Wi-Fi). */
    fun hasInternet(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } == true
        }
    }

    companion object {
        private const val SPACE_MARGIN = 50L * 1024 * 1024
        private val MAGIC = "mapsforge binary OSM".toByteArray(Charsets.US_ASCII)

        private const val MIRROR = "https://ftp-stud.hs-esslingen.de/pub/Mirrors/download.mapsforge.org/maps/v5/"
        private const val MAIN = "https://download.mapsforge.org/maps/v5/"

        /** [path] is relative to the v5 folder; the mirror is tried first. Sizes as of December 2026. */
        private fun region(id: String, path: String, bytes: Long) = MapRegion(id, listOf(MIRROR + path, MAIN + path), bytes)

        val REGIONS = listOf(
            region("iran", "asia/iran.map", 306_690_112L),
        )

        /** Countries bordering Iran by land, plus the Persian Gulf states (one combined file). */
        val NEIGHBORS = listOf(
            region("turkey", "europe/turkey.map", 614_175_859L),
            region("iraq", "asia/iraq.map", 105_222_332L),
            region("armenia", "asia/armenia.map", 47_027_993L),
            region("azerbaijan", "asia/azerbaijan.map", 56_377_138L),
            region("turkmenistan", "asia/turkmenistan.map", 59_842_268L),
            region("afghanistan", "asia/afghanistan.map", 142_773_295L),
            region("pakistan", "asia/pakistan.map", 198_438_075L),
            region("gcc-states", "asia/gcc-states.map", 327_938_747L),
        )

        /** Mapsforge files start with the ASCII magic "mapsforge binary OSM". */
        fun isMapsforgeFile(f: File): Boolean = runCatching {
            f.inputStream().use { s ->
                val b = ByteArray(MAGIC.size)
                s.read(b) == MAGIC.size && b.contentEquals(MAGIC)
            }
        }.getOrDefault(false)

        /** Whether the map covers the track (any point inside its bounds). */
        fun covers(bounds: BoundingBox?, pts: List<Pair<Double, Double>>): Boolean {
            bounds ?: return false
            return pts.any { (lat, lon) -> bounds.contains(lat, lon) }
        }
    }
}
