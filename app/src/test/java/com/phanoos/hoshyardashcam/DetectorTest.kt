package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.Detector
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Runs the real detection against small fake cameras on loopback addresses (127.0.0.x). */
class DetectorTest {
    private val servers = ArrayList<ServerSocket>()

    private fun fakeCamera(ip: String, port: Int = 80, answer: (String) -> String?) {
        val s = ServerSocket()
        s.bind(InetSocketAddress(InetAddress.getByName(ip), port))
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
                            it.getOutputStream().write("$head\r\nContent-Length: ${(body ?: "").length}\r\nConnection: close\r\n\r\n${body ?: ""}".toByteArray())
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

    private fun detect(custom: String?, gateway: String? = null, defaults: List<String> = emptyList()) = runBlocking {
        Detector({ "127.0.0.5" }, ::println, defaultHosts = defaults).detect(gateway, custom, "auto", null)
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
        val s = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("127.0.0.84"), 554)) }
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
