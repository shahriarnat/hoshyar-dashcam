package com.phanoos.hoshyardashcam.cam

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLEncoder

/**
 * JSON "/app/..." protocol used by many cameras sold with the Viidure / RoadCam style apps
 * (default address 192.168.169.1).
 *
 * NOTE: endpoint names are best-effort (not verified against an official document).
 * Parsing is deliberately tolerant: it searches the JSON for the fields it needs instead of
 * assuming an exact layout. Use the Diagnostics screen to see what a given camera answers.
 */
class AppApiCam(host: String) : HttpCam(host) {
    override val protocolId = "appapi"
    override val protocolName = "Viidure (App API)"
    override val features = setOf(
        Feature.RECORD, Feature.PHOTO, Feature.SETTINGS, Feature.TIME_SYNC,
        Feature.FORMAT, Feature.DELETE, Feature.THUMBNAILS, Feature.SD_INFO,
    )

    private var recordingKnown: Boolean? = null

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private suspend fun json(path: String): JSONObject? {
        val t = textOrNull(path) ?: return null
        return runCatching { JSONTokener(t.trim()).nextValue() as? JSONObject }.getOrNull()
    }

    private fun JSONObject.ok() = optInt("result", optInt("code", 0)) == 0

    override suspend fun probe(): DeviceInfo? {
        val prod = json("/app/getproductinfo")
        val attr = json("/app/getdeviceattr")
        if (prod == null && attr == null) return null
        val extra = HashMap<String, String>()
        listOfNotNull(prod?.optJSONObject("info"), attr?.optJSONObject("info")).forEach { o ->
            o.keys().forEach { k -> extra[k] = o.opt(k)?.toString().orEmpty() }
        }
        val model = extra["model"] ?: extra["product"] ?: extra["name"] ?: "Dashcam"
        val fw = extra["softver"] ?: extra["swver"] ?: extra["version"] ?: extra["otaver"] ?: ""
        return DeviceInfo(protocolName, host, model, fw, extra)
    }

    override suspend fun onConnected() {
        textOrNull("/app/enterrecorder")
    }

    override suspend fun startLive() {
        textOrNull("/app/playback?param=exit")
        textOrNull("/app/setting?param=exit")
    }

    override suspend fun liveSources(): List<LiveSource> {
        val out = ArrayList<LiveSource>()
        json("/app/getmediainfo")?.let { j ->
            findStrings(j).filter { it.startsWith("rtsp://", true) || it.startsWith("http://", true) }.forEach {
                out += LiveSource(it.replace("0.0.0.0", host), if (it.startsWith("rtsp", true)) LiveType.RTSP else LiveType.MJPEG)
            }
        }
        out += LiveSource("rtsp://$host", LiveType.RTSP)
        out += LiveSource("rtsp://$host:554/live/ch1", LiveType.RTSP)
        out += LiveSource("rtsp://$host/live/tcp/ch1", LiveType.RTSP)
        out += LiveSource("http://$host:8080/?action=stream", LiveType.MJPEG)
        return out.distinctBy { it.url }
    }

    override suspend fun enterBrowse() {
        textOrNull("/app/playback?param=enter")
    }

    override suspend fun exitBrowse() {
        textOrNull("/app/playback?param=exit")
        textOrNull("/app/enterrecorder")
    }

    override suspend fun listFiles(): List<CamFile> {
        val out = LinkedHashMap<String, CamFile>()
        for ((folder, cat) in FOLDERS) {
            var start = 0
            while (start < 5000) {
                val j = json("/app/getfilelist?folder=$folder&start=$start&end=${start + 99}") ?: break
                val found = ArrayList<JSONObject>()
                collectFiles(j, found)
                val before = out.size
                found.forEach { f -> toCamFile(f, cat)?.let { out.putIfAbsent(it.path, it) } }
                // Stop when the page is short or the camera ignores paging (nothing new).
                if (found.size < 100 || out.size == before) break
                start += 100
            }
        }
        return out.values.sortedByDescending { it.time }
    }

    private fun toCamFile(o: JSONObject, cat: Category): CamFile? {
        val path = o.optString("name").ifBlank { o.optString("file") }.ifBlank { o.optString("path") }
        if (path.isBlank() || !isMediaName(path)) return null
        val name = path.substringAfterLast('/')
        val url = if (path.startsWith("http", true)) path else base + (if (path.startsWith("/")) path else "/$path")
        var time = o.optLong("createtime", 0)
        if (time in 1..9_999_999_999) time *= 1000
        if (time == 0L) time = parseDate(o.optString("createtimestr"), "yyyyMMddHHmmss", "yyyy-MM-dd HH:mm:ss")
        if (time == 0L) time = timeFromName(name)
        val realCat = if (isPhotoName(name)) Category.PHOTO else if (cat == Category.NORMAL) categoryFromPath(path, name) else cat
        return CamFile(
            name = name,
            path = path,
            url = url,
            thumbUrl = "$base/app/getthumbnail?file=${enc(path)}",
            size = o.optLong("size", 0),
            time = time,
            category = realCat,
            locked = realCat == Category.EVENT,
            lens = lensFromName(name) ?: path.lowercase().let {
                when {
                    it.contains("front") -> "front"
                    it.contains("rear") || it.contains("back") -> "rear"
                    else -> null
                }
            },
        )
    }

    override suspend fun delete(file: CamFile): Boolean =
        json("/app/deletefile?file=${enc(file.path)}")?.ok() == true

    override suspend fun isRecording(): Boolean? {
        val j = json("/app/getparamvalue?param=rec") ?: return recordingKnown
        val v = findValue(j, "rec") ?: return recordingKnown
        return (v == "1" || v.equals("true", true) || v.equals("on", true)).also { recordingKnown = it }
    }

    override suspend fun setRecording(on: Boolean): Boolean {
        val ok = json("/app/setparamvalue?param=rec&value=${if (on) 1 else 0}")?.ok() == true
        if (ok) recordingKnown = on
        return ok
    }

    override suspend fun takePhoto(): Boolean = json("/app/snapshot")?.ok() == true

    override suspend fun enterSettings() {
        textOrNull("/app/setting?param=enter")
    }

    override suspend fun exitSettings() {
        textOrNull("/app/setting?param=exit")
    }

    override suspend fun settings(): List<CamSetting> {
        val items = json("/app/getparamitems?param=all") ?: return emptyList()
        val values = json("/app/getparamvalue?param=all")
        val current = HashMap<String, String>()
        values?.let { v ->
            val arr = ArrayList<JSONObject>()
            collectObjects(v, arr)
            arr.forEach { o -> if (o.has("name") && o.has("value")) current[o.getString("name")] = o.get("value").toString() }
        }
        val out = ArrayList<CamSetting>()
        val arr = ArrayList<JSONObject>()
        collectObjects(items, arr)
        arr.forEach { o ->
            val name = o.optString("name")
            val labels = o.optJSONArray("items") ?: return@forEach
            if (name.isBlank() || name in HIDDEN) return@forEach
            val idx = o.optJSONArray("index")
            val opts = (0 until labels.length()).map { i ->
                SettingOption(idx?.opt(i)?.toString() ?: i.toString(), labels.opt(i)?.toString().orEmpty())
            }
            out += CamSetting(name, TITLES[name] ?: name.replace('_', ' ').replaceFirstChar { it.uppercase() }, opts, current[name])
        }
        return out
    }

    override suspend fun applySetting(key: String, value: String): Boolean =
        json("/app/setparamvalue?param=${enc(key)}&value=${enc(value)}")?.ok() == true

    override suspend fun syncTime(): Boolean =
        json("/app/setsystime?date=${now("yyyyMMddHHmmss")}")?.ok() == true

    override suspend fun formatSd(): Boolean = json("/app/sdformat")?.ok() == true

    override suspend fun sdInfo(): SdInfo? {
        val j = json("/app/getsdinfo") ?: return null
        val info = j.optJSONObject("info") ?: j
        fun size(k: String): Long? {
            val v = info.optLong(k, -1).takeIf { it >= 0 } ?: return null
            return when {
                v < 10_000_000 -> v * 1024 * 1024   // MB
                v < 2_000_000_000 -> v * 1024       // KB
                else -> v                           // bytes
            }
        }
        return SdInfo(size("total"), size("free") ?: size("remain"), info.opt("status")?.toString())
    }

    override suspend fun heartbeat(): Boolean = textOrNull("/app/getdeviceattr") != null || textOrNull("/app/getsdinfo") != null

    // ---- JSON helpers ----

    private fun collectObjects(v: Any?, out: MutableList<JSONObject>) {
        when (v) {
            is JSONObject -> {
                out += v
                v.keys().forEach { collectObjects(v.opt(it), out) }
            }
            is JSONArray -> for (i in 0 until v.length()) collectObjects(v.opt(i), out)
        }
    }

    private fun collectFiles(v: Any?, out: MutableList<JSONObject>) {
        val all = ArrayList<JSONObject>()
        collectObjects(v, all)
        all.filterTo(out) { o ->
            val n = o.optString("name").ifBlank { o.optString("file") }.ifBlank { o.optString("path") }
            n.isNotBlank() && isMediaName(n)
        }
    }

    private fun findStrings(v: Any?): List<String> {
        val out = ArrayList<String>()
        fun walk(x: Any?) {
            when (x) {
                is JSONObject -> x.keys().forEach { walk(x.opt(it)) }
                is JSONArray -> for (i in 0 until x.length()) walk(x.opt(i))
                is String -> out += x
            }
        }
        walk(v)
        return out
    }

    private fun findValue(j: JSONObject, name: String): String? {
        val all = ArrayList<JSONObject>()
        collectObjects(j, all)
        all.forEach { o ->
            if (o.optString("name") == name && o.has("value")) return o.get("value").toString()
            if (o.has(name)) return o.get(name).toString()
        }
        return null
    }

    private companion object {
        val FOLDERS = listOf(
            "loop" to Category.NORMAL,
            "emr" to Category.EVENT,
            "event" to Category.EVENT,
            "park" to Category.PARKING,
            "photo" to Category.PHOTO,
        )
        val HIDDEN = setOf("rec", "switchcam")
        val TITLES = mapOf(
            "rec_resolution" to "Video resolution",
            "rec_split_duration" to "Loop recording",
            "rec_loop" to "Loop recording",
            "mic" to "Audio recording",
            "rec_audio" to "Audio recording",
            "osd" to "Date stamp",
            "gsr_sensitivity" to "G-sensor sensitivity",
            "gsensor" to "G-sensor sensitivity",
            "park_gsr_sensitivity" to "Parking G-sensor",
            "parking_monitor" to "Parking mode",
            "speaker" to "Speaker volume",
            "ev" to "Exposure (EV)",
            "wdr" to "WDR / HDR",
            "light_fre" to "Light frequency",
            "timelapse_rate" to "Time-lapse",
            "screen_standby" to "Screen saver",
            "language" to "Language",
        )
    }
}
