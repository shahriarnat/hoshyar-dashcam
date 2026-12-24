package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.GrowingFile
import com.phanoos.hoshyardashcam.net.LocalBridge
import com.phanoos.hoshyardashcam.net.hostOnly
import com.phanoos.hoshyardashcam.net.previewForLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Helpers for cameras that take commands on a socket of their own instead of HTTP. One command at a time:
 * the answers come back on the same socket. The player and the thumbnails (threads of the local bridge)
 * share it with the user interface, so everything that talks to the camera runs inside [talk].
 */
abstract class SocketCam(host: String, defaultPort: Int) : DashCam, Probed {
    final override val host = withPort(host, defaultPort)
    protected val ip = hostOnly(host)
    protected val port = this.host.substringAfter(':').toIntOrNull() ?: defaultPort

    @Volatile
    override var probing = false

    @Volatile
    override var trace: ((String) -> Unit)? = null

    @Volatile
    protected var closed = false
        private set

    private val lock = ReentrantLock()

    /** Runs [block] while nobody else talks to the camera; gives up if it stays busy (e.g. sending a long video). */
    protected fun <T> talk(waitMs: Long = 8000, block: () -> T): T {
        if (!lock.tryLock(waitMs, TimeUnit.MILLISECONDS)) throw IOException("camera is busy")
        try {
            if (closed) throw IOException("disconnected")
            return block()
        } finally {
            lock.unlock()
        }
    }

    protected suspend fun <T> ask(waitMs: Long = 8000, block: () -> T): T = withContext(Dispatchers.IO) { talk(waitMs, block) }

    /** Like [ask]; null if the camera refuses or does not answer. */
    protected suspend fun <T> askOrNull(waitMs: Long = 8000, block: () -> T): T? = try {
        ask(waitMs, block)
    } catch (_: IOException) {
        null
    }

    /** Like [ask]; false if the camera refuses or does not answer. */
    protected suspend fun done(block: () -> Unit): Boolean = askOrNull { block(); true } == true

    protected fun open(port: Int = this.port, readTimeoutMs: Int = 10_000): Socket = Socket().apply {
        try {
            connect(InetSocketAddress(ip, port), 5000)
            if (closed) throw IOException("disconnected")
            soTimeout = readTimeoutMs
            tcpNoDelay = true
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    protected fun note(what: String, answer: String) = trace?.invoke("  $host $what → ${previewForLog(answer)}")

    protected fun now(pattern: String): String = SimpleDateFormat(pattern, Locale.US).format(Date())

    private val handler = LocalBridge.Handler { path, reply -> serve(path, reply) }

    /** Address of the local bridge for this camera; what is requested below it goes to [serve]. */
    protected val bridge: String by lazy {
        if (closed) throw IOException("disconnected")
        LocalBridge.register(protocolId, handler)
    }

    /** Answers a request of the player, the thumbnails or a download. On a thread of its own, may block. */
    internal open fun serve(path: String, reply: LocalBridge.Reply): Unit = reply.fail(404)

    /** Ends the connection. A command that is running fails at once, because its socket is closed. */
    final override fun close() {
        if (closed) return
        closed = true
        LocalBridge.unregister(protocolId, handler)
        // Not on the calling (user interface) thread: some cameras want to be told good-bye.
        thread(isDaemon = true, name = "$protocolId-close") { runCatching { onClose() } }
    }

    /** Must not wait for the camera. May run while a command is under way. */
    protected abstract fun onClose()
}

/**
 * The video being fetched from a camera that can only send a file as a whole. It is kept in a temporary
 * file, so that the player can jump around in it; only one at a time, as such cameras do not send two.
 */
internal class WholeFile(private val name: String) {
    private var key: String? = null
    private var file: GrowingFile? = null

    /**
     * The file for [newKey], starting to fetch it if it is not the current one. [fetch] runs on a thread of its
     * own, passes on what arrives and stops when `wanted()` turns false (nobody reads it any more).
     */
    @Synchronized
    fun get(newKey: String, fetch: (sink: GrowingFile, wanted: () -> Boolean) -> Unit): GrowingFile {
        file?.let { if (key == newKey && !it.failed) return it }
        drop()
        val store = File.createTempFile("camera", ".$name")
        // Left behind when the app was stopped in the middle.
        store.parentFile?.listFiles { it -> it != store && it.name.startsWith("camera") && it.name.endsWith(".$name") }?.forEach { it.delete() }
        val f = GrowingFile(store)
        key = newKey
        file = f
        thread(isDaemon = true, name = "$name-file") {
            try {
                fetch(f) { isCurrent(f) && f.idleMs() < IDLE_MS }
                f.finish()
            } catch (e: Exception) {
                f.finish(e as? IOException ?: IOException(e.toString()))
            }
        }
        return f
    }

    @Synchronized
    private fun isCurrent(f: GrowingFile) = file === f

    /** Somebody (the player, a download) is reading the file right now. */
    val inUse: Boolean @Synchronized get() = file?.let { !it.failed && it.idleMs() == 0L } == true

    @Synchronized
    fun drop() {
        file?.delete()
        file = null
        key = null
    }

    private companion object {
        const val IDLE_MS = 12_000L
    }
}

// ---------------- Little-endian numbers, as all these cameras use them ----------------

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF
internal fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
internal fun ByteArray.u32(at: Int): Long = (u16(at).toLong() or (u16(at + 2).toLong() shl 16))
internal fun ByteArray.u64(at: Int): Long = u32(at) or (u32(at + 4) shl 32)
internal fun le16(v: Int): ByteArray = byteArrayOf(v.toByte(), (v shr 8).toByte())
internal fun le32(v: Long): ByteArray = ByteArray(4) { (v shr (8 * it)).toByte() }

/** Exactly [count] bytes; throws if the other side hangs up before. */
internal fun InputStream.bytes(count: Int): ByteArray = ByteArray(count).also { DataInputStream(this).readFully(it) }
