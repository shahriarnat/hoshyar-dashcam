package com.phanoos.hoshyardashcam.cam

import com.phanoos.hoshyardashcam.net.Net

/**
 * Fallback for unknown cameras: plays a user-given (or common) stream URL and finds files by
 * walking the camera's HTML directory listing, which most dashcam web servers expose.
 */
class GenericCam(host: String, private val customLive: String?) : HttpCam(host) {
    override val protocolId = "generic"
    override val protocolName = "Generic"
    override val features = setOf<Feature>()

    override suspend fun probe(): DeviceInfo? {
        val r = runCatching { Net.get("$base/", http) }.getOrNull() ?: return null
        return DeviceInfo(protocolName, host, model = "HTTP ${r.code}")
    }

    override suspend fun liveSources(): List<LiveSource> {
        val out = ArrayList<LiveSource>()
        customLive?.takeIf { it.isNotBlank() }?.let {
            out += LiveSource(it, if (it.startsWith("rtsp", true)) LiveType.RTSP else LiveType.MJPEG)
        }
        out += LiveSource("rtsp://$ip:554/livestream/1", LiveType.RTSP)
        out += LiveSource("rtsp://$ip/live", LiveType.RTSP)
        out += LiveSource("rtsp://$ip", LiveType.RTSP)
        out += LiveSource("rtsp://$ip/xxx.mov", LiveType.RTSP)
        out += LiveSource("rtsp://$ip:8554/ch01", LiveType.RTSP)
        out += LiveSource("http://$ip:8192", LiveType.MJPEG)
        out += LiveSource("http://$ip:8080/?action=stream", LiveType.MJPEG)
        return out
    }

    override suspend fun listFiles(): List<CamFile> {
        val seen = HashSet<String>()
        val files = LinkedHashMap<String, CamFile>()
        val roots = listOf("/", "/DCIM/", "/CARDV/", "/sd/", "/SD/", "/mnt/sdcard/", "/Normal/", "/Event/")
        val queue = ArrayDeque(roots.map { it to 0 })
        while (queue.isNotEmpty() && seen.size < 60) {
            val (dir, depth) = queue.removeFirst()
            if (!seen.add(dir)) continue
            val html = textOrNull(dir) ?: continue
            Regex("href\\s*=\\s*[\"']([^\"'#?]+)[\"']", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
                var href = m.groupValues[1]
                if (href.startsWith("http", true)) href = href.substringAfter(host).ifBlank { "/" }
                if (!href.startsWith("/")) href = dir + href
                if (href.contains("..")) return@forEach
                if (isMediaName(href)) {
                    val name = href.substringAfterLast('/')
                    files.putIfAbsent(href, CamFile(name, href, base + href, time = timeFromName(name), category = categoryFromPath(href, name)))
                } else if (href.endsWith("/") && depth < 3 && href.length > dir.length && href.startsWith(dir)) {
                    queue.addLast(href to depth + 1)
                }
            }
        }
        return files.values.sortedByDescending { it.time }
    }

    override suspend fun heartbeat(): Boolean = true
}
