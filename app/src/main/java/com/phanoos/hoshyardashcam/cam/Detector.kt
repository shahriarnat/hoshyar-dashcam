package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.CameraAddress
import com.phanoos.hoshyardashcam.net.PortScan
import com.phanoos.hoshyardashcam.net.hostOnly
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds the dashcam on the current Wi-Fi network:
 *  1. the likely addresses (typed, last used, gateway, usual dashcam addresses), with every known protocol;
 *  2. if none is a camera, every address of the Wi-Fi network (or of the typed range);
 *  3. as a last resort, any web or video server at the gateway / typed address, as a generic camera.
 */
class Detector(
    private val phoneIp: () -> String?,
    private val log: (String) -> Unit,
    private val defaultHosts: List<String> = DEFAULT_HOSTS,
    /** Called when the quick search failed and the whole network is searched. */
    private val onScan: () -> Unit = {},
) {
    data class Result(val cam: DashCam, val info: DeviceInfo)

    fun create(protocol: String, host: String, customLive: String?): DashCam = when (protocol) {
        "novatek" -> NovatekCam(host)
        "appapi" -> AppApiCam(host)
        "hisilicon" -> HisiCam(host, phoneIp)
        else -> GenericCam(host, customLive)
    }

    /** [customHost] may be a single address or a range such as 192.168.0.0/24. */
    suspend fun detect(
        gateway: String?,
        customHost: String?,
        forcedProtocol: String,
        customLive: String?,
        lastHost: String? = null,
        /** False: only cameras with a known protocol count, not just any web or video server. */
        allowGeneric: Boolean = true,
    ): Result? {
        // Own scope so a found camera returns at once instead of waiting for slow probes
        // (blocking socket timeouts) on the other addresses to finish.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            return detectIn(scope, gateway, customHost, forcedProtocol, customLive, lastHost, allowGeneric)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun detectIn(
        scope: CoroutineScope,
        gateway: String?,
        customHost: String?,
        forcedProtocol: String,
        customLive: String?,
        lastHost: String?,
        allowGeneric: Boolean,
    ): Result? {
        val typed = CameraAddress.expand(customHost)
        val typedHost = typed.singleOrNull()
        val me = phoneIp()
        val here = LinkedHashSet(CameraAddress.subnetOf(gateway) + CameraAddress.subnetOf(me))
        // An address outside this Wi-Fi can never be the camera. Behind a home router it can even lead
        // to some other device (e.g. the provider's router), so only a typed address may be outside.
        fun onThisWifi(h: String) = here.isEmpty() || hostOnly(h) in here
        val hosts = LinkedHashSet<String>()
        typedHost?.let { hosts += it }
        lastHost?.trim()?.takeIf { it.isNotEmpty() && onThisWifi(it) }?.let { hosts += it }
        gateway?.let { hosts += it }
        hosts += defaultHosts.filter(::onThisWifi)
        log("Hosts: ${hosts.joinToString()}")

        val protocols = when (forcedProtocol) {
            "auto" -> listOf("novatek", "appapi", "hisilicon")
            "generic" -> emptyList()
            else -> listOf(forcedProtocol)
        }

        probeAll(scope, hosts, protocols, customLive)?.let { return it }

        // Nothing at the likely addresses: ask the whole network which addresses answer.
        val others = LinkedHashSet(typed + here)
        others.removeAll(hosts)
        me?.let { others.remove(it) }
        var scanned = emptyMap<String, List<Int>>()
        if (others.isNotEmpty()) {
            onScan()
            log("Searching ${others.size} addresses: ${others.first()} … ${others.last()}")
            scanned = PortScan.scan(others, listOf(80, RTSP_PORT), SCAN_TIMEOUT_MS)
            log("Answering: " + scanned.entries.joinToString { "${it.key} ${it.value}" }.ifEmpty { "none" })
            probeAll(scope, scanned.filterValues { 80 in it }.keys, protocols, customLive)?.let { return it }
        }

        // Fallback: a camera with an unknown protocol. Its video or web server is still useful.
        // Listing the open ports also tells what kind of camera it is when it cannot be used yet.
        val main = listOfNotNull(typedHost, gateway).distinct()
        val ports = PortScan.scan(main.map(::hostOnly).distinct(), KNOWN_PORTS, CONNECT_TIMEOUT_MS)
        main.forEach { h -> log("$h open ports: ${ports[hostOnly(h)]?.joinToString() ?: "none"}") }
        if (allowGeneric && (forcedProtocol == "auto" || forcedProtocol == "generic")) {
            // An open port is not enough: only a server that really speaks RTSP counts as a camera.
            val withVideo = (scanned + ports).filterValues { RTSP_PORT in it }.keys
                .filter { h -> withContext(Dispatchers.IO) { PortScan.speaksRtsp(h, RTSP_PORT, CONNECT_TIMEOUT_MS) } }
            for (h in LinkedHashSet(main + withVideo)) {
                val g = GenericCam(h, customLive).also { it.probing = true }
                val info = withContext(Dispatchers.IO) { runCatching { g.probe() }.getOrNull() }
                    ?: DeviceInfo(g.protocolName, h, "RTSP").takeIf { hostOnly(h) in withVideo }
                g.probing = false
                log("$h · Generic: ${info?.model ?: "—"}")
                if (info != null) return Result(g, info)
            }
            if (forcedProtocol == "generic") main.firstOrNull()?.let {
                return Result(GenericCam(it, customLive), DeviceInfo("Generic", it, "Unknown"))
            }
        }
        return null
    }

    /** Probes every host in parallel; a host is tried with each protocol in order. The first camera that answers wins. */
    private suspend fun probeAll(scope: CoroutineScope, hosts: Collection<String>, protocols: List<String>, customLive: String?): Result? {
        if (hosts.isEmpty() || protocols.isEmpty()) return null
        val results = Channel<Result?>(Channel.UNLIMITED)
        hosts.forEach { h ->
            scope.launch {
                var found: Result? = null
                // One quick connection attempt first: an address where nothing listens is done at
                // once instead of timing out again for every request of every protocol.
                val port = h.substringAfter(':', "").toIntOrNull() ?: 80
                if (PortScan.scan(listOf(hostOnly(h)), listOf(port), CONNECT_TIMEOUT_MS).isEmpty()) {
                    log("$h: no answer on port $port")
                    results.send(null)
                    return@launch
                }
                for (p in protocols) {
                    val cam = create(p, h, customLive)
                    (cam as? HttpCam)?.probing = true
                    val info = withTimeoutOrNull(PROBE_TIMEOUT_MS) { runCatching { cam.probe() }.getOrNull() }
                    (cam as? HttpCam)?.probing = false
                    log("$h · ${cam.protocolName}: ${if (info != null) "OK ${info.model} ${info.firmware}" else "—"}")
                    if (info != null) {
                        found = Result(cam, info); break
                    }
                }
                results.send(found)
            }
        }
        repeat(hosts.size) {
            results.receive()?.let { return it }
        }
        return null
    }

    companion object {
        private const val RTSP_PORT = 554
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val SCAN_TIMEOUT_MS = 800
        /** Covers three requests that each run into the 4 s read timeout. */
        private const val PROBE_TIMEOUT_MS = 13_000L

        /** Ports used by dashcam families, also those the app cannot speak to yet (for the diagnostics log). */
        private val KNOWN_PORTS = listOf(80, RTSP_PORT, 3333, 7878, 8080, 8081, 8192, 8554, 15740)
        val DEFAULT_HOSTS = listOf("192.168.1.254", "192.168.169.1", "192.168.0.1", "192.168.1.1", "192.168.42.1", "192.168.10.1", "192.168.25.1")
        val PROTOCOLS = listOf("auto", "novatek", "appapi", "hisilicon", "generic")
    }
}
