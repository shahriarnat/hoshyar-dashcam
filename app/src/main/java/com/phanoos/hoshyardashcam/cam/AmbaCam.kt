package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.Json
import com.phanoos.hoshyardashcam.net.JsonSplitter
import com.phanoos.hoshyardashcam.net.LocalBridge
import com.phanoos.hoshyardashcam.net.Net
import com.phanoos.hoshyardashcam.net.objects
import com.phanoos.hoshyardashcam.net.str
import okhttp3.Request
import java.io.IOException
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Ambarella cameras, usually at 192.168.42.1. Commands are JSON objects on port 7878, one after the other
 * without any separator; files come over a second connection on port 8787, or from a web server if there is one.
 */
class AmbaCam(host: String) : SocketCam(host, PORT) {
    override val protocolId = "ambarella"
    override val protocolName = "Ambarella"
    override val features = setOf(
        Feature.RECORD, Feature.PHOTO, Feature.SETTINGS, Feature.TIME_SYNC, Feature.FORMAT, Feature.DELETE, Feature.THUMBNAILS, Feature.SD_INFO,
    )

    private class Refused(val code: Int) : IOException("camera error $code")

    private var socket: Socket? = null
    private var data: Socket? = null
    private var splitter = JsonSplitter()
    private val waiting = ArrayDeque<String>()
    private var token = "0"
    private var folder = "/tmp/SD0/DCIM"
    private var web: Boolean? = null
    private var recordAgain = false

    private fun dropLink() {
        runCatching { socket?.close() }
        runCatching { data?.close() }
        socket = null
        data = null
    }

    private fun connected() {
        if (socket?.isClosed == false) return
        socket = open()
        splitter = JsonSplitter()
        waiting.clear()
        try {
            token = "0"
            token = exchange(START_SESSION, "", 5000).let { it.str("param") ?: throw IOException("no session") }
        } catch (e: IOException) {
            dropLink()
            throw e
        }
    }

    /** [fields]: further parts of the command, beginning with a comma. */
    private fun exchange(id: Int, fields: String, timeoutMs: Int): Map<String, Any?> {
        val s = socket ?: throw IOException("not connected")
        s.getOutputStream().apply { write("{\"msg_id\":$id,\"token\":$token$fields}".toByteArray()); flush() }
        val end = System.nanoTime() + timeoutMs * 1_000_000L
        val buf = ByteArray(16 * 1024)
        while (true) {
            while (waiting.isNotEmpty()) {
                val text = waiting.removeFirst()
                val o = Json.obj(text) ?: continue
                // Other messages are announcements of the camera ("recording started", ...).
                if (o.str("msg_id") != "$id" || "rval" !in o) continue
                note("$id$fields", text)
                val code = o.str("rval")?.toIntOrNull() ?: 0
                if (code < 0) throw Refused(code)
                return o
            }
            s.soTimeout = ((end - System.nanoTime()) / 1_000_000).coerceIn(1, timeoutMs.toLong()).toInt()
            val n = s.getInputStream().read(buf)
            if (n < 0) throw IOException("the camera hung up")
            waiting += splitter.feed(buf, n)
        }
    }

    private fun command(id: Int, type: String? = null, param: String? = null, more: String = "", timeoutMs: Int = 8000): Map<String, Any?> {
        val fields = (type?.let { ",\"type\":" + Json.quote(it) } ?: "") + (param?.let { ",\"param\":" + Json.quote(it) } ?: "") + more
        val wait = if (probing) minOf(timeoutMs, 5000) else timeoutMs
        connected()
        try {
            return exchange(id, fields, wait)
        } catch (e: Refused) {
            if (e.code != BAD_TOKEN) throw e
            dropLink() // another app took the session over: start a new one
            connected()
            return exchange(id, fields, wait)
        } catch (e: IOException) {
            dropLink()
            throw e
        }
    }

    override suspend fun probe(): DeviceInfo? {
        if (askOrNull { connected() } == null) return null
        val v = askOrNull { command(DEVICE_INFO) }.orEmpty()
        v.str("media_folder")?.let { folder = it.trimEnd('/') }
        return DeviceInfo(
            protocolName, host,
            model = listOfNotNull(v.str("brand"), v.str("model")).distinct().joinToString(" ").ifEmpty { "Ambarella Dashcam" },
            firmware = v.str("fw_ver", "sw_ver").orEmpty(),
        )
    }

    override suspend fun onConnected() {
        bridge // a download that was interrupted may go on at once
    }

    override suspend fun startLive() {
        askOrNull { command(RESET_LIVE, param = "none_force") }
    }

    override suspend fun liveSources(): List<LiveSource> = listOf(LiveSource("rtsp://$ip/live", LiveType.RTSP))

    // ---------------- Files ----------------

    override suspend fun listFiles(): List<CamFile> {
        val found = ArrayList<Triple<String, Long, String>>()
        val folders = ArrayDeque(listOf(folder to 0))
        while (folders.isNotEmpty()) {
            val (at, depth) = folders.removeFirst()
            val listing = try {
                ask(20_000) {
                    command(CHANGE_FOLDER, param = at)
                    command(LIST, param = " -D -S", timeoutMs = 20_000)
                }.objects("listing")
            } catch (e: Refused) {
                if (depth == 0) throw e else continue
            }
            for (entry in listing) for ((name, about) in entry) {
                if (name.endsWith("/")) {
                    if (depth < 3) folders += "$at/${name.trimEnd('/')}" to depth + 1
                } else if (isMediaName(name)) {
                    val (size, date) = parseEntry(about as? String)
                    found += Triple("$at/$name", size, date)
                }
            }
        }
        val direct = web ?: found.firstOrNull()?.let { (path, size) -> ask { isOnWeb(path, size) }.also { web = it } } ?: false
        return found.map { (path, size, date) -> toFile(path, size, date, if (direct) null else bridge) }.sortedByDescending { it.time }
    }

    private fun webUrl(path: String) = "http://$ip" + queryPath("/DCIM" + path.substringAfter("/DCIM", path.removePrefix(folder)))

    /** Is there a web server with the files as well? It is much faster than asking for them piece by piece. */
    private fun isOnWeb(path: String, size: Long): Boolean = runCatching {
        Net.probeClient.newCall(Request.Builder().url(webUrl(path)).header("Range", "bytes=0-0").build()).execute().use { r ->
            r.isSuccessful && (r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: r.body?.contentLength()) == size
        }
    }.getOrDefault(false)

    private fun toFile(path: String, size: Long, date: String, bridge: String?): CamFile {
        val name = path.substringAfterLast('/')
        val url = if (bridge == null) webUrl(path) else "${bridge}f/$size" + queryPath(path)
        val category = categoryFromPath(path, name)
        return CamFile(
            name = name, path = path, url = url, thumbUrl = if (isPhotoName(name)) url else null, size = size,
            time = timeFromFileName(name).takeIf { it > 0 }
                ?: runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse(date)!!.time }.getOrDefault(0),
            category = category, locked = category == Category.EVENT, lens = lensFromName(name),
        )
    }

    override fun serve(path: String, reply: LocalBridge.Reply) {
        val size = path.removePrefix("f/").substringBefore('/').toLongOrNull() ?: return reply.fail(404)
        val file = java.net.URLDecoder.decode("/" + path.removePrefix("f/").substringAfter('/').replace("+", "%2B"), "UTF-8")
        reply.file(if (isPhotoName(path)) "image/jpeg" else "application/octet-stream", size) { from, count, out ->
            var at = from
            while (at < from + count) {
                val piece = talk(20_000) { piece(file, at, minOf(PIECE, from + count - at).toInt()) }
                out.write(piece)
                out.flush()
                at += piece.size
            }
        }
    }

    /** The camera sends it over the second connection, which has to be there before the command. */
    private fun piece(file: String, from: Long, count: Int): ByteArray {
        connected()
        val d = data?.takeIf { !it.isClosed } ?: open(dataPort, 15_000).also { data = it }
        val answer = command(GET_FILE, param = file, more = ",\"offset\":$from,\"fetch_size\":$count", timeoutMs = 15_000)
        val left = answer.str("size")?.toLongOrNull()?.minus(from) ?: count.toLong()
        if (left <= 0) throw IOException("the file is shorter than listed")
        try {
            return d.getInputStream().bytes(minOf(count.toLong(), left).toInt())
        } catch (e: IOException) {
            dropLink()
            throw e
        }
    }

    override suspend fun delete(file: CamFile): Boolean = done { command(DELETE, param = file.path) }

    // ---------------- Control ----------------

    override suspend fun isRecording(): Boolean? =
        askOrNull { command(GET_SETTING, type = "app_status") }?.str("param")?.let { it.contains("record") }

    override suspend fun setRecording(on: Boolean): Boolean = done { command(if (on) RECORD_START else RECORD_STOP, timeoutMs = 10_000) }

    override suspend fun takePhoto(): Boolean = done { command(TAKE_PHOTO, timeoutMs = 15_000) }

    override suspend fun syncTime(): Boolean = done { command(SET_SETTING, "camera_clock", now("yyyy-MM-dd HH:mm:ss")) }

    override suspend fun formatSd(): Boolean {
        val was = isRecording() == true
        if (was) setRecording(false)
        return done { command(FORMAT, param = "C:", timeoutMs = 30_000) }.also { if (was) setRecording(true) }
    }

    override suspend fun sdInfo(): SdInfo? = askOrNull {
        fun bytes(type: String) = command(SPACE, type = type).str("param")?.toLongOrNull()?.let { it * 1024 }
        SdInfo(bytes("total"), bytes("free"))
    }

    /** Most settings can only be changed while the camera does not record. */
    override suspend fun enterSettings() {
        recordAgain = isRecording() == true
        if (recordAgain) setRecording(false)
    }

    override suspend fun exitSettings() {
        if (recordAgain) setRecording(true)
        recordAgain = false
        startLive()
    }

    override suspend fun settings(): List<CamSetting> {
        val all = askOrNull { command(ALL_SETTINGS, timeoutMs = 10_000) }?.objects("param").orEmpty()
        return all.flatMap { it.entries }.take(80).mapNotNull { (name, value) ->
            val about = askOrNull { command(SETTING_OPTIONS, param = name, timeoutMs = 3000) } ?: return@mapNotNull null
            val options = (about["options"] as? List<*>).orEmpty().filterIsInstance<String>()
            if (options.size < 2 || about.str("permission") == "readonly") return@mapNotNull null
            CamSetting(name, name.replace('_', ' ').replaceFirstChar { it.uppercase() }, options.map { SettingOption(it, it) }, value as? String)
        }
    }

    override suspend fun applySetting(key: String, value: String): Boolean = done { command(SET_SETTING, key, value) }

    override suspend fun heartbeat(): Boolean = try {
        ask { command(GET_SETTING, type = "app_status") }
        true
    } catch (_: Refused) {
        true // it did answer
    } catch (_: IOException) {
        false
    }

    override fun onClose() {
        socket?.let { s -> runCatching { s.getOutputStream().apply { write("{\"msg_id\":$STOP_SESSION,\"token\":$token}".toByteArray()); flush() } } }
        dropLink()
    }

    companion object {
        const val PORT = 7878

        /** Only tests change it: the port can be taken on the computer they run on. */
        internal var dataPort = 8787
        private const val PIECE = 1024 * 1024L
        private const val BAD_TOKEN = -4

        private const val GET_SETTING = 1
        private const val SET_SETTING = 2
        private const val ALL_SETTINGS = 3
        private const val FORMAT = 4
        private const val SPACE = 5
        private const val SETTING_OPTIONS = 9
        private const val DEVICE_INFO = 11
        private const val START_SESSION = 257
        private const val STOP_SESSION = 258
        private const val RESET_LIVE = 259
        private const val RECORD_START = 513
        private const val RECORD_STOP = 514
        private const val TAKE_PHOTO = 769
        private const val DELETE = 1281
        private const val LIST = 1282
        private const val CHANGE_FOLDER = 1283
        private const val GET_FILE = 1285

        /** "43515904 bytes|2014-12-30 14:00:12" → size and date. */
        internal fun parseEntry(about: String?): Pair<Long, String> {
            val text = about.orEmpty()
            return (Regex("""(\d+)\s*bytes""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L) to
                Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""").find(text)?.value.orEmpty()
        }
    }
}
