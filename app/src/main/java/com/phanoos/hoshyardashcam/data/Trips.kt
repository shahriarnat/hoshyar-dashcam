package com.phanoos.hoshyardashcam.data

import com.phanoos.hoshyardashcam.gps.GpsPoint
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** One drive, put together from the GPS tracks of the videos recorded on it. */
class Trip(
    val points: List<GpsPoint>,
    /** Added to the GPS time to get the time of the camera's clock, which also names the videos. */
    private val clockShift: Long,
) {
    val start: Long get() = points.first().timeMs + clockShift
    val end: Long get() = points.last().timeMs + clockShift
    val meters: Double

    /** Time in motion, without waiting at lights or in a parking space. */
    val drivingMs: Long

    /** km/h */
    val topSpeed: Float

    init {
        var way = 0.0
        var driving = 0L
        var anchor = points.first()
        var last = anchor
        var strays = 0
        for (p in points.drop(1)) {
            val step = metersBetween(anchor, p)
            val dt = p.timeMs - last.timeMs
            val moving = maxOf(p.speed, last.speed) >= MOVING_KMH
            if (!moving && step < JITTER_M) {
                // Standing: GPS positions wander around, which is no distance.
                last = p
                continue
            }
            if (step * 1000 / maxOf(p.timeMs - anchor.timeMs, 1000L) > MAX_MPS) {
                // One position far off is an error; if the next ones agree with it, the old one was.
                if (++strays >= 3) { anchor = p; last = p; strays = 0 }
                continue
            }
            strays = 0
            way += step
            driving += dt
            anchor = p
            last = p
        }
        meters = way
        drivingMs = driving
        // A single high value between two low ones is a GPS error, not a speed.
        topSpeed = points.indices.maxOf { i ->
            minOf(points[i].speed, maxOf(points.getOrNull(i - 1)?.speed ?: 0f, points.getOrNull(i + 1)?.speed ?: 0f))
        }
    }

    companion object {
        /** A longer break in the recording means a new trip. */
        private const val BREAK_MS = 5 * 60_000L
        private const val MOVING_KMH = 2f
        private const val JITTER_M = 30.0
        private const val MAX_MPS = 100.0
        /** Less than this is not a trip (parked, or a car being moved). */
        private const val MIN_TRIP_M = 100.0

        /** [clips]: start time (from the file name) and GPS track of each video, in any order; front and rear may repeat. */
        fun of(clips: List<Pair<Long, List<GpsPoint>>>): List<Trip> {
            val withGps = clips.filter { it.second.isNotEmpty() }
            if (withGps.isEmpty()) return emptyList()
            // GPS time is UTC, or the camera's own clock with some models. The first fix may come late in a
            // video: the middle value of all videos is right anyway.
            val shift = withGps.map { (start, track) -> start - track.first().timeMs }.sorted().let { it[it.size / 2] }
            val points = withGps.flatMap { it.second }.sortedBy { it.timeMs }.distinctBy { it.timeMs / 1000 }
            val parts = ArrayList<MutableList<GpsPoint>>()
            for (p in points) {
                val part = parts.lastOrNull()
                if (part == null || p.timeMs - part.last().timeMs > BREAK_MS) parts += mutableListOf(p) else part += p
            }
            return parts.map { Trip(it, shift) }.filter { it.meters >= MIN_TRIP_M }
        }

        fun metersBetween(a: GpsPoint, b: GpsPoint): Double {
            val lat1 = Math.toRadians(a.lat)
            val lat2 = Math.toRadians(b.lat)
            val h = sin((lat2 - lat1) / 2).pow(2) + cos(lat1) * cos(lat2) * sin(Math.toRadians(b.lon - a.lon) / 2).pow(2)
            return 2 * 6_371_000 * asin(sqrt(h.coerceIn(0.0, 1.0)))
        }
    }
}

/** What a day's trips (or a single one) add up to. */
class TripSum(trips: List<Trip>) {
    val meters = trips.sumOf { it.meters }
    val drivingMs = trips.sumOf { it.drivingMs }
    val topSpeed = trips.maxOfOrNull { it.topSpeed } ?: 0f

    /** km/h while driving */
    val averageSpeed: Double = if (drivingMs > 0) meters / drivingMs * 3600 else 0.0
}
