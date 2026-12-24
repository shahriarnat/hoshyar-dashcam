package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.Category
import com.phanoos.hoshyardashcam.cam.Detector
import com.phanoos.hoshyardashcam.cam.MstarCam
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread

/** Runs the real detection against small fake cameras on loopback addresses (127.0.0.x). */
class DetectorTest {
    @get:Rule
    internal val skip = SkipReservedPorts()

    private val servers = ArrayList<ServerSocket>()

    private val log = Collections.synchronizedList(ArrayList<String>())

    /** [saysClose] false: hangs up after each answer without announcing it, as simple camera web servers do. */
    private fun fakeCamera(ip: String, port: Int = 80, saysClose: Boolean = true, answer: (String) -> String?) {
        val s = serverOn(ip, port)
        servers += s
        thread(isDaemon = true) {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        c.use {
                            val line = it.getInputStream().bufferedReader().readLine() ?: return@use
                            val body = answer(line.split(' ')[1])
                            val head = if (body == null) "HTTP/1.1 404 Not Found" else "HTTP/1.1 200 OK"
                            it.getOutputStream().write("$head\r\nContent-Length: ${(body ?: "").length}\r\n${if (saysClose) "Connection: close\r\n" else ""}\r\n${body ?: ""}".toByteArray())
                        }
                    }
                }
            }
        }
    }

    private val novatek = { path: String ->
        if (path.contains("cmd=3012")) "<Function><Cmd>3012</Cmd><Status>0</Status><String>V1</String></Function>" else null
    }

    @After
    fun stop() = servers.forEach { it.close() }

    private fun detect(custom: String?, gateway: String? = null, defaults: List<String> = emptyList(), protocol: String = "auto") = runBlocking {
        Detector({ "127.0.0.5" }, { println(it); log += it }, defaultHosts = defaults).detect(gateway, custom, protocol, null)
    }

    private val appApi = { path: String ->
        if (path == "/app/getdeviceattr") """{"result":0,"info":{"uuid":"A1B2","softver":"v2.7","ssid":"CAR_1234"}}""" else null
    }

    @Test
    fun appApiCameraThatAnswersOnlyOnPort8083IsFound() {
        fakeCamera("127.0.0.85", port = 8083, answer = appApi)
        val r = detect(null, gateway = "127.0.0.85")
        assertEquals("appapi", r?.cam?.protocolId)
        assertEquals("127.0.0.85:8083", r?.cam?.host)
        assertEquals("v2.7", r?.info?.firmware)
        // Live video is another service of the same camera, never on the command port.
        val live = runBlocking { r!!.cam.liveSources() }
        assertTrue(live.toString(), live.isNotEmpty() && live.none { ":8083" in it.url })
    }

    @Test
    fun appApiCameraOnPort8083IsFoundByTheNetworkSearchToo() {
        fakeCamera("127.0.0.86", port = 8083, answer = appApi)
        assertEquals("127.0.0.86:8083", detect(null)?.cam?.host)
    }

    @Test
    fun hisiliconCameraIsAskedExactlyLikeItsOwnAppDoes() {
        // The question mark is always there, also without parameters.
        fakeCamera("127.0.0.87") { p ->
            when (p) {
                "/cgi-bin/hisnet/getwifi.cgi?" -> "var wifissid=\"HiDvr_1\";\r\nvar wifikey=\"top;secret 1\";\r\n"
                "/cgi-bin/hisnet/getdeviceattr.cgi?" -> "var softversion=\"1.0.7\";\r\nvar product=\"X5\";\r\n"
                "/cgi-bin/hisnet/getcamchnl.cgi?&-camid=0" -> "var camchnl=\"12\";\r\n"
                else -> null
            }
        }
        val r = detect(null, gateway = "127.0.0.87")
        assertEquals("hisilicon", r?.cam?.protocolId)
        assertEquals("1.0.7", r?.info?.firmware)
        assertEquals("rtsp://127.0.0.87:554/livestream/12", runBlocking { r!!.cam.liveSources() }.first().url)
        // The log is meant to be sent to others: the answer is in it, the Wi-Fi password is not.
        assertTrue(log.toString(), log.any { "HiDvr_1" in it })
        assertTrue(log.toString(), log.none { "secret" in it })
        assertTrue(r!!.info.extra.values.none { "secret" in it })
    }

    @Test
    fun hisiliconRefusalIsNotACamera() {
        fakeCamera("127.0.0.88") { p -> if (p.contains("hisnet")) "SvrFuncResult=\"-2222\"\r\n" else null }
        assertEquals("generic", detect(null, gateway = "127.0.0.88")?.cam?.protocolId)
    }

    @Test
    fun cameraThatHangsUpWithoutSayingSoIsReadCompletely() {
        fakeCamera("127.0.0.89", saysClose = false) { p ->
            when {
                "hisnet/getwifi" in p -> "var wifissid=\"HiDvr_2\";\r\n"
                "hisnet/getdeviceattr" in p -> "var softversion=\"1.0.8\";\r\n"
                else -> null
            }
        }
        assertEquals("1.0.8", detect(null, gateway = "127.0.0.89")?.info?.firmware)
    }

    @Test
    fun mstarCameraIsFound() {
        fakeCamera("127.0.0.90") { p ->
            if (p == "/cgi-bin/Config.cgi?action=get&property=Net.WIFI_AP.SSID") "0\nOK\nNet.WIFI_AP.SSID=CarDV_1\n" else null
        }
        val r = detect(null, gateway = "127.0.0.90")
        assertEquals("mstar", r?.cam?.protocolId)
        assertEquals("CarDV_1", r?.info?.extra?.get("ssid"))
    }

    @Test
    fun mstarFileListIsRead() {
        val page = """<?xml version="1.0"?><DCIM><file><name>/SD/Normal/F/FILE240131-235959F.MP4</name><format size="1080" fps="30" time="60">mp4</format><size>1234</size><attr>RW</attr><time>2024-01-31 23:59:59</time></file><amount>1</amount></DCIM>"""
        fakeCamera("127.0.0.91") { p -> if ("action=dir&property=Normal&" in p && p.endsWith("from=0")) page else null }
        val f = runBlocking { MstarCam("127.0.0.91").listFiles() }.single()
        assertEquals("http://127.0.0.91/SD/Normal/F/FILE240131-235959F.MP4", f.url)
        assertEquals(1234L, f.size)
        assertEquals(Category.NORMAL, f.category)
        assertTrue(f.time > 0)
    }

    @Test
    fun cameraThatNeverAnswersUnknownRequestsIsFoundQuickly() {
        fakeCamera("127.0.0.92") { p ->
            if ("hisnet/getwifi" !in p && "hisnet/getdeviceattr" !in p) Thread.sleep(30_000)
            "var softversion=\"1.0.9\";"
        }
        val start = System.nanoTime()
        assertEquals("hisilicon", detect(null, gateway = "127.0.0.92")?.cam?.protocolId)
        val seconds = (System.nanoTime() - start) / 1_000_000_000
        assertTrue("took $seconds s", seconds < 5)
    }

    @Test
    fun rangeTypedAsAddressFindsTheCamera() {
        fakeCamera("127.0.0.77", answer = novatek)
        assertEquals("127.0.0.77", detect("127.0.0.0/24")?.cam?.host)
    }

    @Test
    fun cameraAtUnusualAddressIsFoundWithoutTypingAnything() {
        fakeCamera("127.0.0.78", answer = novatek)
        assertEquals("127.0.0.78", detect(null)?.cam?.host)
    }

    @Test
    fun hisiliconCameraWithoutVarKeywordIsRecognised() {
        fakeCamera("127.0.0.79") { p -> if (p.contains("hisnet/getdeviceattr")) "softversion=\"1.0.2\";model=\"DV\";" else null }
        assertEquals("hisilicon", detect(null, gateway = "127.0.0.79")?.cam?.protocolId)
    }

    @Test
    fun wrongTypedAddressDoesNotHideTheCamera() {
        fakeCamera("127.0.0.80", answer = novatek)
        assertEquals("127.0.0.80", detect("127.0.0.9")?.cam?.host)
    }

    @Test
    fun routerThatAnswersEverythingWithItsStartPageIsOnlyGeneric() {
        fakeCamera("127.0.0.81") { "<html><body style=\"color:red\">router</body></html>" }
        assertEquals("generic", detect(null, gateway = "127.0.0.81")?.cam?.protocolId)
    }

    @Test
    fun routerThatAnswersWithXmlIsNotAHisiliconCamera() {
        fakeCamera("127.0.0.82") { "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<page lang=\"en\">login</page>" }
        assertEquals("generic", detect(null, gateway = "127.0.0.82")?.cam?.protocolId)
    }

    @Test
    fun wrongChosenProtocolDoesNotHideTheCamera() {
        fakeCamera("127.0.0.93", answer = novatek)
        assertEquals("novatek", detect(null, gateway = "127.0.0.93", protocol = "jieli")?.cam?.protocolId)
        assertEquals("127.0.0.93", detect(null, protocol = "mstar")?.cam?.host) // by the network search
    }

    @Test
    fun chosenProtocolWinsWhenSeveralFit() {
        fakeCamera("127.0.0.94") { p -> novatek(p) ?: if ("hisnet/getdeviceattr" in p) "var softversion=\"1.0.3\";" else null }
        assertEquals("hisilicon", detect(null, gateway = "127.0.0.94", protocol = "hisilicon")?.cam?.protocolId)
        assertEquals("novatek", detect(null, gateway = "127.0.0.94", protocol = "novatek")?.cam?.protocolId)
    }

    @Test
    fun usualAddressesOutsideThisWifiAreNotAsked() {
        // Behind a home router they lead to other networks, e.g. to the provider's router.
        fakeCamera("127.0.1.1", answer = novatek)
        assertNull(detect(null, defaults = listOf("127.0.1.1"))?.cam?.host)
    }

    @Test
    fun openVideoPortThatDoesNotSpeakRtspIsNotACamera() {
        fakeCamera("127.0.0.83", port = 554) { "hello" }
        assertNull(detect(null)?.cam?.host)
    }

    @Test
    fun unknownCameraWithVideoServerIsFoundAsGeneric() {
        val s = serverOn("127.0.0.84", 554)
        servers += s
        thread(isDaemon = true) {
            while (!s.isClosed) runCatching {
                s.accept().use { it.getInputStream().read(); it.getOutputStream().write("RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n".toByteArray()) }
            }
        }
        val r = detect(null)
        assertEquals("127.0.0.84", r?.cam?.host)
        assertEquals("generic", r?.cam?.protocolId)
    }
}
