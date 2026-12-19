package com.phanoos.hoshyardashcam.cam

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds the dashcam on the current Wi-Fi network: tries the gateway address and the usual
 * dashcam addresses with every known protocol.
 */
class Detector(
    private val phoneIp: () -> String?,
    private val log: (String) -> Unit,
) {
    data class Result(val cam: DashCam, val info: DeviceInfo)

    fun create(protocol: String, host: String, customLive: String?): DashCam = when (protocol) {
        "novatek" -> NovatekCam(host)
        "appapi" -> AppApiCam(host)
        "hisilicon" -> HisiCam(host, phoneIp)
        else -> GenericCam(host, customLive)
    }

    suspend fun detect(
        gateway: String?,
        customHost: String?,
        forcedProtocol: String,
        customLive: String?,
    ): Result? {
        // Own scope so a found camera returns at once instead of waiting for slow probes
        // (blocking socket timeouts) on the other addresses to finish.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            return detectIn(scope, gateway, customHost, forcedProtocol, customLive)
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
    ): Result? {
        val hosts = LinkedHashSet<String>()
        customHost?.takeIf { it.isNotBlank() }?.let { hosts += it.trim() }
        gateway?.let { hosts += it }
        hosts += DEFAULT_HOSTS
        log("Hosts: ${hosts.joinToString()}")

        val protocols = if (forcedProtocol == "auto") listOf("novatek", "appapi", "hisilicon") else listOf(forcedProtocol)

        // Probe every host in parallel; a host is tried with each protocol in order.
        // The first camera that answers wins.
        val results = Channel<Result?>(Channel.UNLIMITED)
        hosts.forEach { h ->
            scope.launch {
                var found: Result? = null
                for (p in protocols) {
                    if (p == "generic") continue
                    val cam = create(p, h, customLive)
                    (cam as? HttpCam)?.probing = true
                    val info = withTimeoutOrNull(7000) { runCatching { cam.probe() }.getOrNull() }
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

        // Fallback: any HTTP server at the gateway / custom host.
        if (forcedProtocol == "auto" || forcedProtocol == "generic") {
            val h = customHost?.takeIf { it.isNotBlank() } ?: gateway ?: return null
            val g = GenericCam(h, customLive).also { it.probing = true }
            val info = withContext(Dispatchers.IO) { runCatching { g.probe() }.getOrNull() }
            g.probing = false
            log("$h · Generic: ${info?.model ?: "—"}")
            if (info != null) return Result(g, info)
            if (forcedProtocol == "generic") return Result(g, DeviceInfo("Generic", h, "Unknown"))
        }
        return null
    }

    companion object {
        val DEFAULT_HOSTS = listOf("192.168.1.254", "192.168.169.1", "192.168.0.1", "192.168.1.1", "192.168.42.1", "192.168.10.1", "192.168.25.1")
        val PROTOCOLS = listOf("auto", "novatek", "appapi", "hisilicon", "generic")
    }
}
