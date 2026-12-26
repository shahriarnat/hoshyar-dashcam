package com.phanoos.hoshyardashcam.cam

enum class Category { NORMAL, EVENT, PARKING, PHOTO }

enum class LiveType { RTSP, MJPEG, HTTP }

data class LiveSource(val url: String, val type: LiveType) {
    /** HiSilicon cameras, the ones with such addresses, describe their streams so badly that the player refuses them. */
    val isBadlyDescribed get() = type == LiveType.RTSP && "/livestream/" in url
}

/** A file stored on the dashcam's SD card. */
data class CamFile(
    /** Display name, e.g. 2024_0101_120000_001.MP4 */
    val name: String,
    /** Path/id the camera uses for delete and similar commands. */
    val path: String,
    /** Direct HTTP URL for streaming/downloading. */
    val url: String,
    val thumbUrl: String? = null,
    val size: Long = 0,
    /** Epoch millis, 0 if unknown. */
    val time: Long = 0,
    val category: Category = Category.NORMAL,
    val locked: Boolean = false,
    /** front / rear / inside when the camera has several lenses. */
    val lens: String? = null,
) {
    val isVideo: Boolean get() = isVideoName(name)
    val isPhoto: Boolean get() = isPhotoName(name)
}

data class DeviceInfo(
    val protocol: String,
    val host: String,
    val model: String = "",
    val firmware: String = "",
    val extra: Map<String, String> = emptyMap(),
)

data class SettingOption(val value: String, val label: String)

data class CamSetting(
    val key: String,
    val title: String,
    val options: List<SettingOption>,
    val current: String?,
)

data class SdInfo(val totalBytes: Long?, val freeBytes: Long?, val status: String? = null, val noCard: Boolean = totalBytes == 0L)

enum class Feature { RECORD, PHOTO, SETTINGS, TIME_SYNC, FORMAT, DELETE, THUMBNAILS, SD_INFO }

private val VIDEO_EXT = setOf("mp4", "mov", "ts", "avi", "mkv", "3gp", "h264", "m4v")
private val PHOTO_EXT = setOf("jpg", "jpeg", "png", "bmp")

fun extOf(name: String) = name.substringAfterLast('.', "").lowercase()
fun isVideoName(name: String) = extOf(name) in VIDEO_EXT
fun isPhotoName(name: String) = extOf(name) in PHOTO_EXT
fun isMediaName(name: String) = isVideoName(name) || isPhotoName(name)

/** Guesses the category from a camera folder/path name. */
fun categoryFromPath(path: String, name: String = path): Category {
    val p = path.uppercase()
    return when {
        isPhotoName(name) || p.contains("PHOTO") || p.contains("PICTURE") || p.contains("SNAP") -> Category.PHOTO
        p.contains("PARK") -> Category.PARKING
        p.contains("/RO/") || p.contains("\\RO\\") || p.contains("EMR") || p.contains("EVENT") ||
            p.contains("LOCK") || p.contains("URGENT") || p.contains("SOS") || p.contains("PROTECT") -> Category.EVENT
        else -> Category.NORMAL
    }
}

/** Extracts a local-time timestamp from a file name like 2024_0131_235959 or 20240131235959; 0 if none. */
fun timeFromFileName(name: String): Long {
    val m = Regex("(20\\d{2})[_-]?(\\d{2})[_-]?(\\d{2})[_-]?(\\d{2})[_-]?(\\d{2})[_-]?(\\d{2})").find(name) ?: return 0
    val (y, mo, d, h, mi, s) = m.destructured
    return try {
        java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US).apply { isLenient = false }
            .parse("$y$mo$d$h$mi$s")?.time ?: 0
    } catch (_: Exception) {
        0
    }
}

/** Guesses the lens (front/rear) from a file name such as xxx_F.MP4 / xxx_R.MP4 / xxxA.MP4. */
fun lensFromName(name: String): String? {
    val base = name.substringBeforeLast('.').uppercase()
    return when {
        base.endsWith("_F") || base.endsWith("F") && base.length > 1 && base[base.length - 2].isDigit() -> "front"
        base.endsWith("_R") || base.endsWith("R") && base.length > 1 && base[base.length - 2].isDigit() -> "rear"
        base.endsWith("_I") -> "inside"
        else -> null
    }
}
