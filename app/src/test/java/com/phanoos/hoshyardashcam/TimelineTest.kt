package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.cam.timeFromFileName
import com.phanoos.hoshyardashcam.data.DayTimeline
import com.phanoos.hoshyardashcam.data.TimelineClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class TimelineTest {
    private val min = 60_000L
    private val t0 = 1_700_000_000_000L

    private fun clip(startMin: Double, dur: Long? = null, cat: Category = Category.NORMAL, name: String = "c$startMin") =
        TimelineClip(uri = name, name = name, start = t0 + (startMin * min).toLong(), durationMs = dur, category = cat)

    @Test
    fun consecutiveClipsWithoutDurationEndAtTheNextStart() {
        val tl = DayTimeline(listOf(clip(0.0), clip(3.0), clip(6.0)))
        assertEquals(t0 + 3 * min, tl.endOf(0))
        assertEquals(t0 + 6 * min, tl.endOf(1))
        // Last clip: typical length (3 min) from the gaps.
        assertEquals(t0 + 9 * min, tl.endOf(2))
    }

    @Test
    fun knownDurationLeavesAGapThatSnapsToTheNextClip() {
        val tl = DayTimeline(listOf(clip(0.0, dur = 10_000), clip(3.0, dur = 10_000)))
        assertEquals(t0 + 10_000, tl.endOf(0))
        // Inside the first clip.
        assertEquals(0 to 5_000L, tl.locate(t0 + 5_000))
        // In the gap -> start of the next clip.
        assertEquals(1 to 0L, tl.locate(t0 + 60_000))
        assertEquals(-1, tl.indexAt(t0 + 60_000))
        // Before the first clip -> first clip.
        assertEquals(0 to 0L, tl.locate(t0 - 1000))
        // After the end -> end of the last clip.
        assertEquals(1 to 10_000L, tl.locate(t0 + 10 * min))
    }

    @Test
    fun overlappingDurationIsCutAtTheNextClip() {
        val tl = DayTimeline(listOf(clip(0.0, dur = 5 * min), clip(3.0)))
        assertEquals(t0 + 3 * min, tl.endOf(0))
    }

    @Test
    fun longRecordingBreakIsNotFilledAndClipIsCapped() {
        val tl = DayTimeline(listOf(clip(0.0), clip(120.0)))
        // A 2 h gap is a break: the first clip is capped (no other clip lengths -> default 1 min).
        assertEquals(t0 + DayTimeline.DEFAULT_CLIP_MS, tl.endOf(0))
        assertEquals(1 to 0L, tl.locate(t0 + 30 * min))
    }

    @Test
    fun sameMomentKeepsTheEventCopy() {
        val tl = DayTimeline(listOf(clip(0.0, name = "normal"), clip(0.0, cat = Category.EVENT, name = "event"), clip(3.0)))
        assertEquals(2, tl.clips.size)
        assertEquals(Category.EVENT, tl.clips[0].category)
    }

    @Test
    fun timeAtAndLocateRoundTrip() {
        val tl = DayTimeline(listOf(clip(0.0), clip(3.0), clip(6.0)))
        val t = tl.timeAt(1, 42_000)
        assertEquals(1 to 42_000L, tl.locate(t))
    }

    @Test
    fun groupsByLocalDayNewestFirst() {
        val utc = TimeZone.getTimeZone("UTC")
        val day1 = 1_700_006_400_000L // 2023-11-15 00:00 UTC
        val clips = listOf(
            TimelineClip("a", "a", day1 + 10 * min),
            TimelineClip("b", "b", day1 + 24 * 60 * min + 5 * min),
            TimelineClip("c", "c", 0), // unknown time is dropped
        )
        val days = DayTimeline.groupByDay(clips, utc)
        assertEquals(2, days.size)
        assertEquals(day1 + 24 * 60 * min, days[0].first)
        assertEquals(day1, days[1].first)
    }

    @Test
    fun parsesDashcamFileNames() {
        val a = timeFromFileName("2024_0517_123500_003.MP4")
        val b = timeFromFileName("20240517123500_0003_F.MP4")
        assertTrue(a > 0)
        assertEquals(a, b)
        assertEquals(0L, timeFromFileName("IMG_0001.JPG"))
    }
}
