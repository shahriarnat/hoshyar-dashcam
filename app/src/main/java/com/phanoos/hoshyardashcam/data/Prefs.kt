package com.phanoos.hoshyardashcam.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

class Prefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("hoshyar", Context.MODE_PRIVATE)

    private fun str(key: String, def: String) = sp.getString(key, def) ?: def
    private fun setStr(key: String, v: String) = sp.edit { putString(key, v) }
    private fun bool(key: String, def: Boolean) = sp.getBoolean(key, def)
    private fun setBool(key: String, v: Boolean) = sp.edit { putBoolean(key, v) }
    private fun int(key: String, def: Int) = sp.getInt(key, def)
    private fun setInt(key: String, v: Int) = sp.edit { putInt(key, v) }

    /** One of Detector.PROTOCOLS. */
    var protocol: String
        get() = str("protocol", "auto")
        set(v) = setStr("protocol", v)

    var customHost: String
        get() = str("customHost", "")
        set(v) = setStr("customHost", v.trim())

    var customLiveUrl: String
        get() = str("customLive", "")
        set(v) = setStr("customLive", v.trim())

    var rtspTcp: Boolean
        get() = bool("rtspTcp", true)
        set(v) = setBool("rtspTcp", v)

    var wifiSsid: String
        get() = str("wifiSsid", "")
        set(v) = setStr("wifiSsid", v.trim())

    var wifiPass: String
        get() = str("wifiPass", "")
        set(v) = setStr("wifiPass", v)

    var autoSyncTime: Boolean
        get() = bool("autoSyncTime", true)
        set(v) = setBool("autoSyncTime", v)

    var autoDownloadEvents: Boolean
        get() = bool("autoDlEvents", false)
        set(v) = setBool("autoDlEvents", v)

    var keepScreenOn: Boolean
        get() = bool("keepScreenOn", true)
        set(v) = setBool("keepScreenOn", v)

    var lowLatency: Boolean
        get() = bool("lowLatency", true)
        set(v) = setBool("lowLatency", v)

    var saveToGallery: Boolean
        get() = bool("saveToGallery", false)
        set(v) = setBool("saveToGallery", v)

    /** Connect without a tap when the phone joins the Wi-Fi of a saved camera while the app is open. */
    var autoConnect: Boolean
        get() = bool("autoConnect", true)
        set(v) = setBool("autoConnect", v)

    /** How much dark pictures are brightened: 0 = off, up to NightVision.MAX. */
    var nightVision: Int
        get() = int("nightVision", 0)
        set(v) = setInt("nightVision", v)

    /** Space for downloaded files in GB; older normal videos make room for new ones. 0 = no limit. */
    var storageLimitGb: Int
        get() = int("storageLimitGb", 0)
        set(v) = setInt("storageLimitGb", v)

    /** The notification permission was asked for once; a second time only from the phone's settings. */
    var notificationsAsked: Boolean
        get() = bool("notificationsAsked", false)
        set(v) = setBool("notificationsAsked", v)

    /** auto | online | offline — which map the GPS track is drawn on. */
    var mapMode: String
        get() = str("mapMode", "auto")
        set(v) = setStr("mapMode", v)

    var lastHost: String
        get() = str("lastHost", "")
        set(v) = setStr("lastHost", v)

    var lastProtocol: String
        get() = str("lastProtocol", "")
        set(v) = setStr("lastProtocol", v)
}
