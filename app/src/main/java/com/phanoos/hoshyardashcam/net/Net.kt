package com.phanoos.hoshyardashcam.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Route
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

    /**
     * Shorter timeouts, used while probing for a camera. It does repeat a request that failed on a reused
     * connection: many cameras hang up after each answer without announcing it.
     */
    val probeClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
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
}

private val SECRET = Regex(
    """((?:"|<)?\w*(?:key|pwd|passwd|password|passphrase|psk|token|uuid|imei|iccid)\w*(?:"|>)?\s*[:=]?\s*)("[^"]*"?|[^&;,<}\s]+)""",
    RegexOption.IGNORE_CASE,
)

/** The start of an answer on one line, for the log. People send that log to others, so passwords are left out. */
fun previewForLog(body: String, max: Int = 160): String {
    val line = SECRET.replace(body.take(1000).replace(Regex("[\\s\\p{Cntrl}]+"), " ").trim(), "$1***")
    return if (line.length > max) line.take(max) + "…" else line.ifEmpty { "(empty)" }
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
