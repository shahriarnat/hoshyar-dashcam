package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.CamFile
import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.cam.DashCam
import com.phanoos.hoshyardashcam.cam.Detector
import com.phanoos.hoshyardashcam.cam.LiveType
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.Closeable
import java.util.Calendar
import java.util.Collections
import java.util.concurrent.TimeUnit

/** The cameras with a protocol of their own: found by the real search, then used like the app does. */
class SocketCamerasTest {
    @get:Rule
    internal val skip = SkipReservedPorts()

    private val open = ArrayList<Closeable>()
    private val log = Collections.synchronizedList(ArrayList<String>())
    private val client = OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).build()

    private fun bytes(size: Int, seed: Int) = ByteArray(size) { (it * 31 + it / 251 + seed).toByte() }
    private val normal = FakeFile("normal", "20240501_101112.mp4", bytes(2_600_000, 1))
    private val event = FakeFile("event", "20240502_080000.mp4", bytes(300_000, 2), isEvent = true)
    private val photo = FakeFile("photo", "20240503_090000.jpg", bytes(40_000, 3))
    private val files = listOf(normal, event, photo)

    private fun <T : FakeCamera> start(camera: T): T = camera.also { open += it }

    @After
    fun stop() = open.forEach { it.close() }

    private fun find(custom: String?, gateway: String? = null, protocol: String = "auto"): Detector.Result? = runBlocking {
        Detector({ "127.0.0.5" }, { log += it }, defaultHosts = emptyList()).detect(gateway, custom, protocol, null)
    }?.also { r -> open += Closeable { r.cam.close() } }

    /** Found by itself at [ip]. Only if the usual port is not to be had on this computer, the search is told where to look. */
    private fun connect(ip: String, protocol: String): DashCam {
        val port = open.filterIsInstance<FakeCamera>().last().port
        val r = if (port == USUAL_PORT[protocol]) find(null, gateway = ip) else find("$ip:$port", protocol = protocol)
        assertEquals(log.joinToString("\n"), protocol, r?.cam?.protocolId)
        return r!!.cam.also { runBlocking { it.onConnected() } }
    }

    private fun get(url: String, from: Int? = null): Pair<Int, ByteArray> =
        client.newCall(Request.Builder().url(url).apply { from?.let { header("Range", "bytes=$it-") } }.build()).execute().use { it.code to it.body!!.bytes() }

    /** Lists, downloads, jumps into the middle and deletes: the same for every camera. */
    private fun checkFiles(cam: DashCam, fake: FakeCamera, hasThumbs: Boolean = true): List<CamFile> = runBlocking {
        cam.enterBrowse()
        val list = cam.listFiles()
        assertEquals(listOf(Category.PHOTO, Category.EVENT, Category.NORMAL), list.map { it.category })
        assertEquals(listOf(false, true, false), list.map { it.locked })
        val c = Calendar.getInstance().apply { timeInMillis = list[2].time }
        assertEquals(listOf(2024, 4, 1, 10, 11, 12), listOf(Calendar.YEAR, Calendar.MONTH, Calendar.DAY_OF_MONTH, Calendar.HOUR_OF_DAY, Calendar.MINUTE, Calendar.SECOND).map(c::get))
        val (code, all) = get(list[2].url)
        assertEquals(200, code)
        assertArrayEquals(normal.content, all)
        val (partial, rest) = get(list[1].url, 123_456)
        assertEquals(206, partial)
        assertArrayEquals(event.content.copyOfRange(123_456, event.content.size), rest)
        if (hasThumbs) assertArrayEquals(FakeCamera.THUMB, get(list[1].thumbUrl!!).second)
        assertTrue(cam.delete(list[1]))
        assertEquals(listOf(normal, photo), fake.files.toList())
        assertEquals(2, cam.listFiles().size)
        cam.exitBrowse()
        list
    }

    @Test
    fun goPlus() = runBlocking {
        val fake = start(FakeGoPlus("127.0.0.100", files))
        val cam = connect("127.0.0.100", "goplus")
        assertEquals("127.0.0.100:${fake.port}", cam.host)
        assertEquals(LiveType.MJPEG, cam.liveSources().first().type)
        val list = checkFiles(cam, fake)
        assertEquals("20240501101112_MOVI0001.avi", list[2].name)
        assertEquals("looking at files must not leave the camera without recording", true, cam.isRecording())
        assertTrue(cam.setRecording(false))
        assertFalse(fake.recording)
        assertTrue(cam.setRecording(true))
        assertTrue(cam.setRecording(true)) // "start or stop" must not be sent twice
        assertTrue(fake.recording)
        assertTrue(cam.takePhoto())
        assertEquals(true, cam.isRecording())
        assertEquals(5_000_000L * 1024, cam.sdInfo()?.freeBytes)
        assertTrue(cam.syncTime())
        val now = Calendar.getInstance()
        assertEquals(listOf(now.get(Calendar.YEAR) and 0xFF, now.get(Calendar.YEAR) shr 8, now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH)), fake.clock!!.take(4))
        fake.busyAnswers = 2
        assertTrue(cam.heartbeat())
    }

    @Test
    fun goPlusVideoCanBePlayedWhileItIsStillArriving() = runBlocking {
        start(FakeGoPlus("127.0.0.101", files, isNew = true, pieceDelayMs = 15)) // 80 pieces: more than a second
        val cam = connect("127.0.0.101", "goplus")
        assertEquals(LiveType.RTSP, cam.liveSources().first().type)
        val f = cam.listFiles().last()
        assertEquals("20240501101112_MOVI0001.mp4", f.name)
        val start = System.nanoTime()
        client.newCall(Request.Builder().url(f.url).build()).execute().use { r ->
            val first = ByteArray(10_000).also { java.io.DataInputStream(r.body!!.byteStream()).readFully(it) }
            assertArrayEquals(normal.content.copyOf(10_000), first)
            assertTrue("the beginning must not wait for the end", System.nanoTime() - start < 800_000_000)
            // A second reader jumps ahead while the first one is still there.
            assertArrayEquals(normal.content.copyOfRange(2_000_000, normal.content.size), get(f.url, 2_000_000).second)
        }
    }

    @Test
    fun goPlusDownloadThatBreaksOffIsNoticed() = runBlocking {
        val fake = start(FakeGoPlus("127.0.0.102", files, pieceDelayMs = 20))
        val cam = connect("127.0.0.102", "goplus")
        val f = cam.listFiles().last()
        val result = runCatching {
            client.newCall(Request.Builder().url(f.url).build()).execute().use { r ->
                r.body!!.byteStream().read()
                fake.close()
                r.body!!.bytes()
            }
        }
        assertTrue("half a video must not look like a whole one", result.isFailure)
    }

    @Test
    fun icatch() = runBlocking {
        val fake = start(FakeIcatch("127.0.0.103", files))
        val cam = connect("127.0.0.103", "icatch")
        assertEquals("SBC V50", find("127.0.0.103:${fake.port}", protocol = "icatch")?.info?.model)
        checkFiles(cam, fake)
        assertTrue(cam.setRecording(true)) // it does already: "busy" is fine
        assertTrue(cam.setRecording(false))
        assertFalse(fake.recording)
        assertTrue(cam.setRecording(true))
        assertTrue(fake.recording)
        assertTrue(cam.takePhoto())
        assertTrue(cam.syncTime())
        assertTrue(fake.clock, Regex("""\d{8}T\d{6}\.0""").matches(fake.clock!!))
        assertEquals(32_000_000_000, cam.sdInfo()?.totalBytes)
        assertTrue(cam.heartbeat())
        assertTrue(fake.probeAnswered)
    }

    @Test
    fun icatchThatOnlySendsWholeFiles() = runBlocking {
        val fake = start(FakeIcatch("127.0.0.104", files, partial = false))
        checkFiles(connect("127.0.0.104", "icatch"), fake)
        assertTrue("101B" !in fake.log)
    }

    @Test
    fun ambarella() = runBlocking {
        val fake = start(FakeAmba("127.0.0.105", files))
        val cam = connect("127.0.0.105", "ambarella")
        checkFiles(cam, fake, hasThumbs = false)
        assertEquals(true, cam.isRecording())
        fake.token = 99 // another app took over
        assertTrue(cam.heartbeat())
        cam.enterSettings()
        assertFalse(fake.recording)
        val s = cam.settings().single()
        assertEquals("video_resolution" to "1920x1080", s.key to s.current)
        assertTrue(cam.applySetting(s.key, "1280x720"))
        assertEquals("1280x720", fake.settings["video_resolution"])
        cam.exitSettings()
        assertTrue(fake.recording)
        assertTrue(cam.syncTime())
        assertTrue(fake.settings["camera_clock"]!!.startsWith("${Calendar.getInstance().get(Calendar.YEAR)}-"))
        assertEquals(30_000_000L * 1024, cam.sdInfo()?.totalBytes)
    }

    @Test
    fun ambarellaWithWebServerSendsFilesFromThere() = runBlocking {
        val fake = start(FakeAmba("127.0.0.106", files, web = true))
        val cam = connect("127.0.0.106", "ambarella")
        val list = checkFiles(cam, fake, hasThumbs = false)
        assertEquals("http://127.0.0.106/DCIM/normal/20240501_101112.mp4", list[2].url)
        assertTrue(fake.log.none { it.startsWith("1285") })
    }

    @Test
    fun jieli() = runBlocking {
        val pictures = List(3) { bytes(5000 + it, it) }
        val fake = start(FakeJieli("127.0.0.107", files, mapOf(2 to pictures)))
        val cam = connect("127.0.0.107", "jieli")
        checkFiles(cam, fake, hasThumbs = false)
        assertTrue("it was recording before", fake.recording)
        assertTrue(log.toString(), log.none { "secret77" in it })
        assertTrue(log.toString(), log.any { "JL_CAR_1" in it })
        val live = cam.liveSources().first()
        assertEquals(LiveType.MJPEG, live.type)
        client.newCall(Request.Builder().url(live.url).build()).execute().use { r ->
            assertTrue(r.header("Content-Type")!!.startsWith("multipart/x-mixed-replace"))
            val input = r.body!!.source()
            repeat(4) { n ->
                assertEquals("--frame", input.readUtf8Line())
                val size = generateSequence { input.readUtf8Line() }.takeWhile { it.isNotEmpty() }.last().substringAfter(": ").toLong()
                assertArrayEquals(pictures[n % 3], input.readByteArray(size))
                input.readUtf8Line()
            }
        }
        waitUntil { fake.streaming == 0 } // nobody watches any more: the camera must not go on sending
        val mic = cam.settings().single()
        assertTrue(cam.applySetting(mic.key, "1"))
        assertEquals("1", fake.quality)
        assertEquals(30_000L * 1024 * 1024, cam.sdInfo()?.totalBytes)
        assertTrue(cam.heartbeat())
        cam.close()
        assertFalse(cam.heartbeat())
    }

    @Test
    fun allwinner() = runBlocking {
        val fake = start(FakeAllwinner("127.0.0.108", files))
        val cam = connect("127.0.0.108", "allwinner")
        assertEquals("127.0.0.108:${fake.port}", cam.host)
        cam.startLive()
        assertTrue(fake.liveOn)
        assertEquals("rtsp://127.0.0.108:8554/ch01", cam.liveSources().first().url)
        checkFiles(cam, fake)
        assertEquals(true, cam.isRecording())
        cam.enterSettings()
        val s = cam.settings().single()
        assertEquals("1", s.current)
        assertTrue(cam.applySetting(s.key, "0"))
        cam.exitSettings()
        assertTrue(fake.recording)
        assertFalse("refused while recording", cam.applySetting(s.key, "1"))
        assertTrue(cam.heartbeat())
    }

    @Test
    fun cameraWithoutWebServerIsFoundByTheNetworkSearch() {
        val fake = start(FakeGoPlus("127.0.0.109", files))
        assumeTrue("port 8081 is reserved by this computer", fake.port == 8081)
        assertEquals("127.0.0.109:8081", find(null)?.cam?.host)
    }

    @Test
    fun protocolChosenByHandIsAskedOnItsOwnPort() {
        val fake = start(FakeIcatch("127.0.0.110", files))
        assumeTrue("port 15740 is reserved by this computer", fake.port == 15740)
        assertEquals("icatch", find("127.0.0.110", protocol = "icatch")?.cam?.protocolId)
        // A wrong choice comes first, but does not hide the camera.
        assertEquals("icatch", find("127.0.0.110", protocol = "goplus")?.cam?.protocolId)
    }

    private fun waitUntil(condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            assertTrue("took too long", System.nanoTime() < end)
            Thread.sleep(20)
        }
    }

    private companion object {
        val USUAL_PORT = mapOf("goplus" to 8081, "icatch" to 15740, "ambarella" to 7878, "jieli" to 3333, "allwinner" to 8082)
    }
}
