package com.phanoos.hoshyardashcam.net

import okhttp3.Credentials
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest

/** One picture with 00 00 00 01 start codes. */
internal class Picture(val data: ByteArray, val timeUs: Long, val isKey: Boolean)

/**
 * Puts the pictures of an RTP video stream together. Whether it is H.264 or H.265 is told by the packets
 * themselves: some cameras describe one and mean the other, or leave out what a decoder has to know beforehand.
 */
internal class RtpPictures(private val clockUs: () -> Long = { System.nanoTime() / 1000 }) {
    /** Null until the stream has shown it. */
    var isHevc: Boolean? = null
        private set

    private val picture = ByteArrayOutputStream()
    private var hasImage = false
    private var hasKey = false
    private var inPiece = false
    private var broken = false
    private var waitForKey = true

    private var lastSeq = -1
    private var lastStamp = -1L
    private var finishedStamp = -1L

    /** The end mark is also set in the middle of pictures, so only a new time ends one. */
    private var marksLie = false

    private var startUs = -1L
    private var shownStamp = -1L
    private var shownUs = 0L

    /** Takes one RTP packet; gives the pictures that are complete with it. */
    fun add(p: ByteArray, size: Int = p.size): List<Picture> {
        if (size < 12 || p[0].toInt() and 0xC0 != 0x80) return emptyList()
        var from = 12 + 4 * (p[0].toInt() and 0x0F)
        if (p[0].toInt() and 0x10 != 0) {
            if (from + 4 > size) return emptyList()
            from += 4 + 4 * u16(p, from + 2)
        }
        val to = if (p[0].toInt() and 0x20 != 0) size - (p[size - 1].toInt() and 0xFF) else size
        // Some cameras leave the start code in.
        if (to - from > 4 && p[from].toInt() == 0 && p[from + 1].toInt() == 0) {
            if (p[from + 2].toInt() == 1) from += 3 else if (p[from + 2].toInt() == 0 && p[from + 3].toInt() == 1) from += 4
        }
        val seq = u16(p, 2)
        val stamp = (u16(p, 4).toLong() shl 16) or u16(p, 6).toLong()
        val out = ArrayList<Picture>(1)

        if (lastStamp >= 0 && stamp != lastStamp) finish(lastStamp)?.let(out::add)
        val lost = lastSeq >= 0 && seq != (lastSeq + 1 and 0xFFFF)
        lastSeq = seq
        lastStamp = stamp
        if (lost) broken = true

        // Too short for anything of use, but it had to be counted.
        if (to - from < 2) return out
        val hevc = isHevc ?: codecOf(p, from, to).also { isHevc = it } ?: return out
        val hadImage = hasImage
        if (hevc) takeHevc(p, from, to) else takeAvc(p, from, to)
        if (stamp == finishedStamp && hasImage && !hadImage) marksLie = true
        if (p[1].toInt() and 0x80 != 0 && !marksLie && !inPiece) {
            finish(stamp)?.let { out += it; finishedStamp = stamp }
        }
        return out
    }

    private fun takeAvc(p: ByteArray, from: Int, to: Int) {
        val head = p[from].toInt()
        when (head and 0x1F) {
            28 -> { // a part of a piece
                val part = p[from + 1].toInt()
                if (part and 0x80 != 0) begin((head and 0xE0 or (part and 0x1F)).toByte()) else if (!inPiece) broken = true
                picture.write(p, from + 2, to - from - 2)
                inPiece = part and 0x40 == 0
            }
            24 -> several(p, from + 1, to)
            in 1..23 -> whole(p, from, to)
        }
    }

    private fun takeHevc(p: ByteArray, from: Int, to: Int) {
        val head = p[from].toInt()
        when (head shr 1 and 0x3F) {
            49 -> if (to - from > 3) {
                val part = p[from + 2].toInt()
                if (part and 0x80 != 0) begin((head and 0x81 or (part and 0x3F shl 1)).toByte(), p[from + 1]) else if (!inPiece) broken = true
                picture.write(p, from + 3, to - from - 3)
                inPiece = part and 0x40 == 0
            }
            48 -> several(p, from + 2, to)
            in 0..47 -> whole(p, from, to)
        }
    }

    private fun several(p: ByteArray, from: Int, to: Int) {
        var at = from
        while (at + 2 < to) {
            val n = u16(p, at)
            if (n == 0 || at + 2 + n > to) break
            whole(p, at + 2, at + 2 + n)
            at += 2 + n
        }
    }

    private fun whole(p: ByteArray, from: Int, to: Int) {
        if (inPiece) broken = true // its end got lost
        inPiece = false
        begin(p[from])
        picture.write(p, from + 1, to - from - 1)
    }

    private fun begin(vararg head: Byte) {
        picture.write(START)
        picture.write(head)
        val type = typeOf(head[0], isHevc!!)
        if (isImage(type)) hasImage = true
        if (isKeyType(type)) hasKey = true
    }

    /** The picture collected so far. Descriptions without an image stay, for the image that follows. */
    private fun finish(stamp: Long): Picture? {
        if (!hasImage && !broken && picture.size() < MAX_WAITING) {
            // Descriptions can carry the image behind them in one piece.
            if (!hasKey || !holdsImage()) return null
        }
        val key = hasKey
        val ok = !broken && !inPiece
        val data = if (ok && (key || !waitForKey)) picture.toByteArray() else null
        picture.reset()
        hasImage = false
        hasKey = false
        inPiece = false
        broken = false
        if (!ok) waitForKey = true
        if (data == null) return null
        waitForKey = false
        return Picture(data, timeOf(stamp), key)
    }

    private fun holdsImage() = TsWriter.nalTypes(picture.toByteArray(), hevc = isHevc!!).any(::isImage)

    /** The camera's own steps between pictures, as long as they agree with the clock. */
    private fun timeOf(stamp: Long): Long {
        val now = clockUs()
        if (startUs < 0) startUs = now
        val arrived = now - startUs
        val step = (stamp - shownStamp and 0xFFFFFFFFL) * 100 / 9
        val planned = shownUs + step
        val time = if (shownStamp >= 0 && step in 1..1_000_000 && planned - arrived in -500_000..500_000) planned
        else if (shownStamp < 0) 0 else maxOf(arrived, shownUs + 1000)
        shownStamp = stamp
        shownUs = time
        return time
    }

    private fun isImage(type: Int) = if (isHevc!!) type < 32 else type in 1..5
    private fun isKeyType(type: Int) = if (isHevc!!) type in 16..21 || type == 33 else type == 5 || type == 7

    internal companion object {
        private val START = byteArrayOf(0, 0, 0, 1)
        private const val MAX_WAITING = 64 * 1024
        private val AVC_PROFILES = setOf(66, 77, 88, 100, 110, 122, 244, 44)

        private fun u16(p: ByteArray, at: Int) = (p[at].toInt() and 0xFF shl 8) or (p[at + 1].toInt() and 0xFF)
        private fun typeOf(head: Byte, hevc: Boolean) = if (hevc) head.toInt() shr 1 and 0x3F else head.toInt() and 0x1F

        /** Told by the packets that describe the stream (true: H.265); null for all others. */
        private fun codecOf(p: ByteArray, at: Int, to: Int): Boolean? {
            if (to - at < 3) return null
            val a = p[at].toInt() and 0xFF
            val b = p[at + 1].toInt() and 0xFF
            val c = p[at + 2].toInt() and 0xFF
            return when {
                b == 1 && (a == 0x40 || a == 0x42) -> true
                b == 1 && a == 0x62 && c and 0x80 != 0 && c and 0x3F in 32..33 -> true
                b == 1 && a == 0x60 && at + 5 < to && p[at + 4].toInt() in setOf(0x40, 0x42) -> true
                a and 0x9F == 7 && b in AVC_PROFILES -> false
                a and 0x9F == 28 && b and 0x9F == 0x87 && c in AVC_PROFILES -> false
                a and 0x9F == 24 && at + 3 < to && p[at + 3].toInt() and 0x9F == 7 -> false
                else -> null
            }
        }
    }
}

/**
 * Reads the video of an RTSP camera without trusting its description, for streams the player refuses.
 * [note] gets what is worth knowing about the stream, for Diagnostics.
 */
internal class RtspReader(
    address: String,
    account: Pair<String, String>?,
    private val tcpFirst: Boolean,
    private val note: (String) -> Unit = {},
) : Closeable {
    private class Refused(message: String) : IOException(message)
    private class Answer(val code: Int, val head: Map<String, List<String>>, val body: String) {
        fun first(name: String) = head[name]?.firstOrNull()
    }

    private val host: String
    private val port: Int
    private val url: String
    private val login: Pair<String, String>?

    init {
        val u = URI(address)
        // A login inside the address is not repeated in the requests.
        url = if (u.rawUserInfo == null) address else address.replaceFirst(u.rawUserInfo + "@", "")
        login = account ?: u.userInfo?.let { it.substringBefore(':') to it.substringAfter(':', "") }
        host = u.host ?: throw IOException("bad address")
        port = if (u.port > 0) u.port else 554
    }

    @Volatile private var closed = false
    @Volatile private var socket: Socket? = null
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var udpControl: DatagramSocket? = null
    private lateinit var input: InputStream
    private var seq = 0
    private var session = ""
    private var channel = 0
    private var challenge = ""
    private var keepAliveMs = 25_000L
    private var lastSign = 0L

    private var pictures = RtpPictures()
    private val ready = ArrayDeque<Picture>()
    private var packets = 0
    private val packet = ByteArray(64 * 1024)

    val isHevc get() = pictures.isHevc == true

    /** Connects and waits for the first picture; over TCP and UDP in turn. */
    fun open() {
        var first: IOException? = null
        for (tcp in listOf(tcpFirst, !tcpFirst)) {
            try {
                start(tcp)
                val end = System.nanoTime() + FIRST_PICTURE_MS * 1_000_000
                while (ready.isEmpty()) {
                    if (System.nanoTime() > end) throw IOException(if (packets == 0) "no video packets" else "no key picture in $packets packets")
                    receive()
                }
                note("Reading the stream directly: ${if (isHevc) "H.265" else "H.264"} over ${if (tcp) "TCP" else "UDP"}")
                return
            } catch (e: IOException) {
                note("Reading the stream directly over ${if (tcp) "TCP" else "UDP"} failed: ${e.message ?: e}")
                drop()
                if (closed) throw e
                first = first ?: e
            }
        }
        throw first!!
    }

    fun next(): Picture {
        while (ready.isEmpty()) receive()
        return ready.removeFirst()
    }

    override fun close() {
        closed = true
        runCatching { if (session.isNotEmpty()) send("TEARDOWN", url) }
        drop()
    }

    private fun drop() {
        runCatching { socket?.close() }
        runCatching { udp?.close() }
        runCatching { udpControl?.close() }
        udp = null
        udpControl = null
    }

    private fun start(tcp: Boolean) {
        if (closed) throw IOException("closed")
        seq = 0
        session = ""
        packets = 0
        pictures = RtpPictures()
        val s = Socket()
        socket = s
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), 6000)
        s.soTimeout = WAIT_MS
        input = s.getInputStream().buffered(64 * 1024)
        ask("OPTIONS", url)
        val described = must("DESCRIBE", url, "Accept: application/sdp")
        val base = described.first("content-base") ?: described.first("content-location") ?: url
        val track = videoTrack(described.body)
        val target = when {
            track == null || track == "*" -> base
            track.startsWith("rtsp://", true) -> track
            else -> base.trimEnd('/') + "/" + track
        }
        val way = if (tcp) "RTP/AVP/TCP;unicast;interleaved=0-1" else {
            val (a, b) = portPair()
            udp = a
            udpControl = b
            "RTP/AVP;unicast;client_port=${a.localPort}-${b.localPort}"
        }
        val setUp = must("SETUP", target, "Transport: $way")
        session = setUp.first("session")?.substringBefore(';')?.trim().orEmpty()
        Regex("timeout=(\\d+)").find(setUp.first("session").orEmpty())?.let { keepAliveMs = (it.groupValues[1].toLong() * 500).coerceIn(5_000, 25_000) }
        channel = Regex("interleaved=(\\d+)").find(setUp.first("transport").orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
        must("PLAY", url, "Range: npt=0.000-")
        lastSign = System.nanoTime()
    }

    private fun portPair(): Pair<DatagramSocket, DatagramSocket> {
        repeat(20) {
            val a = DatagramSocket()
            try {
                if (a.localPort % 2 == 0) return a.apply { soTimeout = WAIT_MS; receiveBufferSize = 1 shl 20 } to DatagramSocket(a.localPort + 1)
            } catch (_: IOException) {
            }
            a.close()
        }
        throw IOException("no free ports")
    }

    // ---------------- Requests ----------------

    private fun must(method: String, target: String, vararg more: String): Answer {
        val a = ask(method, target, *more)
        if (a.code != 200) throw Refused("$method: ${a.code}")
        return a
    }

    private fun ask(method: String, target: String, vararg more: String): Answer {
        send(method, target, *more)
        val a = answer()
        val wanted = a.head["www-authenticate"]
        if (a.code != 401 || login == null || wanted == null || challenge.isNotEmpty()) return a
        challenge = wanted.firstOrNull { it.startsWith("Digest", true) } ?: wanted.first()
        send(method, target, *more)
        return answer()
    }

    private fun send(method: String, target: String, vararg more: String) {
        val text = buildString {
            append("$method $target RTSP/1.0\r\nCSeq: ${++seq}\r\nUser-Agent: Player\r\n")
            if (session.isNotEmpty()) append("Session: $session\r\n")
            if (challenge.isNotEmpty()) append("Authorization: ${credentials(challenge, login!!, method, target)}\r\n")
            more.forEach { append(it).append("\r\n") }
            append("\r\n")
        }
        socket!!.getOutputStream().run { write(text.toByteArray()); flush() }
    }

    /** The next answer; video packets before it are taken as usual. */
    private fun answer(): Answer {
        while (true) message()?.let { return it }
    }

    /** Reads one video packet (null) or one message. */
    private fun message(): Answer? {
        var first = input.read()
        while (first == '\r'.code || first == '\n'.code) first = input.read()
        if (first < 0) throw IOException("the camera hung up")
        if (first == '$'.code) {
            val from = byte()
            val size = byte() shl 8 or byte()
            fill(packet, size)
            if (from == channel) take(size)
            return null
        }
        val lines = ArrayList<String>()
        var line = first.toChar() + line()
        while (line.isNotEmpty()) {
            lines += line
            if (lines.size > 200) throw IOException("not an RTSP answer")
            line = line()
        }
        val head = lines.drop(1).filter { ':' in it }.groupBy({ it.substringBefore(':').trim().lowercase() }, { it.substringAfter(':').trim() })
        val body = ByteArray((head["content-length"]?.first()?.toIntOrNull() ?: 0).coerceIn(0, 256 * 1024))
        fill(body, body.size)
        // A request of the camera itself has no code.
        val code = lines[0].takeIf { it.startsWith("RTSP/") }?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: return null
        return Answer(code, head, String(body))
    }

    private fun byte() = input.read().also { if (it < 0) throw IOException("the camera hung up") }

    private fun fill(to: ByteArray, size: Int) {
        var got = 0
        while (got < size) {
            val n = input.read(to, got, size - got)
            if (n < 0) throw IOException("the camera hung up")
            got += n
        }
    }

    private fun line(): String {
        val s = StringBuilder()
        while (true) {
            val c = byte()
            if (c == '\n'.code) return s.toString().trimEnd('\r')
            s.append(c.toChar())
            if (s.length > 16 * 1024) throw IOException("not an RTSP answer")
        }
    }

    // ---------------- Video ----------------

    private fun receive() {
        if (closed) throw IOException("closed")
        val now = System.nanoTime()
        if (now - lastSign > keepAliveMs * 1_000_000) {
            lastSign = now
            send("OPTIONS", url)
        }
        val u = udp
        try {
            if (u == null) {
                message()
            } else {
                while (input.available() > 0) message()
                val d = DatagramPacket(packet, packet.size)
                u.receive(d)
                take(d.length)
            }
        } catch (e: SocketTimeoutException) {
            throw IOException("no video for ${WAIT_MS / 1000} s", e)
        }
    }

    private fun take(size: Int) {
        // How the stream begins, to understand a camera that still shows nothing.
        if (packets++ < 6) note("Video packet $packets, $size bytes: " + packet.take(minOf(size, 28)).joinToString("") { "%02x".format(it) })
        ready += pictures.add(packet, size)
    }

    internal companion object {
        private const val WAIT_MS = 5000
        private const val FIRST_PICTURE_MS = 8000L

        /** Address of the video in a stream description. */
        fun videoTrack(sdp: String): String? {
            val lines = sdp.lines().map { it.trim() }
            val from = lines.indexOfFirst { it.startsWith("m=video") }
            if (from < 0) return null
            return lines.drop(from + 1).takeWhile { !it.startsWith("m=") }.firstOrNull { it.startsWith("a=control:") }?.substringAfter(':')?.trim()
        }

        fun credentials(challenge: String, login: Pair<String, String>, method: String, uri: String): String {
            val (user, pass) = login
            if (!challenge.startsWith("Digest", true)) {
                return Credentials.basic(user, pass)
            }
            fun value(name: String) = Regex("\\b$name=\"([^\"]*)\"").find(challenge)?.groupValues?.get(1).orEmpty()
            fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
            val realm = value("realm")
            val nonce = value("nonce")
            val a = md5("$user:$realm:$pass")
            val b = md5("$method:$uri")
            val qop = challenge.contains("qop", true)
            val answer = md5(if (qop) "$a:$nonce:00000001:0a4f113b:auth:$b" else "$a:$nonce:$b")
            return "Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", response=\"$answer\"" +
                if (qop) ", qop=auth, nc=00000001, cnonce=\"0a4f113b\"" else ""
        }
    }
}
