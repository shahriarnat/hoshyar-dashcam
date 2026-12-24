package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.JieliCam
import com.phanoos.hoshyardashcam.net.GrowingFile
import com.phanoos.hoshyardashcam.net.Json
import com.phanoos.hoshyardashcam.net.JsonSplitter
import com.phanoos.hoshyardashcam.net.LocalBridge
import com.phanoos.hoshyardashcam.net.TsWriter
import com.phanoos.hoshyardashcam.net.objects
import com.phanoos.hoshyardashcam.net.str
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The parts that turn a camera's own way of sending things into something the player understands. */
class StreamsTest {
    @Test
    fun jsonOfCamerasIsRead() {
        val o = Json.obj("""ok {"a":1,"b":"x\"y\u0041","c":null,"d":[{"e":true},5,],"f":{}} trailing""")!!
        assertEquals("1", o.str("a"))
        assertEquals("x\"yA", o.str("b"))
        assertNull(o.str("c"))
        assertEquals("true", o.objects("d").single().str("e"))
        assertNull(Json.obj("""{"a":"cut of"""))
        assertNull(Json.obj("<html>"))
        assertEquals("x\n\"\\", Json.obj("{\"a\":${Json.quote("x\n\"\\")}}")!!.str("a"))
    }

    @Test
    fun jsonObjectsWithoutSeparatorAreSplit() {
        val all = """{"a":"}{"}{"b":{"c":"\"}"}} {"d":"é"}""".toByteArray()
        val s = JsonSplitter()
        // Byte by byte: the network cuts anywhere, also inside a character.
        val parts = all.flatMap { s.feed(byteArrayOf(it), 1) }
        assertEquals(listOf("""{"a":"}{"}""", """{"b":{"c":"\"}"}}""", """{"d":"é"}"""), parts)
    }

    @Test
    fun transportStreamIsWellFormed() {
        val out = ByteArrayOutputStream()
        val ts = TsWriter(out)
        val key = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 0, 1, 0x65) + ByteArray(1000) { 7 }
        val sizes = listOf(1, 150, 164, 165, 166, 167, 168, 169, 170, 348, 349, 350, 351, 352, 5000) // around the packet limits
        ts.write(key, 100_000, true)
        sizes.forEachIndexed { i, n -> ts.write(byteArrayOf(0, 0, 0, 1, 0x41) + ByteArray(n) { 9 }, 140_000L + i * 40_000, false) }
        val data = out.toByteArray()
        assertEquals(0, data.size % 188)
        val video = ArrayList<ByteArrayOutputStream>()
        val counters = HashMap<Int, Int>()
        for (at in data.indices step 188) {
            assertEquals(0x47, data[at].toInt())
            val pid = (data[at + 1].toInt() and 0x1F shl 8) or (data[at + 2].toInt() and 0xFF)
            val counter = data[at + 3].toInt() and 0x0F
            counters[pid]?.let { assertEquals("no packet may be missing", it + 1 and 0x0F, counter) }
            counters[pid] = counter
            val hasField = data[at + 3].toInt() and 0x20 != 0
            val from = at + 4 + if (hasField) 1 + (data[at + 4].toInt() and 0xFF) else 0
            if (pid == 0x100) {
                if (data[at + 1].toInt() and 0x40 != 0) video += ByteArrayOutputStream()
                video.last().write(data, from, at + 188 - from)
            } else {
                // A section with its checksum gives zero.
                val length = (data[from + 2].toInt() and 0x0F shl 8) or (data[from + 3].toInt() and 0xFF)
                assertEquals(0, TsWriter.crc32(data.copyOfRange(from + 1, from + 4 + length)))
            }
        }
        assertEquals(1 + sizes.size, video.size)
        val first = video[0].toByteArray()
        assertArrayEquals(key, first.copyOfRange(14 + 6, first.size))
        assertEquals(sizes.map { 14 + 6 + 5 + it }, video.drop(1).map { it.size() })
        val p = first.map { it.toLong() and 0xFF }
        assertEquals("time of the picture in 1/90000 s", 9000L, (p[9] and 0x0E shl 29) or (p[10] shl 22) or (p[11] and 0xFE shl 14) or (p[12] shl 7) or (p[13] shr 1))
    }

    @Test
    fun jieliPicturesArePutTogetherFromDatagrams() {
        fun piece(number: Int, whole: ByteArray, from: Int, count: Int) = ByteBuffer.allocate(20 + count).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x82.toByte()).put(0).putShort(count.toShort()).putInt(number).putInt(whole.size).putInt(from).putInt(0).put(whole, from, count).array()

        val a = ByteArray(3000) { it.toByte() }
        val b = ByteArray(2000) { (it * 3).toByte() }
        val s = JieliCam.StreamAssembler()
        fun add(d: ByteArray) = s.add(d, d.size)
        // Out of order, and two pieces in one datagram.
        assertTrue(add(piece(1, a, 1400, 1400)).isEmpty())
        val done = add(piece(1, a, 0, 1400) + piece(1, a, 2800, 200)).single()
        assertArrayEquals(a, done.data)
        assertEquals(2, done.type)
        // Picture 2 stays incomplete: 3 says so.
        assertTrue(add(piece(2, a, 0, 1400)).isEmpty())
        assertTrue(add(piece(3, b, 0, 1400)).isEmpty())
        assertTrue(add(piece(2, a, 1400, 1600)).isEmpty())
        val next = add(piece(3, b, 1400, 600)).single()
        assertArrayEquals(b, next.data)
        assertTrue(next.afterLoss)
        // Nonsense does no harm.
        assertTrue(add(ByteArray(30) { -1 }).isEmpty())
    }

    @Test
    fun bridgeAnswersRangesAndKeepsStrangersOut() {
        val content = ByteArray(1000) { it.toByte() }
        val handler = LocalBridge.Handler { path, reply ->
            if (path == "x") reply.file("video/mp4", 1000) { from, count, out -> out.write(content, from.toInt(), count.toInt()) } else reply.fail(404)
        }
        val at = LocalBridge.register("test", handler)
        fun ask(url: String, range: String? = null) = (URL(url).openConnection() as HttpURLConnection).apply { range?.let { setRequestProperty("Range", it) } }
        try {
            ask(at + "x", "bytes=990-").run {
                assertEquals(206, responseCode)
                assertEquals("bytes 990-999/1000", getHeaderField("Content-Range"))
                assertArrayEquals(content.copyOfRange(990, 1000), inputStream.readBytes())
            }
            ask(at + "x", "bytes=0-0").run { assertEquals(1, inputStream.readBytes().size) }
            assertEquals(416, ask(at + "x", "bytes=1000-").responseCode)
            assertEquals(200, ask(at + "x").responseCode)
            assertEquals(404, ask(at + "y").responseCode)
            assertEquals(404, ask(at.replace(Regex("/[0-9a-f]{32}/"), "/${"0".repeat(32)}/") + "x").responseCode)
        } finally {
            LocalBridge.unregister("test", handler)
        }
        assertEquals("camera gone", 503, ask(at + "x").responseCode)
    }

    @Test
    fun growingFileWaitsForWhatIsStillMissing() {
        val f = GrowingFile(File.createTempFile("growing", ".test"))
        val content = ByteArray(200_000) { (it / 7).toByte() }
        val writer = Thread {
            for (at in content.indices step 20_000) {
                Thread.sleep(20)
                f.append(content, at, 20_000)
            }
            f.finish()
        }
        writer.start()
        val end = ByteArrayOutputStream()
        f.copyTo(end, 150_000, null)
        assertArrayEquals(content.copyOfRange(150_000, 200_000), end.toByteArray())
        val middle = ByteArrayOutputStream()
        f.copyTo(middle, 10, 30)
        assertArrayEquals(content.copyOfRange(10, 40), middle.toByteArray())
        assertTrue(f.isComplete)
        assertTrue(runCatching { f.copyTo(ByteArrayOutputStream(), 199_999, 2) }.isFailure)
        f.delete()
    }
}
