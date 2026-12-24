package com.phanoos.hoshyardashcam.net

import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * A tiny web server inside the app, reachable from this phone only. Some cameras send their files and
 * live pictures over a socket protocol of their own; the bridge turns that into plain HTTP addresses,
 * so the player, the thumbnails and the downloads work the same way with every camera.
 *
 * The addresses contain a random part, so that other apps on the phone cannot guess them, and stay the
 * same while the app runs: a download goes on after the camera was reconnected.
 */
internal object LocalBridge {
    /** Answers requests below one name. Runs on a thread of its own and may block. */
    fun interface Handler {
        @Throws(IOException::class)
        fun handle(path: String, reply: Reply)
    }

    private val handlers = ConcurrentHashMap<String, Handler>()
    private val secret = UUID.randomUUID().toString().replace("-", "")
    private var server: ServerSocket? = null

    /** Starts serving [name]; returns the address its paths are appended to. */
    @Synchronized
    fun register(name: String, handler: Handler): String {
        handlers[name] = handler
        val s = server?.takeIf { !it.isClosed } ?: ServerSocket(0, 32, InetAddress.getByName("127.0.0.1")).also { new ->
            server = new
            thread(isDaemon = true, name = "bridge") {
                while (!new.isClosed) {
                    val c = try {
                        new.accept()
                    } catch (_: IOException) {
                        break
                    }
                    thread(isDaemon = true, name = "bridge-client") { runCatching { c.use(::serve) } }
                }
            }
        }
        return "http://127.0.0.1:${s.localPort}/$secret/$name/"
    }

    /** Stops serving [name], unless another camera has taken it over meanwhile. */
    fun unregister(name: String, handler: Handler) {
        handlers.remove(name, handler)
    }

    private fun serve(c: Socket) {
        c.soTimeout = 15_000
        c.tcpNoDelay = true
        val input = c.getInputStream().buffered()
        val request = readLine(input)?.split(' ') ?: return
        var range: Pair<Long, Long?>? = null
        while (true) {
            val h = readLine(input) ?: return
            if (h.isEmpty()) break
            if (h.startsWith("range:", ignoreCase = true)) range = parseRange(h.substringAfter(':'))
        }
        val out = BufferedOutputStream(c.getOutputStream(), 64 * 1024)
        val reply = Reply(out, range, headOnly = request[0] == "HEAD")
        val parts = request.getOrElse(1) { "" }.trimStart('/').split('/', limit = 3)
        val handler = if (parts.size == 3 && parts[0] == secret) handlers[parts[1]] else null
        try {
            if (handler == null) reply.fail(if (parts[0] == secret) 503 else 404) else handler.handle(parts[2], reply)
        } catch (e: IOException) {
            // Nothing sent yet: say so. Otherwise hanging up early tells the other side that something is missing.
            if (!reply.started) reply.fail(503) else throw e
        }
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) return null
            sb.append(b.toChar())
        }
    }

    internal fun parseRange(value: String): Pair<Long, Long?>? {
        val m = Regex("""bytes=(\d+)-(\d*)""").find(value.replace(" ", "")) ?: return null
        return (m.groupValues[1].toLongOrNull() ?: return null) to m.groupValues[2].toLongOrNull()
    }

    class Reply(private val out: OutputStream, private val range: Pair<Long, Long?>?, val headOnly: Boolean) {
        var started = false
            private set

        private fun head(status: String, vararg headers: String) {
            started = true
            out.write(("HTTP/1.1 $status\r\n" + headers.joinToString("") { it + "\r\n" } + "Connection: close\r\n\r\n").toByteArray())
        }

        fun fail(code: Int) = head("$code Error", "Content-Length: 0")

        /** A small complete answer. */
        fun data(type: String, bytes: ByteArray) {
            head("200 OK", "Content-Type: $type", "Content-Length: ${bytes.size}")
            if (!headOnly) out.write(bytes)
        }

        /** An endless answer (live video); write to the result and flush after each picture. */
        fun stream(type: String): OutputStream {
            head("200 OK", "Content-Type: $type", "Cache-Control: no-store")
            return out
        }

        /**
         * A file of [size] bytes, or the part of it that was asked for. [write] gets the first byte, the
         * number of bytes and where to put them.
         */
        fun file(type: String, size: Long, write: (from: Long, count: Long, out: OutputStream) -> Unit) {
            val from = range?.first ?: 0
            if (from > size || (from == size && size > 0)) return head("416 Range Not Satisfiable", "Content-Range: bytes */$size", "Content-Length: 0")
            val to = minOf(range?.second ?: Long.MAX_VALUE, size - 1)
            val count = to - from + 1
            val common = arrayOf("Content-Type: $type", "Content-Length: $count", "Accept-Ranges: bytes")
            if (range != null) head("206 Partial Content", *common, "Content-Range: bytes $from-$to/$size") else head("200 OK", *common)
            if (!headOnly && count > 0) write(from, count, out)
        }

        /** A file that may still be arriving. Its size is unknown until then, so it is sent in chunks. */
        fun file(type: String, growing: GrowingFile) {
            if (growing.isComplete) return file(type, growing.size) { from, count, to -> growing.copyTo(to, from, count) }
            // If it breaks off, the last (empty) chunk is missing, and the other side knows that it is not all.
            head(if (range != null) "206 Partial Content" else "200 OK", "Content-Type: $type", "Accept-Ranges: bytes", "Transfer-Encoding: chunked")
            out.flush()
            if (headOnly) return
            growing.copyTo(Chunks(out), range?.first ?: 0, null)
            out.write("0\r\n\r\n".toByteArray())
        }
    }

    private class Chunks(private val out: OutputStream) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            out.write((len.toString(16) + "\r\n").toByteArray())
            out.write(b, off, len)
            out.write("\r\n".toByteArray())
        }

        override fun flush() = out.flush()
    }
}

/**
 * A file that is still arriving from the camera while others already read it. For cameras that can only
 * send a file from its beginning: jumping ahead in a video waits until that part has arrived.
 */
internal class GrowingFile(private val file: File) {
    private val lock = Object()
    private val sink = RandomAccessFile(file, "rw").apply { setLength(0) }
    private var length = 0L
    private var ended = false
    private var error: IOException? = null
    private var readers = 0
    private var idleSince = System.nanoTime()

    val size: Long get() = synchronized(lock) { length }
    val failed: Boolean get() = synchronized(lock) { error != null }
    val isComplete: Boolean get() = synchronized(lock) { ended && error == null }

    fun append(data: ByteArray, offset: Int, count: Int) {
        sink.write(data, offset, count)
        synchronized(lock) { length += count; lock.notifyAll() }
    }

    fun finish(e: IOException? = null) {
        runCatching { sink.close() }
        synchronized(lock) { if (!ended) { ended = true; error = e }; lock.notifyAll() }
    }

    /** Milliseconds since somebody last read from this file. */
    fun idleMs(): Long = synchronized(lock) { if (readers > 0) 0 else (System.nanoTime() - idleSince) / 1_000_000 }

    fun delete() {
        finish(IOException("deleted"))
        file.delete()
    }

    /** Copies [count] bytes (null: all) from [from] on, waiting for those that have not arrived yet. */
    fun copyTo(out: OutputStream, from: Long, count: Long?, waitMs: Long = 60_000) {
        synchronized(lock) { readers++ }
        try {
            RandomAccessFile(file, "r").use { f ->
                val buf = ByteArray(64 * 1024)
                var pos = from
                val end = if (count == null) Long.MAX_VALUE else from + count
                while (pos < end) {
                    val have = waitFor(pos, waitMs)
                    if (have <= pos) {
                        if (count == null) return
                        throw IOException("file ended at $have")
                    }
                    f.seek(pos)
                    val n = f.read(buf, 0, minOf(buf.size.toLong(), have - pos, end - pos).toInt())
                    if (n < 0) throw IOException("file is gone")
                    out.write(buf, 0, n)
                    if (pos + n >= have) out.flush() // caught up with the camera: pass on what there is
                    pos += n
                }
            }
        } finally {
            synchronized(lock) { readers--; idleSince = System.nanoTime() }
        }
    }

    /** Waits until the byte at [pos] is there; returns how many bytes there are. */
    private fun waitFor(pos: Long, waitMs: Long): Long = synchronized(lock) {
        var seen = length
        var deadline = System.nanoTime() + waitMs * 1_000_000
        while (length <= pos && !ended) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) throw IOException("the camera stopped sending")
            lock.wait(left)
            if (length != seen) { // still arriving, even if it takes long to get there
                seen = length
                deadline = System.nanoTime() + waitMs * 1_000_000
            }
        }
        if (length <= pos) error?.let { throw it }
        length
    }
}
