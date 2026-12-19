package com.phanoos.hoshyardashcam.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.data.DayTimeline
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

private val ParkBlue = Color(0xFF4FC3F7)
private val TickColor = Color(0xFF6B7380)
private const val DAY_MS = 24 * 60 * 60_000L

/** Label steps: the smallest one that leaves room for a label is used. */
private val STEPS = longArrayOf(
    10_000, 30_000, 60_000, 2 * 60_000, 5 * 60_000, 10 * 60_000, 15 * 60_000, 30 * 60_000,
    60 * 60_000, 2 * 60 * 60_000, 3 * 60 * 60_000, 6 * 60 * 60_000,
)

/**
 * A horizontal day timeline with a fixed playhead in the middle (dashcam style).
 * Drag to scrub, pinch to zoom, tap to jump. [onSeek] is called once when a gesture ends,
 * not on every frame, so cameras are not flooded with range requests.
 * Always laid out left to right (time runs left to right also in Persian).
 */
@Composable
fun TimelineBar(
    timeline: DayTimeline,
    dayStart: Long,
    current: Long,
    onSeek: (Long) -> Unit,
    onScrub: (Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    // Zoom: milliseconds per pixel. 0 = not initialised yet (fit the recorded span on first layout).
    // Keyed by day only: the timeline object is rebuilt whenever a clip length becomes known,
    // which must not reset the user's zoom or cancel a drag.
    var msPerPx by remember(dayStart) { mutableFloatStateOf(0f) }
    var dragTime by remember { mutableStateOf<Long?>(null) }
    val center = dragTime ?: current
    val latestCurrent by rememberUpdatedState(current)
    val latestSeek by rememberUpdatedState(onSeek)
    val latestScrub by rememberUpdatedState(onScrub)
    val minT = dayStart
    val maxT = dayStart + DAY_MS

    ForceLtr {
        Canvas(
            modifier.pointerInput(dayStart) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var t = dragTime ?: latestCurrent
                    var moved = false
                    var totalMove = 0f
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.none { it.pressed }) break
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            totalMove += abs(pan.x)
                            if (zoom != 1f && msPerPx > 0f) {
                                val maxScale = DAY_MS.toFloat() / size.width
                                msPerPx = (msPerPx / zoom).coerceIn(200f, maxScale)
                            }
                            if (totalMove > viewConfiguration.touchSlop || zoom != 1f) {
                                moved = true
                                t = (t - (pan.x * msPerPx).toLong()).coerceIn(minT, maxT)
                                dragTime = t
                                latestScrub(t)
                            }
                            event.changes.forEach { if (it.positionChange() != Offset.Zero) it.consume() }
                        }
                        if (!moved) {
                            // Tap: jump to the tapped time.
                            t = ((dragTime ?: latestCurrent) + ((down.position.x - size.width / 2f) * msPerPx).toLong()).coerceIn(minT, maxT)
                        }
                        latestSeek(t)
                    } finally {
                        // Also when the gesture is cancelled: never leave the playhead stuck at a drag position.
                        dragTime = null
                        latestScrub(null)
                    }
                }
            },
        ) {
            val w = size.width
            val h = size.height
            if (msPerPx == 0f) {
                val span = (timeline.lastEnd - timeline.firstStart).coerceAtLeast(30 * 60_000L)
                msPerPx = (span * 1.15f / w).coerceIn(200f, DAY_MS.toFloat() / w)
            }
            val x = { time: Long -> w / 2f + (time - center) / msPerPx }
            val left = center - (w / 2f * msPerPx).toLong()
            val right = center + (w / 2f * msPerPx).toLong()

            // Background and the part of the day outside 00:00–24:00.
            drawRect(Color(0xFF12161C))
            if (left < minT) drawRect(Color(0xFF0A0C10), Offset.Zero, Size(x(minT).coerceAtLeast(0f), h))
            if (right > maxT) drawRect(Color(0xFF0A0C10), Offset(x(maxT), 0f), Size(w - x(maxT), h))

            // Ticks and labels.
            val labelPx = 90f
            val step = STEPS.firstOrNull { it / msPerPx >= labelPx } ?: STEPS.last()
            val minor = step / 5
            val labelStyle = TextStyle(color = Color(0xFFB4BAC4), fontSize = 11.sp)
            val axisY = h * 0.30f
            var tick = alignDown(left, minor, dayStart)
            while (tick <= right) {
                val tx = x(tick)
                val major = (tick - dayStart) % step == 0L
                drawLine(TickColor, Offset(tx, axisY - if (major) 10f else 5f), Offset(tx, axisY), strokeWidth = if (major) 2f else 1f)
                if (major && tick in minT..maxT) {
                    val label = timeLabel(tick, step < 60_000)
                    val layout = measurer.measure(label, labelStyle)
                    drawText(layout, topLeft = Offset(tx - layout.size.width / 2f, axisY - 12f - layout.size.height))
                }
                tick += minor
            }
            drawLine(TickColor, Offset(0f, axisY), Offset(w, axisY), strokeWidth = 1f)

            // Clips.
            val top = h * 0.40f
            val bottom = h * 0.80f
            timeline.clips.forEachIndexed { i, c ->
                val x1 = x(c.start)
                val x2 = x(timeline.endOf(i))
                if (x2 < 0 || x1 > w) return@forEachIndexed
                val color = when (c.category) {
                    Category.EVENT -> EventOrange
                    Category.PARKING -> ParkBlue
                    else -> Amber
                }
                val playing = current >= c.start && current < timeline.endOf(i)
                drawRoundRect(
                    color.copy(alpha = if (playing) 1f else 0.7f),
                    topLeft = Offset(x1, top),
                    size = Size((x2 - x1 - 1.5f).coerceAtLeast(2f), bottom - top),
                    cornerRadius = CornerRadius(4f, 4f),
                )
            }
            // Photos as small markers under the clips.
            timeline.photoTimes.forEach { p ->
                val px = x(p)
                if (px in 0f..w) drawCircle(Color.White.copy(alpha = .8f), 4f, Offset(px, bottom + 10f))
            }

            // Playhead with the current time.
            val cx = w / 2f
            drawLine(Color.White, Offset(cx, h * 0.34f), Offset(cx, h), strokeWidth = 3f)
            val tri = Path().apply {
                moveTo(cx - 9f, h * 0.34f - 2f); lineTo(cx + 9f, h * 0.34f - 2f); lineTo(cx, h * 0.34f + 10f); close()
            }
            drawPath(tri, Color.White)
            val now = measurer.measure(
                timeLabel(center, true),
                TextStyle(color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Bold),
            )
            val bx = (cx - now.size.width / 2f - 8f).coerceIn(0f, w - now.size.width - 16f)
            drawRoundRect(
                if (dragTime != null) Color.White else Amber,
                topLeft = Offset(bx, 0f),
                size = Size(now.size.width + 16f, now.size.height + 4f),
                cornerRadius = CornerRadius(8f, 8f),
            )
            drawText(now, topLeft = Offset(bx + 8f, 2f))
        }
    }
}

/** Aligns [t] down to a multiple of [step] counted from [origin] (local midnight). */
private fun alignDown(t: Long, step: Long, origin: Long): Long {
    val d = t - origin
    return origin + Math.floorDiv(d, step) * step
}

private fun timeLabel(t: Long, seconds: Boolean): String {
    val c = Calendar.getInstance().apply { timeInMillis = t }
    val hh = c.get(Calendar.HOUR_OF_DAY)
    val mm = c.get(Calendar.MINUTE)
    return if (seconds) String.format(Locale.getDefault(), "%02d:%02d:%02d", hh, mm, c.get(Calendar.SECOND))
    else String.format(Locale.getDefault(), "%02d:%02d", hh, mm)
}
