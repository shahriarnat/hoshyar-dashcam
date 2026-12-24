package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.GrowingFile
import com.phanoos.hoshyardashcam.net.LocalBridge
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.random.Random

/**
 * GeneralPlus cameras ("GoPlus Cam"), usually at 192.168.25.1. Commands and files share one connection on
 * port 8081. A packet starts with the text GPSOCKET, then u16 type, u8 mode, u8 command and the data.
 * The camera sends a file from its beginning only, so videos go through a temporary file.
 */
class GoPlusCam(host: String) : SocketCam(host, PORT) {
    override val protocolId = "goplus"
    override val protocolName = "GoPlus"
    override val features = setOf(Feature.RECORD, Feature.PHOTO, Feature.TIME_SYNC, Feature.DELETE, Feature.THUMBNAILS, Feature.SD_INFO)

    /** The camera answered, but does not want to. */
    private class Refused(val code: Int) : IOException("camera error 0x%04X".format(code))

    /** Everything known about the camera's state: byte 0 = mode, byte 1 bit 0 = recording, ... */
    internal class Status(private val b: ByteArray) {
        val mode: Int get() = b.u8(0)
        val isRecording: Boolean get() = mode == RECORD && b.size > 1 && b.u8(1) and 1 != 0
        /** Newer cameras: live video over RTSP and more file types. */
        val isNew: Boolean get() = b.size > 2 && b.u8(2) and 0x80 != 0
        val sd: SdInfo? get() = if (b.size < 16) null else SdInfo(
            if (b.size >= 24 && b.u8(15) == 1) b.u32(20) * 1024 else null,
            if (b.size >= 24 && b.u8(15) == 1) b.u32(16) * 1024 else null,
            b.u8(15).toString(),
        )
    }

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var isNew = false
    @Volatile private var transferring = false
    @Volatile private var browsing = false
    private var recordAgain = false
    private val whole = WholeFile("goplus")

    private fun dropLink() {
        runCatching { socket?.close() }
        socket = null
        input = null
    }

    private fun connected(): Socket = socket?.takeIf { !it.isClosed } ?: open().also { s ->
        socket = s
        input = s.getInputStream().buffered(64 * 1024)
        // Introduce ourselves. The answer is a checksum that does not matter here; old cameras do not know this.
        try {
            exchange(0, 5, Random.nextBytes(4), 3000)
        } catch (_: Refused) {
        } catch (_: SocketTimeoutException) {
        }
    }

    private fun exchange(mode: Int, command: Int, data: ByteArray, timeoutMs: Int): ByteArray {
        val s = socket ?: throw IOException("not connected")
        s.soTimeout = timeoutMs
        s.getOutputStream().apply { write(request(mode, command, data)); flush() }
        return answer(mode, command)
    }

    private fun answer(mode: Int, command: Int): ByteArray {
        while (true) {
            val p = readPacket(input ?: throw IOException("not connected"))
            // Answers to earlier questions that nobody waited for are skipped.
            if (p.mode == mode && p.command == command) return p.data ?: throw Refused(p.error)
        }
    }

    /** Sends a command and returns the data of the answer; asks again for a while if the camera is busy. */
    private fun command(mode: Int, command: Int, data: ByteArray = ByteArray(0), timeoutMs: Int = 8000): ByteArray {
        connected()
        var tries = 0
        while (true) {
            try {
                return exchange(mode, command, data, if (probing) minOf(timeoutMs, 5000) else timeoutMs)
                    .also { note("$mode/$command", it.joinToString(" ", limit = 32) { b -> "%02x".format(b) }) }
            } catch (e: Refused) {
                note("$mode/$command", e.message.orEmpty())
                if (e.code != BUSY || ++tries > 5) throw e
                Thread.sleep(400)
            } catch (e: IOException) {
                dropLink() // it may be in the middle of an answer
                throw e
            }
        }
    }

    private fun status() = Status(command(0, 1).also { if (it.isEmpty()) throw IOException("empty status") })

    /** Any other mode ends the recording, so start it again when coming back. */
    private fun switchTo(mode: Int) {
        val before = status()
        if (before.mode == mode) return
        if (before.isRecording) recordAgain = true
        command(0, 0, byteArrayOf(mode.toByte()), 15_000)
        if (mode == RECORD && recordAgain) {
            recordAgain = false
            if (!status().isRecording) command(1, 0)
        }
    }

    override suspend fun probe(): DeviceInfo? {
        val s = askOrNull { status() } ?: return null
        isNew = s.isNew
        return DeviceInfo(protocolName, host, model = "GoPlus Dashcam")
    }

    override suspend fun onConnected() {
        bridge // a download that was interrupted may go on at once
    }

    /** Not while a download is under way: the camera can do only one of the two. */
    override suspend fun startLive() {
        if (whole.inUse) return
        whole.drop()
        ask {
            switchTo(RECORD)
            runCatching { command(0, 4) } // restart the stream
        }
    }

    override suspend fun liveSources(): List<LiveSource> {
        val rtsp = LiveSource("rtsp://$ip:8080/?action=stream", LiveType.RTSP)
        val http = LiveSource("http://$ip:8080/?action=stream", LiveType.MJPEG)
        return if (isNew) listOf(rtsp, http) else listOf(http, rtsp)
    }

    // ---------------- Files ----------------

    override suspend fun enterBrowse() {
        browsing = true
        ask { switchTo(PLAYBACK) }
    }

    override suspend fun exitBrowse() {
        browsing = false
        if (whole.inUse) return // back to recording when the download is done, see fetch()
        whole.drop()
        ask { switchTo(RECORD) }
    }

    /** In playback mode the camera does not record: go back as soon as the files are not needed any more. */
    private fun fetch(block: () -> Unit) = talk(20_000) {
        transferring = true
        try {
            block()
        } finally {
            transferring = false
            if (!browsing && !closed) runCatching { switchTo(RECORD) }
        }
    }

    override suspend fun listFiles(): List<CamFile> = ask(20_000) {
        switchTo(PLAYBACK)
        val count = command(3, 2).let { if (it.size >= 2) it.u16(0) else 0 }
        val found = LinkedHashMap<Int, Entry>()
        while (found.size < count) {
            // The first page, then always the page after the last file received.
            val from = found.keys.lastOrNull()
            val page = parsePage(command(3, 3, if (from == null) byteArrayOf(1, 0, 0) else byteArrayOf(0) + le16(from)))
            val before = found.size
            page.forEach { found.putIfAbsent(it.index, it) }
            if (found.size == before) break
        }
        found.values.mapNotNull { toFile(it, isNew, bridge) }.sortedByDescending { it.time }
    }

    override fun serve(path: String, reply: LocalBridge.Reply) {
        val index = path.substringAfter('/').substringBefore('/').toIntOrNull() ?: return reply.fail(404)
        if (path.startsWith("t/")) {
            if (transferring) return reply.fail(503) // a video is on its way: no picture now
            val picture = java.io.ByteArrayOutputStream()
            fetch { receive(4, index, { true }) { picture.write(it) } }
            return reply.data("image/jpeg", picture.toByteArray())
        }
        val f = whole.get(path) { sink, wanted -> fetch { receive(5, index, wanted) { sink.append(it, 0, it.size) } } }
        reply.file(if (isPhotoName(path)) "image/jpeg" else "application/octet-stream", f)
    }

    /** Fetches a file (command 5) or its thumbnail (4): pieces follow each other until an empty one. */
    private fun receive(command: Int, index: Int, wanted: () -> Boolean, sink: (ByteArray) -> Unit) {
        switchTo(PLAYBACK)
        var piece = command(3, command, le16(index), 15_000)
        try {
            while (piece.isNotEmpty()) {
                if (!wanted()) throw IOException("not needed any more")
                sink(piece)
                piece = answer(3, command)
            }
        } catch (e: IOException) {
            dropLink() // the only way to make the camera stop sending
            throw e
        }
    }

    override suspend fun delete(file: CamFile): Boolean = done { switchTo(PLAYBACK); command(3, 8, le16(file.path.toInt())) }

    // ---------------- Control ----------------

    override suspend fun isRecording(): Boolean? = askOrNull { status() }?.takeIf { it.mode == RECORD }?.isRecording

    /** The camera only knows "start or stop", so ask first what it is doing. */
    override suspend fun setRecording(on: Boolean): Boolean = done {
        switchTo(RECORD)
        if (status().isRecording != on) command(1, 0)
    }

    override suspend fun takePhoto(): Boolean = done {
        switchTo(CAPTURE)
        try {
            command(2, 0, timeoutMs = 15_000)
        } finally {
            switchTo(RECORD)
        }
    }

    override suspend fun syncTime(): Boolean = done { command(255, 0, clock(Calendar.getInstance())) }

    override suspend fun sdInfo(): SdInfo? = askOrNull { status().sd }

    override suspend fun heartbeat(): Boolean = transferring || askOrNull { status() } != null

    override fun onClose() {
        whole.drop()
        dropLink()
    }

    internal class Packet(val mode: Int, val command: Int, val data: ByteArray?, val error: Int)

    /** One file of the camera's list. [index] is the number in its name, and what the commands want. */
    internal class Entry(val letter: Char, val index: Int, val time: String, val kilobytes: Long)

    companion object {
        const val PORT = 8081
        private const val RECORD = 0
        private const val CAPTURE = 1
        private const val PLAYBACK = 2
        private const val BUSY = 0xFFFF
        private val MAGIC = "GPSOCKET".toByteArray()

        /** File types: letter in the list → start of the name and extension. */
        private val OLD_TYPES = types("A=MOVI,avi;J=PICT,jpg;L=LOCK,avi;S=SOSO,avi")
        private val NEW_TYPES = types(
            "A=MOVI,mov;J=PICT,jpg;L=LOCK,mov;S=SOSO,mov;V=MOVI,avi;K=LOCK,avi;O=SOSO,avi;T=LAPS,mov;P=PIR,mov;C=COMP,mov;" +
                "m=MOVI,mp4;l=LOCK,mp4;s=SOSO,mp4;t=LAPS,mp4",
        )

        private fun types(text: String) = text.split(';').associate { it[0] to it.substring(2).split(',').let { (name, ext) -> name to ext } }

        internal fun request(mode: Int, command: Int, data: ByteArray): ByteArray =
            MAGIC + byteArrayOf(1, 0, mode.toByte(), command.toByte()) + data

        internal fun readPacket(input: InputStream): Packet {
            val h = input.bytes(12)
            if (!h.copyOf(8).contentEquals(MAGIC)) throw IOException("not a GoPlus answer")
            val value = input.bytes(2).u16(0)
            return when (h.u16(8)) {
                2 -> Packet(h.u8(10), h.u8(11), input.bytes(value), 0)
                3 -> Packet(h.u8(10), h.u8(11), null, value)
                else -> throw IOException("unknown GoPlus answer ${h.u16(8)}")
            }
        }

        /** u8 count, then that many entries of the same size: letter, u16 number, 6 bytes time, u32 size in KB, ... */
        internal fun parsePage(data: ByteArray): List<Entry> {
            val count = if (data.isEmpty()) 0 else data.u8(0)
            if (count == 0) return emptyList()
            val size = (data.size - 1) / count
            if (size < 13) return emptyList()
            return (0 until count).map { i ->
                val at = 1 + i * size
                val time = "20" + (3..8).joinToString("") { "%02d".format(Locale.US, data.u8(at + it)) }
                Entry(data.u8(at).toChar(), data.u16(at + 1), time, data.u32(at + 9))
            }
        }

        internal fun toFile(e: Entry, isNew: Boolean, bridge: String): CamFile? {
            val (start, ext) = (if (isNew) NEW_TYPES else OLD_TYPES)[e.letter] ?: NEW_TYPES[e.letter] ?: return null
            val name = "%s_%s%04d.%s".format(Locale.US, e.time, start, e.index, ext)
            val event = start == "LOCK" || start == "SOSO"
            return CamFile(
                name = name, path = e.index.toString(),
                url = "${bridge}f/${e.index}/$name", thumbUrl = "${bridge}t/${e.index}/$name",
                size = e.kilobytes * 1024,
                time = runCatching { SimpleDateFormat("yyyyMMddHHmmss", Locale.US).parse(e.time)!!.time }.getOrDefault(0),
                category = when {
                    ext == "jpg" -> Category.PHOTO
                    event -> Category.EVENT
                    start == "LAPS" || start == "PIR" -> Category.PARKING
                    else -> Category.NORMAL
                },
                locked = event,
            )
        }

        internal fun clock(c: Calendar): ByteArray {
            val year = c.get(Calendar.YEAR)
            return "GPVENDOR".toByteArray() + byteArrayOf(0, 0) + le16(year) + byteArrayOf(
                (c.get(Calendar.MONTH) + 1).toByte(), c.get(Calendar.DAY_OF_MONTH).toByte(),
                c.get(Calendar.HOUR_OF_DAY).toByte(), c.get(Calendar.MINUTE).toByte(), c.get(Calendar.SECOND).toByte(),
            )
        }
    }
}
