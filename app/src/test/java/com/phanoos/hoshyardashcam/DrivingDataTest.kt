package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.data.CameraProfile
import com.phanoos.hoshyardashcam.data.DriveWatch
import com.phanoos.hoshyardashcam.data.StoredVideo
import com.phanoos.hoshyardashcam.data.Trip
import com.phanoos.hoshyardashcam.data.TripSum
import com.phanoos.hoshyardashcam.data.expiredOf
import com.phanoos.hoshyardashcam.data.profileForWifi
import com.phanoos.hoshyardashcam.data.surplusOf
import com.phanoos.hoshyardashcam.gps.GpsExtractor
import com.phanoos.hoshyardashcam.gps.GpsPoint
import com.phanoos.hoshyardashcam.gps.GpsTracks
import com.phanoos.hoshyardashcam.gps.pointAt
import com.phanoos.hoshyardashcam.ui.NightVision
import com.phanoos.hoshyardashcam.ui.distanceText
import com.phanoos.hoshyardashcam.ui.speedText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/** Trip report, GPS cache, storage limit and the choice of a camera for a Wi-Fi. */
class DrivingDataTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val t0 = 1_715_900_000_000L // a whole second

    /** [seconds] points, one per second, going north at [kmh]. */
    private fun drive(start: Long, seconds: Int, kmh: Double, lat0: Double = 35.7): List<GpsPoint> =
        List(seconds) { i -> GpsPoint(start + i * 1000L, lat0 + i * kmh / 3.6 / 111_195.0, 51.4, kmh.toFloat()) }

    // ---- Trips ----

    @Test
    fun `distance, time and speeds of a steady drive`() {
        val trip = Trip.of(listOf(t0 to drive(t0, 601, 72.0))).single()
        assertEquals(12_000.0, trip.meters, 30.0)
        assertEquals(600_000L, trip.drivingMs)
        assertEquals(72f, trip.topSpeed, .01f)
        assertEquals(72.0, TripSum(listOf(trip)).averageSpeed, .3)
    }

    @Test
    fun `front, rear and event copies of the same minute count once`() {
        val whole = drive(t0, 181, 60.0)
        val clips = listOf(whole.subList(0, 60), whole.subList(60, 120), whole.subList(120, 181), whole.subList(0, 60), whole.subList(50, 130))
        val trip = Trip.of(clips.map { it.first().timeMs to it }.shuffled()).single()
        assertEquals(181, trip.points.size)
        assertEquals(3000.0, trip.meters, 10.0)
    }

    @Test
    fun `a long break starts a new trip, a short stop does not`() {
        val a = drive(t0, 120, 50.0)
        val b = drive(t0 + 240_000, 120, 50.0, a.last().lat) // two minutes later
        val c = drive(t0 + 1_800_000, 120, 50.0, b.last().lat) // half an hour later
        val trips = Trip.of(listOf(a, b, c).map { it.first().timeMs to it })
        assertEquals(2, trips.size)
        assertEquals(240, trips[0].points.size)
        assertEquals(t0 + 1_800_000, trips[1].start)
    }

    @Test
    fun `standing at a light adds neither distance nor time`() {
        val a = drive(t0, 61, 60.0)
        val stop = List(120) { i -> GpsPoint(a.last().timeMs + (i + 1) * 1000L, a.last().lat + (i % 5) * 2e-5, 51.4 + (i % 3) * 3e-5, .4f) }
        val b = drive(stop.last().timeMs + 1000, 61, 60.0, a.last().lat)
        val trip = Trip.of(listOf(t0 to a + stop + b)).single()
        assertEquals(2000.0, trip.meters, 40.0)
        assertTrue("driving ${trip.drivingMs}", trip.drivingMs in 118_000..124_000)
    }

    @Test
    fun `a wrong position and a wrong speed do not spoil the numbers`() {
        val good = drive(t0, 121, 60.0)
        val bad = good.toMutableList()
        bad[50] = bad[50].copy(lat = bad[50].lat + 1.0) // 111 km away for a second
        bad[80] = bad[80].copy(speed = 250f)
        val trip = Trip.of(listOf(t0 to bad)).single()
        assertEquals(2000.0, trip.meters, 40.0)
        assertEquals(60f, trip.topSpeed, .01f)
    }

    @Test
    fun `a wrong first position is given up`() {
        val good = drive(t0, 121, 60.0)
        val trip = Trip.of(listOf(t0 to listOf(good[0].copy(lat = 0.0, lon = 0.0)) + good.drop(1))).single()
        assertEquals(2000.0, trip.meters, 100.0)
    }

    @Test
    fun `a parked car is no trip`() {
        val parked = List(600) { i -> GpsPoint(t0 + i * 1000L, 35.7 + (i % 7) * 2e-5, 51.4, .3f) }
        assertEquals(emptyList<Trip>(), Trip.of(listOf(t0 to parked)))
        assertEquals(emptyList<Trip>(), Trip.of(listOf(t0 to emptyList())))
        assertEquals(emptyList<Trip>(), Trip.of(emptyList()))
    }

    @Test
    fun `times are those of the camera clock even if one fix came late`() {
        val shift = 3 * 3_600_000L + 1_800_000L // Iran, UTC+3:30
        val whole = drive(t0, 180, 60.0)
        val clips = listOf(
            t0 + shift to whole.subList(25, 60), // no fix in the first 25 seconds
            t0 + 60_000 + shift to whole.subList(60, 120),
            t0 + 120_000 + shift to whole.subList(120, 180),
        )
        val trip = Trip.of(clips).single()
        assertEquals(t0 + 25_000 + shift, trip.start)
        assertEquals(t0 + 179_000 + shift, trip.end)
    }

    // ---- GPS files ----

    @Test
    fun `a route written for a clip is read back`() {
        val video = File(folder.root, "CLIP_20240517_083000.mp4").apply { writeBytes(ByteArray(100)) }
        val route = listOf(
            GpsPoint(t0, 35.712345, 51.398765, 63f, 271.5f),
            GpsPoint(t0 + 1000, -33.912345, -70.598765, 0f, 0f),
            GpsPoint(t0 + 2000, 0.000123, 9.99999, 120f, 359.9f),
        )
        File(folder.root, "CLIP_20240517_083000.NMEA").writeText(GpsExtractor.toNmea(route))
        val back = GpsExtractor.extract(video)
        assertEquals(3, back.size)
        route.zip(back).forEach { (a, b) ->
            assertEquals(a.timeMs, b.timeMs)
            assertEquals(a.lat, b.lat, 1e-6)
            assertEquals(a.lon, b.lon, 1e-6)
            assertEquals(a.speed, b.speed, .1f)
            assertEquals(a.bearing, b.bearing, .1f)
        }
        assertEquals(route[1].lat, pointAt(back, 1500).lat, 1e-6)
    }

    @Test
    fun `a track is kept until the video changes`() {
        val video = File(folder.root, "2024_0517_083000.mp4").apply { writeBytes(ByteArray(100)) }
        val nmea = File(folder.root, "2024_0517_083000.NMEA").apply { writeText(GpsExtractor.toNmea(drive(t0, 5, 50.0))) }
        val cache = File(folder.root, "gps")
        val tracks = GpsTracks(cache)
        val first = tracks.of(video)
        assertEquals(5, first.size)
        assertEquals(first, tracks.of(video))
        assertEquals(1, cache.listFiles()!!.size)
        // Read from the cache, not from the video: a changed entry shows it.
        cache.listFiles()!!.single().writeText("$t0,1.5,2.5,3.5,4.5")
        assertEquals(listOf(GpsPoint(t0, 1.5, 2.5, 3.5f, 4.5f)), tracks.of(video))
        nmea.writeText(GpsExtractor.toNmea(drive(t0, 9, 50.0)))
        assertEquals(9, tracks.of(video).size)
    }

    @Test
    fun `no GPS is remembered too, and a damaged cache file is ignored`() {
        val video = File(folder.root, "2024_0517_083100.mp4").apply { writeBytes(ByteArray(100)) }
        val cache = File(folder.root, "gps")
        assertEquals(emptyList<GpsPoint>(), GpsTracks(cache).of(video))
        assertEquals(emptyList<GpsPoint>(), GpsTracks(cache).of(video))
        cache.listFiles()!!.single().writeText("half a li")
        assertEquals(emptyList<GpsPoint>(), GpsTracks(cache).of(video))
    }

    // ---- Storage limit ----

    @Test
    fun `the oldest videos go first and no more than needed`() {
        val videos = listOf(3L, 1L, 4L, 2L).map { StoredVideo(File("v$it"), 100, it) }
        fun names(used: Long, limit: Long) = surplusOf(videos, used, limit).map { it.name }
        assertEquals(emptyList<String>(), names(400, 400))
        assertEquals(listOf("v1"), names(401, 400))
        assertEquals(listOf("v1", "v2"), names(450, 250))
        // Photos and event videos alone are over the limit: everything that may go goes, nothing else.
        assertEquals(listOf("v1", "v2", "v3", "v4"), names(10_000, 100))
    }

    // ---- Automatic connection ----

    @Test
    fun `the camera with this Wi-Fi is chosen, the last used of several`() {
        val a = CameraProfile(id = "a", name = "A", wifiSsid = "Cam_1", lastUsed = 5)
        val b = CameraProfile(id = "b", name = "B", wifiSsid = "Cam_1", lastUsed = 9)
        val c = CameraProfile(id = "c", name = "C", wifiSsid = "", lastUsed = 20)
        assertEquals("b", profileForWifi("Cam_1", listOf(a, b, c))?.id)
        assertNull(profileForWifi("cam_1", listOf(a, b, c)))
        assertNull(profileForWifi("", listOf(a, b, c)))
        assertNull(profileForWifi(null, listOf(a, b, c)))
    }

    // ---- Night vision ----

    @Test
    fun `each level is brighter, gray stays gray and nothing turns transparent`() {
        fun apply(level: Int, r: Float, g: Float, b: Float): List<Float> {
            val m = NightVision.matrix(level)
            return (0..3).map { m[it * 5] * r + m[it * 5 + 1] * g + m[it * 5 + 2] * b + m[it * 5 + 3] * 255 + m[it * 5 + 4] }
        }
        var last = 0f
        for (level in 0..NightVision.MAX) {
            val (r, g, b, a) = apply(level, 40f, 40f, 40f)
            assertEquals(r, g, .01f)
            assertEquals(g, b, .01f)
            assertEquals(255f, a, .01f)
            assertTrue("level $level: $r", r > last)
            last = r
        }
        assertEquals(listOf(10f, 200f, 30f, 255f), apply(0, 10f, 200f, 30f))
    }

    // ---- Warnings while driving ----

    @Test
    fun `speed warning comes once above the limit, again after a while, and anew after slowing down`() {
        val w = DriveWatch()
        fun at(second: Int, kmh: Float) = DriveWatch.Alert.SPEED in w.feed(1_000_000L + second * 1000, kmh, 90, 0)
        assertEquals(false, at(0, 90f))
        assertEquals(false, at(1, 92f)) // GPS is not exact
        assertEquals(true, at(2, 95f))
        assertEquals(false, at(3, 95f))
        assertEquals(true, at(22, 95f))
        assertEquals(false, at(23, 88f))
        assertEquals(true, at(24, 95f))
        assertTrue(w.feed(2_000_000, 200f, 0, 0).isEmpty()) // switched off
    }

    @Test
    fun `break reminder counts driving, and a rest starts it again`() {
        val w = DriveWatch()
        var now = 5_000_000L
        fun drive(minutes: Int, kmh: Float) = (1..minutes * 60).count { now += 1000; DriveWatch.Alert.BREAK in w.feed(now, kmh, 0, 1) }
        assertEquals(0, drive(40, 60f))
        assertEquals(0, drive(5, 0f)) // a traffic light is no rest
        assertEquals(0, drive(19, 60f))
        assertEquals(1, drive(2, 60f))
        assertEquals(1, drive(15, 60f)) // and once more if nobody stops
        assertEquals(0, drive(16, 0f))
        assertEquals(0, drive(59, 60f))
        assertEquals(1, drive(2, 60f))
        now += 40 * 60_000L // the app was closed
        assertEquals(0, drive(30, 60f))
    }

    @Test
    fun `only videos that are on the phone long enough expire`() {
        val day = 86_400_000L
        val now = 100 * day
        val v = listOf(1L, 6, 8, 50).map { StoredVideo(File("$it.mp4"), 1, now - it * day) } + StoredVideo(File("unknown.mp4"), 1, Long.MAX_VALUE)
        assertEquals(listOf("8.mp4", "50.mp4"), expiredOf(v, 7, now).map { it.name })
    }

    @Test
    fun `speed and distance in both units`() {
        assertEquals("100 km/h", speedText(100.0, false, Locale.US))
        assertEquals("62 mph", speedText(100.0, true, Locale.US))
        assertEquals("1.5 km", distanceText(1500.0, false, 1, Locale.US))
        assertEquals("1.0 mi", distanceText(1609.3, true, 1, Locale.US))
    }
}
