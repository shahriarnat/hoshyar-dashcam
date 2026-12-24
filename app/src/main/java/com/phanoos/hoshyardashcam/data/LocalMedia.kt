package com.phanoos.hoshyardashcam.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.system.Os
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.core.content.edit
import com.phanoos.hoshyardashcam.cam.CamFile
import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.cam.isMediaName
import com.phanoos.hoshyardashcam.cam.isPhotoName
import com.phanoos.hoshyardashcam.cam.isVideoName
import com.phanoos.hoshyardashcam.cam.lensFromName
import com.phanoos.hoshyardashcam.cam.timeFromFileName
import com.phanoos.hoshyardashcam.gps.GpsExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LocalFile(
    val file: File,
    val category: Category,
    /** Cut out of a video with this app, so not a recording of its own (timeline, trips). */
    val isClip: Boolean = false,
) {
    val name: String get() = file.name
    val isVideo get() = isVideoName(file.name)
    val isPhoto get() = isPhotoName(file.name)
    val size get() = file.length()
    val time get() = file.lastModified()
}

/**
 * True if a file of [actual] bytes can be the one the camera lists with [listed] bytes (0 = unknown).
 * Some cameras list whole kilobytes only: then a small difference is just rounding.
 */
internal fun sameSize(actual: Long, listed: Long): Boolean =
    listed <= 0 || actual == listed || (listed % 1024 == 0L && kotlin.math.abs(actual - listed) < 64 * 1024)

internal data class StoredVideo(val file: File, val size: Long, val time: Long)

/** Which of the [deletable] videos have to go, oldest first, so that [used] bytes become at most [limit]. */
internal fun surplusOf(deletable: List<StoredVideo>, used: Long, limit: Long): List<File> {
    var left = used
    return deletable.sortedBy { it.time }.takeWhile { v -> (left > limit).also { if (it) left -= v.size } }.map { it.file }
}

/** Which of the [videos] came to the phone more than [days] days ago. */
internal fun expiredOf(videos: List<StoredVideo>, days: Int, now: Long): List<File> =
    videos.filter { it.time < now - days * 86_400_000L }.map { it.file }

/** Files downloaded from the camera, stored in the app's own media folder (no storage permission needed). */
class LocalMedia(private val context: Context) {

    val root: File by lazy {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(context.filesDir, "media")
        File(base, "HoshyarDashcam").apply { mkdirs() }
    }

    fun dirFor(category: Category) = File(root, category.name.lowercase()).apply { mkdirs() }

    fun targetFor(category: Category, name: String) = File(dirFor(category), name)

    fun exists(category: Category, name: String, size: Long): Boolean {
        val f = targetFor(category, name)
        return f.exists() && sameSize(f.length(), size)
    }

    fun snapshotsDir() = dirFor(Category.PHOTO)

    fun clipsDir() = File(root, "clips").apply { mkdirs() }

    fun isClip(file: File) = file.parentFile == clipsDir()

    /** File for a part of a video; [start] is when it was recorded (0 = unknown). */
    fun newClip(source: File, start: Long): File {
        val lens = lensFromName(source.name)?.let { "_" + it.first().uppercase() } ?: ""
        val name = if (start > 0) "CLIP_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(start)) else "CLIP_" + source.nameWithoutExtension
        return generateSequence(1) { it + 1 }.map { n -> File(clipsDir(), name + (if (n > 1) "-$n" else "") + lens + ".mp4") }.first { !it.exists() }
    }

    suspend fun list(): List<LocalFile> = withContext(Dispatchers.IO) {
        fun media(dir: File) = dir.listFiles()?.filter { it.isFile && isMediaName(it.name) && !it.name.endsWith(".part") }.orEmpty()
        (Category.entries.flatMap { c -> media(dirFor(c)).map { LocalFile(it, c) } } +
            media(clipsDir()).map { LocalFile(it, Category.NORMAL, isClip = true) }).sortedByDescending { it.time }
    }

    /** Deletes a file and the GPS file that belongs to it. */
    fun delete(file: File): Boolean {
        GpsExtractor.sidecar(file)?.delete()
        val ok = file.delete()
        if (ok) keepForever(remove = file)
        return ok
    }

    // ---------------- Storage limit ----------------

    private val marks = context.getSharedPreferences("hoshyar_media", Context.MODE_PRIVATE)

    /** Some cameras leave a locked video in the folder of the normal ones: the app has to remember it. */
    @Synchronized
    private fun keepForever(add: Collection<File> = emptyList(), remove: File? = null) {
        val old = marks.getStringSet(LOCKED, null).orEmpty()
        val new = old + add.map(::markOf) - listOfNotNull(remove?.let(::markOf)).toSet()
        if (new != old) marks.edit { putStringSet(LOCKED, new) }
    }

    private fun markOf(f: File) = f.parentFile?.name + "/" + f.name

    fun markLocked(files: List<CamFile>) =
        keepForever(add = files.filter { it.locked && it.category != Category.EVENT }.map { targetFor(it.category, it.name) }.filter { it.exists() })

    /** Files on the screen right now, set by the app: they are never cleaned up. */
    @Volatile
    var isInUse: (File) -> Boolean = { false }

    /** The videos that have to go to get below [limit] bytes; only normal and parking videos, the oldest first. */
    suspend fun surplus(limit: Long, keep: Set<File> = emptySet()): List<File> = withContext(Dispatchers.IO) {
        if (limit <= 0) return@withContext emptyList()
        surplusOf(deletable(keep), usedBytes(), limit)
    }

    /** The videos that came to the phone more than [days] days ago, of the same kinds. */
    suspend fun expired(days: Int, keep: Set<File> = emptySet()): List<File> = withContext(Dispatchers.IO) {
        if (days <= 0) emptyList() else expiredOf(
            // The date of the file is the one of the recording. When it came here only the time of its last change of any kind tells.
            deletable(keep).map { StoredVideo(it.file, it.size, runCatching { Os.stat(it.file.path).st_ctime * 1000 }.getOrDefault(Long.MAX_VALUE)) },
            days, System.currentTimeMillis(),
        )
    }

    private suspend fun deletable(keep: Set<File>): List<StoredVideo> {
        val locked = marks.getStringSet(LOCKED, null).orEmpty()
        return list().filter {
            it.isVideo && !it.isClip && (it.category == Category.NORMAL || it.category == Category.PARKING) &&
                it.file !in keep && markOf(it.file) !in locked && !isInUse(it.file)
        }.map { StoredVideo(it.file, it.size, timeFromFileName(it.name).takeIf { t -> t > 0 } ?: it.time) }
    }

    fun usedBytes(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun uriFor(file: File): Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)

    fun shareIntent(files: List<File>): Intent {
        val uris = ArrayList(files.map { uriFor(it) })
        val mime = if (files.all { isPhotoName(it.name) }) "image/*" else if (files.all { isVideoName(it.name) }) "video/*" else "*/*"
        return if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).setType(mime).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Copies a file into the public gallery (Movies/HoshyarDashcam or Pictures/HoshyarDashcam). */
    suspend fun exportToGallery(file: File): Boolean = withContext(Dispatchers.IO) {
        val photo = isPhotoName(file.name)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val collection = if (photo) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(file.name))
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        (if (photo) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES) + "/HoshyarDashcam",
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(collection, values) ?: return@withContext false
                resolver.openOutputStream(uri)?.use { out -> FileInputStream(file).use { it.copyTo(out, 256 * 1024) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(if (photo) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES),
                    "HoshyarDashcam",
                ).apply { mkdirs() }
                file.copyTo(File(dir, file.name), overwrite = true)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val LOCKED = "locked"

        fun mimeOf(name: String) = when (name.substringAfterLast('.').lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "ts" -> "video/mp2t"
            "avi" -> "video/x-msvideo"
            "mkv" -> "video/x-matroska"
            "3gp" -> "video/3gpp"
            "png" -> "image/png"
            "bmp" -> "image/bmp"
            "jpg", "jpeg" -> "image/jpeg"
            else -> "application/octet-stream"
        }
    }
}
