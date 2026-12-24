package com.phanoos.hoshyardashcam.cam

import java.net.URLEncoder

/**
 * Novatek chipset protocol (NT9665x / NT9667x / NT9856x...), used by a large share of
 * Wi-Fi dashcams. Default address 192.168.1.254.
 *
 * Commands: http://IP/?custom=1&cmd=NNNN[&par=N][&str=S], XML answers:
 *   <Function><Cmd>3012</Cmd><Status>0</Status><String>...</String></Function>
 * Command numbers below follow the community documented list (dashcamtalk.com).
 */
class NovatekCam(host: String) : HttpCam(host) {
    override val protocolId = "novatek"
    override val protocolName = "Novatek"
    override val features = setOf(
        Feature.RECORD, Feature.PHOTO, Feature.SETTINGS, Feature.TIME_SYNC,
        Feature.FORMAT, Feature.DELETE, Feature.THUMBNAILS, Feature.SD_INFO,
    )

    private var recordingKnown: Boolean? = null

    data class Reply(val raw: String) {
        val status: Int? get() = tag("Status")?.toIntOrNull()
        val ok: Boolean get() = raw.contains("<Function>", true) && (status ?: 0) >= 0
        val value: String? get() = tag("Value")
        val string: String? get() = tag("String")
        fun tag(name: String) = Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(raw)?.groupValues?.get(1)?.trim()
    }

    private suspend fun cmd(cmd: Int, par: Any? = null, str: String? = null): Reply {
        val sb = StringBuilder("/?custom=1&cmd=").append(cmd)
        if (par != null) sb.append("&par=").append(par)
        // Novatek firmwares expect str mostly raw (A:\CARDV\..., 12:30:00); only escape what URLs require.
        if (str != null) sb.append("&str=").append(
            URLEncoder.encode(str, "UTF-8").replace("+", "%20").replace("%3A", ":").replace("%2F", "/"),
        )
        return Reply(text(sb.toString()))
    }

    private suspend fun cmdOrNull(cmd: Int, par: Any? = null, str: String? = null): Reply? =
        try {
            cmd(cmd, par, str)
        } catch (_: Exception) {
            null
        }

    override suspend fun probe(): DeviceInfo? {
        val r = cmdOrNull(3012) ?: return null
        if (!r.raw.contains("<Function>", true) && !r.raw.contains("<Cmd>", true)) return null
        val fw = r.string.orEmpty()
        return DeviceInfo(protocolName, host, model = "Novatek Dashcam", firmware = fw)
    }

    override suspend fun onConnected() {
        cmdOrNull(3016) // heartbeat; some firmwares require it first
    }

    override suspend fun startLive() {
        cmdOrNull(3001, 1) // movie mode
        cmdOrNull(2015, 1) // live view on (ignored by firmwares that stream always)
    }

    override suspend fun liveSources() = listOf(
        LiveSource("rtsp://$ip/xxx.mov", LiveType.RTSP),
        LiveSource("rtsp://$ip/xxx.mp4", LiveType.RTSP),
        LiveSource("http://$ip:8192", LiveType.MJPEG),
        LiveSource("rtsp://$ip:554/live", LiveType.RTSP),
    )

    override suspend fun enterBrowse() {
        cmdOrNull(3001, 2) // playback mode
    }

    override suspend fun exitBrowse() {
        cmdOrNull(3001, 1)
    }

    override suspend fun listFiles(): List<CamFile> {
        val xml = cmd(3015).raw
        val out = ArrayList<CamFile>()
        Regex("<File>(.*?)</File>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).findAll(xml).forEach { m ->
            val block = m.groupValues[1]
            fun t(n: String) = Regex("<$n>(.*?)</$n>", RegexOption.DOT_MATCHES_ALL).find(block)?.groupValues?.get(1)?.trim()
            val name = t("NAME") ?: return@forEach
            val fpath = t("FPATH") ?: "A:\\CARDV\\MOVIE\\$name"
            val url = base + fpath.substringAfter(':').replace('\\', '/').let { if (it.startsWith("/")) it else "/$it" }
            val attr = t("ATTR")?.toIntOrNull() ?: 0
            val cat = categoryFromPath(fpath, name)
            val time = parseDate(t("TIME"), "yyyy/MM/dd HH:mm:ss", "yyyy-MM-dd HH:mm:ss").takeIf { it > 0 } ?: timeFromName(name)
            out += CamFile(
                name = name,
                path = fpath,
                url = url,
                thumbUrl = "$url?custom=1&cmd=4001",
                size = t("SIZE")?.toLongOrNull() ?: 0,
                time = time,
                category = cat,
                locked = cat == Category.EVENT || (attr and 1) == 1,
                lens = lensFromName(name),
            )
        }
        return out.sortedByDescending { it.time }
    }

    override suspend fun delete(file: CamFile): Boolean = cmdOrNull(4003, str = file.path)?.let { it.ok && (it.status ?: 0) == 0 } == true

    override suspend fun isRecording(): Boolean? = recordingKnown

    override suspend fun setRecording(on: Boolean): Boolean {
        cmdOrNull(3001, 1)
        val ok = cmdOrNull(2001, if (on) 1 else 0)?.let { (it.status ?: 0) == 0 } == true
        if (ok) recordingKnown = on
        return ok
    }

    override suspend fun takePhoto(): Boolean {
        // 2017 = snapshot while recording (newer firmwares); 1001 = capture in photo mode.
        cmdOrNull(2017)?.let { if (it.ok && (it.status ?: 0) == 0) return true }
        cmdOrNull(3001, 0) ?: return false
        val ok = cmdOrNull(1001)?.let { (it.status ?: 0) == 0 } == true
        cmdOrNull(3001, 1)
        if (recordingKnown == true) cmdOrNull(2001, 1)
        return ok
    }

    override suspend fun enterSettings() {
        // Most firmwares refuse settings while recording.
        cmdOrNull(3001, 1)
        if (cmdOrNull(2001, 0) != null) recordingKnown = false
    }

    override suspend fun exitSettings() {
        if (cmdOrNull(2001, 1)?.let { (it.status ?: 0) == 0 } == true) recordingKnown = true
    }

    override suspend fun settings(): List<CamSetting> {
        val current = HashMap<String, String>()
        cmdOrNull(3014)?.raw?.let { raw ->
            Regex("<Cmd>(\\d+)</Cmd>\\s*<Status>(-?\\d+)</Status>").findAll(raw).forEach {
                current[it.groupValues[1]] = it.groupValues[2]
            }
        }
        // 3031: menu description, supported by many newer firmwares.
        val menu = cmdOrNull(3031, str = "all")?.raw
        val fromMenu = menu?.let { parseMenu(it, current) }.orEmpty()
        if (fromMenu.isNotEmpty()) return fromMenu

        return KNOWN.filter { current.containsKey(it.key) || current.isEmpty() }.map { k ->
            CamSetting(k.key, k.title, k.options, current[k.key])
        }
    }

    private fun parseMenu(xml: String, current: Map<String, String>): List<CamSetting> {
        val out = ArrayList<CamSetting>()
        Regex("<Item>(.*?)</Item>", RegexOption.DOT_MATCHES_ALL).findAll(xml).forEach { m ->
            val b = m.groupValues[1]
            val cmd = Regex("<Cmd>(\\d+)</Cmd>").find(b)?.groupValues?.get(1) ?: return@forEach
            val name = Regex("<Name>(.*?)</Name>").find(b)?.groupValues?.get(1)?.trim().orEmpty()
            val opts = Regex("<Option>(.*?)</Option>", RegexOption.DOT_MATCHES_ALL).findAll(b).mapNotNull { o ->
                val ob = o.groupValues[1]
                val idx = Regex("<Index>(-?\\d+)</Index>").find(ob)?.groupValues?.get(1) ?: return@mapNotNull null
                val id = Regex("<Id>(.*?)</Id>").find(ob)?.groupValues?.get(1)?.trim() ?: idx
                SettingOption(idx, prettify(id))
            }.toList()
            if (opts.isNotEmpty()) {
                val title = KNOWN.firstOrNull { it.key == cmd }?.title ?: prettify(name.ifBlank { cmd })
                out += CamSetting(cmd, title, opts, current[cmd])
            }
        }
        return out
    }

    private fun prettify(s: String) = s.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }

    override suspend fun applySetting(key: String, value: String): Boolean {
        val c = key.toIntOrNull() ?: return false
        return cmdOrNull(c, value)?.let { (it.status ?: 0) == 0 } == true
    }

    override suspend fun syncTime(): Boolean {
        val d = cmdOrNull(3005, str = now("yyyy-MM-dd"))
        val t = cmdOrNull(3006, str = now("HH:mm:ss"))
        return d != null && t != null
    }

    override suspend fun formatSd(): Boolean {
        cmdOrNull(2001, 0)
        recordingKnown = false
        return cmdOrNull(3010, 1)?.let { (it.status ?: 0) == 0 } == true
    }

    override suspend fun sdInfo(): SdInfo? {
        val free = cmdOrNull(3017)?.value?.toLongOrNull()
        val status = cmdOrNull(3024)?.value
        if (free == null && status == null) return null
        return SdInfo(null, free, status, noCard = status == "0")
    }

    override suspend fun heartbeat(): Boolean = cmdOrNull(3016) != null

    private class Known(val key: String, val title: String, val options: List<SettingOption>)

    private companion object {
        fun onOff() = listOf(SettingOption("0", "Off"), SettingOption("1", "On"))
        fun idx(vararg labels: String) = labels.mapIndexed { i, l -> SettingOption(i.toString(), l) }

        // Fallback when the firmware cannot describe its own menu (cmd 3031).
        // Option labels are the usual meaning; exact values vary between firmwares.
        val KNOWN = listOf(
            Known("2002", "Video resolution", idx("Option 0", "Option 1", "Option 2", "Option 3", "Option 4")),
            Known("2003", "Loop recording", idx("Off", "1 min", "3 min", "5 min")),
            Known("2004", "WDR / HDR", onOff()),
            Known("2005", "Exposure (EV)", idx("+2.0", "+1.7", "+1.3", "+1.0", "+0.7", "+0.3", "0", "-0.3", "-0.7", "-1.0", "-1.3", "-1.7", "-2.0")),
            Known("2006", "Motion detection", onOff()),
            Known("2007", "Audio recording", onOff()),
            Known("2008", "Date stamp", onOff()),
            Known("2011", "G-sensor sensitivity", idx("Off", "Low", "Medium", "High")),
            Known("3009", "TV format", idx("NTSC", "PAL")),
        )
    }
}
