package com.phanoos.hoshyardashcam.cam

import android.database.sqlite.SQLiteDatabase
import com.phanoos.hoshyardashcam.net.Json
import com.phanoos.hoshyardashcam.net.objects
import com.phanoos.hoshyardashcam.net.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

/**
 * Allwinner (sunxi) cameras, usually at 192.168.10.1: numbered commands on port 8082, answers in JSON.
 *   http://IP:8082/api/getdeviceinfo/?custom=1&cmd=2001        ask
 *   http://IP:8082/api/setdeviceinfo/?custom=1&cmd=1100&par=1  change
 * The list of files is the camera's own SQLite database, or (newer firmwares) command 3015.
 */
class AllwinnerCam(host: String) : HttpCam(withPort(host, PORT)) {
    override val protocolId = "allwinner"
    override val protocolName = "Allwinner"
    override val features = setOf(
        Feature.RECORD, Feature.PHOTO, Feature.SETTINGS, Feature.TIME_SYNC, Feature.FORMAT, Feature.DELETE, Feature.THUMBNAILS, Feature.SD_INFO,
    )

    private var listsByCommand = false
    private var recordAgain = false

    private suspend fun ask(cmd: Int): Map<String, Any?>? = Json.obj(textOrNull("/api/getdeviceinfo/?custom=1&cmd=$cmd"))

    private suspend fun tell(cmd: String, value: String): Boolean {
        val answer = textOrNull("/api/setdeviceinfo/?custom=1&cmd=$cmd&$value") ?: return false
        val result = Json.obj(answer)?.str("result", "Result", "ret", "status", "Status") ?: return true
        return !result.startsWith("-") && !result.contains("fail", true) && !result.contains("err", true)
    }

    override suspend fun probe(): DeviceInfo? {
        val v = ask(2001) ?: return null
        if (v.keys.none { it.lowercase() in KNOWN_KEYS }) return null
        listsByCommand = v.str("filelist") == "1"
        val ssid = v.str("wifi_ssid", "ssid").orEmpty()
        return DeviceInfo(
            protocolName, host,
            model = v.str("product")?.substringBefore('@') ?: ssid.ifEmpty { "Allwinner Dashcam" },
            firmware = v.str("Version", "version", "sp").orEmpty(),
            extra = if (ssid.isEmpty()) emptyMap() else mapOf("ssid" to ssid),
        )
    }

    override suspend fun onConnected() {
        tell("4900", "par=1") // the phone introduces itself
    }

    override suspend fun startLive() {
        tell("3033", "par=1")
    }

    override suspend fun enterBrowse() {
        tell("3033", "par=0")
    }

    override suspend fun liveSources(): List<LiveSource> {
        val listed = ask(2006)?.str("channel")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return (listed + listOf("ch01", "ch13")).distinct().map { LiveSource("rtsp://$ip:8554/$it", LiveType.RTSP) }
    }

    override suspend fun listFiles(): List<CamFile> {
        val found = if (listsByCommand) byCommand().ifEmpty { fromDatabase() } else fromDatabase().ifEmpty { byCommand() }
        return found.distinctBy { it.path }.sortedByDescending { it.time }
    }

    private suspend fun byCommand(): List<CamFile> = ask(3015)?.objects("List").orEmpty().mapNotNull {
        fileOf(it.str("fpath", "file") ?: return@mapNotNull null, it.str("type"), it.str("time")?.toLongOrNull(), it.str("size")?.toLongOrNull())
    }

    /** [seconds]: time as the camera notes it. Most names contain the local time, which is more reliable. */
    internal fun fileOf(path: String, type: String?, seconds: Long?, size: Long?): CamFile? {
        val name = path.substringAfterLast('/')
        if (!isMediaName(name)) return null
        val kind = type.orEmpty().uppercase()
        val url = "$base/" + path.trimStart('/')
        val category = when {
            isPhotoName(name) -> Category.PHOTO
            kind.endsWith("SOS") -> Category.EVENT
            kind.endsWith("PARK") -> Category.PARKING
            else -> categoryFromPath(path, name)
        }
        return CamFile(
            name = name, path = path, url = url,
            thumbUrl = if (isPhotoName(name)) url else url.substringBeforeLast('.') + "_ths.jpg",
            size = size ?: 0,
            time = timeFromName(name).takeIf { it > 0 } ?: ((seconds ?: 0) * 1000),
            category = category, locked = category == Category.EVENT,
            lens = when {
                kind.startsWith("B_") || kind.contains("_B") -> "rear"
                kind.startsWith("C_") || kind.contains("_C") -> "inside"
                else -> lensFromName(name)
            },
        )
    }

    private suspend fun fromDatabase(): List<CamFile> = withContext(Dispatchers.IO) {
        val copy = runCatching { File.createTempFile("camera", ".db") }.getOrNull() ?: return@withContext emptyList()
        try {
            if (DATABASES.none { fetchTo(copy, it) }) return@withContext emptyList()
            SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use(::readDatabase)
        } catch (_: Exception) {
            emptyList()
        } finally {
            SQLiteDatabase.deleteDatabase(copy)
        }
    }

    private fun fetchTo(target: File, path: String): Boolean = runCatching {
        http.newCall(Request.Builder().url(base + path).build()).execute().use { r ->
            if (!r.isSuccessful) return false
            target.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
        }
        target.length() > 0
    }.getOrDefault(false)

    private fun readDatabase(db: SQLiteDatabase): List<CamFile> {
        val out = ArrayList<CamFile>()
        val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'MediaFile%'", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        for (table in tables) db.rawQuery("SELECT * FROM \"$table\"", null).use { c ->
            fun column(name: String) = c.columnNames.indexOfFirst { it.equals(name, ignoreCase = true) }
            val file = column("file")
            val type = column("type")
            val time = column("time")
            val size = column("size")
            if (file < 0) return@use
            while (c.moveToNext()) {
                fileOf(
                    c.getString(file) ?: continue,
                    if (type >= 0) c.getString(type) else null,
                    if (time >= 0) c.getString(time)?.toLongOrNull() else null,
                    if (size >= 0) c.getString(size)?.toLongOrNull() else null,
                )?.let { out += it }
            }
        }
        return out
    }

    override suspend fun delete(file: CamFile): Boolean = tell("4003", "str=" + queryPath(file.path))

    override suspend fun isRecording(): Boolean? = ask(2005)?.str("RecodStatus", "RecordStatus")?.let { it == "1" }

    override suspend fun setRecording(on: Boolean): Boolean = tell("1100", "par=" + if (on) 1 else 0)

    override suspend fun takePhoto(): Boolean = tell("1101", "par=0")

    /** Settings can only be changed while the camera does not record. */
    override suspend fun enterSettings() {
        recordAgain = isRecording() == true
        tell("3033", "par=0")
        if (recordAgain) setRecording(false)
    }

    override suspend fun exitSettings() {
        tell("3033", "par=1")
        if (recordAgain) setRecording(true)
        recordAgain = false
    }

    override suspend fun settings(): List<CamSetting> {
        val current = ask(2002)?.objects("info").orEmpty().associate { it.str("cmd").orEmpty() to it.str("status") }
        return ask(3031)?.objects("Menu").orEmpty().mapNotNull { m ->
            val cmd = m.str("Cmd", "cmd") ?: return@mapNotNull null
            val options = m.objects("MenuList").mapNotNull { o ->
                val index = o.str("Index", "index") ?: return@mapNotNull null
                SettingOption(index, o.str("Id", "id") ?: index)
            }
            if (options.size < 2) null else CamSetting(cmd, m.str("Name", "name") ?: cmd, options, current[cmd])
        }
    }

    override suspend fun applySetting(key: String, value: String): Boolean = tell(key, "par=$value")

    override suspend fun syncTime(): Boolean =
        tell("3005", "str=" + now("yyyy-MM-dd")) and tell("3006", "str=" + now("HH:mm:ss"))

    override suspend fun formatSd(): Boolean {
        val was = isRecording() == true
        if (was) setRecording(false)
        val ok = tell("1013", "par=0")
        if (was) setRecording(true)
        return ok
    }

    override suspend fun sdInfo(): SdInfo? {
        val v = ask(2004) ?: return null
        fun megabytes(vararg keys: String) = v.str(*keys)?.toLongOrNull()?.let { it * 1024 * 1024 }
        return SdInfo(megabytes("capacity"), megabytes("free_space"), v.str("disk_status"))
    }

    override suspend fun heartbeat(): Boolean = ask(2005) != null || ask(2001) != null

    companion object {
        const val PORT = 8082
        private val KNOWN_KEYS = setOf("version", "product", "wifi_ssid", "ssid", "mac", "sp", "otaversion", "filelist")
        private val DATABASES = listOf("/tmp/sqlite/sunxi.db", "/tmp/.data/sqlite/sunxi.db")
    }
}

/** [host] with [port] added, unless it names a port already. */
internal fun withPort(host: String, port: Int): String = if (':' in host) host else "$host:$port"
