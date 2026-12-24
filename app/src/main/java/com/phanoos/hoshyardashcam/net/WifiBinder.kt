package com.phanoos.hoshyardashcam.net

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import kotlin.coroutines.resume

/**
 * Dashcam Wi-Fi networks have no internet access. Android then prefers mobile data and
 * requests to 192.168.x.x fail. We bind the whole process (OkHttp, ExoPlayer, RTSP...) to the
 * Wi-Fi network so every socket goes to the camera.
 */
class WifiBinder(context: Context) {
    private val app = context.applicationContext
    private val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var specifierCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var boundNetwork: Network? = null
        private set

    /** Finds the current Wi-Fi network (with or without internet). */
    @Suppress("DEPRECATION")
    fun findWifiNetwork(): Network? {
        boundNetwork?.let { n ->
            if (isRealWifi(n)) return n
        }
        return cm.allNetworks.firstOrNull(::isRealWifi)
    }

    /** A VPN running over Wi-Fi also reports the Wi-Fi transport, but the camera is not reachable through it. */
    private fun isRealWifi(n: Network): Boolean = cm.getNetworkCapabilities(n)?.let {
        it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    } == true

    /** Binds the process to the current Wi-Fi network. Returns the network or null if no Wi-Fi. */
    fun bindToWifi(): Network? {
        val n = findWifiNetwork() ?: return null
        bind(n)
        return n
    }

    /** Called (on a binder thread) when the network the process is bound to goes away. */
    @Volatile
    var onBoundNetworkLost: (() -> Unit)? = null
    private var watchCallback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    fun bind(n: Network) {
        cm.bindProcessToNetwork(n)
        boundNetwork = n
        watchWifi()
    }

    @Synchronized
    fun unbind() {
        cm.bindProcessToNetwork(null)
        boundNetwork = null
    }

    /** Unbinds, drops an in-app Wi-Fi request and stops watching. */
    @Synchronized
    fun release() {
        specifierCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        specifierCallback = null
        watchCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        watchCallback = null
        unbind()
    }

    /**
     * A process bound to a network that disconnects has no network at all (no fallback),
     * so unbind as soon as the bound Wi-Fi is lost and tell the app.
     */
    private fun handleLost(network: Network) {
        val wasBound = synchronized(this) {
            if (boundNetwork == network) { unbind(); true } else false
        }
        if (wasBound) onBoundNetworkLost?.invoke()
    }

    private fun watchWifi() {
        if (watchCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) = handleLost(network)
        }
        if (runCatching { cm.registerNetworkCallback(anyWifi(), cb) }.isSuccess) watchCallback = cb
    }

    private fun anyWifi() = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()

    /** Tells (on a binder thread) about the Wi-Fi the phone is on and every one it joins, until the result is called. */
    fun watchJoins(onJoined: (Network) -> Unit): () -> Unit {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onJoined(network)
        }
        runCatching { cm.registerNetworkCallback(anyWifi(), cb) }
        return { runCatching { cm.unregisterNetworkCallback(cb) } }
    }

    /** Gateway of the Wi-Fi network, which is almost always the dashcam itself. */
    @SuppressLint("NewApi")
    fun gatewayIp(n: Network? = findWifiNetwork()): String? {
        n ?: return null
        val lp: LinkProperties = cm.getLinkProperties(n) ?: return null
        lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress?.let {
            if (it != "0.0.0.0") return it
        }
        if (Build.VERSION.SDK_INT >= 30) {
            lp.dhcpServerAddress?.hostAddress?.let { return it }
        }
        lp.routes.firstOrNull { it.gateway is Inet4Address && it.gateway?.hostAddress != "0.0.0.0" }
            ?.gateway?.hostAddress?.let { return it }
        // Fallback for old devices
        @Suppress("DEPRECATION")
        val wm = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val gw = wm?.dhcpInfo?.gateway ?: 0
        if (gw != 0) return intToIp(gw)
        return null
    }

    /** IPv4 address of the phone on the Wi-Fi network. */
    fun phoneIp(n: Network? = findWifiNetwork()): String? {
        n ?: return null
        return cm.getLinkProperties(n)?.linkAddresses
            ?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
    }

    @Suppress("DEPRECATION")
    fun currentSsid(): String? {
        val wm = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        val s = runCatching { wm.connectionInfo?.ssid }.getOrNull() ?: return null
        val clean = s.trim('"')
        return if (clean.isBlank() || clean == "<unknown ssid>") null else clean
    }

    /**
     * Connects to a dashcam hotspot by SSID/password (Android 10+), without the user
     * leaving the app. On older Android the user must connect in system Wi-Fi settings.
     */
    suspend fun connectToSsid(ssid: String, password: String, timeoutMs: Long = 30_000): Network? {
        if (Build.VERSION.SDK_INT < 29) return bindToWifi()
        specifierCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        specifierCallback = null

        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            if (password.isNotEmpty()) setWpa2Passphrase(password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()

        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        bind(network)
                        if (cont.isActive) cont.resume(network)
                    }

                    override fun onUnavailable() {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onLost(network: Network) = handleLost(network)
                }
                specifierCallback = cb
                // Keep the callback registered: unregistering drops the connection.
                cm.requestNetwork(request, cb)
            }
        }
        // Timed out or refused: drop the request so the phone is not left pinned to that SSID.
        if (result == null) release()
        return result
    }

    private fun intToIp(i: Int) =
        "${i and 0xff}.${i shr 8 and 0xff}.${i shr 16 and 0xff}.${i shr 24 and 0xff}"
}
