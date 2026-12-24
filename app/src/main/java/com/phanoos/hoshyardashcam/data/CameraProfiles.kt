package com.phanoos.hoshyardashcam.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A saved camera: everything needed to reconnect without typing anything again.
 * [lastHost]/[lastProtocol] are filled in after a successful connection so the next
 * detection tries the known address and protocol first.
 */
data class CameraProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    /** One of Detector.PROTOCOLS. */
    val protocol: String = "auto",
    val wifiSsid: String = "",
    val wifiPass: String = "",
    /** Camera IP or host[:port]; empty = automatic. */
    val host: String = "",
    /** Camera login (RTSP / HTTP), for cameras that need one. */
    val user: String = "",
    val pass: String = "",
    val liveUrl: String = "",
    val rtspTcp: Boolean = true,
    val lastHost: String = "",
    val lastProtocol: String = "",
    val lastUsed: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("protocol", protocol)
        .put("wifiSsid", wifiSsid).put("wifiPass", wifiPass).put("host", host)
        .put("user", user).put("pass", pass).put("liveUrl", liveUrl).put("rtspTcp", rtspTcp)
        .put("lastHost", lastHost).put("lastProtocol", lastProtocol).put("lastUsed", lastUsed)

    companion object {
        fun fromJson(o: JSONObject) = CameraProfile(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = o.optString("name"),
            protocol = o.optString("protocol", "auto").ifBlank { "auto" },
            wifiSsid = o.optString("wifiSsid"),
            wifiPass = o.optString("wifiPass"),
            host = o.optString("host"),
            user = o.optString("user"),
            pass = o.optString("pass"),
            liveUrl = o.optString("liveUrl"),
            rtspTcp = o.optBoolean("rtspTcp", true),
            lastHost = o.optString("lastHost"),
            lastProtocol = o.optString("lastProtocol"),
            lastUsed = o.optLong("lastUsed"),
        )
    }
}

/** The saved camera with this Wi-Fi; with several (e.g. two of the same model) the one used last. */
internal fun profileForWifi(ssid: String?, profiles: List<CameraProfile>): CameraProfile? =
    if (ssid.isNullOrBlank()) null else profiles.filter { it.wifiSsid == ssid }.maxByOrNull { it.lastUsed }

/** Saved camera profiles, stored as JSON in the app's private preferences. */
class CameraProfiles(context: Context) {
    private val sp = context.getSharedPreferences("hoshyar_profiles", Context.MODE_PRIVATE)
    private val _list = MutableStateFlow(load())
    /** Most recently used first. */
    val list: StateFlow<List<CameraProfile>> = _list

    private fun load(): List<CameraProfile> = runCatching {
        val a = JSONArray(sp.getString("profiles", "[]"))
        (0 until a.length()).map { CameraProfile.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList()).sortedByDescending { it.lastUsed }

    private fun save(l: List<CameraProfile>) {
        val sorted = l.sortedByDescending { it.lastUsed }
        sp.edit { putString("profiles", JSONArray().apply { sorted.forEach { put(it.toJson()) } }.toString()) }
        _list.value = sorted
    }

    fun get(id: String?): CameraProfile? = _list.value.firstOrNull { it.id == id }

    /** Adds a new profile or replaces the one with the same id. */
    fun upsert(p: CameraProfile) = save(_list.value.filterNot { it.id == p.id } + p)

    fun delete(id: String) = save(_list.value.filterNot { it.id == id })

    /** Remember where the camera was found, and mark the profile as most recently used. */
    fun markConnected(id: String, host: String, protocol: String) {
        val p = get(id) ?: return
        upsert(p.copy(lastHost = host, lastProtocol = protocol, lastUsed = System.currentTimeMillis()))
    }
}
