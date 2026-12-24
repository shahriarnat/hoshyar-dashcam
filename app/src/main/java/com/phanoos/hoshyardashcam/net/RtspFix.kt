package com.phanoos.hoshyardashcam.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Connections for the RTSP player that correct the description of the stream (SDP) on its way in. Some cameras
 * (HiSilicon among them) leave values empty, such as the name of the stream ("s="), and the player refuses those.
 */
class RtspSockets(private val onSdp: (String) -> Unit) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket() {
        private val fixed by lazy { SdpFixingStream(super.getInputStream(), onSdp) }
        override fun getInputStream(): InputStream = fixed
    }

    private fun connected(to: InetSocketAddress, from: InetSocketAddress? = null): Socket = createSocket().apply {
        try {
            from?.let(::bind)
            connect(to, CONNECT_MS)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun createSocket(host: String, port: Int) = connected(InetSocketAddress(host, port))
    override fun createSocket(host: InetAddress, port: Int) = connected(InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) =
        connected(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int) =
        connected(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    private companion object {
        const val CONNECT_MS = 6000
    }
}

/** Passes everything on unchanged (also video packets between the messages), except for SDP answers. */
internal class SdpFixingStream(source: InputStream, private val onSdp: (String) -> Unit) : InputStream() {
    private val input = source.buffered(64 * 1024)
    private var ready = ByteArray(0)
    private var at = 0

    /** Bytes that go through without a look at them. */
    private var untouched = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (at == ready.size && untouched == 0L && !next()) return -1
        if (at < ready.size) {
            val n = minOf(len, ready.size - at)
            ready.copyInto(b, off, at, at + n)
            at += n
            return n
        }
        val n = input.read(b, off, minOf(len.toLong(), untouched).toInt())
        if (n > 0) untouched -= n
        return n
    }

    override fun available(): Int = if (at < ready.size) ready.size - at else minOf(input.available().toLong(), untouched).toInt()

    override fun close() = input.close()

    /** Reads the start of the next packet or message. */
    private fun next(): Boolean {
        val first = input.read()
        if (first < 0) return false
        val out = ByteArrayOutputStream()
        out.write(first)
        at = 0
        if (first == '$'.code) {
            // A video packet: channel, then its length in two bytes.
            repeat(3) { input.read().let { if (it >= 0) out.write(it) } }
            ready = out.toByteArray()
            if (ready.size == 4) untouched = (ready[2].toLong() and 0xFF shl 8) or (ready[3].toLong() and 0xFF)
            return true
        }
        // Lines up to an empty one.
        var lineLength = if (first == '\n'.code || first == '\r'.code) 0 else 1
        while (true) {
            val c = input.read()
            if (c < 0) break
            out.write(c)
            if (c == '\n'.code) { if (lineLength == 0) break else lineLength = 0 } else if (c != '\r'.code) lineLength++
            if (out.size() > MAX_HEAD) {
                untouched = Long.MAX_VALUE // not RTSP at all
                break
            }
        }
        ready = out.toByteArray()
        if (untouched > 0) return true
        val head = String(ready, Charsets.ISO_8859_1)
        val size = LENGTH.find(head)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        if (size !in 1..MAX_SDP || !SDP.containsMatchIn(head)) {
            untouched = size
            return true
        }
        val body = ByteArray(size.toInt())
        var got = 0
        while (got < body.size) {
            val n = input.read(body, got, body.size - got)
            if (n < 0) break
            got += n
        }
        val sdp = String(body, 0, got, Charsets.UTF_8)
        onSdp(sdp)
        val fixed = fixSdp(sdp).toByteArray()
        ready = LENGTH.replace(head) { "\nContent-Length: ${fixed.size}" }.toByteArray(Charsets.ISO_8859_1) + fixed
        return true
    }

    private companion object {
        const val MAX_HEAD = 64 * 1024
        const val MAX_SDP = 256 * 1024L
        val LENGTH = Regex("\\nContent-Length[ \\t]*:[ \\t]*(\\d+)", RegexOption.IGNORE_CASE)
        val SDP = Regex("\\nContent-Type[ \\t]*:[ \\t]*application/sdp", RegexOption.IGNORE_CASE)
    }
}

/** Fills in what must not be empty and drops lines that say nothing. */
internal fun fixSdp(sdp: String): String = sdp.split('\n').map { it.trim() }.mapNotNull { line ->
    when {
        line.length < 2 || line[1] != '=' || !line[0].isLetter() -> null
        line.substring(2).isNotBlank() -> line
        line[0] == 's' -> "s=-"
        line[0] == 't' -> "t=0 0"
        line[0] == 'o' -> "o=- 0 0 IN IP4 0.0.0.0"
        else -> null
    }
}.joinToString("") { "$it\r\n" }