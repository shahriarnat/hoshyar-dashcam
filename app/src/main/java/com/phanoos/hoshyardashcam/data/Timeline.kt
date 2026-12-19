package com.phanoos.hoshyardashcam.data

import com.phanoos.hoshyardashcam.cam.CamFile
import com.phanoos.hoshyardashcam.cam.Category
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/** One video on the timeline. [start] is epoch millis (from the file name when possible). */
data class TimelineClip(
    val uri: String,
    val name: String,
    val start: Long,
    /** Real length when known (local files); null = estimate from the next clip. */
    val durationMs: Long? = null,
    val category: Category = Category.NORMAL,
    val lens: String? = null,
    val local: File? = null,
    val camFile: CamFile? = null,
) {
    /** Lens used for filtering: files without a lens marker count as the front camera. */
    val lensKey: String get() = lens ?: LENS_FRONT
}

const val LENS_FRONT = "front"

/**
 * The clips of one day laid end to end, as dashcams record them (loop recording).
 * Pure logic, no Android types, so it can be unit-tested.
 */
class DayTimeline(clips: List<TimelineClip>, val photoTimes: List<Long> = emptyList()) {
    /** Sorted by start; for two clips starting within a second of each other only one is kept (event wins). */
    val clips: List<TimelineClip>

    /** End time (epoch ms) of each clip in [clips]. */
    private val ends: LongArray

    init {
        val sorted = clips.sortedWith(compareBy<TimelineClip> { it.start }.thenBy { priority(it.category) })
        val unique = ArrayList<TimelineClip>(sorted.size)
        for (c in sorted) {
            val prev = unique.lastOrNull()
            if (prev != null && c.start - prev.start < 1000) continue // same moment (e.g. copied into the event folder)
            unique += c
        }
        this.clips = unique
        // Typical clip length, for clips whose length cannot be estimated from the next clip.
        val gaps = (1 until unique.size).map { unique[it].start - unique[it - 1].start }.filter { it in 1..MAX_CLIP_MS }
        val known = unique.mapNotNull { it.durationMs }.filter { it > 0 }
        val typical = median(known.ifEmpty { gaps }) ?: DEFAULT_CLIP_MS
        ends = LongArray(unique.size) { i ->
            val c = unique[i]
            val next = unique.getOrNull(i + 1)?.start
            val own = c.durationMs?.takeIf { it > 0 }
            // Unknown length: up to the next clip, unless that gap is a break in recording.
            val gap = next?.let { it - c.start }?.takeIf { it in 1..MAX_CLIP_MS }
            var end = c.start + (own ?: gap ?: typical)
            end = minOf(end, c.start + MAX_CLIP_MS)
            if (next != null) end = minOf(end, next)
            maxOf(end, c.start + 1)
        }
    }

    val isEmpty get() = clips.isEmpty()
    val firstStart: Long get() = clips.firstOrNull()?.start ?: 0
    val lastEnd: Long get() = if (ends.isEmpty()) 0 else ends.last()

    fun endOf(i: Int): Long = ends[i]

    /**
     * Clip index and offset inside it for a time on the timeline.
     * A time in a gap (or before the first clip) snaps to the start of the next clip;
     * a time after the last clip snaps to the end of the last clip.
     */
    fun locate(time: Long): Pair<Int, Long> {
        if (clips.isEmpty()) return 0 to 0L
        for (i in clips.indices) {
            val s = clips[i].start
            if (time < s) return i to 0L
            if (time < ends[i]) return i to (time - s)
        }
        val last = clips.lastIndex
        return last to (ends[last] - clips[last].start)
    }

    /** Timeline time for a position inside clip [index]. */
    fun timeAt(index: Int, positionMs: Long): Long =
        clips.getOrNull(index)?.let { it.start + positionMs.coerceAtLeast(0) } ?: 0

    /** Index of the clip containing [time], or -1 when [time] falls in a gap. */
    fun indexAt(time: Long): Int {
        for (i in clips.indices) if (time >= clips[i].start && time < ends[i]) return i
        return -1
    }

    companion object {
        /** Longest plausible single clip; longer gaps are breaks in recording. */
        const val MAX_CLIP_MS = 5 * 60_000L
        const val DEFAULT_CLIP_MS = 60_000L

        private fun priority(c: Category) = when (c) {
            Category.EVENT -> 0
            Category.PARKING -> 1
            else -> 2
        }

        private fun median(v: List<Long>): Long? = if (v.isEmpty()) null else v.sorted()[v.size / 2]

        /** Local midnight (epoch ms) of [time]. */
        fun dayOf(time: Long, zone: TimeZone = TimeZone.getDefault()): Long =
            Calendar.getInstance(zone).apply {
                timeInMillis = time
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis

        /** Groups clips by local day, newest day first. */
        fun groupByDay(clips: List<TimelineClip>, zone: TimeZone = TimeZone.getDefault()): List<Pair<Long, List<TimelineClip>>> =
            clips.filter { it.start > 0 }.groupBy { dayOf(it.start, zone) }.toList().sortedByDescending { it.first }
    }
}
