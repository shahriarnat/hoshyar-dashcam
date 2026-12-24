package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.LocalBridge
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.Locale
import kotlin.concurrent.thread

/**
 * iCatch cameras, usually at 192.168.1.1. They speak PTP/IP, the standard of digital cameras (ISO 15740)
 * on port 15740: numbered operations on one connection, events of the camera on a second one.
 */
class IcatchCam(host: String) : SocketCam(host, PORT) {
    override val protocolId = "icatch"
    override val protocolName = "iCatch"
    override val features = setOf(
        Feature.RECORD, Feature.PHOTO, Feature.TIME_SYNC, Feature.FORMAT, Feature.DELETE, Feature.THUMBNAILS, Feature.SD_INFO,
    )

    private class Refused(val code: Int) : IOException("camera error 0x%04X".format(code))

    private var commands: Socket? = null
    private var input: InputStream? = null
    private var events: Socket? = null
    private var transaction = 0L
    private var recording = 0L
    private var partial = true
    private val whole = WholeFile("icatch")

    private fun dropLink() {
        runCatching { commands?.close() }
        runCatching { events?.close() }
        commands = null
        events = null
        input = null
    }

    private fun connected(): Socket = commands?.takeIf { !it.isClosed } ?: run {
        dropLink()
        try {
            val c = open(readTimeoutMs = 5000).also { commands = it }
            val i = c.getInputStream().buffered(64 * 1024).also { input = it }
            send(c, INIT_COMMAND, GUID + "Hoshyar Dashcam\u0000".toByteArray(Charsets.UTF_16LE) + le32(0x00010000))
            val ack = readPacket(i)
            if (ack.type != INIT_COMMAND_ACK) throw IOException("camera refused the connection")
            val e = open(readTimeoutMs = 5000).also { events = it }
            send(e, INIT_EVENT, ack.data.copyOf(4))
            val fromCamera = e.getInputStream().buffered()
            if (readPacket(fromCamera).type != INIT_EVENT_ACK) throw IOException("camera refused the event connection")
            listenForEvents(e, fromCamera)
            transaction = 0
            try {
                operation(OPEN_SESSION, 1)
            } catch (r: Refused) {
                if (r.code != SESSION_ALREADY_OPEN) throw r
            }
            c
        } catch (e: IOException) {
            dropLink()
            throw e
        }
    }

    /** The events themselves are not used, but the camera checks from time to time whether we are still there. */
    private fun listenForEvents(s: Socket, from: InputStream) {
        s.soTimeout = 0
        thread(isDaemon = true, name = "icatch-events") {
            runCatching { while (true) if (readPacket(from).type == PROBE_REQUEST) send(s, PROBE_RESPONSE, ByteArray(0)) }
        }
    }

    private fun send(s: Socket, type: Int, data: ByteArray) =
        s.getOutputStream().run { write(packet(type, data)); flush() }

    /** Runs one operation on the open connection; [sink] gets the data the camera sends. Returns the answer's numbers. */
    private fun operation(code: Int, vararg params: Long, data: ByteArray? = null, timeoutMs: Int = 8000, sink: ((ByteArray) -> Unit)? = null): List<Long> {
        val s = commands ?: throw IOException("not connected")
        s.soTimeout = if (probing) minOf(timeoutMs, 5000) else timeoutMs
        val id = if (code == OPEN_SESSION) 0 else ++transaction
        send(s, OPERATION, le32(if (data != null) 2 else 1) + le16(code) + le32(id) + params.fold(ByteArray(0)) { a, p -> a + le32(p) })
        if (data != null) {
            send(s, START_DATA, le32(id) + le32(data.size.toLong()) + le32(0))
            send(s, END_DATA, le32(id) + data)
        }
        while (true) {
            val p = readPacket(input!!)
            when (p.type) {
                DATA, END_DATA -> if (p.data.size > 4) sink?.invoke(p.data.copyOfRange(4, p.data.size))
                PROBE_REQUEST -> send(s, PROBE_RESPONSE, ByteArray(0))
                RESPONSE -> if (p.data.u32(2) == id) {
                    val answer = p.data.u16(0)
                    if (answer != OK) throw Refused(answer)
                    return (6..p.data.size - 4 step 4).map { p.data.u32(it) }
                }
            }
        }
    }

    /** [operation] with connecting first and closing the connection when it is in an unknown state. */
    private fun run(code: Int, vararg params: Long, data: ByteArray? = null, timeoutMs: Int = 8000, sink: ((ByteArray) -> Unit)? = null): List<Long> {
        connected()
        val what = "0x%04X".format(code)
        try {
            return operation(code, *params, data = data, timeoutMs = timeoutMs, sink = sink).also { note(what, "ok $it") }
        } catch (e: Refused) {
            note(what, e.message.orEmpty())
            throw e
        } catch (e: IOException) {
            dropLink()
            throw e
        }
    }

    private fun fetch(code: Int, vararg params: Long, timeoutMs: Int = 8000): ByteArray {
        val out = ByteArrayOutputStream()
        run(code, *params, timeoutMs = timeoutMs) { out.write(it) }
        return out.toByteArray()
    }

    override suspend fun probe(): DeviceInfo? {
        val info = askOrNull { fetch(GET_DEVICE_INFO) } ?: return null
        val (maker, model, version) = parseDeviceInfo(info)
        partial = supports(info, GET_PARTIAL_OBJECT)
        return DeviceInfo(protocolName, host, model = model.ifEmpty { maker.ifEmpty { "iCatch Dashcam" } }, firmware = version)
    }

    override suspend fun onConnected() {
        bridge // a download that was interrupted may go on at once
    }

    override suspend fun liveSources(): List<LiveSource> = listOf(
        "H264?W=1280&H=720&BR=3000000&FPS=25", "H264?W=960&H=536&BR=3000000&FPS=25", "H264?W=640&H=360&BR=2000000&FPS=25",
        "MJPG?W=640&H=360&BR=3000000&FPS=15",
    ).map { LiveSource("rtsp://$ip/$it", LiveType.RTSP) }

    // ---------------- Files ----------------

    override suspend fun listFiles(): List<CamFile> {
        val handles = ask(20_000) { fetch(GET_OBJECT_HANDLES, ALL, 0, 0, timeoutMs = 20_000) }
        val count = if (handles.size < 4) 0 else minOf(handles.u32(0), (handles.size - 4) / 4L).toInt()
        val objects = LinkedHashMap<Long, ObjectInfo>()
        // One question per file; other requests (a thumbnail, the keep-alive) may come in between.
        for (n in 0 until count) {
            val handle = handles.u32(4 + 4 * n)
            val info = try {
                ask { fetch(GET_OBJECT_INFO, handle) }
            } catch (_: Refused) {
                continue // deleted meanwhile, e.g. by loop recording
            }
            parseObjectInfo(info)?.let { objects[handle] = it }
        }
        return objects.mapNotNull { (handle, o) -> toFile(handle, o, objects[o.parent]?.name.orEmpty(), bridge) }.sortedByDescending { it.time }
    }

    override fun serve(path: String, reply: LocalBridge.Reply) {
        val parts = path.split('/')
        val handle = parts.getOrNull(1)?.toLongOrNull() ?: return reply.fail(404)
        if (parts[0] == "t") return reply.data("image/jpeg", talk(20_000) { fetch(GET_THUMB, handle) })
        val size = parts.getOrNull(2)?.toLongOrNull() ?: return reply.fail(404)
        val type = if (isPhotoName(path)) "image/jpeg" else "application/octet-stream"
        if (partial) return reply.file(type, size) { from, count, out ->
            var at = from
            while (at < from + count) {
                val piece = talk(20_000) { fetch(GET_PARTIAL_OBJECT, handle, at, minOf(PIECE, from + count - at), timeoutMs = 15_000) }
                if (piece.isEmpty()) throw IOException("the camera sent nothing")
                out.write(piece)
                out.flush()
                at += piece.size
            }
        }
        reply.file(type, whole.get(path) { sink, wanted ->
            talk(20_000) {
                run(GET_OBJECT, handle, timeoutMs = 15_000) {
                    if (!wanted()) throw IOException("not needed any more")
                    sink.append(it, 0, it.size)
                }
            }
        })
    }

    override suspend fun delete(file: CamFile): Boolean = done { run(DELETE_OBJECT, file.path.toLong(), 0) }

    // ---------------- Control ----------------

    /** The camera does not say whether it records; "busy" when starting means that it does already. */
    override suspend fun setRecording(on: Boolean): Boolean = done {
        if (on) try {
            run(INITIATE_OPEN_CAPTURE, 0, 0)
            recording = transaction
        } catch (e: Refused) {
            if (e.code != DEVICE_BUSY) throw e
        } else {
            run(TERMINATE_OPEN_CAPTURE, recording)
            recording = 0
        }
    }

    override suspend fun takePhoto(): Boolean = done { run(INITIATE_CAPTURE, 0, 0, timeoutMs = 15_000) }

    override suspend fun syncTime(): Boolean = done { run(SET_PROPERTY, DATE_TIME, data = ptpString(now("yyyyMMdd'T'HHmmss") + ".0")) }

    private fun storages(): List<Long> = fetch(GET_STORAGE_IDS).let { b ->
        if (b.size < 4) emptyList() else (0 until minOf(b.u32(0), (b.size - 4) / 4L).toInt()).map { b.u32(4 + 4 * it) }
    }

    override suspend fun formatSd(): Boolean = done { storages().ifEmpty { throw IOException("no card") }.forEach { run(FORMAT_STORE, it, 0, timeoutMs = 30_000) } }

    override suspend fun sdInfo(): SdInfo? = askOrNull {
        val b = fetch(GET_STORAGE_INFO, storages().firstOrNull() ?: return@askOrNull null)
        if (b.size < 22) null else SdInfo(b.u64(6), b.u64(14))
    }

    override suspend fun heartbeat(): Boolean = askOrNull { storages() } != null

    override fun onClose() {
        whole.drop()
        // Without a good-bye some cameras refuse the next connection for a while.
        commands?.let { s -> runCatching { send(s, OPERATION, le32(1) + le16(CLOSE_SESSION) + le32(transaction + 1)) } }
        dropLink()
    }

    internal class Packet(val type: Int, val data: ByteArray)

    internal class ObjectInfo(val name: String, val format: Int, val isProtected: Boolean, val size: Long, val parent: Long, val date: String)

    companion object {
        const val PORT = 15740
        private const val PIECE = 1024 * 1024L
        private const val ALL = 0xFFFFFFFFL
        private val GUID = "HoshyarDashcam\u0000\u0001".toByteArray(Charsets.ISO_8859_1)

        // Packet types
        private const val INIT_COMMAND = 1
        private const val INIT_COMMAND_ACK = 2
        private const val INIT_EVENT = 3
        private const val INIT_EVENT_ACK = 4
        private const val OPERATION = 6
        private const val RESPONSE = 7
        private const val START_DATA = 9
        private const val DATA = 10
        private const val END_DATA = 12
        private const val PROBE_REQUEST = 13
        private const val PROBE_RESPONSE = 14

        // Operations
        private const val GET_DEVICE_INFO = 0x1001
        private const val OPEN_SESSION = 0x1002
        private const val CLOSE_SESSION = 0x1003
        private const val GET_STORAGE_IDS = 0x1004
        private const val GET_STORAGE_INFO = 0x1005
        private const val GET_OBJECT_HANDLES = 0x1007
        private const val GET_OBJECT_INFO = 0x1008
        private const val GET_OBJECT = 0x1009
        private const val GET_THUMB = 0x100A
        private const val DELETE_OBJECT = 0x100B
        private const val INITIATE_CAPTURE = 0x100E
        private const val FORMAT_STORE = 0x100F
        private const val SET_PROPERTY = 0x1016
        private const val TERMINATE_OPEN_CAPTURE = 0x1018
        private const val GET_PARTIAL_OBJECT = 0x101B
        private const val INITIATE_OPEN_CAPTURE = 0x101C
        private const val DATE_TIME = 0x5011L

        // Answers
        private const val OK = 0x2001
        private const val DEVICE_BUSY = 0x2019
        private const val SESSION_ALREADY_OPEN = 0x201E

        internal fun packet(type: Int, data: ByteArray): ByteArray = le32(8L + data.size) + le32(type.toLong()) + data

        internal fun readPacket(input: InputStream): Packet {
            val h = input.bytes(8)
            val size = h.u32(0) - 8
            if (size !in 0..64L * 1024 * 1024) throw IOException("not a PTP answer")
            return Packet(h.u32(4).toInt(), input.bytes(size.toInt()))
        }

        /** Text in PTP: u8 number of characters including the closing zero, then UTF-16. */
        internal fun ptpString(s: String): ByteArray = byteArrayOf((s.length + 1).toByte()) + (s + "\u0000").toByteArray(Charsets.UTF_16LE)

        /** The text at [at] and the position behind it. */
        internal fun readString(b: ByteArray, at: Int): Pair<String, Int> {
            if (at >= b.size) return "" to at
            val end = minOf(b.size, at + 1 + b.u8(at) * 2)
            return String(b, at + 1, end - at - 1, Charsets.UTF_16LE).substringBefore('\u0000') to end
        }

        /** The device information lists all operations; true as well if that list cannot be read. */
        internal fun supports(b: ByteArray, operation: Int): Boolean = runCatching {
            val at = readString(b, 8).second + 2
            val count = b.u32(at).toInt()
            count == 0 || (0 until count).any { b.u16(at + 4 + 2 * it) == operation }
        }.getOrDefault(true)

        /** Maker, model and firmware. */
        internal fun parseDeviceInfo(b: ByteArray): Triple<String, String, String> = runCatching {
            var at = readString(b, 8).second + 2
            repeat(5) { at += 4 + b.u32(at).toInt() * 2 } // lists of supported operations, events, ...
            val (maker, a1) = readString(b, at)
            val (model, a2) = readString(b, a1)
            Triple(maker, model, readString(b, a2).first)
        }.getOrDefault(Triple("", "", ""))

        internal fun parseObjectInfo(b: ByteArray): ObjectInfo? {
            if (b.size < 53) return null
            val (name, next) = readString(b, 52)
            return ObjectInfo(name, b.u16(4), b.u16(6) != 0, b.u32(8), b.u32(38), readString(b, next).first)
        }

        internal fun toFile(handle: Long, o: ObjectInfo, folder: String, bridge: String): CamFile? {
            if (!isMediaName(o.name)) return null
            val category = categoryFromPath("/$folder/${o.name}", o.name).let { if (it == Category.NORMAL && o.isProtected) Category.EVENT else it }
            val escaped = o.name.replace(Regex("[^A-Za-z0-9._-]")) { "%%%02X".format(Locale.US, it.value[0].code and 0xFF) }
            return CamFile(
                name = o.name, path = handle.toString(),
                url = "${bridge}f/$handle/${o.size}/$escaped", thumbUrl = "${bridge}t/$handle/$escaped",
                size = o.size,
                time = timeFromFileName(o.name).takeIf { it > 0 } ?: timeFromFileName(o.date.replace("T", "")),
                category = category, locked = o.isProtected || category == Category.EVENT,
                lens = lensFromName(o.name),
            )
        }
    }
}
