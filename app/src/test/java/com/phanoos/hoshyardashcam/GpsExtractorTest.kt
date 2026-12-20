package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.gps.GpsExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GpsExtractorTest {

    /** Builds a Novatek "free GPS " block with the record at [recordOffset]. */
    private fun gpsBlock(sec: Int, latNmea: Float, lonNmea: Float, knots: Float, recordOffset: Int = 48): ByteArray {
        val size = 4096
        val bb = ByteBuffer.allocate(size)
        bb.order(ByteOrder.BIG_ENDIAN).putInt(size)
        bb.put("free".toByteArray()); bb.put("GPS ".toByteArray())
        bb.order(ByteOrder.LITTLE_ENDIAN)
        bb.position(recordOffset)
        bb.putInt(12); bb.putInt(30); bb.putInt(sec)       // h m s
        bb.putInt(24); bb.putInt(5); bb.putInt(17)         // y m d
        bb.put('A'.code.toByte()); bb.put('N'.code.toByte()); bb.put('E'.code.toByte()); bb.put(0)
        bb.putFloat(latNmea); bb.putFloat(lonNmea); bb.putFloat(knots); bb.putFloat(90f)
        return bb.array()
    }

    private fun atom(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ByteBuffer.allocate(4).putInt(payload.size + 8).array())
        out.write(type.toByteArray())
        out.write(payload)
        return out.toByteArray()
    }

    @Test
    fun parsesNovatekIndexedBlocks() {
        val ftyp = atom("ftyp", "isom0000".toByteArray())
        val blocks = listOf(gpsBlock(0, 3541.5f, 5124.0f, 10f), gpsBlock(1, 3541.6f, 5124.1f, 20f))
        val mdatPayload = blocks.fold(ByteArray(0)) { a, b -> a + b }
        val mdat = atom("mdat", mdatPayload)
        val firstOffset = ftyp.size + 8
        val idx = ByteBuffer.allocate(8 + blocks.size * 8)
        idx.putInt(0x15); idx.putInt(0)
        blocks.forEachIndexed { i, b -> idx.putInt(firstOffset + i * b.size); idx.putInt(b.size) }
        val moov = atom("moov", atom("gps ", idx.array()))

        val f = File.createTempFile("nvt", ".MP4")
        f.writeBytes(ftyp + mdat + moov)
        val pts = GpsExtractor.extract(f)
        f.delete()

        assertEquals(2, pts.size)
        assertEquals(35 + 41.5 / 60, pts[0].lat, 1e-4)
        assertEquals(51 + 24.0 / 60, pts[0].lon, 1e-4)
        assertEquals(18.52f, pts[0].speed, 0.05f)
        assertEquals(1000L, pts[1].timeMs - pts[0].timeMs)
    }

    @Test
    fun scansWhenIndexMissingAndOtherOffset() {
        val ftyp = atom("ftyp", "isom0000".toByteArray())
        val mdat = atom("mdat", ByteArray(1000) + gpsBlock(5, 3541.5f, 5124.0f, 0f, recordOffset = 16) + ByteArray(500))
        val f = File.createTempFile("nvt2", ".MOV")
        f.writeBytes(ftyp + mdat)
        val pts = GpsExtractor.extract(f)
        f.delete()
        assertEquals(1, pts.size)
        assertTrue(pts[0].lat > 35.6 && pts[0].lat < 35.8)
    }

    @Test
    fun parsesNmea() {
        val pts = GpsExtractor.parseNmea(
            listOf(
                "\$GPRMC,123000,A,3541.500,N,05124.000,E,10.0,90.0,170524,,,A*00",
                "\$GPRMC,123001,V,3541.500,N,05124.000,E,10.0,90.0,170524,,,A*00",
                "\$GNRMC,123002,A,3541.600,N,05124.100,E,20.0,90.0,170524,,,A*00",
            ),
        )
        assertEquals(2, pts.size)
        assertEquals(37.04f, pts[1].speed, 0.05f)
    }
}
