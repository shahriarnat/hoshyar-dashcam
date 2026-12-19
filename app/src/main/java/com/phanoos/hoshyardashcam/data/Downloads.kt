package com.phanoos.hoshyardashcam.data

import android.content.Context
import android.os.PowerManager
import com.phanoos.hoshyardashcam.cam.CamFile
import com.phanoos.hoshyardashcam.net.Net
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

enum class DlStatus { QUEUED, RUNNING, DONE, FAILED, CANCELED }

data class DlItem(
    val file: CamFile,
    val status: DlStatus,
    val done: Long = 0,
    val total: Long = file.size,
    val bytesPerSec: Long = 0,
    val error: String? = null,
) {
    val progress: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * Sequential download queue (dashcams handle one transfer at a time best).
 * Supports resume (HTTP Range) of partially downloaded files.
 */
class Downloads(context: Context, private val media: LocalMedia, private val prefs: Prefs) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<CamFile>(Channel.UNLIMITED)
    private val _items = MutableStateFlow<Map<String, DlItem>>(emptyMap())
    val items: StateFlow<Map<String, DlItem>> = _items
    private var current: Job? = null
    private var currentKey: String? = null
    private val canceled = HashSet<String>()

    private val wakeLock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hoshyar:download").apply { setReferenceCounted(false) }

    /** Called with each finished file. */
    var onFinished: ((CamFile, File) -> Unit)? = null

    init {
        scope.launch {
            for (f in queue) {
                // Skip entries that were canceled or already handled (duplicates in the channel).
                if (_items.value[f.url]?.status != DlStatus.QUEUED) continue
                synchronized(canceled) { canceled.remove(f.url) }
                currentKey = f.url
                wakeLock.acquire(60 * 60 * 1000L)
                val job = launch { run(f) }
                current = job
                job.join()
                current = null
                currentKey = null
                if (_items.value.values.none { it.status == DlStatus.QUEUED }) wakeLock.release()
            }
        }
    }

    fun enqueue(files: List<CamFile>) {
        files.forEach { f ->
            val existing = _items.value[f.url]
            if (existing != null && (existing.status == DlStatus.QUEUED || existing.status == DlStatus.RUNNING)) return@forEach
            if (media.exists(f.category, f.name, f.size)) {
                set(f.url, DlItem(f, DlStatus.DONE, f.size, f.size))
                return@forEach
            }
            synchronized(canceled) { canceled.remove(f.url) }
            set(f.url, DlItem(f, DlStatus.QUEUED))
            queue.trySend(f)
        }
    }

    fun cancel(url: String) {
        synchronized(canceled) { canceled.add(url) }
        if (currentKey == url) current?.cancel()
        _items.update { m -> m[url]?.let { m + (url to it.copy(status = DlStatus.CANCELED)) } ?: m }
    }

    fun cancelAll() {
        _items.value.values.filter { it.status == DlStatus.QUEUED || it.status == DlStatus.RUNNING }.forEach { cancel(it.file.url) }
    }

    fun clearFinished() {
        _items.update { m -> m.filterValues { it.status == DlStatus.QUEUED || it.status == DlStatus.RUNNING } }
    }

    private fun set(key: String, item: DlItem) = _items.update { it + (key to item) }

    private suspend fun run(f: CamFile) = withContext(Dispatchers.IO) {
        val target = media.targetFor(f.category, f.name)
        val part = File(target.path + ".part")
        try {
            var attempt = 0
            while (true) {
                try {
                    download(f, part)
                    break
                } catch (e: IOException) {
                    ensureActive()
                    if (++attempt >= 3) throw e
                    kotlinx.coroutines.delay(1500L * attempt)
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("rename failed")
            if (f.time > 0) target.setLastModified(f.time)
            set(f.url, DlItem(f, DlStatus.DONE, target.length(), target.length()))
            if (prefs.saveToGallery) media.exportToGallery(target)
            onFinished?.invoke(f, target)
        } catch (e: Exception) {
            val wasCanceled = synchronized(canceled) { canceled.remove(f.url) } || e is kotlinx.coroutines.CancellationException
            set(f.url, (_items.value[f.url] ?: DlItem(f, DlStatus.FAILED)).copy(
                status = if (wasCanceled) DlStatus.CANCELED else DlStatus.FAILED,
                error = e.message,
            ))
            if (wasCanceled) part.delete()
        }
    }

    private suspend fun download(f: CamFile, part: File) = withContext(Dispatchers.IO) {
        val have = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(f.url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        Net.streamClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            val append = have > 0 && resp.code == 206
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
            if (total > 0 && done < total) throw IOException("incomplete $done/$total")
        }
    }
}
