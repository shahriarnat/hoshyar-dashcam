package com.phanoos.hoshyardashcam.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Shared HTTP clients. All traffic goes through the network the process is bound to
 * (see [WifiBinder]) so requests reach the dashcam even though its Wi-Fi has no internet.
 */
object Net {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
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
