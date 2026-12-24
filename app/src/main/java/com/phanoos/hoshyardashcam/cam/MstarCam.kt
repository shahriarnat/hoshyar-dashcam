package com.phanoos.hoshyardashcam.cam

/**
 * MStar / SigmaStar (AIT) "Config.cgi" protocol, default address 192.72.1.1.
 * Requests: /cgi-bin/Config.cgi?action=get|set|dir|del&property=...
 * Answers to "get" look like:  0\nOK\nNet.WIFI_AP.SSID=CarDV_1234
 * File lists are XML:  <file><name>/SD/Normal/F/x.MP4</name><size>123</size><time>2024-01-31 23:59:59</time></file>
 */
class MstarCam(host: String) : HttpCam(host) {
    override val protocolId = "mstar"
    override val protocolName = "MStar / SigmaStar"
    override val features = setOf(Feature.RECORD, Feature.PHOTO, Feature.TIME_SYNC, Feature.FORMAT, Feature.DELETE)

    private suspend fun config(query: String): String? = textOrNull("/cgi-bin/Config.cgi?action=$query")

    /** Value of a property. Firmwares differ in upper/lower case of the names. */
    private suspend fun get(property: String): String? =
        config("get&property=$property")?.lineSequence()?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$property=", ignoreCase = true) }?.substringAfter('=')?.trim()

    private suspend fun set(property: String, value: String): Boolean =
        config("set&property=$property&value=$value")?.contains("OK", ignoreCase = true) == true

    override suspend fun probe(): DeviceInfo? {
        val ssid = get("Net.WIFI_AP.SSID") ?: return null
        val fw = get("Camera.Menu.FWversion").orEmpty()
        return DeviceInfo(protocolName, host, model = ssid.ifEmpty { "MStar Dashcam" }, firmware = fw, extra = mapOf("ssid" to ssid))
    }

    override suspend fun liveSources() =
        listOf("av4", "v1", "av1", "v3", "av2").map { LiveSource("rtsp://$ip/liveRTSP/$it", LiveType.RTSP) }

    override suspend fun enterBrowse() {
        set("Playback", "enter")
    }

    override suspend fun exitBrowse() {
        set("Playback", "exit")
    }

    override suspend fun listFiles(): List<CamFile> {
        val out = LinkedHashMap<String, CamFile>()
        for ((action, lens) in listOf("dir" to null, "reardir" to "rear")) {
            for ((folder, cat) in FOLDERS) {
                var from = 0
                while (from < 5000) {
                    val xml = config("$action&property=$folder&format=all&backward=1&count=$PAGE&from=$from") ?: break
                    val found = parse(xml, cat, lens)
                    val before = out.size
                    found.forEach { out.putIfAbsent(it.path, it) }
                    // Stop when the page is short or the camera ignores paging (nothing new).
                    if (found.size < PAGE || out.size == before) break
                    from += PAGE
                }
            }
        }
        return out.values.sortedByDescending { it.time }
    }

    private fun parse(xml: String, cat: Category, lens: String?): List<CamFile> =
        FILE.findAll(xml).mapNotNull { m ->
            fun tag(n: String) = Regex("<$n(?:\\s[^>]*)?>(.*?)</$n>", OPTIONS).find(m.groupValues[1])?.groupValues?.get(1)?.trim()
            val path = tag("name")?.takeIf { isMediaName(it) } ?: return@mapNotNull null
            val name = path.substringAfterLast('/')
            CamFile(
                name = name,
                path = path,
                url = "$base/${path.trimStart('/')}",
                size = tag("size")?.toLongOrNull() ?: 0,
                time = parseDate(tag("time"), "yyyy-MM-dd HH:mm:ss", "yyyyMMdd-HHmmss").takeIf { it > 0 } ?: timeFromName(name),
                category = if (isPhotoName(name)) Category.PHOTO else cat,
                locked = cat == Category.EVENT,
                lens = lens ?: lensFromName(name),
            )
        }.toList()

    // Slashes in the path are written as "$" in this command.
    override suspend fun delete(file: CamFile): Boolean =
        config("del&property=" + file.path.replace('/', '$'))?.contains("OK", ignoreCase = true) == true

    override suspend fun isRecording(): Boolean? =
        get("Camera.Preview.MJPEG.status.record")?.let { it.equals("Recording", true) || it.equals("EmrRecording", true) }

    override suspend fun setRecording(on: Boolean): Boolean =
        set("Video", if (on) "recordon" else "recordoff") ||
            // Older firmwares only know "record", which toggles.
            (isRecording() == !on && set("Video", "record"))

    override suspend fun takePhoto(): Boolean = set("Video", "capture")

    override suspend fun syncTime(): Boolean = set("TimeSettings", now("yyyy'$'MM'$'dd'$'HH'$'mm'$'ss"))

    override suspend fun formatSd(): Boolean = set("SD0", "format")

    override suspend fun heartbeat(): Boolean = get("Net.WIFI_AP.SSID") != null

    private companion object {
        const val PAGE = 16
        val OPTIONS = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        val FILE = Regex("<file>(.*?)</file>", OPTIONS)
        val FOLDERS = listOf(
            "Normal" to Category.NORMAL,
            "Event" to Category.EVENT,
            "Parking" to Category.PARKING,
            "Photo" to Category.PHOTO,
        )
    }
}
