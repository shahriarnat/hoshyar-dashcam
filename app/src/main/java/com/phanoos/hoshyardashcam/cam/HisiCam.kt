package com.phanoos.hoshyardashcam.cam

import java.net.URLEncoder

/**
 * HiSilicon "hisnet" CGI protocol (SSID often HiDvr_xxx, default address 192.168.0.1).
 * Live view rtsp://IP:554/livestream/1 and file download http://IP/<path> are documented in
 * CVE-2025-6532; the CGI names follow the HiSilicon DV SDK and are best-effort.
 * Answers look like:  var count="12";
 */
class HisiCam(host: String, private val phoneIp: () -> String?) : HttpCam(host) {
    override val protocolId = "hisilicon"
    override val protocolName = "HiSilicon (HiDvr)"
    override val features = setOf(Feature.RECORD, Feature.PHOTO, Feature.TIME_SYNC, Feature.FORMAT, Feature.DELETE, Feature.SD_INFO)

    private var recordingKnown: Boolean? = null

    // Some firmwares leave out "var": softversion="1.0.2";
    private fun vars(s: String): Map<String, String> =
        Regex("(?:var\\s+)?\\b(\\w+)\\s*=\\s*\"?([^\";\\r\\n]*)\"?").findAll(s).associate { it.groupValues[1] to it.groupValues[2].trim() }

    private suspend fun cgi(name: String, query: String = ""): String? =
        textOrNull("/cgi-bin/hisnet/$name.cgi" + if (query.isNotEmpty()) "?$query" else "")

    private suspend fun register() {
        val ip = phoneIp() ?: return
        cgi("client", "-operation=register&-ip=$ip")
    }

    override suspend fun probe(): DeviceInfo? {
        register()
        val attr = cgi("getdeviceattr") ?: cgi("getdevattr") ?: return null
        // Home routers answer any address with a page of their own: only plain name="value" text is a camera.
        if ('<' in attr || '{' in attr) return null
        val v = vars(attr)
        if (v.isEmpty()) return null
        return DeviceInfo(
            protocolName, host,
            model = v["model"] ?: v["devicename"] ?: "HiDvr",
            firmware = v["softversion"] ?: v["softwareversion"] ?: v["version"] ?: "",
            extra = v,
        )
    }

    override suspend fun liveSources() = listOf(
        LiveSource("rtsp://$host:554/livestream/1", LiveType.RTSP),
        LiveSource("rtsp://$host:554/livestream/12", LiveType.RTSP),
        LiveSource("rtsp://$host:554/livestream/11", LiveType.RTSP),
    )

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
                val end = minOf(count - 1, start + 49)
                val list = cgi("getdirfilelist", "-dir=$dir&-start=$start&-end=$end") ?: break
                list.split(';', '\n', '\r').map { it.trim().trim('"') }.filter { isMediaName(it) }.forEach { p ->
                    val clean = p.replace(Regex("/{2,}"), "/").trimStart('/')
                    val name = clean.substringAfterLast('/')
                    val cat = when {
                        isPhotoName(name) -> Category.PHOTO
                        dir.contains("emr", true) || dir.contains("event", true) -> Category.EVENT
                        dir.contains("park", true) -> Category.PARKING
                        else -> categoryFromPath(clean, name)
                    }
                    out += CamFile(
                        name = name, path = p, url = "$base/$clean", size = 0,
                        time = timeFromName(name), category = cat, locked = cat == Category.EVENT, lens = lensFromName(name),
                    )
                }
                start = end + 1
            }
        }
        return out.sortedByDescending { it.time }
    }

    override suspend fun delete(file: CamFile): Boolean =
        cgi("deletefile", "-name=" + URLEncoder.encode(file.path, "UTF-8")) != null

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
}
