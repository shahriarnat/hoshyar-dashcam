package com.phanoos.hoshyardashcam.data

import android.content.Context
import android.net.Network
import android.os.PowerManager
import android.os.SystemClock
import com.phanoos.hoshyardashcam.cam.CamFile
import com.phanoos.hoshyardashcam.net.Net
import com.phanoos.hoshyardashcam.net.WifiBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

enum class DlStatus { QUEUED, RUNNING, DONE, FAILED, CANCELED }

data class DlItem(
    val file: CamFile,
    val status: DlStatus,
    val done: Long = 0,
    val total: Long = file.size,
    val bytesPerSec: Long = 0,
    val error: String? = null,
    /** Files queued together; 0 = was on the phone already. See [DownloadBatch]. */
    val batch: Int = 0,
    /** The camera does not answer right now; the download goes on when it is back. */
    val waiting: Boolean = false,
) {
    val progress: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * Sequential download queue (dashcams handle one transfer at a time best).
 * Supports resume (HTTP Range) of partially downloaded files.
 */
class Downloads(context: Context, private val media: LocalMedia, private val prefs: Prefs, private val wifi: WifiBinder) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<CamFile>(Channel.UNLIMITED)
    private val _items = MutableStateFlow<Map<String, DlItem>>(emptyMap())
    val items: StateFlow<Map<String, DlItem>> = _items
    @Volatile private var current: Job? = null
    @Volatile private var currentKey: String? = null
    private val canceled = HashSet<String>()
    private var batch = 0
    @Volatile private var call: Call? = null

    private val wakeLock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hoshyar:download").apply { setReferenceCounted(false) }

    /** Called with each finished file. */
    var onFinished: ((CamFile, File) -> Unit)? = null

    /** Called when old videos were deleted to stay within the storage limit. */
    var onCleanedUp: ((count: Int) -> Unit)? = null

    init {
        scope.launch {
            for (f in queue) {
                val job = launch(start = CoroutineStart.LAZY) { run(f) }
                // Announce the job before looking at the status: cancel() does it the other way round,
                // so a file canceled at this very moment is noticed by one of the two.
                current = job
                currentKey = f.url
                // Skip entries that were canceled or already handled (duplicates in the channel).
                if (_items.value[f.url]?.status == DlStatus.QUEUED) {
                    wakeLock.acquire(60 * 60 * 1000L)
                    job.join()
                } else job.cancel()
                currentKey = null
                current = null
                if (_items.value.values.none { it.status == DlStatus.QUEUED }) wakeLock.release()
            }
        }
    }

    private val DlItem.pending get() = status == DlStatus.QUEUED || status == DlStatus.RUNNING

    fun isBusy() = _items.value.values.any { it.pending }

    fun enqueue(files: List<CamFile>) {
        if (!isBusy()) batch++
        files.forEach { f ->
            if (_items.value[f.url]?.pending == true) return@forEach
            if (media.exists(f.category, f.name, f.size)) {
                _items.update { it + (f.url to DlItem(f, DlStatus.DONE, f.size, f.size)) }
                return@forEach
            }
            synchronized(canceled) { canceled.remove(f.url) }
            set(f.url, DlItem(f, DlStatus.QUEUED))
            queue.trySend(f)
        }
    }

    fun cancel(url: String) {
        synchronized(canceled) { canceled.add(url) }
        _items.update { m -> m[url]?.let { m + (url to it.copy(status = DlStatus.CANCELED)) } ?: m }
        if (currentKey == url) {
            current?.cancel()
            call?.cancel() // unblock a stalled read right away
        }
    }

    fun cancelAll() {
        // The current one last: otherwise the queue would go on with the next file.
        _items.value.values.filter { it.pending }.sortedBy { it.file.url == currentKey }.forEach { cancel(it.file.url) }
    }

    fun retryFailed() = enqueue(_items.value.values.filter { it.status == DlStatus.FAILED }.map { it.file })

    fun clearFinished() {
        _items.update { m -> m.filterValues { it.pending } }
    }

    /** Deletes videos that have been on the phone longer than wanted. */
    fun cleanUpExpired() {
        val days = prefs.keepDays
        if (days <= 0) return
        scope.launch {
            val n = media.expired(days).count { media.delete(it) }
            if (n > 0) {
                forgetDeleted()
                onCleanedUp?.invoke(n)
            }
        }
    }

    /** Deletes the oldest normal videos if the storage limit is exceeded, but nothing that was downloaded just now. */
    private suspend fun cleanUp() {
        val limit = prefs.storageLimitGb * GB
        if (limit <= 0) return
        val justNow = _items.value.values.filter { it.batch == batch }.map { media.targetFor(it.file.category, it.file.name) }.toSet()
        val n = media.surplus(limit, justNow).count { media.delete(it) }
        if (n > 0) {
            forgetDeleted()
            onCleanedUp?.invoke(n)
        }
    }

    /** Finished files that are no longer on the phone are not "downloaded" any more. */
    fun forgetDeleted() {
        _items.update { m -> m.filterValues { it.status != DlStatus.DONE || media.targetFor(it.file.category, it.file.name).exists() } }
    }

    private fun set(key: String, item: DlItem) = _items.update { it + (key to item.copy(batch = batch)) }

    private suspend fun run(f: CamFile) = withContext(Dispatchers.IO) {
        val target = media.targetFor(f.category, f.name)
        val part = File(target.path + ".part")
        var cameraGone = false
        try {
            var attempt = 0
            var drops = 0
            while (true) {
                try {
                    download(f, part)
                    break
                } catch (e: IOException) {
                    ensureActive()
                    if (!isReachable(f.url)) {
                        // Usually a short Wi-Fi drop: wait, then go on where the file stopped.
                        cameraGone = ++drops > MAX_DROPS || !waitForCamera(f)
                        if (cameraGone) throw e
                    } else {
                        if (++attempt >= 3) throw e
                        delay(1500L * attempt)
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("rename failed")
            if (f.time > 0) target.setLastModified(f.time)
            set(f.url, DlItem(f, DlStatus.DONE, target.length(), target.length()))
            media.markLocked(listOf(f))
            if (prefs.saveToGallery) media.exportToGallery(target)
            runCatching { cleanUp() }
            onFinished?.invoke(f, target)
        } catch (e: Exception) {
            val wasCanceled = synchronized(canceled) { canceled.remove(f.url) } || e is kotlinx.coroutines.CancellationException
            set(f.url, (_items.value[f.url] ?: DlItem(f, DlStatus.FAILED)).copy(
                status = if (wasCanceled) DlStatus.CANCELED else DlStatus.FAILED,
                error = e.message, waiting = false,
            ))
            if (wasCanceled) part.delete() else if (cameraGone) failQueued(f.url, e.message)
        }
    }

    /**
     * After a Wi-Fi drop the app is no longer bound to the camera's network, and Android prefers mobile
     * data over a Wi-Fi without internet: ask for the Wi-Fi explicitly. Null = the usual route is fine.
     */
    private fun cameraNetwork(host: String): Network? =
        if (wifi.boundNetwork != null || host.startsWith("127.") || host == "localhost") null else wifi.findWifiNetwork()

    private suspend fun isReachable(url: String): Boolean = withContext(Dispatchers.IO) {
        val u = url.toHttpUrlOrNull() ?: return@withContext false
        try {
            (cameraNetwork(u.host)?.socketFactory?.createSocket() ?: Socket()).use { it.connect(InetSocketAddress(u.host, u.port), 3000) }
            true
        } catch (_: IOException) {
            false
        }
    }

    /** Waits until the camera answers again; false if it stays away. */
    private suspend fun waitForCamera(f: CamFile): Boolean {
        set(f.url, (_items.value[f.url] ?: DlItem(f, DlStatus.RUNNING)).copy(status = DlStatus.RUNNING, bytesPerSec = 0, waiting = true))
        val end = SystemClock.elapsedRealtime() + CAMERA_WAIT_MS
        while (SystemClock.elapsedRealtime() < end) {
            delay(2000)
            if (isReachable(f.url)) return true
        }
        return false
    }

    /** The camera is gone (switched off, out of range): don't wait for every other file to time out as well. */
    private fun failQueued(url: String, error: String?) {
        val host = url.toHttpUrlOrNull()?.host
        _items.update { m ->
            m.mapValues { (k, v) ->
                if (v.status == DlStatus.QUEUED && k.toHttpUrlOrNull()?.host == host) v.copy(status = DlStatus.FAILED, error = error) else v
            }
        }
    }

    private suspend fun download(f: CamFile, part: File) = withContext(Dispatchers.IO) {
        val have = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(f.url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        val http = cameraNetwork(req.url.host)?.let { Net.streamClient.newBuilder().socketFactory(it.socketFactory).build() } ?: Net.streamClient
        val c = http.newCall(req).also { call = it }
        ensureActive()
        c.execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            val append = have > 0 && resp.code == 206
            if (!append && isWrongFile(body.contentLength(), body.contentType()?.subtype, have, f.size)) throw IOException("not the requested file")
            val start = if (append) have else 0L
            val total = body.contentLength().let { if (it > 0) it + start else f.size }
            var done = start
            var lastTick = System.currentTimeMillis()
            var lastBytes = done
            var speed = 0L
            set(f.url, DlItem(f, DlStatus.RUNNING, done, total))
            FileOutputStream(part, append).use { out ->
                val buf = ByteArray(128 * 1024)
                val input = body.byteStream()
                while (true) {
                    ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - lastTick >= 400) {
                        speed = (done - lastBytes) * 1000 / (now - lastTick)
                        lastTick = now
                        lastBytes = done
                        set(f.url, DlItem(f, DlStatus.RUNNING, done, total, speed))
                    }
                }
            }
            // A total taken from the file list may be rounded.
            val complete = done >= total || (body.contentLength() <= 0 && sameSize(done, total))
            if (total > 0 && !complete) throw IOException("incomplete $done/$total")
        }
    }

    companion object {
        const val GB = 1L shl 30
        private const val CAMERA_WAIT_MS = 60_000L
        private const val MAX_DROPS = 20
    }
}

/**
 * After a Wi-Fi drop the phone may have joined another network with some other device at the camera's
 * address (home routers are often 192.168.0.1 too), and its web page must not be saved as a video.
 * [length] is -1 if the answer doesn't say; [have] bytes are on the phone already; [listed] is the size
 * in the camera's file list (0 = unknown, may be rounded).
 */
internal fun isWrongFile(length: Long, type: String?, have: Long, listed: Long): Boolean =
    length in 0 until maxOf(have, listed / 2) || (type == "html" && length < 256 * 1024)
