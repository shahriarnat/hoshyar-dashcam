package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.net.SdpFixingStream
import com.phanoos.hoshyardashcam.net.fixSdp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class RtspFixTest {
    /** Hands out little at a time, like a network. */
    private fun slow(b: ByteArray) = object : InputStream() {
        val i = ByteArrayInputStream(b)
        override fun read() = i.read()
        override fun read(x: ByteArray, off: Int, len: Int) = i.read(x, off, minOf(len, 7))
    }

    @Test
    fun emptyNameIsFilledInAndTheRestStaysAsItWas() {
        val options = "RTSP/1.0 200 OK\r\nCSeq: 1\r\nPublic: DESCRIBE\r\n\r\n"
        val sdp = "v=0\r\ns=\r\ni=\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\n"
        val fixed = "v=0\r\ns=-\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\n"
        fun describe(s: String) = "RTSP/1.0 200 OK\r\nCSeq: 2\r\nContent-Type: application/sdp\r\nContent-Length: ${s.length}\r\n\r\n$s"
        // A video packet whose content looks like the end of a message.
        val content = ByteArray(300) { if (it % 2 == 0) 13 else 10 }
        val packet = byteArrayOf('$'.code.toByte(), 0, 1, 44) + content
        val play = "RTSP/1.0 200 OK\r\nCSeq: 3\r\n\r\n"
        val seen = ArrayList<String>()
        val got = SdpFixingStream(slow((options + describe(sdp)).toByteArray() + packet + play.toByteArray() + packet), seen::add).readBytes()
        assertArrayEquals((options + describe(fixed)).toByteArray() + packet + play.toByteArray() + packet, got)
        assertEquals(listOf(sdp), seen)
    }

    @Test
    fun goodDescriptionIsNotChanged() {
        val sdp = "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=Live\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\na=recvonly\r\n"
        assertEquals(sdp, fixSdp(sdp))
        assertEquals(sdp, fixSdp(sdp.replace("\r\n", "\n")))
    }
}