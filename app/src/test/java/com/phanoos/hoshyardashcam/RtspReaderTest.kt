package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.net.Picture
import com.phanoos.hoshyardashcam.net.PictureClock
import com.phanoos.hoshyardashcam.net.RtpPictures
import com.phanoos.hoshyardashcam.net.RtspReader
import com.phanoos.hoshyardashcam.net.TsWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.Collections
import kotlin.concurrent.thread

class RtspReaderTest {
    private val start = byteArrayOf(0, 0, 0, 1)
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun rtp(seq: Int, stamp: Int, end: Boolean, data: ByteArray): ByteArray =
        ByteBuffer.allocate(12 + data.size).put(0x80.toByte()).put((96 or if (end) 0x80 else 0).toByte()).putShort(seq.toShort()).putInt(stamp).putInt(7).put(data).array()

    private fun RtpPictures.all(vararg p: ByteArray): List<Picture> = p.flatMap { add(it) }

    private val sps = b(0x67, 100, 0, 30, 1)
    private val pps = b(0x68, 1, 2)

    // ---------------- Talking to the camera ----------------

    /** The first bit of an image is set in the first one of a picture. */
    private val body = ByteArray(5000) { (it % 251 + 1).toByte() }.also { it[0] = 0x88.toByte() }
    private fun key(hevc: Boolean) = if (hevc) start + b(0x40, 1, 9) + start + b(0x42, 1, 9) + start + b(0x44, 1, 9) + start + b(0x26, 1) + body
    else start + sps + start + pps + start + b(0x65) + body
    private fun other(hevc: Boolean) = if (hevc) start + b(0x02, 1) + body else start + b(0x41) + body

    /** Reads [count] pictures and compares them with those sent. */
    private fun check(r: RtspReader, hevc: Boolean, count: Int = 7) {
        r.open()
        assertEquals(hevc, r.isHevc)
        val got = List(count) { r.next() }
        got.forEachIndexed { i, p ->
            assertArrayEquals("picture $i", if (i % 3 == 0) key(hevc) else other(hevc), p.data)
            assertEquals(i % 3 == 0, p.isKey)
        }
        assertTrue(got.zipWithNext().all { (a, b) -> b.timeUs > a.timeUs })
    }

    private fun read(hevc: Boolean, onlyUdp: Boolean, tcpFirst: Boolean, ip: String) {
        val notes = ArrayList<String>()
        FakeHisi(ip, emptyList(), listOf(key(hevc), other(hevc), other(hevc)), hevc, onlyUdp).use {
            RtspReader("rtsp://$ip:554/livestream/11", null, tcpFirst, notes::add).use { r -> check(r, hevc) }
        }
        assertTrue(notes.toString(), notes.last().lines().first().endsWith(if (onlyUdp || !tcpFirst) "over UDP" else "over TCP"))
        // One entry for every attempt: the first two ways are refused by a camera that only knows UDP.
        assertEquals(notes.toString(), if (onlyUdp) 3 else 1, notes.size)
        assertTrue(notes.last(), listOf("OPTIONS: 200 OK; public: ", "SETUP: 200 OK; transport: ", "Video packet 6, ").all { it in notes.last() })
    }

    @Test fun avcWithoutParametersIsRead() = read(hevc = false, onlyUdp = false, tcpFirst = true, ip = "127.0.0.131")
    @Test fun hevcCalledAvcIsRead() = read(hevc = true, onlyUdp = false, tcpFirst = true, ip = "127.0.0.132")
    @Test fun udpIsTriedWhenTcpIsRefused() = read(hevc = true, onlyUdp = true, tcpFirst = true, ip = "127.0.0.133")
    @Test fun udpFirst() = read(hevc = false, onlyUdp = false, tcpFirst = false, ip = "127.0.0.134")

    @Test
    fun oddCamerasAreAskedLikeFfmpegDoes() {
        val ip = "127.0.0.135"
        val camera = FakeHisi(ip, emptyList(), listOf(key(false), other(false), other(false)), odd = true, login = true)
        val sdp = ArrayList<String>()
        camera.use { RtspReader("rtsp://admin:1@$ip:554/livestream/1", null, true, onSdp = sdp::add).use { r -> check(r, false, 30) } }
        val asked = synchronized(camera.log) { camera.log.toList() }.filterNot { it.startsWith("TEARDOWN") }.distinct().map { it.removeSuffix(" RTSP/1.0").replace("rtsp://$ip:554/livestream/", "") }
        assertEquals(listOf("OPTIONS 1", "DESCRIBE 1", "SETUP base/trackID=1", "SETUP base/metadata", "PLAY base/", "GET_PARAMETER base/"), asked)
        assertTrue(sdp.single().startsWith("v=0"))
    }

    /** What is missing costs a picture or two, neither the connection nor all pictures up to the next key picture. */
    @Test(timeout = 20_000)
    fun missingBytesDoNotStopTheStream() {
        val ip = "127.0.0.140"
        // Only the first one is a key picture. The second byte of the image is the number of the picture.
        fun numberAt(isKey: Boolean) = (if (isKey) key(false) else other(false)).size - body.size + 1
        val sent = List(100) { i -> (if (i == 0) key(false) else other(false)).also { it[numberAt(i == 0)] = (i + 1).toByte() } }
        val camera = FakeHisi(ip, emptyList(), sent, leaky = true)
        camera.use {
            RtspReader("rtsp://$ip:554/livestream/1", null, true).use { r ->
                r.open()
                val got = List(45) { r.next() }
                val numbers = got.map { it.data[numberAt(it.isKey)].toInt() }
                val whole = got.zip(numbers).count { (p, n) -> p.data.contentEquals(sent.getOrNull(n - 1)) }
                assertTrue("$whole whole ones: $numbers", whole >= 40)
                assertTrue("$numbers", numbers.zipWithNext().all { (a, b) -> b > a } && numbers.last() <= 55)
            }
            assertEquals(1, synchronized(camera.log) { camera.log.count { it.startsWith("PLAY") } })
        }
    }

    @Test
    fun goodDescriptionsAreLeftToThePlayer() {
        val ip = "127.0.0.136"
        val camera = FakeHisi(ip, emptyList(), listOf(key(false)), complete = true)
        camera.use {
            RtspReader("rtsp://$ip:554/livestream/1", null, true, onlyIfNeeded = true).use { r -> assertThrows(RtspReader.GoodEnough::class.java) { r.open() } }
            assertEquals(2, synchronized(camera.log) { camera.log.size })
        }
        fun sdp(codec: String, about: String) = "v=0\r\ns=\r\na=fmtp:96 sprop-parameter-sets=Z2QAKQ==,aO48gA==\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 $codec/90000\r\na=fmtp:96 $about\r\nm=audio 0 RTP/AVP 8\r\na=rtpmap:8 PCMA/8000\r\n"
        assertTrue(RtspReader.isComplete(sdp("H264", "packetization-mode=1;sprop-parameter-sets=Z2QAKQ==,aO48gA==")))
        assertTrue(RtspReader.isComplete(sdp("H265", "sprop-vps=QAEMAf//;sprop-sps=QgEBAWAA;sprop-pps=RAHBcrRi")))
        assertTrue(RtspReader.isComplete(sdp("JPEG", "x=1")))
        assertFalse(RtspReader.isComplete(sdp("H264", "profile-space=0;profile-id=1")))
        assertFalse("a well-known placeholder of HiSilicon", RtspReader.isComplete(sdp("H264", "packetization-mode=1; sprop-parameter-sets=AAABBCCC")))
        assertFalse(RtspReader.isComplete(sdp("H264", "sprop-parameter-sets=Z2QAKQ==")))
        assertFalse(RtspReader.isComplete(sdp("H265", "sprop-vps=QAEMAf//;sprop-sps=QgEBAWAA")))
        assertFalse(RtspReader.isComplete("v=0\r\n"))
    }

    @Test
    fun failuresAreExplained() {
        val ip = "127.0.0.137"
        val notes = ArrayList<String>()
        fun why(url: String) = assertThrows(RtspReader.Failed::class.java) { RtspReader(url, null, true, notes::add).use { it.open() } }.message
        val camera = FakeHisi(ip, emptyList(), listOf(key(false)), onlyUdp = true)
        camera.use {
            assertEquals("DESCRIBE: 404 Not Found", why("rtsp://$ip:554/livestream/none"))
            assertEquals("asked once is enough", 1, synchronized(camera.log) { camera.log.count { it.startsWith("DESCRIBE") } })
            assertTrue(notes.toString(), notes.single().endsWith("DESCRIBE: 404 Not Found"))
            assertEquals("no connection to $ip:555", why("rtsp://$ip:555/livestream/1"))
            assertTrue(notes.toString(), "java.net.ConnectException" in notes.last())
        }
        // One that hangs up at every question about the stream.
        ServerSocket(554, 5, InetAddress.getByName("127.0.0.138")).use { server ->
            thread(isDaemon = true) { runCatching { while (true) server.accept().close() } }
            assertTrue("OPTIONS: " in why("rtsp://127.0.0.138:554/livestream/1")!!)
        }
    }

    @Test
    fun givesUpSoonWhenNobodyWaits() {
        ServerSocket(554, 5, InetAddress.getByName("127.0.0.139")).use {
            val notes = Collections.synchronizedList(ArrayList<String>())
            val t = thread { runCatching { RtspReader("rtsp://127.0.0.139:554/livestream/1", null, true, notes::add).use { r -> r.open() } } }
            Thread.sleep(300)
            t.interrupt()
            t.join(1500)
            assertFalse(t.isAlive)
            assertEquals("no further attempt", emptyList<String>(), notes)
        }
    }

    @Test
    fun loginsAreAnswered() {
        val digest = "Digest realm=\"testrealm@host.com\", nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\""
        // RFC 2069 example with the corrected answer from its errata.
        assertTrue(RtspReader.credentials(digest, "Mufasa" to "CircleOfLife", "GET", "/dir/index.html").contains("response=\"1949323746fe6a43ef61f9606e7febea\""))
        assertEquals("Basic YTpi", RtspReader.credentials("Basic realm=\"x\"", "a" to "b", "PLAY", "x"))
    }

    // ---------------- Pictures ----------------

    /** What cameras get wrong around the pictures. Their own apps read them with ffmpeg, which does not mind any of it. */
    private enum class Oddity { NONE, NO_END_MARKS, END_MARKS_EVERYWHERE, SAME_TIME, NEW_TIME_EACH_PACKET, SAME_NUMBER, NUMBERS_WITH_GAPS, PIECES_WITHOUT_END, PIECES_END_EARLY }

    @Test
    fun onlyWhatIsInThePacketsCounts() {
        val wrong = ArrayList<String>()
        for (hevc in listOf(false, true)) for (odd in Oddity.entries) {
            var n = 0
            // Two parts each; the first bit of an image tells which one is the first of its picture.
            fun slice(head: ByteArray, first: Boolean, size: Int) = head + b(if (first) 0x9A else 0x1A, ++n) + ByteArray(size) { (it % 200 + 1).toByte() }
            val pictures = List(9) { i ->
                val head = if (hevc) b(if (i % 3 == 0) 0x26 else 0x02, 1) else b(if (i % 3 == 0) 0x65 else 0x41)
                val sets = if (i % 3 != 0) emptyList() else if (hevc) listOf(b(0x40, 1, 9), b(0x42, 1, 9), b(0x44, 1, 9)) else listOf(sps, pps)
                sets + listOf(slice(head, true, 900), slice(head, false, 20))
            }
            // Over TCP nothing gets lost, so that the numbers do not matter.
            val r = RtpPictures(lossy = odd != Oddity.NUMBERS_WITH_GAPS)
            var count = 0
            val got = ArrayList<List<Byte>>()
            for ((i, units) in pictures.withIndex()) for ((k, u) in units.withIndex()) {
                val parts = rtpParts(u, hevc, 400, ends = odd != Oddity.PIECES_WITHOUT_END)
                for ((j, part) in parts.withIndex()) {
                    count++
                    if (odd == Oddity.PIECES_END_EARLY && parts.size > 1) part[if (hevc) 2 else 1] = (part[if (hevc) 2 else 1].toInt() or 0x40).toByte()
                    val seq = if (odd == Oddity.SAME_NUMBER) 5 else if (odd == Oddity.NUMBERS_WITH_GAPS) count + count / 4 else count
                    val stamp = if (odd == Oddity.SAME_TIME) 7 else if (odd == Oddity.NEW_TIME_EACH_PACKET) count * 90 else i * 3000
                    val end = if (odd == Oddity.NO_END_MARKS) false else odd == Oddity.END_MARKS_EVERYWHERE || k == units.lastIndex && j == parts.lastIndex
                    got += r.add(rtp(seq, stamp, end, part)).map { it.data.toList() }
                }
            }
            val sent = pictures.map { units -> units.flatMap { (start + it).toList() } }
            // Wrong end marks may cost the first pictures, but nothing after the second key picture. The last one can still be waiting.
            val from = if (odd == Oddity.END_MARKS_EVERYWHERE) 3 else 0
            val rest = got.drop(maxOf(0, got.indexOf(sent[from])))
            if (rest.size < sent.size - from - 1 || rest != sent.drop(from).take(rest.size)) wrong += "$odd (${if (hevc) "H.265" else "H.264"}): ${got.size} pictures, whole: ${got.count { it in sent }}"
        }
        assertEquals("", wrong.joinToString("\n"))
    }

    @Test
    fun rightEndMarksGiveThePictureAtOnce() {
        val r = RtpPictures()
        assertEquals(0, r.all(rtp(1, 0, false, sps), rtp(2, 0, false, pps)).size)
        for (i in 0..3) assertEquals(1, r.all(rtp(3 + i, i * 3000, true, b(if (i == 0) 0x65 else 0x41, 0x9A, 5, 5))).size)
    }

    @Test
    fun aLossCostsOnlyThePictureItIsIn() {
        val r = RtpPictures()
        val key = b(0x65, 0x88, 5, 5)
        val parts = rtpParts(b(0x41, 0x9A) + ByteArray(1000) { 1 }, false, 400)
        val got = r.all(
            rtp(1, 0, true, b(0x41, 0x9A, 1, 1)), // before the first description
            rtp(2, 90, false, sps), rtp(3, 90, false, pps), rtp(4, 90, true, key),
            rtp(6, 180, true, b(0x41, 0x9A, 2, 2)), // 5 is missing
            rtp(7, 270, false, parts[0]), rtp(9, 270, true, parts[2]), // and 8
            rtp(10, 360, true, b(0x41, 0x9A, 4, 4)),
        )
        assertEquals(listOf<Byte>(5, 2, 4), got.map { it.data.last() })
        assertArrayEquals(start + sps + start + pps + start + key, got[0].data)
    }

    @Test
    fun aPictureWithAHoleIsLeftOut() {
        val parts = rtpParts(b(0x65, 0x88) + ByteArray(2000) { 1 }, false, 400)
        val r = RtpPictures()
        assertEquals(0, r.all(rtp(1, 0, false, sps), rtp(2, 0, false, pps), rtp(3, 0, false, parts[0]), rtp(5, 0, false, parts[2]), rtp(6, 0, true, parts.last())).size)
        assertEquals(1, r.all(rtp(7, 90, true, b(0x65, 0x88, 5, 5))).size)
    }

    @Test
    fun descriptionsWithTheirOwnTimeAndEndMarkStayWithTheImage() {
        val key = b(0x65, 0x88, 5, 5)
        val got = RtpPictures().all(rtp(65534, 10, true, sps), rtp(65535, 20, true, pps), rtp(0, 30, true, key))
        assertArrayEquals(start + sps + start + pps + start + key, got.single().data)
    }

    @Test
    fun severalInOnePacketAndEverythingInOnePiece() {
        val key = b(0x65, 0x88, 5, 5)
        val together = b(0x78, 0, sps.size) + sps + b(0, pps.size) + pps + b(0, key.size) + key
        assertArrayEquals(start + sps + start + pps + start + key, RtpPictures().all(rtp(0, 0, true, together)).single().data)
        val glued = sps + start + pps + start + key
        val one = RtpPictures().all(rtp(0, 0, true, start + glued)).single()
        assertArrayEquals(start + glued, one.data)
        assertTrue(one.isKey)
    }

    @Test
    fun veryShortPacketsAreNotTakenForLostOnes() {
        val mark = b(9, 0x10)
        val key = b(0x25, 0x88, 5, 5)
        val got = RtpPictures().all(
            rtp(0, 0, false, mark), rtp(1, 0, false, b(0x27, 77, 0, 31)), rtp(2, 0, false, b(0x28, 1)), rtp(3, 0, false, mark), rtp(4, 0, true, key),
            rtp(5, 90, false, mark), rtp(6, 90, false, ByteArray(0)), rtp(7, 90, true, b(0x21, 0x9A, 1)),
        )
        assertEquals(listOf(true, false), got.map { it.isKey })
        assertArrayEquals(start + b(0x27, 77, 0, 31) + start + b(0x28, 1) + start + mark + start + key, got[0].data)
    }

    // ---------------- Times ----------------

    /** When pictures are shown that arrive at these times (ms) with these stamps of the camera. */
    private fun shown(arrivals: List<Int>, stamp: (Int) -> Long): List<Long> {
        var now = 0L
        val clock = PictureClock { now }
        return arrivals.mapIndexed { i, at -> now = 1_000_000 + at * 1000L; clock.timeOf(stamp(i) and 0xFFFFFFFFL) }
    }

    private fun List<Long>.steps() = zipWithNext { a, b -> (b - a) / 1000 }

    @Test
    fun picturesAreShownEvenly() {
        val shaky = List(300) { it * 40 + intArrayOf(0, 25, 10, 35, 5, 60, 30, 0)[it % 8] }.runningReduce { a, b -> maxOf(a, b) }
        assertTrue(shown(shaky) { 0xFFFFF000L + it * 3600L }.steps().drop(16).all { it in 36..44 })
    }

    @Test
    fun wrongTimesOfTheCameraDoNotMatter() {
        val arrivals = List(500) { it * 40 }
        // Always the same, a thousand times too slow, twice as fast, backwards, slightly wrong.
        for (stamp in listOf<(Int) -> Long>({ 7 }, { it * 4L }, { it * 7200L }, { -it * 3600L }, { it * 4000L }, { it * 3200L })) {
            val got = shown(arrivals, stamp)
            assertTrue("${stamp(1)}: ${got.steps().drop(40)}", got.steps().drop(40).all { it in 30..50 })
            assertTrue("${stamp(1)}: ${got.last()}", got.last() / 1000 in arrivals.last() - 250..arrivals.last() + 250)
        }
    }

    @Test
    fun liveStaysLive() {
        // Two seconds of old pictures at once in the beginning, and a standstill of three seconds later on.
        val burst = List(50) { it / 10 } + List(200) { 40 + it * 40 }
        assertTrue(shown(burst) { it * 3600L }.last() / 1000 < burst.last() + 150)
        val halt = List(100) { it * 40 } + List(100) { 7000 + it * 40 }
        val got = shown(halt) { (if (it < 100) it else it + 75) * 3600L }
        assertTrue(got.steps().toString(), got.steps().all { it in 36..44 })
    }

    @Test
    fun transportStreamNamesTheCodec() {
        val out = java.io.ByteArrayOutputStream()
        TsWriter(out, hevc = true).write(start + b(0x26, 1, 1, 1), 0, true)
        val table = out.toByteArray().copyOfRange(188 + 5, 376)
        assertEquals(0x24, table[12].toInt())
    }
}
