package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.net.Picture
import com.phanoos.hoshyardashcam.net.RtpPictures
import com.phanoos.hoshyardashcam.net.RtspReader
import com.phanoos.hoshyardashcam.net.TsWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class RtspReaderTest {
    private val start = byteArrayOf(0, 0, 0, 1)
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun rtp(seq: Int, stamp: Int, end: Boolean, data: ByteArray): ByteArray =
        ByteBuffer.allocate(12 + data.size).put(0x80.toByte()).put((96 or if (end) 0x80 else 0).toByte()).putShort(seq.toShort()).putInt(stamp).putInt(7).put(data).array()

    private fun RtpPictures.all(vararg p: ByteArray): List<Picture> = p.flatMap { add(it) }

    private val sps = b(0x67, 100, 0, 30, 1)
    private val pps = b(0x68, 1, 2)

    private fun read(hevc: Boolean, onlyUdp: Boolean, tcpFirst: Boolean, ip: String) {
        val body = ByteArray(5000) { (it % 251 + 1).toByte() }
        val key = if (hevc) start + b(0x40, 1, 9) + start + b(0x42, 1, 9) + start + b(0x44, 1, 9) + start + b(0x26, 1) + body
        else start + sps + start + pps + start + b(0x65) + body
        val other = if (hevc) start + b(0x02, 1) + body else start + b(0x41) + body
        val notes = ArrayList<String>()
        FakeHisi(ip, emptyList(), listOf(key, other, other), hevc, onlyUdp).use {
            RtspReader("rtsp://$ip:554/livestream/11", null, tcpFirst, notes::add).use { r ->
                r.open()
                assertEquals(hevc, r.isHevc)
                val got = List(7) { r.next() }
                assertTrue(notes.toString(), got[0].isKey)
                got.forEachIndexed { i, p ->
                    assertArrayEquals("picture $i", if (i % 3 == 0) key else other, p.data)
                    assertEquals(i % 3 == 0, p.isKey)
                }
                assertTrue(got.zipWithNext().all { (a, b) -> b.timeUs > a.timeUs })
            }
        }
        assertTrue(notes.toString(), notes.any { it.endsWith(if (onlyUdp || !tcpFirst) "over UDP" else "over TCP") })
    }

    @Test fun avcWithoutParametersIsRead() = read(hevc = false, onlyUdp = false, tcpFirst = true, ip = "127.0.0.131")
    @Test fun hevcCalledAvcIsRead() = read(hevc = true, onlyUdp = false, tcpFirst = true, ip = "127.0.0.132")
    @Test fun udpIsTriedWhenTcpIsRefused() = read(hevc = true, onlyUdp = true, tcpFirst = true, ip = "127.0.0.133")
    @Test fun udpFirst() = read(hevc = false, onlyUdp = false, tcpFirst = false, ip = "127.0.0.134")

    @Test
    fun afterALossOnlyTheNextKeyPictureCounts() {
        val r = RtpPictures()
        val key = b(0x65, 5, 5, 5)
        val got = r.all(
            rtp(1, 0, true, b(0x41, 1, 1, 1)), // before the first description
            rtp(2, 90, false, sps), rtp(3, 90, false, pps), rtp(4, 90, true, key),
            rtp(6, 180, true, b(0x41, 2, 2, 2)), // 5 is missing
            rtp(7, 270, true, b(0x41, 3, 3, 3)),
            rtp(8, 360, true, key), rtp(9, 450, true, b(0x41, 4, 4, 4)),
        )
        assertEquals(listOf(true, true, false), got.map { it.isKey })
        assertArrayEquals(start + sps + start + pps + start + key, got[0].data)
    }

    @Test
    fun descriptionsWithTheirOwnTimeAndEndMarkStayWithTheImage() {
        val key = b(0x65, 5, 5, 5)
        val got = RtpPictures().all(rtp(65534, 10, true, sps), rtp(65535, 20, true, pps), rtp(0, 30, true, key))
        assertArrayEquals(start + sps + start + pps + start + key, got.single().data)
    }

    @Test
    fun picturesInSeveralPiecesEachWithEndMark() {
        val r = RtpPictures()
        val a = b(0x41, 1, 1, 1)
        val packets = ArrayList<ByteArray>()
        packets += rtp(0, 0, false, sps)
        packets += rtp(1, 0, true, b(0x65, 1, 1, 1))
        packets += rtp(2, 0, true, b(0x65, 2, 2, 2))
        for (i in 1..3) { packets += rtp(1 + 2 * i, i * 90, true, a); packets += rtp(2 + 2 * i, i * 90, true, a) }
        val got = r.all(*packets.toTypedArray())
        // Only the first can be split; the last one waits for the next time.
        assertArrayEquals(start + a + start + a, got.last().data)
    }

    @Test
    fun severalInOnePacketAndEverythingInOnePiece() {
        val key = b(0x65, 5, 5, 5)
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
        val key = b(0x25, 5, 5, 5)
        val got = RtpPictures().all(
            rtp(0, 0, false, mark), rtp(1, 0, false, b(0x27, 77, 0, 31)), rtp(2, 0, false, b(0x28, 1)), rtp(3, 0, false, mark), rtp(4, 0, true, key),
            rtp(5, 90, false, mark), rtp(6, 90, false, ByteArray(0)), rtp(7, 90, true, b(0x21, 1, 1)),
        )
        assertEquals(listOf(true, false), got.map { it.isKey })
        assertArrayEquals(start + b(0x27, 77, 0, 31) + start + b(0x28, 1) + start + mark + start + key, got[0].data)
    }

    @Test
    fun loginsAreAnswered() {
        val digest = "Digest realm=\"testrealm@host.com\", nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\""
        // RFC 2069 example with the corrected answer from its errata.
        assertTrue(RtspReader.credentials(digest, "Mufasa" to "CircleOfLife", "GET", "/dir/index.html").contains("response=\"1949323746fe6a43ef61f9606e7febea\""))
        assertEquals("Basic YTpi", RtspReader.credentials("Basic realm=\"x\"", "a" to "b", "PLAY", "x"))
    }

    @Test
    fun transportStreamNamesTheCodec() {
        val out = java.io.ByteArrayOutputStream()
        TsWriter(out, hevc = true).write(start + b(0x26, 1, 1, 1), 0, true)
        val table = out.toByteArray().copyOfRange(188 + 5, 376)
        assertEquals(0x24, table[12].toInt())
    }
}