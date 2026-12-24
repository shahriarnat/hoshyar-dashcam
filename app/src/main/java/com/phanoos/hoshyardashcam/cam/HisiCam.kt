package com.phanoos.hoshyardashcam.cam

/**
 * HiSilicon "hisnet" CGI protocol (SSID often HiDvr_xxx, default address 192.168.0.1).
 * Live view rtsp://IP:554/livestream/1 and file download http://IP/<path> are documented in
 * CVE-2025-6532; the CGI names and the form of the requests ("?&-dir=norm", with a question mark
 * even when there are no parameters) are the ones such cameras are known to accept.
 * Answers look like:  var count="12";   A refusal looks like:  SvrFuncResult="-2222"
 */
class HisiCam(host: String, private val phoneIp: () -> String?) : HttpCam(host) {
    override val protocolId = "hisilicon"
    override val protocolName = "HiSilicon (HiDvr)"
    override val features = setOf(Feature.RECORD, Feature.PHOTO, Feature.TIME_SYNC, Feature.FORMAT, Feature.DELETE, Feature.SD_INFO, Feature.SETTINGS)

    private var recordingKnown: Boolean? = null

    // Some firmwares leave out "var": softversion="1.0.2";
    private fun vars(s: String): Map<String, String> =
        VAR.findAll(s).associate { it.groupValues[1] to (it.groupValues[2] + it.groupValues[3]).trim() }

    /** The answer to a command, null if the camera refused it. Some firmwares send good answers with an error status. */
    private suspend fun cgi(name: String, query: String = ""): String? {
        val r = fetchOrNull("/cgi-bin/hisnet/$name.cgi?" + if (query.isNotEmpty()) "&$query" else "") ?: return null
        return r.body.takeIf { (r.code in 200..299 || "=\"" in it) && !REFUSED.containsMatchIn(it) }
    }

    /** The values in an answer. Home routers answer any address with a page of their own: that is not one. */
    private suspend fun values(name: String, query: String = ""): Map<String, String>? =
        cgi(name, query)?.takeIf { '<' !in it && '{' !in it }?.let(::vars)?.takeIf { it.isNotEmpty() }

    private suspend fun register() {
        val me = phoneIp() ?: return
        cgi("client", "-operation=register&-ip=$me")
    }

    override suspend fun probe(): DeviceInfo? {
        val ssid = values("getwifi")?.get("wifissid")
        val attr = values("getdeviceattr") ?: run {
            // Some firmwares answer only after the phone has introduced itself.
            register()
            values("getdeviceattr") ?: values("getdevattr")
        }
        if (ssid == null && attr == null) return null
        val v = attr.orEmpty()
        return DeviceInfo(
            protocolName, host,
            model = v["model"] ?: v["devicename"] ?: v["product"] ?: "HiDvr",
            firmware = v["softversion"] ?: v["softwareversion"] ?: v["version"] ?: "",
            extra = if (ssid != null) v + ("ssid" to ssid) else v,
        )
    }

    override suspend fun liveSources(): List<LiveSource> {
        val channel = values("getcamchnl", "-camid=0")?.get("camchnl")?.takeIf { it.isNotEmpty() }
        return listOfNotNull(channel, "0", "1", "12", "11").distinct().map { LiveSource("rtsp://$ip:554/livestream/$it", LiveType.RTSP) }
    }

    override suspend fun startLive() {
        register()
    }

    override suspend fun enterBrowse() {
        register()
        cgi("workmodecmd", "-cmd=stop")
        recordingKnown = false
    }

    override suspend fun exitBrowse() {
        if (cgi("workmodecmd", "-cmd=start") != null) recordingKnown = true
    }

    override suspend fun listFiles(): List<CamFile> {
        val caps = cgi("getdircapability")?.let { vars(it).values.joinToString(",") }.orEmpty()
        val dirs = caps.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '_' } }
            .ifEmpty { listOf("norm", "emr", "photo", "park") }
        val out = ArrayList<CamFile>()
        for (dir in dirs.distinct()) {
            val count = cgi("getdirfilecount", "-dir=$dir")?.let { vars(it)["count"]?.toIntOrNull() } ?: continue
            if (count <= 0) continue
            var start = 0
            while (start < count) {
                val end = minOf(count - 1, start + 99)
                val list = cgi("getdirfilelist", "-dir=$dir&-start=$start&-end=$end") ?: break
                list.split(';', '\n', '\r').map { it.trim().trim('"') }.filter { isMediaName(it) }.forEach { p ->
                    val clean = p.replace(Regex("/{2,}"), "/").trimStart('/')
                    val name = clean.substringAfterLast('/')
                    val cat = when {
                        isPhotoName(name) -> Category.PHOTO
                        EVENT_DIRS.any { dir.contains(it, true) } -> Category.EVENT
                        dir.contains("park", true) -> Category.PARKING
                        else -> categoryFromPath(clean, name)
                    }
                    out += CamFile(
                        name = name, path = p, url = "$base/$clean", size = 0,
                        time = timeFromName(name), category = cat, locked = cat == Category.EVENT, lens = lensFromName(name) ?: "rear".takeIf { dir.contains("rear", true) || dir.contains("back", true) },
                    )
                }
                start = end + 1
            }
        }
        return out.sortedByDescending { it.time }
    }

    override suspend fun delete(file: CamFile): Boolean =
        cgi("deletefile", "-name=" + queryPath(file.path)) != null

    override suspend fun isRecording(): Boolean? = recordingKnown

    override suspend fun setRecording(on: Boolean): Boolean {
        val ok = cgi("workmodecmd", "-cmd=" + if (on) "start" else "stop") != null
        if (ok) recordingKnown = on
        return ok
    }

    override suspend fun takePhoto(): Boolean = cgi("workmodecmd", "-cmd=trigger") != null

    /** The value called [name] in the answer to a question about a setting; null if the camera does not know it. */
    private suspend fun ask(verb: String, item: Item, name: String): String? =
        cgi(verb.replace("*", if (item.common) "comm" else "cam"), item.query)?.let(::vars)?.get(name)?.takeIf { it.isNotEmpty() }

    /** Asks for each setting the family has; a camera refuses the ones it does not have. */
    override suspend fun settings(): List<CamSetting> {
        val out = ArrayList<CamSetting>()
        for (item in ITEMS) {
            // No answer at all: the camera is gone, or cannot do this. Do not wait for every other setting too.
            val r = fetchOrNull("/cgi-bin/hisnet/${if (item.common) "getcommparam" else "getcamparam"}.cgi?&${item.query}") ?: break
            val current = r.body.takeIf { "=\"" in it && !REFUSED.containsMatchIn(it) }?.let(::vars)?.get("value")?.takeIf { it.isNotEmpty() } ?: continue
            val values = ask("get*paramcapability", item, "capability")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
                ?: SWITCHES.firstOrNull { s -> s.any { it.equals(current, true) } }
                ?: continue
            if (values.size < 2) continue
            out += CamSetting(item.type, item.title, values.map { SettingOption(it, label(it, values)) }, current)
        }
        return out
    }

    /** Switches are only called "Off" and "On" when there is nothing else to choose. */
    private fun label(value: String, all: List<String>): String =
        if (all.size != 2 || SWITCHES.none { s -> s.all { v -> all.any { it.equals(v, true) } } }) value
        else if (value == "1" || value.equals("on", true)) "On" else "Off"

    override suspend fun applySetting(key: String, value: String): Boolean {
        val item = ITEMS.firstOrNull { it.type == key } ?: return false
        val name = if (item.common) "setcommparam" else "setcamparam"
        val query = item.query + "&-value=" + java.net.URLEncoder.encode(value, "UTF-8")
        if (cgi(name, query) != null) return true
        // Some settings can't be changed while the camera records.
        if (cgi("workmodecmd", "-cmd=stop") == null) return false
        return try {
            cgi(name, query) != null
        } finally {
            recordingKnown = cgi("workmodecmd", "-cmd=start") != null
        }
    }

    override suspend fun syncTime(): Boolean = cgi("setsystime", "-time=" + now("yyyyMMddHHmmss")) != null

    override suspend fun formatSd(): Boolean = cgi("sdcommand", "-format") != null

    override suspend fun sdInfo(): SdInfo? {
        val v = cgi("getsdstatus")?.let { vars(it) } ?: return null
        fun find(vararg keys: String) = keys.firstNotNullOfOrNull { k -> v.entries.firstOrNull { it.key.contains(k, true) }?.value?.toLongOrNull() }
        val total = find("total")?.let { it * 1024 * 1024 }
        val free = find("free", "left", "remain")?.let { it * 1024 * 1024 }
        return SdInfo(total, free, v["sdstatus"])
    }

    override suspend fun heartbeat(): Boolean = (cgi("getdeviceattr") ?: cgi("getdevattr") ?: cgi("getsdstatus")) != null

    /** One setting. [common]: of the whole device, otherwise of its normal recording mode. */
    private class Item(val type: String, val title: String, val common: Boolean = true) {
        val query = if (common) "-type=$type" else "-workmode=NORM_REC&-type=$type"
    }

    private companion object {
        val SWITCHES = listOf(listOf("0", "1"), listOf("OFF", "ON"))
        val ITEMS = listOf(
            Item("MEDIAMODE", "Video resolution", common = false),
            Item("ENC_PAYLOAD_TYPE", "Video format", common = false),
            Item("Rec_Split_Time", "Loop recording", common = false),
            Item("WDR", "WDR / HDR", common = false),
            Item("EV", "Exposure (EV)", common = false),
            Item("MIRROR", "Mirror picture", common = false),
            Item("FLIP", "Turn picture over", common = false),
            Item("ANTIFLICKER", "Light frequency", common = false),
            Item("OSD", "Date stamp", common = false),
            Item("SPEED_OSD", "Speed stamp", common = false),
            Item("GPS_OSD", "Position stamp", common = false),
            Item("AUDIO", "Audio recording"),
            Item("VOLUME", "Speaker volume"),
            Item("KEYTONE", "Button sounds"),
            Item("BOOTSOUND", "Start-up sound"),
            Item("SPEECH", "Voice control"),
            Item("GSR_SENSITIVITY", "G-sensor sensitivity"),
            Item("GSR_PARKING", "Parking G-sensor"),
            Item("LOW_FPS_REC", "Time-lapse"),
            Item("LOW_FPS_REC_TIME", "Time-lapse duration"),
            Item("LOW_FPS_REC_INTERVAL", "Time-lapse interval"),
            Item("ADAS", "Driver assistance"),
            Item("SPEED_UNIT", "Speed unit"),
            Item("SCREEN_DORMANT", "Screen saver"),
        )
        /** name="value" or name=value */
        val VAR = Regex("\\b(\\w+)\\s*=\\s*(?:\"([^\"\\r\\n]*)\"|([^\";\\r\\n]*))")
        val REFUSED = Regex("SvrFuncResult\\s*=\\s*\"?-")
        val EVENT_DIRS = listOf("emr", "emer", "event", "lock")
    }
}
