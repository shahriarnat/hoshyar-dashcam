package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.Json
import com.phanoos.hoshyardashcam.net.LocalBridge
import com.phanoos.hoshyardashcam.net.Net
import com.phanoos.hoshyardashcam.net.TsWriter
import com.phanoos.hoshyardashcam.net.objects
import com.phanoos.hoshyardashcam.net.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/**
 * JieLi (AC54xx/AC57xx) cameras, usually at 192.168.1.1. Commands are JSON messages on port 3333, each with
 * a topic; files are plain HTTP on port 8080; live pictures come over a stream of JieLi's own, which the
 * local bridge turns into something the player understands.
 */
class JieliCam(host: String) : SocketCam(host, PORT) {
    override val protocolId = "jieli"
    override val protocolName = "JieLi"
    override val features = setOf(
        Feature.RECORD, Feature.PHOTO, Feature.SETTINGS, Feature.TIME_SYNC, Feature.FORMAT, Feature.DELETE, Feature.THUMBNAILS, Feature.SD_INFO,
    )

    private class Answer(val error: Int, val param: Map<String, Any?>)

    /** The command connection. The camera also sends messages nobody asked for, so a thread reads all of them. */
    private class Link(val socket: Socket) {
        private val lock = Object()
        private val answers = HashMap<String, Answer>()
        private var ended = false
        @Volatile var anyMessage = false
        @Volatile var lastHeard = System.nanoTime()

        init {
            thread(isDaemon = true, name = "jieli") {
                try {
                    val input = socket.getInputStream().buffered()
                    while (true) {
                        val (topic, json) = readMessage(input)
                        val o = Json.obj(json) ?: emptyMap()
                        @Suppress("UNCHECKED_CAST")
                        val a = Answer(o.str("errno")?.toIntOrNull() ?: 0, o["param"] as? Map<String, Any?> ?: emptyMap())
                        anyMessage = true
                        lastHeard = System.nanoTime()
                        synchronized(lock) { answers[topic] = a; lock.notifyAll() }
                    }
                } catch (_: Exception) {
                    // closed, by the camera or by us
                } finally {
                    runCatching { socket.close() }
                    synchronized(lock) { ended = true; lock.notifyAll() }
                }
            }
        }

        val isOpen: Boolean get() = synchronized(lock) { !ended }

        fun send(topic: String, op: String, param: Map<String, String>) {
            synchronized(lock) { answers.remove(topic) }
            socket.getOutputStream().apply { write(message(topic, op, param)); flush() }
        }

        fun await(topic: String, timeoutMs: Long): Answer = synchronized(lock) {
            val end = System.nanoTime() + timeoutMs * 1_000_000
            while (true) {
                answers.remove(topic)?.let { return it }
                if (ended) throw IOException("the camera hung up")
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) throw SocketTimeoutException("no answer to $topic")
                lock.wait(left)
            }
            @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
        }
    }

    @Volatile private var link: Link? = null
    private var description: Map<String, Any?> = emptyMap()
    private var keepAliveAnswered = false
    private var recordAgain = false

    @Volatile private var viewer = 0
    @Volatile private var liveSocket: java.io.Closeable? = null

    private fun connected(): Link = link?.takeIf { it.isOpen } ?: Link(open(readTimeoutMs = 0)).also { new ->
        link = new
        // The camera answers other topics only after this one.
        runCatching {
            new.send("APP_ACCESS", "PUT", mapOf("type" to "0", "ver" to "10000"))
            note("APP_ACCESS", "errno " + new.await("APP_ACCESS", 4000).error)
        }
    }

    /** Sends a command and waits for the answer to it. */
    private fun command(topic: String, param: Map<String, String>? = null, timeoutMs: Long = 5000): Answer {
        val l = connected()
        l.send(topic, if (param == null) "GET" else "PUT", param.orEmpty())
        val a = l.await(topic, timeoutMs)
        note(topic, "errno ${a.error} ${a.param}")
        return a
    }

    private fun must(topic: String, param: Map<String, String>? = null, timeoutMs: Long = 5000): Map<String, Any?> =
        command(topic, param, timeoutMs).let { if (it.error == 0) it.param else throw IOException("$topic: error ${it.error}") }

    override suspend fun probe(): DeviceInfo? {
        if (askOrNull { connected().anyMessage } != true) return null
        description = fetchJson("mnt/spiflash/res/dev_desc.txt").orEmpty()
        val product = askOrNull { must("PRODUCT_INFO", timeoutMs = 2000) }.orEmpty()
        val ssid = askOrNull { must("AP_SSID_INFO", timeoutMs = 2000) }?.str("ssid").orEmpty()
        return DeviceInfo(
            protocolName, host,
            model = product.str("model", "brand") ?: description.str("product_type") ?: ssid.ifEmpty { "JieLi Dashcam" },
            firmware = product.str("version") ?: description.str("firmware_version").orEmpty(),
            extra = if (ssid.isEmpty()) emptyMap() else mapOf("ssid" to ssid),
        )
    }

    private suspend fun fetchJson(path: String): Map<String, Any?>? = runCatching {
        val r = Net.get("http://$ip:$FILE_PORT/$path", if (probing) Net.probeClient else Net.client)
        note("/$path", "${r.code} ${r.body}")
        if (r.code in 200..299) Json.obj(r.body) else null
    }.getOrNull()

    // ---------------- Live ----------------

    override suspend fun liveSources(): List<LiveSource> {
        val jpeg = LiveSource("${bridge}front.mjpg", LiveType.MJPEG)
        val h264 = LiveSource("${bridge}front.ts", LiveType.HTTP)
        val out = ArrayList<LiveSource>()
        out += if (description.str("rts_type") == "1") listOf(h264, jpeg) else listOf(jpeg, h264)
        out += listOf("hd", "sd").map { LiveSource("rtsp://$ip:554/264_pcm_rt/XXX.$it", LiveType.RTSP) }
        if (description.str("behind_support") == "1") {
            if (isUdp) out += LiveSource("${bridge}rear.ts", LiveType.HTTP)
            out += LiveSource("rtsp://$ip:554/264_pcm_rt/rear.sd", LiveType.RTSP)
        }
        return out
    }

    private val isUdp get() = description.str("net_type") == "1"

    /** One viewer of the live picture: asks the camera for it, passes the pictures on and stops it at the end. */
    override fun serve(path: String, reply: LocalBridge.Reply) {
        val rear = path.startsWith("rear")
        val h264 = path.endsWith(".ts")
        val me = synchronized(this) { ++viewer }
        runCatching { liveSocket?.close() } // the one before, if it is still there
        val wanted = { viewer == me && !closed }
        if (reply.headOnly) return reply.data(if (h264) "video/mp2t" else JPEG_STREAM, ByteArray(0))
        val frames = Frames(rear)
        liveSocket = frames
        try {
            talk {
                must(
                    if (rear) "OPEN_PULL_RT_STREAM" else "OPEN_RT_STREAM",
                    mapOf("format" to if (h264) "1" else "0", "w" to if (h264) "1280" else "640", "h" to if (h264) "720" else "480", "fps" to "25"),
                    timeoutMs = 8000,
                )
            }
            var out: java.io.OutputStream? = null
            var ts: TsWriter? = null
            var clock = -1L
            var waitForKey = true
            while (wanted()) {
                val f = frames.next() ?: continue
                if (f.type != if (h264) H264 else JPEG) continue
                if (h264) {
                    val types = TsWriter.nalTypes(f.data)
                    val isKey = 5 in types || 7 in types
                    if (f.afterLoss) waitForKey = true
                    if (waitForKey && !isKey) continue
                    waitForKey = false
                    val to = out ?: reply.stream("video/mp2t").also { out = it; ts = TsWriter(it) }
                    // Own clock: the camera's may start anywhere and jump.
                    val t = System.nanoTime() / 1000
                    if (clock < 0) clock = t
                    ts!!.write(f.data, t - clock + 100_000, isKey)
                    to.flush()
                } else {
                    val to = out ?: reply.stream(JPEG_STREAM).also { out = it }
                    to.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.data.size}\r\n\r\n".toByteArray())
                    to.write(f.data)
                    to.write("\r\n".toByteArray())
                    to.flush()
                }
            }
        } finally {
            frames.close()
            // Another viewer may have started it anew already: then it must go on.
            if (viewer == me && !closed) runCatching {
                talk { command(if (rear) "CLOSE_PULL_RT_STREAM" else "CLOSE_RT_STREAM", mapOf("status" to "1"), 2000) }
            }
        }
    }

    /** Receives the pictures, over TCP (we connect) or UDP (the camera sends them to a fixed port of the phone). */
    private inner class Frames(rear: Boolean) : java.io.Closeable {
        private val udp = if (isUdp) DatagramSocket(if (rear) 2225 else 2224).apply { soTimeout = FRAME_WAIT_MS } else null
        private val tcp = if (udp == null) this@JieliCam.open(2229, FRAME_WAIT_MS) else null
        private val input = tcp?.getInputStream()?.buffered(64 * 1024)
        private val packet = DatagramPacket(ByteArray(256 * 1024), 256 * 1024)
        private val assembler = StreamAssembler()
        private val ready = ArrayDeque<StreamFrame>()

        init {
            if (tcp != null) Thread.sleep(500) // the camera needs a moment to notice the connection
        }

        /** The next picture; null for something else (sound). Throws when nothing comes any more. */
        fun next(): StreamFrame? {
            if (input != null) return readTcpFrame(input)
            while (ready.isEmpty()) {
                packet.length = packet.data.size
                udp!!.receive(packet)
                ready += assembler.add(packet.data, packet.length)
            }
            return ready.removeFirst()
        }

        override fun close() {
            runCatching { tcp?.close() }
            runCatching { udp?.close() }
        }
    }

    // ---------------- Files ----------------

    override suspend fun listFiles(): List<CamFile> {
        val out = LinkedHashMap<String, CamFile>()
        for ((topic, lens) in LISTS) {
            if (topic != LISTS[0].first && description.isNotEmpty() && lens == "rear" && description.str("behind_support") == "0") continue
            val answer = askOrNull(20_000) {
                var a = command(topic, mapOf("type" to "1"), 15_000)
                if (a.error == BUSY_RECORDING) { // some models list files only while they do not record
                    must("VIDEO_CTRL", mapOf("status" to "0"), 8000)
                    recordAgain = true
                    a = command(topic, mapOf("type" to "1"), 15_000)
                }
                a
            }
            if (answer == null || answer.error != 0) {
                if (topic == LISTS[0].first) throw IOException(if (answer == null) "no answer" else "error ${answer.error}")
                continue
            }
            val path = answer.param.str("path") ?: continue
            parseFileList(fetchJson(path.trimStart('/')).orEmpty(), "http://$ip:$FILE_PORT/", lens).forEach { out.putIfAbsent(it.path, it) }
        }
        return out.values.sortedByDescending { it.time }
    }

    override suspend fun exitBrowse() {
        if (recordAgain) setRecording(true)
        recordAgain = false
    }

    override suspend fun delete(file: CamFile): Boolean = done { must("FILES_DELETE", mapOf("path_0" to file.path)) }

    // ---------------- Control ----------------

    override suspend fun isRecording(): Boolean? = askOrNull { must("VIDEO_CTRL") }?.str("status")?.let { it == "1" }

    override suspend fun setRecording(on: Boolean): Boolean = done { must("VIDEO_CTRL", mapOf("status" to if (on) "1" else "0"), 8000) }

    override suspend fun takePhoto(): Boolean = done { must("PHOTO_CTRL", emptyMap(), 8000) }

    override suspend fun syncTime(): Boolean = done { must("DATE_TIME", mapOf("date" to now("yyyyMMddHHmmss"))) }

    override suspend fun formatSd(): Boolean = done { must("FORMAT", mapOf("frm" to "1"), 20_000) }

    override suspend fun sdInfo(): SdInfo? {
        val v = askOrNull { must("TF_CAP", timeoutMs = 3000) } ?: return null
        fun megabytes(key: String) = v.str(key)?.toLongOrNull()?.let { it * 1024 * 1024 }
        return SdInfo(megabytes("total"), megabytes("left"))
    }

    /** Each of these topics has one value; its name differs, so it is taken from the camera's answer. */
    override suspend fun settings(): List<CamSetting> = SETTINGS.mapNotNull { (topic, title, last) ->
        val param = askOrNull { must(topic, timeoutMs = 2000) } ?: return@mapNotNull null
        val (name, value) = param.entries.singleOrNull { it.value is String } ?: return@mapNotNull null
        CamSetting("$topic:$name", title, (0..last).map { SettingOption("$it", if (last == 1) ON_OFF[it] else "$it") }, value as String)
    }

    override suspend fun applySetting(key: String, value: String): Boolean =
        done { must(key.substringBefore(':'), mapOf(key.substringAfter(':') to value)) }

    override suspend fun heartbeat(): Boolean = withContext(Dispatchers.IO) {
        val answered = try {
            talk { command("CTP_KEEP_ALIVE", emptyMap(), 3000) }
            true
        } catch (_: IOException) {
            false
        }
        if (answered) keepAliveAnswered = true
        // Some cameras do not confirm it: then an open connection has to do.
        answered || (!keepAliveAnswered && link?.isOpen == true)
    }

    override fun onClose() {
        runCatching { liveSocket?.close() }
        runCatching { link?.socket?.close() }
    }

    /** One picture (or piece of sound) of the live stream. [afterLoss]: something before it did not arrive. */
    internal class StreamFrame(val type: Int, val data: ByteArray, val afterLoss: Boolean = false)

    /**
     * Puts pictures together from datagrams. A datagram holds one or more packets; a packet is a
     * 20-byte header (type, -, u16 length, u32 number of the picture, u32 size of the picture, u32 where this
     * piece belongs, u32 time) and a piece of the picture.
     */
    internal class StreamAssembler {
        private class Partial(val number: Long, val type: Int, size: Int) {
            val data = ByteArray(size)
            var missing = size
        }

        private val current = HashMap<Int, Partial>()
        private val lost = HashSet<Int>()

        fun add(datagram: ByteArray, length: Int): List<StreamFrame> {
            val out = ArrayList<StreamFrame>()
            var at = 0
            while (at + HEADER <= length) {
                val type = datagram.u8(at) and 0x7F
                val count = datagram.u16(at + 2)
                val number = datagram.u32(at + 4)
                val size = datagram.u32(at + 8)
                val offset = datagram.u32(at + 12)
                val from = at + HEADER
                at = from + count
                if (count == 0 || at > length || size !in 1..MAX_FRAME || offset + count > size) break
                var p = current[type]
                if (p == null || p.number != number) {
                    if (p != null && number < p.number && p.number - number < 1000) continue // late piece of an old picture
                    if (p != null && p.missing > 0) lost += type
                    p = Partial(number, type, size.toInt())
                    current[type] = p
                }
                if (p.missing <= 0 || p.data.size < offset + count) continue
                datagram.copyInto(p.data, offset.toInt(), from, from + count)
                p.missing -= count
                if (p.missing <= 0) out += StreamFrame(type, p.data, lost.remove(type))
            }
            return out
        }
    }

    companion object {
        const val PORT = 3333
        private const val FILE_PORT = 8080
        private const val HEADER = 20
        private const val MAX_FRAME = 2L * 1024 * 1024
        private const val FRAME_WAIT_MS = 6000
        private const val JPEG = 2
        private const val H264 = 3
        private const val BUSY_RECORDING = 8
        private const val JPEG_STREAM = "multipart/x-mixed-replace; boundary=frame"

        private val LISTS = listOf(
            "FORWARD_MEDIA_FILES_LIST" to null,
            "BEHIND_MEDIA_FILES_LIST" to "rear",
        )
        private val ON_OFF = listOf("Off", "On")

        /** Topic, title, highest value. Only topics whose values are plain on/off or a level. */
        private val SETTINGS = listOf(
            Triple("VIDEO_MIC", "Audio recording", 1),
            Triple("VIDEO_WDR", "WDR / HDR", 1),
            Triple("VIDEO_DATE", "Date stamp", 1),
            Triple("VIDEO_PAR_CAR", "Parking mode", 1),
            Triple("GRA_SEN", "G-sensor sensitivity", 3),
            Triple("BOARD_VOICE", "Startup sound", 1),
            Triple("KEY_VOICE", "Key sound", 1),
        )

        internal fun message(topic: String, op: String, param: Map<String, String>): ByteArray {
            val json = "{\"errno\":0,\"op\":\"$op\",\"param\":{" + param.entries.joinToString(",") { Json.quote(it.key) + ":" + Json.quote(it.value) } + "}}"
            val t = topic.toByteArray()
            val body = json.toByteArray()
            return "CTP:".toByteArray() + le16(t.size) + t + le32(body.size.toLong()) + body
        }

        /** The next message: its topic and its JSON text. */
        internal fun readMessage(input: InputStream): Pair<String, String> {
            if (String(input.bytes(4), Charsets.US_ASCII) != "CTP:") throw IOException("not a JieLi message")
            val topic = String(input.bytes(input.bytes(2).u16(0)))
            val size = input.bytes(4).u32(0)
            if (size > 5_000_000) throw IOException("message too long")
            return topic to String(input.bytes(size.toInt()))
        }

        /** Over TCP every picture comes in one piece, behind the same header. */
        internal fun readTcpFrame(input: InputStream): StreamFrame {
            val h = input.bytes(HEADER)
            val size = h.u32(8)
            if (size !in 1..MAX_FRAME) throw IOException("bad stream")
            val type = h.u8(0) and 0x7F
            return StreamFrame(if (type == 5) H264 else type, input.bytes(size.toInt()))
        }

        internal fun parseFileList(json: Map<String, Any?>, base: String, listLens: String?): List<CamFile> = json.objects("file_list").mapNotNull { f ->
            val path = f.str("f")?.trimStart('/') ?: return@mapNotNull null
            val name = path.substringAfterLast('/')
            val kind = f.str("y")
            if (!isMediaName(name) || kind == "0") return@mapNotNull null
            val category = when {
                isPhotoName(name) -> Category.PHOTO
                kind == "2" -> Category.EVENT
                kind == "3" || name.contains("T_") -> Category.PARKING
                else -> Category.NORMAL
            }
            CamFile(
                name = name, path = path, url = base + path,
                thumbUrl = if (isPhotoName(name)) base + path else null,
                size = f.str("s")?.toLongOrNull() ?: 0,
                time = f.str("t")?.let(::timeFromFileName)?.takeIf { it > 0 } ?: ((f.str("e")?.toLongOrNull() ?: 0) * 1000),
                category = category, locked = category == Category.EVENT,
                lens = when {
                    path.contains("rear", true) || path.contains("behind", true) -> "rear"
                    path.contains("inside", true) -> "inside"
                    else -> listLens
                },
            )
        }
    }
}
