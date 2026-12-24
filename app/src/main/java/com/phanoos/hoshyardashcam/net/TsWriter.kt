package com.phanoos.hoshyardashcam.net

import java.io.OutputStream

/**
 * Packs H.264 (or H.265, if [hevc]) pictures into an MPEG transport stream, the simplest container the player can read
 * without knowing the end. One video track, no sound.
 */
internal class TsWriter(private val out: OutputStream, private val hevc: Boolean = false) {
    private val counters = HashMap<Int, Int>()

    /** [frame]: one picture with its 00 00 00 01 start codes. [timeUs]: when it is shown. */
    fun write(frame: ByteArray, timeUs: Long, isKey: Boolean) {
        // The tables are repeated before every key frame, so that the player can start there.
        if (isKey || counters.isEmpty()) {
            section(PAT_PID, PAT)
            section(PMT_PID, if (hevc) PMT_HEVC else PMT)
        }
        val pts = timeUs * 9 / 100 and 0x1FFFFFFFFL
        val header = byteArrayOf(
            0, 0, 1, 0xE0.toByte(), 0, 0, // video; length 0 = until the next one starts
            0x80.toByte(), 0x80.toByte(), 5,
            (0x21 or (pts shr 29 and 0x0E).toInt()).toByte(),
            (pts shr 22).toByte(),
            (1 or (pts shr 14 and 0xFE).toInt()).toByte(),
            (pts shr 7).toByte(),
            (1 or (pts shl 1 and 0xFE).toInt()).toByte(),
        )
        // The player needs the mark "a new picture starts here"; most cameras leave it out.
        val mark = if (hevc || nalTypes(frame, 1).firstOrNull() == 9) ByteArray(0) else byteArrayOf(0, 0, 0, 1, 9, 0xF0.toByte())
        val data = header + mark + frame
        var pos = 0
        while (pos < data.size) {
            val first = pos == 0
            // The first packet also carries the clock.
            val clock = if (first) byteArrayOf(
                if (isKey) 0x50 else 0x10,
                (pts shr 25).toByte(), (pts shr 17).toByte(), (pts shr 9).toByte(), (pts shr 1).toByte(),
                (pts shl 7 and 0x80 or 0x7E).toByte(), 0,
            ) else ByteArray(0)
            pos += packet(VIDEO_PID, first, clock, data, pos)
        }
        out.flush()
    }

    private fun section(pid: Int, body: ByteArray) {
        val crc = crc32(body)
        val data = byteArrayOf(0) + body + ByteArray(4) { (crc ushr (24 - 8 * it)).toByte() }
        // Tables are filled up with FF instead of an adaptation field.
        packet(pid, true, ByteArray(0), data + ByteArray(184 - data.size) { 0xFF.toByte() }, 0)
    }

    /** Writes one 188-byte packet; returns how many bytes of [data] went into it. */
    private fun packet(pid: Int, start: Boolean, adaptation: ByteArray, data: ByteArray, from: Int): Int {
        val p = ByteArray(188)
        val counter = counters[pid] ?: 0
        counters[pid] = counter + 1 and 0x0F
        p[0] = 0x47
        p[1] = ((if (start) 0x40 else 0) or (pid shr 8)).toByte()
        p[2] = pid.toByte()
        val left = data.size - from
        var room = 184 - if (adaptation.isEmpty()) 0 else adaptation.size + 1
        val count = minOf(room, left)
        val hasField = adaptation.isNotEmpty() || count < room
        p[3] = ((if (hasField) 0x30 else 0x10) or counter).toByte()
        if (hasField) {
            val fieldSize = 184 - count - 1
            p[4] = fieldSize.toByte()
            for (i in 0 until fieldSize) p[5 + i] = adaptation.getOrElse(i) { if (i == 0) 0 else 0xFF.toByte() }
        }
        room = 188 - count
        data.copyInto(p, room, from, from + count)
        out.write(p)
        return count
    }

    companion object {
        private const val PAT_PID = 0
        private const val PMT_PID = 0x1000
        private const val VIDEO_PID = 0x100
        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        private val PAT = bytes(0x00, 0xB0, 13, 0, 1, 0xC1, 0, 0, 0, 1, 0xE0 or (PMT_PID shr 8), PMT_PID and 0xFF)
        private val PMT = bytes(
            0x02, 0xB0, 18, 0, 1, 0xC1, 0, 0, 0xE0 or (VIDEO_PID shr 8), VIDEO_PID and 0xFF, 0xF0, 0,
            0x1B, 0xE0 or (VIDEO_PID shr 8), VIDEO_PID and 0xFF, 0xF0, 0, // 0x1B = H.264
        )
        private val PMT_HEVC = PMT.copyOf().also { it[12] = 0x24 }

        internal fun crc32(data: ByteArray): Int {
            var crc = -1
            for (b in data) {
                crc = crc xor (b.toInt() shl 24)
                repeat(8) { crc = if (crc < 0) crc shl 1 xor 0x04C11DB7 else crc shl 1 }
            }
            return crc
        }

        /** Types of the pieces in a picture. H.264: 5 = key frame, 7 = stream description. */
        fun nalTypes(frame: ByteArray, max: Int = Int.MAX_VALUE, hevc: Boolean = false): List<Int> {
            val out = ArrayList<Int>()
            var i = 0
            while (i + 3 < frame.size && out.size < max) {
                if (frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 1.toByte()) {
                    out += if (hevc) frame[i + 3].toInt() shr 1 and 0x3F else frame[i + 3].toInt() and 0x1F
                    i += 3
                } else i++
            }
            return out
        }
    }
}
