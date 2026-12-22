package com.phanoos.hoshyardashcam.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Route
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Shared HTTP clients. All traffic goes through the network the process is bound to
 * (see [WifiBinder]) so requests reach the dashcam even though its Wi-Fi has no internet.
 */
object Net {
    /** Login of the current camera profile. Sent only to [hosts], and only when the camera asks for it. */
    data class CamLogin(val user: String, val pass: String, val hosts: Set<String>)

    @Volatile
    var camLogin: CamLogin? = null

    /** Answers an HTTP 401 (Basic) from the camera with the profile's login; never sent to other hosts. */
    private object CameraAuthenticator : Authenticator {
        override fun authenticate(route: Route?, response: okhttp3.Response): Request? {
            val l = camLogin ?: return null
            val req = response.request
            if (req.url.host !in l.hosts) return null
            if (req.header("Authorization") != null) return null // login refused: don't retry forever
            if (response.challenges().none { it.scheme.equals("Basic", true) }) return null
            return req.newBuilder().header("Authorization", Credentials.basic(l.user, l.pass)).build()
        }
    }

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .authenticator(CameraAuthenticator)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Short timeouts, used while probing for a camera. */
    val probeClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** Long read timeout for big video downloads and streams. */
    val streamClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    data class Response(val code: Int, val body: String)

    suspend fun get(url: String, http: OkHttpClient = client): Response = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", "HoshyarDashcam/1.0").build()
        http.newCall(req).execute().use { r ->
            Response(r.code, r.body?.string().orEmpty())
        }
    }

    /** GET returning the body or throwing if the status is not 2xx. */
    suspend fun getText(url: String, http: OkHttpClient = client): String {
        val r = get(url, http)
        if (r.code !in 200..299) throw IOException("HTTP ${r.code}")
        return r.body
    }

    suspend fun getOrNull(url: String, http: OkHttpClient = client): String? =
        try {
            val r = get(url, http)
            if (r.code in 200..299) r.body else null
        } catch (_: Exception) {
            null
        }
}

/** Host part of a camera address such as "192.168.1.254" or "127.0.0.1:8080". */
fun hostOnly(address: String): String {
    val a = address.trim().substringAfter("://").substringBefore('/')
    return if (a.count { it == ':' } == 1) a.substringBefore(':') else a
}

/** Puts a login into an URL (rtsp://user:pass@host/...), percent-encoded; an URL that already has one is left alone. */
fun withUserInfo(url: String, user: String, pass: String): String {
    val i = url.indexOf("://")
    if (i < 0 || user.isEmpty()) return url
    val rest = url.substring(i + 3)
    val end = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
    if ('@' in rest.substring(0, end)) return url
    fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    return url.substring(0, i + 3) + enc(user) + ":" + enc(pass) + "@" + rest
}
