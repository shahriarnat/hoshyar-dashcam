package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.AmbaCam
import com.phanoos.hoshyardashcam.net.Json
import com.phanoos.hoshyardashcam.net.JsonSplitter
import com.phanoos.hoshyardashcam.net.str
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.concurrent.thread

/*
 * Small stand-ins for cameras that speak a protocol of their own. They follow the descriptions of the
 * protocols, not the app's code, and are strict: what a real camera would refuse, they refuse as well.
 * They can also be started on their own, for trying the app on an emulator; see main() at the end.
 */

internal class FakeFile(val folder: String, val name: String, val content: ByteArray, val isEvent: Boolean = false)

/** The computer keeps the port for itself: Windows reserves ranges of ports, others after every start and in between. */
internal class PortReserved(message: String) : BindException(message)

/** Port 0 takes any free one. */
internal fun serverOn(ip: String, port: Int): ServerSocket {
    val address = InetSocketAddress(InetAddress.getByName(ip), port)
    val s = ServerSocket()
    try {
        s.reuseAddress = true
        s.bind(address)
    } catch (e: BindException) {
        s.close()
        // Somebody who answers there is a mistake of the tests (a camera left open) and must be seen as one.
        val answers = runCatching { Socket().use { it.connect(address, 300) } }.isSuccess
        throw if (answers) e else PortReserved("port $port is reserved by this computer")
    }
    return s
}

internal abstract class FakeCamera(private val ip: String, files: List<FakeFile>) : Closeable {
    val files: MutableList<FakeFile> = Collections.synchronizedList(ArrayList(files))
    val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    @Volatile var recording = true
    private val open = Collections.synchronizedList(ArrayList<Closeable>())

    /** Where it takes commands: the usual port of its kind, or any other if this computer does not give us that one. */
    var port = 0
        private set

    protected fun listenForCommands(usual: Int, serve: (Socket) -> Unit) {
        port = listenAnywhere(usual, serve)
    }

    protected fun listenAnywhere(usual: Int, serve: (Socket) -> Unit): Int =
        try { listen(usual, serve) } catch (_: PortReserved) { listen(0, serve) }

    private fun listen(port: Int, serve: (Socket) -> Unit): Int {
        val s = serverOn(ip, port)
        open += s
        thread(isDaemon = true) {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                open += c
                thread(isDaemon = true) { c.use { runCatching { serve(c) }.onFailure { log += "error $it" } } }
            }
        }
        return s.localPort
    }

    /** A port that has to be the right one. Without it there is no camera at all: half a one would disturb other tests. */
    protected fun listenExactly(port: Int, serve: (Socket) -> Unit) {
        try { listen(port, serve) } catch (e: BindException) { close(); throw e }
    }

    /** One request of a plain web server; understands ranges. */
    protected fun http(c: Socket, answer: (path: String) -> ByteArray?) {
        val lines = generateSequence { readLine(c) }.takeWhile { it.isNotEmpty() }.toList()
        val path = lines.firstOrNull()?.split(' ')?.getOrNull(1) ?: return
        log += path
        val body = answer(path)
        val out = c.getOutputStream()
        if (body == null) return out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        val range = lines.firstOrNull { it.startsWith("range:", true) }?.let { Regex("""(\d+)-(\d*)""").find(it) }
        val from = range?.groupValues?.get(1)?.toInt() ?: 0
        val to = minOf(range?.groupValues?.get(2)?.toIntOrNull() ?: Int.MAX_VALUE, body.size - 1)
        val status = if (range != null) "206 Partial Content\r\nContent-Range: bytes $from-$to/${body.size}" else "200 OK"
        out.write("HTTP/1.1 $status\r\nContent-Length: ${to - from + 1}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body, from, to - from + 1)
        out.flush()
    }

    protected fun readLine(c: Socket): String? {
        val sb = StringBuilder()
        while (true) {
            val b = c.getInputStream().read()
            if (b < 0) return null
            if (b == 10) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    override fun close() = synchronized(open) { open.toList() }.forEach { runCatching { it.close() } }

    companion object {
        fun le(size: Int, fill: ByteBuffer.() -> Unit): ByteArray = ByteArray(size).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).fill() }
        fun DataInputStream.exactly(n: Int) = ByteArray(n).also { readFully(it) }
        fun ByteArray.le(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
        val THUMB = "a small picture".toByteArray()
    }
}

/** GeneralPlus: everything over one connection on port 8081. */
internal class FakeGoPlus(ip: String, files: List<FakeFile>, private val isNew: Boolean = false, private val pieceDelayMs: Long = 0) : FakeCamera(ip, files) {
    @Volatile var mode = 0
    @Volatile var busyAnswers = 0
    @Volatile var clock: List<Int>? = null
    private val numbers = HashMap<FakeFile, Int>()

    init {
        files.forEachIndexed { i, f -> numbers[f] = i + 1 }
        listenForCommands(8081, ::serve)
    }

    private fun size(mode: Int, command: Int) = when (mode to command) {
        0 to 0, 0 to 8, 3 to 6 -> 1
        0 to 5, 0 to 7, 4 to 0 -> 4
        3 to 3 -> 3
        3 to 4, 3 to 5, 3 to 7, 3 to 8 -> 2
        255 to 0 -> 17
        else -> 0
    }

    private fun serve(c: Socket) {
        val input = DataInputStream(c.getInputStream().buffered())
        val out = c.getOutputStream()
        while (true) {
            check(String(input.exactly(8)) == "GPSOCKET")
            check(input.exactly(2).le().getShort().toInt() == 1)
            val m = input.read()
            val command = input.read()
            val data = input.exactly(size(m, command))
            log += "$m/$command"
            fun head(type: Int) = "GPSOCKET".toByteArray() + byteArrayOf(type.toByte(), 0, m.toByte(), command.toByte())
            fun ok(answer: ByteArray = ByteArray(0)) = out.write(head(2) + le(2) { putShort(answer.size.toShort()) } + answer)
            fun no(code: Int) = out.write(head(3) + le(2) { putShort(code.toShort()) })
            fun file() = data.le().getShort().toInt().let { n -> files.firstOrNull { numbers[it] == n } }
            when {
                busyAnswers > 0 && !(m == 0 && command == 5) -> { busyAnswers--; no(0xFFFF) }
                m in 1..3 && mode != m - 1 -> no(0xFFFC)
                m == 0 && command == 0 -> { mode = data[0].toInt(); if (mode != 0) recording = false; ok() }
                m == 0 && command == 1 -> ok(
                    le(24) {
                        put(mode.toByte()); put(if (recording && mode == 0) 1 else 0); put((if (isNew) 0x82 else 2).toByte())
                        put(15, 1); putInt(16, 5_000_000); putInt(20, 30_000_000)
                    },
                )
                m == 0 && command == 5 -> ok(ByteArray(6))
                m == 0 && command == 4 -> ok()
                m == 1 && command == 0 -> { recording = !recording; ok() }
                m == 2 && command == 0 -> ok()
                m == 3 && command == 2 -> ok(le(2) { putShort(files.size.toShort()) })
                m == 3 && command == 3 -> {
                    val after = if (data[0].toInt() == 1) 0 else ByteBuffer.wrap(data, 1, 2).order(ByteOrder.LITTLE_ENDIAN).getShort().toInt()
                    val page = files.filter { numbers[it]!! > after }.take(2)
                    ok(byteArrayOf(page.size.toByte()) + page.map(::entry).fold(ByteArray(0)) { a, b -> a + b })
                }
                m == 3 && (command == 4 || command == 5) -> {
                    val f = file()
                    if (f == null) no(0xFFF3) else {
                        val body = if (command == 4) THUMB else f.content
                        for (at in body.indices step PIECE) {
                            ok(body.copyOfRange(at, minOf(body.size, at + PIECE)))
                            if (pieceDelayMs > 0) Thread.sleep(pieceDelayMs)
                        }
                        ok()
                    }
                }
                m == 3 && command == 8 -> { val f = file(); if (f == null) no(0xFFF3) else { files -= f; ok() } }
                m == 255 -> { check(String(data, 0, 8) == "GPVENDOR"); clock = data.drop(10).map { it.toInt() and 0xFF }; ok() }
                else -> no(0xFFFE)
            }
            out.flush()
        }
    }

    /** Names are yyyyMMdd_HHmmss.ext here; the camera itself lists type, number and time only. */
    private fun entry(f: FakeFile): ByteArray {
        val t = f.name.filter { it.isDigit() }.take(14).drop(2).chunked(2).map { it.toByte() }
        val letter = when {
            f.name.endsWith("jpg") -> 'J'
            f.isEvent -> if (isNew) 'l' else 'L'
            else -> if (isNew) 'm' else 'A'
        }
        return le(13) { put(letter.code.toByte()); putShort(numbers[f]!!.toShort()); t.forEach { put(it) }; putInt(f.content.size / 1024) }
    }

    private companion object {
        const val PIECE = 32 * 1024
    }
}

/** iCatch: PTP/IP on port 15740. */
internal class FakeIcatch(ip: String, files: List<FakeFile>, private val partial: Boolean = true) : FakeCamera(ip, files) {
    private val folders = files.map { it.folder }.distinct()
    private val handles = files.withIndex().associate { (i, f) -> f to 0x8000_0100L.toInt() + i }
    @Volatile var probeAnswered = false
    @Volatile var clock: String? = null
    @Volatile private var session = false

    init {
        listenForCommands(15740) { c ->
            val input = DataInputStream(c.getInputStream().buffered())
            val out = c.getOutputStream()
            val (type, data) = packet(input)
            when (type) {
                1 -> {
                    val name = String(data, 16, data.size - 20, Charsets.UTF_16LE)
                    check(name.endsWith("\u0000") && data.le().getInt(data.size - 4) == 0x10000) { "bad greeting" }
                    send(out, 2, le(4) { putInt(7) } + ByteArray(16) + "CAM\u0000".toByteArray(Charsets.UTF_16LE) + le(4) { putInt(0x10000) })
                    operations(input, out)
                }
                3 -> {
                    check(data.le().getInt() == 7)
                    send(out, 4, ByteArray(0))
                    send(out, 13, ByteArray(0))
                    while (true) if (packet(input).first == 14) probeAnswered = true
                }
            }
        }
    }

    private fun packet(input: DataInputStream): Pair<Int, ByteArray> = input.exactly(8).le().let { it.getInt(4) to input.exactly(it.getInt(0) - 8) }

    private fun send(out: OutputStream, type: Int, data: ByteArray) {
        out.write(le(8) { putInt(data.size + 8); putInt(type) } + data)
        out.flush()
    }

    private fun text(s: String) = byteArrayOf((s.length + 1).toByte()) + "$s\u0000".toByteArray(Charsets.UTF_16LE)
    private fun words(vararg v: Int) = le(4 + 2 * v.size) { putInt(v.size); v.forEach { putShort(it.toShort()) } }

    private fun operations(input: DataInputStream, out: OutputStream) {
        while (true) {
            val (type, data) = packet(input)
            check(type == 6) { "expected an operation, got $type" }
            val b = data.le()
            val code = b.getShort(4).toInt()
            val id = b.getInt(6)
            val params = (10 until data.size step 4).map { b.getInt(it) }
            log += "%04X".format(code)
            var received = ByteArray(0)
            if (b.getInt(0) == 2) {
                check(packet(input).first == 9)
                do {
                    val (t, d) = packet(input)
                    received += d.drop(4)
                } while (t != 12)
            }
            fun respond(answer: Int, vararg p: Int) = send(out, 7, le(6 + 4 * p.size) { putShort(answer.toShort()); putInt(id); p.forEach { putInt(it) } })
            fun give(body: ByteArray, vararg p: Int) {
                send(out, 9, le(12) { putInt(id); putLong(body.size.toLong()) })
                val half = body.size / 2
                if (half > 0) send(out, 10, le(4) { putInt(id) } + body.copyOf(half))
                send(out, 12, le(4) { putInt(id) } + body.drop(half))
                respond(0x2001, *p)
            }
            fun file() = files.firstOrNull { handles[it] == params[0] }
            if (!session && code != 0x1001 && code != 0x1002) {
                respond(0x2003)
                continue
            }
            when (code) {
                0x1001 -> give(
                    le(8) { putShort(100); putInt(6); putShort(100) } + text("iCatch") + le(2) {} +
                        (if (partial) words(0x1001, 0x1002, 0x101B) else words(0x1001, 0x1002)) + words() + words(0x5011) + words() + words(0x3001) +
                        text("iCatchTek") + text("SBC V50") + text("1.4.2") + text("0001"),
                )
                0x1002 -> { check(id == 0 && params == listOf(1)); respond(if (session) 0x201E else 0x2001); session = true }
                0x1003 -> { session = false; respond(0x2001); return }
                0x1004 -> give(le(8) { putInt(1); putInt(0x10001) })
                0x1005 -> give(le(22) { putShort(4); putShort(3); putShort(0); putLong(32_000_000_000); putLong(7_000_000_000) } + le(4) {} + text("") + text(""))
                0x1007 -> {
                    val all = folders.indices.map { it + 1 } + files.map { handles[it]!! }
                    give(le(4 + 4 * all.size) { putInt(all.size); all.forEach { putInt(it) } })
                }
                0x1008 -> {
                    val f = file()
                    if (f != null) give(objectInfo(f.name, 0x300D, if (f.isEvent) 1 else 0, f.content.size, folders.indexOf(f.folder) + 1))
                    else folders.getOrNull(params[0] - 1)?.let { give(objectInfo(it, 0x3001, 0, 0, 0)) } ?: respond(0x2009)
                }
                0x1009 -> file()?.let { give(it.content) } ?: respond(0x2009)
                0x100A -> give(THUMB)
                0x100B -> { val f = file(); if (f == null) respond(0x2009) else { files -= f; respond(0x2001) } }
                0x100E -> respond(0x2001)
                0x1016 -> { check(params == listOf(0x5011)); clock = String(received, 1, received.size - 3, Charsets.UTF_16LE); respond(0x2001) }
                0x1018 -> { recording = false; respond(0x2001) }
                0x101B -> {
                    val f = file()
                    if (!partial) respond(0x2005) else if (f == null) respond(0x2009) else {
                        val piece = f.content.copyOfRange(params[1], minOf(f.content.size, params[1] + params[2]))
                        give(piece, piece.size)
                    }
                }
                0x101C -> if (recording) respond(0x2019) else { recording = true; respond(0x2001) }
                else -> respond(0x2005)
            }
        }
    }

    private fun objectInfo(name: String, format: Int, protection: Int, size: Int, parent: Int) =
        le(52) { putInt(0x10001); putShort(format.toShort()); putShort(protection.toShort()); putInt(size); putInt(38, parent) } +
            text(name) + text("20240501T101112") + text("20240501T101112") + text("")
}

/** Ambarella: JSON objects on port 7878, files on port 8787 (and on a web server, if there is one). */
internal class FakeAmba(ip: String, files: List<FakeFile>, web: Boolean = false) : FakeCamera(ip, files) {
    private val dataLinks = Collections.synchronizedList(ArrayList<Socket>())
    @Volatile var token = 1
    val settings = linkedMapOf("video_resolution" to "1920x1080", "app_status" to "record", "camera_clock" to "2014-01-01 00:00:00")

    init {
        AmbaCam.dataPort = listenAnywhere(8787) { c -> dataLinks += c; while (c.getInputStream().read() >= 0) Unit }
        listenForCommands(7878, ::serve)
        if (web) listenExactly(80) { c -> http(c) { p -> files.firstOrNull { "/DCIM/${it.folder}/${it.name}" == p }?.content } }
    }

    private fun serve(c: Socket) {
        val out = c.getOutputStream()
        val splitter = JsonSplitter()
        val buf = ByteArray(4096)
        var folder = "/tmp/SD0/DCIM"
        while (true) {
            val n = c.getInputStream().read(buf)
            if (n < 0) return
            for (text in splitter.feed(buf, n)) {
                val q = Json.obj(text)!!
                val id = q.str("msg_id")!!.toInt()
                val param = q.str("param")
                val type = q.str("type")
                log += "$id ${type.orEmpty()} ${param.orEmpty()}".trim()
                fun say(rval: Int, more: String = "") = out.write("{\"rval\":$rval,\"msg_id\":$id$more}".toByteArray())
                out.write("{\"msg_id\":7,\"type\":\"battery\",\"param\":\"80\"}".toByteArray()) // something nobody asked for
                fun file() = files.firstOrNull { "/tmp/SD0/DCIM/${it.folder}/${it.name}" == param }
                if (id != 257 && q.str("token") != "$token") {
                    say(-4)
                } else when (id) {
                    257 -> { token += 1; say(0, ",\"param\":$token") }
                    258, 259, 260, 4 -> say(0)
                    11 -> say(0, ",\"brand\":\"Ambarella\",\"model\":\"A12\",\"fw_ver\":\"2.0.1\",\"media_folder\":\"/tmp/SD0/DCIM\"")
                    1 -> settings[type]?.let { say(0, ",\"type\":\"$type\",\"param\":\"$it\"") } ?: say(-13)
                    2 -> if (type in settings && (!recording || type == "camera_clock")) { settings[type!!] = param!!; say(0) } else say(-14)
                    3 -> say(0, ",\"param\":[" + settings.entries.joinToString(",") { "{\"${it.key}\":\"${it.value}\"}" } + "]")
                    9 -> if (param == "video_resolution") say(0, ",\"permission\":\"settable\",\"options\":[\"1920x1080\",\"1280x720\"]") else say(-13)
                    5 -> say(0, ",\"param\":" + if (type == "total") 30_000_000 else 5_000_000)
                    513, 514 -> { recording = id == 513; settings["app_status"] = if (recording) "record" else "vf"; say(0) }
                    769 -> say(0)
                    1283 -> { folder = param!!; say(0, ",\"pwd\":\"$folder\"") }
                    1282 -> {
                        val inside = files.filter { "/tmp/SD0/DCIM/${it.folder}" == folder }.map { "{\"${it.name}\":\"${it.content.size} bytes|2024-05-01 10:11:12\"}" }
                        val below = if (folder == "/tmp/SD0/DCIM") files.map { "{\"${it.folder}/\":\"2024-05-01 10:11:12\"}" }.distinct() else emptyList()
                        say(0, ",\"listing\":[" + (below + inside).joinToString(",") + "]")
                    }
                    1281 -> { val f = file(); if (f == null) say(-26) else { files -= f; say(0) } }
                    1285 -> {
                        val f = file()
                        if (f == null) say(-26) else {
                            val from = q.str("offset")!!.toInt()
                            val count = minOf(q.str("fetch_size")!!.toInt(), f.content.size - from)
                            say(0, ",\"rem_size\":${f.content.size - from - count},\"size\":${f.content.size}")
                            out.flush()
                            // The second connection may have been made a moment ago, and not be on the list yet.
                            fun link() = synchronized(dataLinks) { dataLinks.lastOrNull { !it.isClosed } }
                            val end = System.nanoTime() + 5_000_000_000
                            while (link() == null && System.nanoTime() < end) Thread.sleep(5)
                            link()!!.getOutputStream().apply { write(f.content, from, count); flush() }
                        }
                    }
                    else -> say(-23)
                }
                out.flush()
            }
        }
    }
}

/** JieLi: messages on port 3333, files on port 8080, live pictures on port 2229. [live]: type (2 = JPEG, 3 = H.264) → pictures. */
internal class FakeJieli(ip: String, files: List<FakeFile>, private val live: Map<Int, List<ByteArray>> = emptyMap()) : FakeCamera(ip, files) {
    private val viewers = Collections.synchronizedList(ArrayList<Socket>())
    @Volatile var streaming = 0
    @Volatile var quality = "0"

    init {
        listenForCommands(3333, ::serve)
        listenExactly(2229) { c -> viewers += c; while (c.getInputStream().read() >= 0) Unit }
        listenExactly(8080) { c ->
            http(c) { p ->
                when {
                    p == "/mnt/spiflash/res/dev_desc.txt" -> """{"product_type":"AC54_CAR","firmware_version":"3.1","net_type":"0","rts_type":"${if (3 in live) 1 else 0}","behind_support":"0"}""".toByteArray()
                    p == "/storage/sd0/C/list.json" -> list().toByteArray()
                    else -> this.files.firstOrNull { "/storage/sd0/C/${it.folder}/${it.name}" == p }?.content
                }
            }
        }
    }

    private fun list() = "{\"file_list\":[" + files.joinToString(",") {
        val kind = if (it.name.endsWith("jpg")) 1 else if (it.isEvent) 2 else 1
        """{"y":$kind,"f":"storage/sd0/C/${it.folder}/${it.name}","t":"${it.name.filter(Char::isDigit).take(14)}","s":"${it.content.size}","d":"60"}"""
    } + "]}"

    private fun serve(c: Socket) {
        val input = DataInputStream(c.getInputStream().buffered())
        val out = c.getOutputStream()
        var known = false
        while (true) {
            check(String(input.exactly(4)) == "CTP:")
            val topic = String(input.exactly(input.exactly(2).le().getShort().toInt()))
            val q = Json.obj(String(input.exactly(input.exactly(4).le().getInt())))!!
            @Suppress("UNCHECKED_CAST") val param = q["param"] as Map<String, Any?>
            log += "$topic ${q.str("op")} $param"
            fun say(error: Int, vararg p: Pair<String, String>, about: String = topic) {
                val json = "{\"errno\":$error,\"op\":\"NOTIFY\",\"param\":{" + p.joinToString(",") { "\"${it.first}\":\"${it.second}\"" } + "}}"
                out.write("CTP:".toByteArray() + le(2) { putShort(about.length.toShort()) } + about.toByteArray() + le(4) { putInt(json.length) } + json.toByteArray())
                out.flush()
            }
            val put = q.str("op") == "PUT"
            if (topic == "APP_ACCESS") { known = true; say(0); say(0, "online" to "1", about = "SD_STATUS"); continue }
            if (!known) { say(3); continue }
            when (topic) {
                "AP_SSID_INFO" -> say(0, "ssid" to "JL_CAR_1", "pwd" to "secret77")
                "CTP_KEEP_ALIVE", "DATE_TIME", "PHOTO_CTRL" -> say(0)
                "VIDEO_CTRL" -> { if (put) recording = param["status"] == "1"; say(0, "status" to if (recording) "1" else "0") }
                "VIDEO_MIC" -> { if (put) quality = param["mic"] as String; say(0, "mic" to quality) }
                "TF_CAP" -> say(0, "left" to "7000", "total" to "30000")
                "FORWARD_MEDIA_FILES_LIST" -> if (recording) say(8) else say(0, "type" to "1", "path" to "storage/sd0/C/list.json")
                "FILES_DELETE" -> { files.removeAll { "storage/sd0/C/${it.folder}/${it.name}" == param["path_0"] }; say(0) }
                "OPEN_RT_STREAM" -> {
                    val type = if (param["format"] == "1") 3 else 2
                    val pictures = live[type]
                    if (pictures == null) say(17) else { say(0, "format" to "${param["format"]}"); show(type, pictures) }
                }
                "CLOSE_RT_STREAM" -> { streaming = 0; say(0, "status" to "1") }
                else -> say(6)
            }
        }
    }

    private fun show(type: Int, pictures: List<ByteArray>) {
        val to = viewers.last { !it.isClosed }.getOutputStream()
        streaming = type
        thread(isDaemon = true) {
            runCatching {
                var n = 0
                while (streaming == type) {
                    val p = pictures[n++ % pictures.size]
                    to.write(le(20) { put(type.toByte()); putShort(2, 0); putInt(4, n); putInt(8, p.size); putInt(16, n * 40) } + p)
                    to.flush()
                    Thread.sleep(40)
                }
            }
        }
    }
}

/** Allwinner: numbered commands and files on port 8082. [database]: the camera's list of files, as SQLite file. */
internal class FakeAllwinner(ip: String, files: List<FakeFile>, private val database: ByteArray? = null) : FakeCamera(ip, files) {
    @Volatile var liveOn = false
    @Volatile var resolution = "1"

    init {
        listenForCommands(8082) { c -> http(c, ::answer) }
    }

    private fun answer(p: String): ByteArray? {
        val cmd = p.substringAfter("cmd=", "").substringBefore('&')
        val value = p.substringAfter("par=", "")
        return when {
            p.startsWith("/api/getdeviceinfo/?custom=1&cmd=") -> when (cmd) {
                "2001" -> """{"Version":"V5.2","product":"V533@x","wifi_ssid":"AW_CAR","filelist":${if (database == null) 1 else 0}}"""
                "2002" -> """{"info":[{"cmd":"2011","status":"$resolution"}]}"""
                "2004" -> """{"capacity":30000,"free_space":5000,"disk_status":1}"""
                "2005" -> """{"RecodStatus":${if (recording) 1 else 0}}"""
                "2006" -> """{"channel":"ch01,ch13"}"""
                "3015" -> if (liveOn) null else """{"List":[""" + files.joinToString(",") {
                    """{"fpath":"${path(it)}","type":"${if (it.isEvent) "F_SOS" else "F_NOR"}","time":"1714558272","size":"${it.content.size}"}"""
                } + "]}"
                "3031" -> """{"Menu":[{"Cmd":"2011","Name":"Resolution","MenuList":[{"Index":"0","Id":"1080P"},{"Index":"1","Id":"720P"}]}]}"""
                else -> null
            }?.toByteArray()
            p.startsWith("/api/setdeviceinfo/?custom=1&cmd=") -> {
                when (cmd) {
                    "3033" -> liveOn = value == "1"
                    "1100" -> recording = value == "1"
                    "2011" -> if (recording) return """{"result":"-1"}""".toByteArray() else resolution = value
                    "4003" -> files.removeAll { path(it) == p.substringAfter("str=") }
                }
                """{"result":"0"}""".toByteArray()
            }
            p == "/tmp/sqlite/sunxi.db" -> database
            p.endsWith("_ths.jpg") -> THUMB
            else -> files.firstOrNull { path(it) == p }?.content
        }
    }

    private fun path(f: FakeFile) = "/mnt/sdcard/mmcblk1p1/${f.folder}/${f.name}"
}

/** Pictures (with start codes) of the video in an MP4 file, for the live stream of a fake camera. */
internal fun h264Of(mp4: ByteArray): List<ByteArray> {
    val b = ByteBuffer.wrap(mp4)
    fun find(from: Int, to: Int, type: String): IntRange? {
        var at = from
        while (at + 8 <= to) {
            val size = b.getInt(at)
            if (size < 8) return null
            if (String(mp4, at + 4, 4, Charsets.ISO_8859_1) == type) return at + 8 until at + size
            at += size
        }
        return null
    }
    fun IntRange.box(type: String) = find(first, last + 1, type)
    val moov = find(0, mp4.size, "moov") ?: return emptyList()
    var at = moov.first
    while (at < moov.last) {
        val track = find(at, moov.last + 1, "trak") ?: return emptyList()
        at = track.last + 1
        val table = track.box("mdia")?.box("minf")?.box("stbl") ?: continue
        val entry = table.box("stsd")!!.first + 8
        if (String(mp4, entry + 4, 4, Charsets.ISO_8859_1) != "avc1") continue
        val config = find(entry + 86, entry + b.getInt(entry), "avcC")!!.first
        val start = byteArrayOf(0, 0, 0, 1)
        val spsSize = b.getShort(config + 6).toInt()
        val pps = config + 8 + spsSize + 1
        val sets = start + mp4.copyOfRange(config + 8, config + 8 + spsSize) + start + mp4.copyOfRange(pps + 2, pps + 2 + b.getShort(pps))
        val sizes = table.box("stsz")!!.first
        val wide = table.box("stco") == null // 64-bit positions
        val chunks = (table.box(if (wide) "co64" else "stco") ?: return emptyList()).first
        val runs = table.box("stsc")!!.first
        val out = ArrayList<ByteArray>()
        var run = 0
        for (chunk in 1..b.getInt(chunks + 4)) {
            while (run + 1 < b.getInt(runs + 4) && b.getInt(runs + 8 + 12 * (run + 1)) <= chunk) run++
            var pos = b.getInt(chunks + 4 + (if (wide) 8 else 4) * chunk)
            repeat(b.getInt(runs + 8 + 12 * run + 4)) {
                if (out.size >= b.getInt(sizes + 8)) return@repeat
                val size = b.getInt(sizes + 4).takeIf { it != 0 } ?: b.getInt(sizes + 12 + 4 * out.size)
                val picture = ByteArrayOutputStream()
                var key = false
                var p = pos
                while (p < pos + size) {
                    val n = b.getInt(p)
                    if (mp4[p + 4].toInt() and 0x1F == 5) key = true
                    picture.write(start + mp4.copyOfRange(p + 4, p + 4 + n))
                    p += 4 + n
                }
                out += if (key) sets + picture.toByteArray() else picture.toByteArray()
                pos += size
            }
        }
        return out
    }
    return emptyList()
}

/** Pictures of a raw stream; every one is a single piece, with the descriptions before it. */
internal fun picturesOf(raw: ByteArray, hevc: Boolean): List<ByteArray> {
    val starts = (0..raw.size - 5).filter { i -> raw[i].toInt() == 0 && raw[i + 1].toInt() == 0 && raw[i + 2].toInt() == 0 && raw[i + 3].toInt() == 1 }
    val out = ArrayList<ByteArray>()
    val picture = ByteArrayOutputStream()
    starts.forEachIndexed { n, s ->
        picture.write(raw.copyOfRange(s, starts.getOrNull(n + 1) ?: raw.size))
        val head = raw[s + 4].toInt()
        if (if (hevc) head shr 1 and 0x3F < 32 else head and 0x1F in 1..5) { out += picture.toByteArray(); picture.reset() }
    }
    return out
}

/** A piece of a picture as the contents of RTP packets; without [ends], the last part is not marked as such. */
internal fun rtpParts(u: ByteArray, hevc: Boolean, size: Int = 1400, ends: Boolean = true): List<ByteArray> {
    if (u.size <= size) return listOf(u)
    val head = if (hevc) 2 else 1
    return (head until u.size step size).map { from ->
        val to = minOf(from + size, u.size)
        val mark = (if (from == head) 0x80 else 0) or (if (to == u.size && ends) 0x40 else 0)
        val first = u[0].toInt()
        (if (hevc) byteArrayOf((first and 0x81 or (49 shl 1)).toByte(), u[1], (mark or (first shr 1 and 0x3F)).toByte())
        else byteArrayOf((first and 0x60 or 28).toByte(), (mark or (first and 0x1F)).toByte())) + u.copyOfRange(from, to)
    }
}

/**
 * HiSilicon: CGI on port 80 and live pictures over RTSP. The description is word for word that of a real GK7201: an empty
 * name ("s="), H.264 with the parameters of H.265, and without those a decoder needs (unless it is [complete]).
 * An [odd] one does everything in RTSP that is unusual, but no problem for ffmpeg; one with a [login] also renews its
 * question for it. A [leaky] one leaves out the end of a packet now and then, as when its network is too slow for it. The
 * stream "none" does not exist.
 */
internal class FakeHisi(
    private val ip: String, files: List<FakeFile>, private val pictures: List<ByteArray>, private val hevc: Boolean = false,
    private val onlyUdp: Boolean = false, private val complete: Boolean = false, private val odd: Boolean = false, private val login: Boolean = false,
    private val leaky: Boolean = false, private val hangsUpAfter: Int = Int.MAX_VALUE, private val beginsWith: Int = 0,
) : FakeCamera(ip, files) {
    /** Type to its possible values; without any, the camera refuses to list them. */
    private val choices = mapOf(
        "MEDIAMODE" to "2304X1296P25,1920X1080P30", "Rec_Split_Time" to "1MIN,2MIN,3MIN", "WDR" to "", "OSD" to "0,1",
        "AUDIO" to "", "VOLUME" to "LOW,MIDDLE,HIGH", "GSR_SENSITIVITY" to "OFF,LOW,MIDDLE,HIGH",
    )
    val values = Collections.synchronizedMap(
        hashMapOf("MEDIAMODE" to "2304X1296P25", "Rec_Split_Time" to "1MIN", "WDR" to "ON", "OSD" to "1", "AUDIO" to "1", "VOLUME" to "HIGH", "GSR_SENSITIVITY" to "LOW"),
    )

    private fun setting(path: String): String {
        val refused = "SvrFuncResult=\"-2222\"\r\n"
        val m = Regex("""/(get|set)(cam|comm)param(capability)?\.cgi\?&(-workmode=NORM_REC&)?-type=(\w+)(?:&-value=(\w+))?$""").find(path) ?: return refused
        val (verb, kind, all, mode, type, value) = m.destructured
        val ofCamera = type in setOf("MEDIAMODE", "Rec_Split_Time", "WDR", "OSD")
        if (type !in values || (kind == "cam") != ofCamera || mode.isNotEmpty() != ofCamera) return refused
        if (verb == "get") return if (all.isEmpty()) "var value=\"${values[type]}\";\r\n" else choices[type]!!.ifEmpty { null }?.let { "var capability=\"$it\";\r\n" } ?: refused
        // The resolution can't be changed in the middle of a recording.
        if (type == "MEDIAMODE" && recording) return refused
        values[type] = value
        return "Success\r\n"
    }

    init {
        listenExactly(80) { c ->
            http(c) { p ->
                when {
                    "param" in p -> setting(p).toByteArray()
                    "workmodecmd" in p -> { recording = p.endsWith("-cmd=start"); "Success\r\n".toByteArray() }
                    "getdeviceattr" in p -> "var model=\"\";\r\nvar softversion=\"GST-1296PG83-20250312\";\r\nvar boardVersion=\"gk7201\";\r\n".toByteArray()
                    "client.cgi" in p || "getcamchnl" in p -> "Success\r\n".toByteArray()
                    else -> null
                }
            }
        }
        listenExactly(554, ::rtsp)
    }

    private fun units(picture: ByteArray): List<ByteArray> {
        val starts = (0..picture.size - 4).filter { i -> picture[i].toInt() == 0 && picture[i + 1].toInt() == 0 && picture[i + 2].toInt() == 0 && picture[i + 3].toInt() == 1 }
        return starts.mapIndexed { n, s -> picture.copyOfRange(s + 4, starts.getOrNull(n + 1) ?: picture.size) }
    }

    /** Whether the log tells the connections apart. */
    var numbered = false
    private val connections = java.util.concurrent.atomic.AtomicInteger()

    private fun rtsp(c: Socket) {
        val prefix = if (numbered) "${System.currentTimeMillis() % 1_000_000} #${connections.incrementAndGet()} " else ""
        val out = c.getOutputStream()
        var udpPort = 0
        var nonce = "first"
        fun refuse(seq: String, why: String) = synchronized(out) { out.write("RTSP/1.0 $why\r\n$seq\r\n\r\n".toByteArray()) }
        while (true) {
            val lines = generateSequence { readLine(c) }.takeWhile { it.isNotEmpty() }.toList()
            if (lines.isEmpty()) return
            log += prefix + lines.first()
            val seq = lines.first { it.startsWith("CSeq", true) }
            val (method, target) = lines.first().split(' ')
            if (target.endsWith("/none")) { refuse(seq, "404 Not Found"); continue }
            if (login && lines.none { it.startsWith("Authorization") && "nonce=\"$nonce\"" in it }) {
                refuse(seq, "401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"x\"\r\nWWW-Authenticate: Digest realm=\"x\", nonce=\"$nonce\"")
                continue
            }
            var body = ""
            val more = when (method) {
                "OPTIONS" -> "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN${if (odd) ", GET_PARAMETER" else ""}\r\n"
                "DESCRIBE" -> {
                    nonce = "second"
                    body = "v=0\r\no=StreamingServer 3433055887 1798159859850533 IN IP4 192.168.0.1\r\ns=\r\ne=NONE\r\nc=IN IP4 192.168.0.1\r\nt=0 0\r\n" +
                        "m=video 0 RTP/AVP 96\r\nb=AS:70\r\na=control:trackID=1\r\na=rtpmap:96 H264/90000\r\n" +
                        "a=fmtp:96 profile-space=0;profile-id=1;tier-flag=0;level-id=60;interop-constraints=B00000000000\r\n" +
                        "m=application 0 RTP/AVP 120\r\na=control:metadata\r\na=rtpmap:120 vnd.onvif.metadata/90000\r\n"
                    if (complete) {
                        val sets = units(pictures.first()).take(2).joinToString(",") { java.util.Base64.getEncoder().encodeToString(it) }
                        body = body.replace(Regex("profile-space=[^\r]*"), "packetization-mode=1;sprop-parameter-sets=$sets")
                    }
                    (if (odd) "Content-Base: rtsp://$ip:554/livestream/base/\r\n" else "") + "Content-Type: application/sdp\r\nContent-Length: ${body.length}\r\n"
                }
                "SETUP" -> {
                    val wanted = lines.first { it.startsWith("Transport", true) }
                    if (onlyUdp && "client_port" !in wanted) { refuse(seq, "461 Unsupported Transport"); continue }
                    if (odd && target.endsWith("metadata")) { refuse(seq, "404 Not Found"); continue }
                    udpPort = Regex("client_port=(\\d+)").find(wanted)?.groupValues?.get(1)?.toInt() ?: 0
                    (if (udpPort > 0) "$wanted;server_port=6000-6001" else wanted) + "\r\nSession: 1234;timeout=${if (odd) 2 else 60}\r\n"
                }
                else -> "Session: 1234\r\n"
            }
            val answer = "RTSP/1.0 200 OK\r\n$seq\r\n$more\r\n$body"
            if (method == "PLAY") {
                thread(isDaemon = true) { runCatching { play(c, out, udpPort) } }
                if (odd) {
                    // The video begins before the answer, and goes on between its lines.
                    Thread.sleep(150)
                    synchronized(out) { out.write(answer.substringBefore("Session").toByteArray()) }
                    Thread.sleep(150)
                    synchronized(out) { out.write(("Session" + answer.substringAfter("Session")).toByteArray()) }
                    continue
                }
            }
            synchronized(out) { out.write(answer.toByteArray()) }
        }
    }

    private fun play(c: Socket, out: OutputStream, udpPort: Int) {
        val udp = if (udpPort > 0) java.net.DatagramSocket() else null
        var seq = 0
        var n = beginsWith
        while (!c.isClosed) {
            if (n == hangsUpAfter) return c.close()
            val units = units(pictures[n % pictures.size])
            for ((i, u) in units.withIndex()) {
                val parts = rtpParts(u, hevc)
                for ((k, p) in parts.withIndex()) {
                    val last = i == units.lastIndex && k == parts.lastIndex
                    val head = ByteBuffer.allocate(16).put('$'.code.toByte()).put(0).putShort((12 + p.size).toShort())
                        .put(0x80.toByte()).put((96 or (if (last) 0x80 else 0)).toByte()).putShort(seq++.toShort()).putInt(n * 6000).putInt(7)
                    if (udp != null) (head.array().drop(4).toByteArray() + p).let { udp.send(java.net.DatagramPacket(it, it.size, c.inetAddress, udpPort)) }
                    else synchronized(out) { out.write(head.array() + if (leaky && seq % 50 == 0) p.copyOf(p.size * 3 / 4) else p) }
                    // What belongs to others: a report (200) and ONVIF data (120), normally on channels of their own.
                    if (udp == null && (odd || last && n % 15 == 0)) for ((channel, type) in listOf(1 to 200, 2 to 120)) {
                        val other = ByteArray(28) { 1 }.also { it[0] = 0x80.toByte(); it[1] = type.toByte() }
                        synchronized(out) { out.write(byteArrayOf('$'.code.toByte(), if (odd) 0 else channel.toByte(), 0, 28) + other) }
                    }
                }
            }
            n++
            Thread.sleep(66)
        }
    }
}

/** Arguments: kind, address, folder with sub-folders of videos (file names yyyyMMdd_HHmmss...), JPEG folder or SQLite file. */
fun main(args: Array<String>) {
    val (kind, ip, folder) = args
    val files = File(folder).walkTopDown().filter { it.extension in setOf("mp4", "jpg") }.sortedBy { it.name }.map {
        FakeFile(it.parentFile.name, it.name, it.readBytes(), isEvent = it.parentFile.name == "event")
    }.toList()
    val extra = args.getOrNull(3)?.let(::File)
    val camera = when (kind) {
        "goplus" -> FakeGoPlus(ip, files, isNew = true)
        "icatch" -> FakeIcatch(ip, files)
        "icatch-whole" -> FakeIcatch(ip, files, partial = false)
        "ambarella" -> FakeAmba(ip, files)
        "jieli" -> FakeJieli(ip, files, mapOf(3 to h264Of(files.first { it.name.endsWith("mp4") }.content)))
        "jieli-jpeg" -> FakeJieli(ip, files, mapOf(2 to extra!!.listFiles()!!.sorted().map { it.readBytes() }))
        "allwinner" -> FakeAllwinner(ip, files, extra?.readBytes())
        "hisi" -> FakeHisi(ip, files, h264Of(files.first { it.name.endsWith("mp4") }.content))
        "hisi-complete" -> FakeHisi(ip, files, h264Of(files.first { it.name.endsWith("mp4") }.content), complete = true)
        "hisi-odd" -> FakeHisi(ip, files, h264Of(files.first { it.name.endsWith("mp4") }.content), odd = true)
        "hisi-leaky" -> FakeHisi(ip, files, h264Of(files.first { it.name.endsWith("mp4") }.content), leaky = true)
        "hisi-dead" -> FakeHisi(ip, files, listOf(byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 1, 1))) // never a key picture
        "hisi-hevc" -> FakeHisi(ip, files, picturesOf(extra!!.readBytes(), hevc = true), hevc = true)
        "hisi-raw" -> args.getOrNull(4).let { how -> FakeHisi(ip, files, picturesOf(extra!!.readBytes(), hevc = false), leaky = how == "leaky", hangsUpAfter = how?.toIntOrNull() ?: Int.MAX_VALUE, beginsWith = if (how == "late") 1 else 0) }
        else -> error("unknown kind $kind")
    }
    if (camera is FakeHisi) camera.numbered = true
    println("$kind on $ip:${camera.port} with ${files.size} files")
    var shown = 0
    while (true) {
        Thread.sleep(200)
        synchronized(camera.log) { while (shown < camera.log.size) println(camera.log[shown++]) }
    }
}
