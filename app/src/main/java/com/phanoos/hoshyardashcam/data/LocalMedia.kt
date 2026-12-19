package com.phanoos.hoshyardashcam.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.cam.isMediaName
import com.phanoos.hoshyardashcam.cam.isPhotoName
import com.phanoos.hoshyardashcam.cam.isVideoName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

data class LocalFile(val file: File, val category: Category) {
    val name: String get() = file.name
    val isVideo get() = isVideoName(file.name)
    val isPhoto get() = isPhotoName(file.name)
    val size get() = file.length()
    val time get() = file.lastModified()
}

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
        return f.exists() && (size <= 0 || f.length() == size)
    }

    fun snapshotsDir() = dirFor(Category.PHOTO)

    suspend fun list(): List<LocalFile> = withContext(Dispatchers.IO) {
        Category.entries.flatMap { c ->
            dirFor(c).listFiles()?.filter { it.isFile && isMediaName(it.name) && !it.name.endsWith(".part") }
                ?.map { LocalFile(it, c) }.orEmpty()
        }.sortedByDescending { it.time }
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
