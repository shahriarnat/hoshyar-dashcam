package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.CameraAddress
import com.phanoos.hoshyardashcam.net.PortScan
import com.phanoos.hoshyardashcam.net.hostOnly
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds the dashcam on the current Wi-Fi network:
 *  1. the likely addresses (typed, last used, gateway, first address of the network, usual dashcam
 *     addresses), with every known protocol, a chosen one first;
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
        "mstar" -> MstarCam(host)
        "allwinner" -> AllwinnerCam(host)
        "jieli" -> JieliCam(host)
        "goplus" -> GoPlusCam(host)
        "icatch" -> IcatchCam(host)
        "ambarella" -> AmbaCam(host)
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
        var found: Result? = null
        try {
            found = detectIn(scope, gateway, customHost, forcedProtocol, customLive, lastHost, allowGeneric)
            return found
        } finally {
            scope.cancel()
            // Some cameras accept a single connection only: don't leave any behind.
            synchronized(tried) { tried.toList().also { tried.clear() } }.forEach { if (it !== found?.cam) it.close() }
        }
    }

    /** Every camera object a search made; all but the one that is used are closed at the end. */
    private val tried = ArrayList<DashCam>()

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
        // The camera made this Wi-Fi, so it nearly always has its first address, whatever gateway it announces.
        val first = me?.let { it.substringBeforeLast('.') + ".1" }?.takeIf { it != me }
        first?.let { hosts += it }
        hosts += defaultHosts.filter(::onThisWifi)
        log("Hosts: ${hosts.joinToString()}")

        // The chosen protocol goes first. It can be wrong (a guess, or another camera by now), and that
        // must not hide a camera that is there: the others are asked after it.
        val known = PROTOCOLS - setOf("auto", "generic")
        val rounds = when (forcedProtocol) {
            "auto" -> listOf(known)
            "generic" -> emptyList()
            else -> listOf(listOf(forcedProtocol), known - forcedProtocol)
        }
        suspend fun ask(addresses: Collection<String>): Result? {
            rounds.forEachIndexed { i, protocols ->
                if (i > 0 && addresses.isNotEmpty()) log("Not a $forcedProtocol camera: asking for the other kinds")
                probeAll(scope, addresses, protocols, customLive)?.let { return it }
            }
            return null
        }

        ask(hosts)?.let { return it }

        // Nothing at the likely addresses: ask the whole network which addresses answer.
        val others = LinkedHashSet(typed + here)
        others.removeAll(hosts)
        me?.let { others.remove(it) }
        var scanned = emptyMap<String, List<Int>>()
        if (others.isNotEmpty()) {
            onScan()
            log("Searching ${others.size} addresses: ${others.first()} … ${others.last()}")
            scanned = PortScan.scan(others, listOf(HTTP_PORT, APP_API_PORT, RTSP_PORT), SCAN_TIMEOUT_MS)
            log("Answering: " + scanned.entries.joinToString { "${it.key} ${it.value}" }.ifEmpty { "none" })
            ask(scanned.filterValues { HTTP_PORT in it || APP_API_PORT in it }.keys)?.let { return it }
            // Then the cameras without a web server, each kind on its own port.
            val ownPorts = if (rounds.isEmpty()) emptyList() else OWN_PORT.values.toList()
            if (ownPorts.isNotEmpty()) {
                val special = PortScan.scan(others, ownPorts, SCAN_TIMEOUT_MS)
                log("Answering on camera ports: " + special.entries.joinToString { "${it.key} ${it.value}" }.ifEmpty { "none" })
                ask(special.flatMap { (h, open) -> open.map { "$h:$it" } })?.let { return it }
            }
        }

        // Fallback: a camera with an unknown protocol. Its video or web server is still useful.
        // Listing the open ports also tells what kind of camera it is when it cannot be used yet.
        val main = listOfNotNull(typedHost, gateway ?: first).distinct()
        val ports = PortScan.scan(main.map(::hostOnly).distinct(), KNOWN_PORTS, CONNECT_TIMEOUT_MS)
        main.forEach { h -> log("$h open ports: ${ports[hostOnly(h)]?.joinToString() ?: "none"}") }
        if (allowGeneric && (forcedProtocol == "auto" || forcedProtocol == "generic")) {
            // An open port is not enough: only a server that really speaks RTSP counts as a camera.
            val withVideo = (scanned + ports).filter { (h, open) ->
                withContext(Dispatchers.IO) { VIDEO_PORTS.any { it in open && PortScan.speaksRtsp(h, it, CONNECT_TIMEOUT_MS) } }
            }.keys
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

    /** Probes every address at the same time. The first camera that answers wins. */
    private suspend fun probeAll(scope: CoroutineScope, hosts: Collection<String>, protocols: List<String>, customLive: String?): Result? {
        if (protocols.isEmpty()) return null
        val jobs = ArrayList<suspend () -> Result?>()
        fun ask(address: String, protocols: List<String>, quiet: Boolean = false) {
            if (protocols.isNotEmpty()) jobs += { probeAddress(scope, address, protocols, customLive, quiet) }
        }
        val (own, web) = protocols.partition { it in OWN_PORT }
        hosts.forEach { h ->
            val port = h.substringAfter(':', "").toIntOrNull()
            if (port != null) {
                // On the port of one kind of camera only that one is asked. On any other: whatever was chosen.
                val usual = own.filter { OWN_PORT[it] == port }
                ask(h, usual.ifEmpty { web.ifEmpty { own } })
                return@forEach
            }
            ask(h, web)
            // Some "/app/" cameras take commands on this port only and have nothing on port 80.
            val onAppPort = "$h:$APP_API_PORT"
            if ("appapi" in protocols && onAppPort !in hosts) ask(onAppPort, listOf("appapi"))
            own.forEach { p -> "$h:${OWN_PORT[p]}".let { if (it !in hosts) ask(it, listOf(p), quiet = protocols.size > 1) } }
        }
        return firstOf(scope, jobs)
    }

    private suspend fun probeAddress(
        scope: CoroutineScope,
        address: String,
        protocols: List<String>,
        customLive: String?,
        /** Don't log that nothing listens there. */
        quiet: Boolean = false,
    ): Result? {
        // One connection attempt first: an address where nothing listens is done at
        // once instead of timing out again for every request of every protocol.
        val port = address.substringAfter(':', "").toIntOrNull() ?: HTTP_PORT
        if (PortScan.scan(listOf(hostOnly(address)), listOf(port), CONNECT_TIMEOUT_MS).isEmpty()) {
            if (!quiet) log("${hostOnly(address)}: no answer on port $port")
            return null
        }
        // The usual protocol of a well-known address gets a head start. The others are asked at the same
        // time: a camera may leave requests it does not know unanswered, which takes long one by one.
        val usual = USUAL_PROTOCOL[hostOnly(address)]?.takeIf { it in protocols }
        val early = usual?.let { p -> scope.async { probe(p, address, customLive) } }
        if (early != null) withTimeoutOrNull(HEAD_START_MS) { early.await() }?.let { return it }
        val rest = protocols.filter { it != usual }.map { p -> suspend { probe(p, address, customLive) } }
        return firstOf(scope, rest + listOfNotNull(early?.let { e -> suspend { e.await() } }))
    }

    private suspend fun probe(protocol: String, address: String, customLive: String?): Result? {
        val cam = create(protocol, address, customLive)
        synchronized(tried) { tried += cam }
        (cam as? Probed)?.apply { probing = true; trace = log }
        val info = withTimeoutOrNull(PROBE_TIMEOUT_MS) { runCatching { cam.probe() }.getOrNull() }
        (cam as? Probed)?.apply { probing = false; trace = null }
        // Stopped because another probe found the camera: this one has no result to report.
        currentCoroutineContext().ensureActive()
        if (info == null) cam.close()
        log("$address · ${cam.protocolName}: ${if (info != null) "OK ${info.model} ${info.firmware}" else "—"}")
        return info?.let { Result(cam, it) }
    }

    /** Runs all [jobs] at the same time and returns the first result, without waiting for the rest; null if none has one. */
    private suspend fun <T : Any> firstOf(scope: CoroutineScope, jobs: List<suspend () -> T?>): T? {
        val results = Channel<T?>(Channel.UNLIMITED)
        jobs.forEach { job -> scope.launch { results.send(runCatching { job() }.getOrNull()) } }
        repeat(jobs.size) {
            results.receive()?.let { return it }
        }
        return null
    }

    companion object {
        private const val HTTP_PORT = 80
        private const val APP_API_PORT = 8083
        private const val RTSP_PORT = 554
        private val VIDEO_PORTS = listOf(RTSP_PORT, 8554)
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val SCAN_TIMEOUT_MS = 800
        private const val HEAD_START_MS = 2000L
        /** Covers three requests that each run into the 5 s read timeout. */
        private const val PROBE_TIMEOUT_MS = 16_000L

        /** Cameras that do not use a web server for their commands. */
        val OWN_PORT = mapOf(
            "allwinner" to AllwinnerCam.PORT,
            "jieli" to JieliCam.PORT,
            "goplus" to GoPlusCam.PORT,
            "icatch" to IcatchCam.PORT,
            "ambarella" to AmbaCam.PORT,
        )

        /** Ports used by dashcam families, also those the app cannot speak to yet (for the diagnostics log). */
        private val KNOWN_PORTS = listOf(HTTP_PORT, RTSP_PORT, 3333, 7878, 8080, 8081, 8082, APP_API_PORT, 8192, 8554, 9999, 15740)
        val DEFAULT_HOSTS = listOf("192.168.1.254", "192.168.169.1", "192.168.0.1", "192.72.1.1", "192.168.1.1", "192.168.42.1", "192.168.10.1", "192.168.25.1")
        private val USUAL_PROTOCOL = mapOf(
            "192.168.1.254" to "novatek",
            "192.168.169.1" to "appapi",
            "192.168.0.1" to "appapi",
            "192.72.1.1" to "mstar",
        )
        val PROTOCOLS = listOf("auto", "novatek", "appapi", "hisilicon", "mstar", "allwinner", "jieli", "goplus", "icatch", "ambarella", "generic")
    }
}
