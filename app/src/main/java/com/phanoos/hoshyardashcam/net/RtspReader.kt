package com.phanoos.hoshyardashcam.net

import okhttp3.Credentials
import okio.ByteString.Companion.decodeBase64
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

/**
 * Reads the video of an RTSP camera without trusting its description, for streams the player refuses. Asks the camera
 * the same questions in the same order as ffmpeg, because that is what the apps made for these cameras are built on.
 * [note] gets what is worth knowing about the stream, for Diagnostics, and [onSdp] its description.
 */
internal class RtspReader(
    address: String,
    account: Pair<String, String>?,
    private val tcpFirst: Boolean,
    private val note: (String) -> Unit = {},
    private val onSdp: (String) -> Unit = {},
    /** Stops with [GoodEnough] when the description turns out to have all the player needs. */
    private val onlyIfNeeded: Boolean = false,
) : Closeable {
    class GoodEnough : IOException("the player can read this stream itself")

    /** No picture; the message says why. */
    class Failed(message: String, cause: Throwable? = null) : IOException(message, cause)

    private enum class Way(val text: String) { TCP("TCP"), TCP_VIDEO("TCP, video only"), UDP("UDP") }

    private class Answer(val status: String, val head: Map<String, List<String>>, val body: String) {
        val code = status.substringBefore(' ').toIntOrNull() ?: 0
        fun first(name: String) = head[name]?.firstOrNull()
    }

    /** A part of the stream, for example "video", with the numbers its packets have. */
    internal class Track(val kind: String, val types: List<Int>) {
        var address: String? = null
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

    /** The player interrupts its thread when it does not need the stream any more. */
    private val unwanted get() = closed || Thread.currentThread().isInterrupted

    @Volatile private var socket: Socket? = null
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var udpControl: DatagramSocket? = null
    private lateinit var input: InputStream

    /** Of a message that is still coming. */
    private val lines = ArrayList<String>()
    private var seq = 0
    private var session = ""
    private var challenge = ""

    /** What requests about the whole stream go to. */
    private var base = url
    private var tracks = emptyList<Track>()
    private var channel = 0

    /** Packets with these numbers are not video, whatever channel they come on. */
    private var otherTypes = emptySet<Int>()

    private var keepAlive = "OPTIONS"
    private var keepAliveMs = 25_000L
    private var lastSign = 0L

    /** What the camera has answered so far and how its video begins, to understand one that shows nothing. */
    private val told = ArrayList<String>()

    private var pictures = RtpPictures()
    private val ready = ArrayDeque<Picture>()
    private var packets = 0
    private val packet = ByteArray(64 * 1024)

    val isHevc get() = pictures.isHevc == true

    /** Connects and waits for the first picture, one way after the other. */
    fun open() {
        val reasons = LinkedHashMap<String, String>()
        for (way in if (tcpFirst) listOf(Way.TCP, Way.TCP_VIDEO, Way.UDP) else listOf(Way.UDP, Way.TCP, Way.TCP_VIDEO)) {
            if (way == Way.TCP_VIDEO && tracks.size < 2) continue
            try {
                start(way)
                awaitPicture(way)
                note("Reading the stream directly: ${if (isHevc) "H.265" else "H.264"} over ${way.text}" + details())
                return
            } catch (e: IOException) {
                hangUp()
                if (unwanted || e is GoodEnough) throw e
                val reason = e.message ?: e.toString()
                note("Reading the stream directly over ${way.text} failed after $packets video packets: $reason" + (e.cause?.let { " ($it)" } ?: "") + details())
                if (e is Failed) throw e
                reasons[way.text] = reason
            }
        }
        throw Failed(reasons.values.distinct().singleOrNull() ?: reasons.entries.joinToString("; ") { "${it.key}: ${it.value}" })
    }

    private fun details() = told.joinToString("") { "\n  $it" }

    private fun awaitPicture(way: Way) {
        val begin = System.nanoTime()
        while (ready.isEmpty()) {
            val ms = (System.nanoTime() - begin) / 1_000_000
            // Over TCP nothing gets lost: if the video comes, its next key picture will, too. Another way would not help.
            if (packets > 0 && way != Way.UDP) {
                if (ms > KEY_PICTURE_MS) throw Failed("video without a key picture")
            } else if (ms > FIRST_PICTURE_MS) throw IOException(if (packets == 0) "no video" else "video without a whole picture")
            receive()
        }
    }

    fun next(): Picture {
        val end = System.nanoTime() + NO_PICTURE_MS * 1_000_000
        while (ready.isEmpty()) {
            if (System.nanoTime() > end) throw IOException("no picture for ${NO_PICTURE_MS / 1000} s")
            receive()
        }
        return ready.removeFirst()
    }

    override fun close() {
        closed = true
        hangUp()
    }

    private fun hangUp() {
        runCatching { if (session.isNotEmpty()) send("TEARDOWN", base) }
        session = ""
        runCatching { socket?.close() }
        runCatching { udp?.close() }
        runCatching { udpControl?.close() }
        udp = null
        udpControl = null
    }

    // ---------------- The start of a stream ----------------

    private fun start(way: Way) {
        seq = 0
        challenge = ""
        base = url
        packets = 0
        lines.clear()
        told.clear()
        pictures = RtpPictures(lossy = way == Way.UDP)
        connect()
        keepAlive = if ("GET_PARAMETER" in ask("OPTIONS", url).first("public").orEmpty()) "GET_PARAMETER" else "OPTIONS"
        val described = ask("DESCRIBE", url, "Accept: application/sdp")
        // Another way would not change this answer.
        if (described.code != 200) throw Failed("DESCRIBE: ${described.status}")
        onSdp(described.body)
        if (onlyIfNeeded && isComplete(described.body)) throw GoodEnough()
        described.first("content-base")?.takeIf { it.startsWith("rtsp://", true) }?.let { base = it }
        setUp(described.body, way)
        try {
            must("PLAY", base, "Range: npt=0.000-")
        } catch (e: IOException) {
            // Some send the video and forget the answer.
            if (packets == 0) throw e
        }
        lastSign = System.nanoTime()
    }

    private fun connect() {
        val s = Socket()
        socket = s
        if (unwanted) throw IOException("closed")
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), WAIT_MS)
            s.soTimeout = SLICE_MS
        } catch (e: IOException) {
            throw Failed("no connection to $host:$port", e)
        }
        val raw = s.getInputStream()
        input = object : InputStream() {
            override fun read() = patiently { raw.read() }
            override fun read(b: ByteArray, off: Int, len: Int) = patiently { raw.read(b, off, len) }
            override fun available() = raw.available()
        }.buffered(64 * 1024)
    }

    /** Like ffmpeg, asks for everything there is, although only the video is read; [Way.TCP_VIDEO] and UDP leave out the rest. */
    private fun setUp(sdp: String, way: Way) {
        val listed = tracksIn(sdp)
        val video = listed.firstOrNull { it.kind == "video" } ?: Track("video", emptyList())
        tracks = if (video in listed) listed else listed + video
        otherTypes = tracks.filter { it.kind != "video" }.flatMap { it.types }.toSet() - video.types.toSet()
        for ((i, track) in tracks.withIndex()) {
            if (track !== video && way != Way.TCP) continue
            val transport = if (way != Way.UDP) "RTP/AVP/TCP;unicast;interleaved=${2 * i}-${2 * i + 1}" else {
                val (a, b) = portPair()
                udp = a
                udpControl = b
                "RTP/AVP;unicast;client_port=${a.localPort}-${b.localPort}"
            }
            val address = track.address?.takeIf { it != "*" }
            val target = if (address == null) base else if (address.startsWith("rtsp://", true)) address else base.trimEnd('/') + "/" + address
            val a = if (track === video) must("SETUP", target, "Transport: $transport") else ask("SETUP", target, "Transport: $transport")
            a.first("session")?.let { s ->
                // The first one counts, which is that of the video.
                if (session.isEmpty()) session = s.substringBefore(';').trim()
                Regex("timeout=(\\d+)").find(s)?.let { keepAliveMs = (it.groupValues[1].toLong() * 500).coerceIn(1_000, 25_000) }
            }
            if (track === video) channel = Regex("interleaved=(\\d+)").find(a.first("transport").orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: (2 * i)
        }
    }

    private fun portPair(): Pair<DatagramSocket, DatagramSocket> {
        repeat(20) {
            val a = DatagramSocket()
            try {
                if (a.localPort % 2 == 0) return a.apply { soTimeout = SLICE_MS; receiveBufferSize = 1 shl 20 } to DatagramSocket(a.localPort + 1)
            } catch (_: IOException) {
            }
            a.close()
        }
        throw IOException("no free ports")
    }

    // ---------------- Requests ----------------

    /** Waits for the camera, but not for long when nobody needs the stream any more. */
    private fun <T> patiently(read: () -> T): T {
        val end = System.nanoTime() + WAIT_MS * 1_000_000L
        while (true) {
            try {
                return read()
            } catch (e: SocketTimeoutException) {
                if (unwanted) throw IOException("closed", e)
                if (System.nanoTime() > end) throw e
            }
        }
    }

    private fun must(method: String, target: String, vararg more: String): Answer {
        val a = ask(method, target, *more)
        if (a.code != 200) throw IOException("$method: ${a.status}")
        return a
    }

    private fun ask(method: String, target: String, vararg more: String): Answer {
        fun once(): Answer {
            send(method, target, *more)
            val a = answer()
            told += "$method: ${a.status}" + listOf("public", "content-base", "transport", "session").mapNotNull { name -> a.first(name)?.let { "; $name: $it" } }.joinToString("")
            return a
        }
        try {
            val a = once()
            return if (learn(a)) once() else a
        } catch (e: SocketTimeoutException) {
            throw IOException("$method: no answer", e)
        } catch (e: IOException) {
            throw IOException("$method: ${e.message ?: e}", e)
        }
    }

    /** Whether the camera wants to see a login, and in another way than so far. */
    private fun learn(a: Answer): Boolean {
        val wanted = a.head["www-authenticate"]
        if (a.code != 401 || login == null || wanted == null) return false
        val new = wanted.firstOrNull { it.startsWith("Digest", true) } ?: wanted.first()
        return (new != challenge).also { challenge = new }
    }

    private fun send(method: String, target: String, vararg more: String) {
        val text = buildString {
            append("$method $target RTSP/1.0\r\n")
            more.forEach { append(it).append("\r\n") }
            append("CSeq: ${++seq}\r\nUser-Agent: Player\r\n")
            if (session.isNotEmpty()) append("Session: $session\r\n")
            if (challenge.isNotEmpty()) append("Authorization: ${credentials(challenge, login!!, method, target)}\r\n")
            append("\r\n")
        }
        socket!!.getOutputStream().run { write(text.toByteArray()); flush() }
    }

    /** The next answer; packets before it are taken as usual. */
    private fun answer(): Answer {
        val end = System.nanoTime() + WAIT_MS * 1_000_000L
        while (true) {
            message()?.let { return it }
            if (System.nanoTime() > end) throw SocketTimeoutException()
        }
    }

    /** Reads one packet or one line, and gives the message that is complete with it. Packets come even between its lines. */
    private fun message(): Answer? {
        val first = byte()
        if (first == '$'.code) {
            val from = byte()
            val size = byte() shl 8 or byte()
            fill(packet, size)
            if (from == channel || from == channel + 1) take(size)
            return null
        }
        val line = if (first == '\n'.code) "" else (first.toChar() + line()).trimEnd('\r')
        if (line.isNotEmpty()) {
            if (packets > 0 && lines.isEmpty() && "RTSP/" !in line) findVideo() else lines += line
            if (lines.size > 200) throw IOException("not an RTSP answer")
            return null
        }
        if (lines.isEmpty()) return null
        val top = lines[0]
        val head = lines.drop(1).filter { ':' in it }.groupBy({ it.substringBefore(':').trim().lowercase() }, { it.substringAfter(':').trim() })
        lines.clear()
        val body = ByteArray((head["content-length"]?.first()?.toIntOrNull() ?: 0).coerceIn(0, 256 * 1024))
        fill(body, body.size)
        // A request of the camera itself is no answer.
        return if (top.startsWith("RTSP/")) Answer(top.substringAfter(' ', ""), head, String(body)) else null
    }

    /**
     * Some bytes are missing, so that we are in the middle of something: cameras leave out the end of a packet when their
     * network is too slow for it. Goes on with the next packet of the video.
     */
    private fun findVideo() {
        pictures.lost()
        // The last five bytes: '$', the channel, two for the size and the first one of an RTP packet.
        var last = 0L
        repeat(1 shl 20) {
            last = (last shl 8 or byte().toLong()) and 0xFFFFFFFFFFL
            val size = (last shr 8 and 0xFFFF).toInt()
            if (last shr 24 == ('$'.code.toLong() shl 8 or channel.toLong()) && last and 0xC0 == 0x80L && size >= 12) {
                packet[0] = last.toByte()
                fill(packet, size, 1)
                return take(size)
            }
        }
        throw IOException("lost the thread")
    }

    private fun byte() = input.read().also { if (it < 0) throw IOException("the camera hung up") }

    private fun fill(to: ByteArray, size: Int, from: Int = 0) {
        var got = from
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
            if (c == '\n'.code) return s.toString()
            s.append(c.toChar())
            if (s.length > 16 * 1024) throw IOException("not an RTSP answer")
        }
    }

    // ---------------- Video ----------------

    /** Reads what comes next, a packet or a message. */
    private fun receive() {
        if (unwanted) throw IOException("closed")
        val now = System.nanoTime()
        if (now - lastSign > keepAliveMs * 1_000_000) {
            lastSign = now
            send(keepAlive, base)
        }
        val u = udp
        try {
            if (u == null) {
                message()?.let(::learn)
            } else {
                while (input.available() > 0) message()?.let(::learn)
                val d = DatagramPacket(packet, packet.size)
                patiently { u.receive(d) }
                take(d.length)
            }
        } catch (e: SocketTimeoutException) {
            throw IOException("no video for ${WAIT_MS / 1000} s", e)
        }
    }

    private fun take(size: Int) {
        if (size < 12) return
        val type = packet[1].toInt() and 0x7F
        // Reports about the stream (72 to 76) and what belongs to other tracks can come on the same channel.
        if (type in 72..76 || type in otherTypes) return
        if (packets++ < 6) told += "Video packet $packets, $size bytes: " + packet.take(minOf(size, 28)).joinToString("") { "%02x".format(it) }
        ready += pictures.add(packet, size)
    }

    internal companion object {
        /** How long the camera may be silent, and how often to look whether that still matters. */
        private const val WAIT_MS = 5000
        private const val SLICE_MS = 500
        private const val FIRST_PICTURE_MS = 8000L
        private const val KEY_PICTURE_MS = 20_000L
        private const val NO_PICTURE_MS = 15_000L

        /** The parts of the stream that a description lists. */
        fun tracksIn(sdp: String): List<Track> {
            val out = ArrayList<Track>()
            for (line in sdp.lines().map { it.trim() }) {
                if (line.startsWith("m=")) line.drop(2).split(' ').let { w -> out += Track(w[0], w.drop(3).mapNotNull { it.toIntOrNull() }) }
                if (line.startsWith("a=control:")) out.lastOrNull()?.address = line.substringAfter(':').trim()
            }
            return out
        }

        /** Whether a description tells all the player wants to know about the video in advance. */
        fun isComplete(sdp: String): Boolean {
            val video = sdp.lines().map { it.trim() }.dropWhile { !it.startsWith("m=video") }.drop(1).takeWhile { !it.startsWith("m=") }
            val about = video.firstOrNull { it.startsWith("a=fmtp:") }.orEmpty()
            /** Types of the pieces under a name. Some cameras write anything there. */
            fun types(name: String, hevc: Boolean) = Regex("[ ;]$name=([^; ]+)").find(about)?.groupValues?.get(1).orEmpty().split(',').map {
                val head = it.decodeBase64()?.takeIf { piece -> piece.size > 2 }?.get(0)?.toInt() ?: -1
                if (hevc) head shr 1 and 0x3F else head and 0x1F
            }
            return when (video.firstOrNull { it.startsWith("a=rtpmap:") }?.substringAfter(' ')?.substringBefore('/')?.uppercase()) {
                null -> false
                "H264" -> types("sprop-parameter-sets", false) == listOf(7, 8)
                "H265" -> types("sprop-vps", true) + types("sprop-sps", true) + types("sprop-pps", true) == listOf(32, 33, 34)
                else -> true // nothing that could be read here
            }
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
