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
    override val features = setOf(Feature.RECORD, Feature.PHOTO, Feature.TIME_SYNC, Feature.FORMAT, Feature.DELETE, Feature.SD_INFO)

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

    private companion object {
        /** name="value" or name=value */
        val VAR = Regex("\\b(\\w+)\\s*=\\s*(?:\"([^\"\\r\\n]*)\"|([^\";\\r\\n]*))")
        val REFUSED = Regex("SvrFuncResult\\s*=\\s*\"?-")
        val EVENT_DIRS = listOf("emr", "emer", "event", "lock")
    }
}
