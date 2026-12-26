package com.phanoos.hoshyardashcam.net

import java.io.ByteArrayOutputStream

/** One picture with 00 00 00 01 start codes. */
internal class Picture(val data: ByteArray, val timeUs: Long, val isKey: Boolean)

/**
 * Puts the pictures of an RTP video stream together, going only by what is in the packets: whether it is H.264 or H.265,
 * and where a picture begins. Cameras get the rest wrong (the description, end marks, times, packet numbers), and nobody
 * notices because ffmpeg, which their own apps are made with, does not rely on it either.
 * [lossy]: packets can get lost on the way (UDP), so their numbers have to be looked at. A picture with a hole is left out,
 * and the next ones are shown nevertheless: a smear until the next key picture is better than a standstill.
 */
internal class RtpPictures(private val lossy: Boolean = true, clockUs: () -> Long = { System.nanoTime() / 1000 }) {
    /** Null until the stream has shown it. */
    var isHevc: Boolean? = null
        private set

    private val clock = PictureClock(clockUs)
    private val done = ArrayList<Picture>()

    /** The picture being collected. */
    private val picture = ByteArrayOutputStream()
    private var pictureStamp = 0L
    private var hasImage = false
    private var hasKey = false
    private var broken = false

    /** Nothing can be shown before the first key picture. */
    private var begun = false

    /** The last piece came in parts, so that more of them can follow; and the last one did not say that it is the end. */
    private var inParts = false
    private var open = false

    /** The last picture was given away because of its end mark. Some cameras also set it in the middle of pictures. */
    private var marked = false
    private var marksLie = false

    private var lastSeq = -1
    private var stamp = 0L

    /** Takes one RTP packet; gives the pictures that are complete with it. */
    fun add(p: ByteArray, size: Int = p.size): List<Picture> {
        if (size < 12 || p[0].toInt() and 0xC0 != 0x80) return emptyList()
        var from = 12 + 4 * (p[0].toInt() and 0x0F)
        if (p[0].toInt() and 0x10 != 0) {
            if (from + 4 > size) return emptyList()
            from += 4 + 4 * u16(p, from + 2)
        }
        val to = if (p[0].toInt() and 0x20 != 0) size - (p[size - 1].toInt() and 0xFF) else size
        // Some cameras leave the start code in.
        if (to - from > 4 && p[from].toInt() == 0 && p[from + 1].toInt() == 0) {
            if (p[from + 2].toInt() == 1) from += 3 else if (p[from + 2].toInt() == 0 && p[from + 3].toInt() == 1) from += 4
        }
        val seq = u16(p, 2)
        if (lossy && lastSeq >= 0 && seq != lastSeq && seq != (lastSeq + 1 and 0xFFFF)) lost()
        lastSeq = seq
        stamp = (u16(p, 4).toLong() shl 16) or u16(p, 6).toLong()
        if (to - from < 2) return emptyList() // too short for anything of use, but it had to be counted
        if (isHevc == null) isHevc = codecIn(p, from, to) ?: return emptyList()

        if (isHevc!!) takeHevc(p, from, to) else takeAvc(p, from, to)
        if (p[1].toInt() and 0x80 != 0 && !marksLie && !open && holdsImage()) {
            finish()
            marked = true
        }
        if (done.isEmpty()) return emptyList()
        return ArrayList(done).also { done.clear() }
    }

    private fun takeAvc(p: ByteArray, from: Int, to: Int) {
        val head = p[from].toInt()
        when (head and 0x1F) {
            28 -> p[from + 1].toInt().let { mark -> part(p, from + 2, to, mark, (head and 0xE0 or (mark and 0x1F)).toByte()) }
            24 -> several(p, from + 1, to)
            in 1..23 -> whole(p, from, to)
        }
    }

    private fun takeHevc(p: ByteArray, from: Int, to: Int) {
        val head = p[from].toInt()
        when (head shr 1 and 0x3F) {
            49 -> if (to - from > 3) p[from + 2].toInt().let { mark -> part(p, from + 3, to, mark, (head and 0x81 or (mark and 0x3F shl 1)).toByte(), p[from + 1]) }
            48 -> several(p, from + 2, to)
            in 0..47 -> whole(p, from, to)
        }
    }

    /** A part of a piece. [mark] tells whether it is the first or the last one, [head] is that of the whole piece. */
    private fun part(p: ByteArray, from: Int, to: Int, mark: Int, vararg head: Byte) {
        if (mark and 0x80 != 0) {
            begin(if (from < to) p[from].toInt() else 0, *head)
            inParts = true
        } else if (!inParts) return headless()
        append(p, from, to)
        open = mark and 0x40 == 0
    }

    private fun several(p: ByteArray, from: Int, to: Int) {
        var at = from
        while (at + 2 < to) {
            val n = u16(p, at)
            if (n == 0 || at + 2 + n > to) break
            whole(p, at + 2, at + 2 + n)
            at += 2 + n
        }
    }

    private fun whole(p: ByteArray, from: Int, to: Int) {
        val body = from + if (isHevc!!) 2 else 1
        if (body >= to) return
        begin(p[body].toInt(), *p.copyOfRange(from, body))
        append(p, body, to)
        inParts = false
        open = false
    }

    /** A piece begins with its [head]; [next] is the byte behind that. */
    private fun begin(next: Int, vararg head: Byte) {
        val type = typeOf(head[0], isHevc!!)
        val image = isImage(type)
        // The first bit of an image tells whether it is the first one of its picture.
        val opens = if (image) next and 0x80 != 0 else isPrelude(type)
        if (opens && (broken || holdsImage())) finish()
        if (image && !opens && !holdsImage()) headless()
        if (picture.size() == 0 || image && !hasImage) pictureStamp = stamp
        picture.write(START)
        picture.write(head)
        if (image) hasImage = true
        if (isKeyType(type)) hasKey = true
        marked = false
    }

    private fun append(p: ByteArray, from: Int, to: Int) {
        if (picture.size() < MAX_PICTURE) picture.write(p, from, to - from) else broken = true
    }

    /** What comes now is the rest of a picture whose beginning is lost, or was given away because of a wrong end mark. */
    private fun headless() {
        if (marked) marksLie = true
        marked = false
        broken = true
    }

    /** Something is missing before the next packet. */
    fun lost() {
        if (picture.size() > 0) broken = true
        marked = false
        inParts = false
    }

    private fun finish() {
        val key = hasKey || !hasImage && types().any(::isKeyType)
        if (!broken && (key || begun)) {
            done += Picture(picture.toByteArray(), clock.timeOf(pictureStamp), key)
            begun = true
        }
        picture.reset()
        hasImage = false
        hasKey = false
        broken = false
        inParts = false
        open = false
    }

    /** Some cameras send the image in one piece with the descriptions before it. */
    private fun holdsImage() = hasImage || types().any(::isImage)
    private fun types() = TsWriter.nalTypes(picture.toByteArray(), hevc = isHevc!!)

    private fun isImage(type: Int) = if (isHevc!!) type < 32 else type in 1..5
    private fun isKeyType(type: Int) = if (isHevc!!) type in 16..21 || type == 33 else type == 5 || type == 7

    /** Pieces that only come before an image: descriptions, remarks and the mark for a new picture. */
    private fun isPrelude(type: Int) = if (isHevc!!) type in 32..35 || type == 39 else type in 6..9

    private companion object {
        val START = byteArrayOf(0, 0, 0, 1)
        const val MAX_PICTURE = 8 * 1024 * 1024
        val AVC_PROFILES = setOf(66, 77, 88, 100, 110, 122, 244, 44)

        fun u16(p: ByteArray, at: Int) = (p[at].toInt() and 0xFF shl 8) or (p[at + 1].toInt() and 0xFF)
        fun typeOf(head: Byte, hevc: Boolean) = if (hevc) head.toInt() shr 1 and 0x3F else head.toInt() and 0x1F

        /** Told by the packets that describe the stream (true: H.265); null for all others. */
        fun codecIn(p: ByteArray, from: Int, to: Int): Boolean? = codecOf(p, from, to) ?: (from..to - 6).firstNotNullOfOrNull { i ->
            if (p[i].toInt() == 0 && p[i + 1].toInt() == 0 && p[i + 2].toInt() == 1) codecOf(p, i + 3, to) else null
        }

        fun codecOf(p: ByteArray, at: Int, to: Int): Boolean? {
            if (to - at < 3) return null
            val a = p[at].toInt() and 0xFF
            val b = p[at + 1].toInt() and 0xFF
            val c = p[at + 2].toInt() and 0xFF
            return when {
                b == 1 && (a == 0x40 || a == 0x42) -> true
                b == 1 && a == 0x62 && c and 0x80 != 0 && c and 0x3F in 32..33 -> true
                b == 1 && a == 0x60 && at + 5 < to && p[at + 4].toInt() in setOf(0x40, 0x42) -> true
                a and 0x9F == 7 && b in AVC_PROFILES -> false
                a and 0x9F == 28 && b and 0x9F == 0x87 && c in AVC_PROFILES -> false
                a and 0x9F == 24 && at + 3 < to && p[at + 3].toInt() and 0x9F == 7 -> false
                else -> null
            }
        }
    }
}

/**
 * Decides when a picture is shown. The camera's own times make the steps even, once they have proved to go with the clock.
 * Where the pictures are ahead of the clock or behind it is made up for bit by bit, and a standstill is left out: live
 * stays live.
 */
internal class PictureClock(private val clockUs: () -> Long) {
    private var started = false
    private var seen = 0L
    private var stamp = 0L

    /** Time that has passed, without standstills, and the time of the last picture. */
    private var passed = 0L
    private var shown = 0L

    /** How long the last pictures took, by the clock and by the camera. */
    private var count = 0
    private var real = 0L
    private var told = 0L
    private var trusted = false

    /** [stamp]: of the camera, 90 for a millisecond. */
    fun timeOf(stamp: Long): Long {
        val now = clockUs()
        val gap = now - seen
        val step = (stamp - this.stamp and 0xFFFFFFFFL) * 100 / 9
        seen = now
        this.stamp = stamp
        if (!started) {
            started = true
            return 0
        }
        if (gap >= STANDSTILL_US) {
            shown += USUAL_STEP_US
            passed = shown
            return shown
        }
        passed += gap
        real += gap
        told += minOf(step, STANDSTILL_US)
        if (++count == 16) {
            // Generous, because the pictures do not arrive evenly.
            trusted = told in real * 5 / 8..real * 8 / 5
            count = 0
            real = 0
            told = 0
        }
        val by = if (trusted && step < STANDSTILL_US) step else gap
        shown += maxOf(1000, by + (passed - shown - by) / 32)
        return shown
    }

    private companion object {
        const val STANDSTILL_US = 500_000L
        const val USUAL_STEP_US = 40_000L
    }
}
