package com.phanoos.hoshyardashcam.gps

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.floor

data class GpsPoint(
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    /** km/h */
    val speed: Float,
    val bearing: Float = 0f,
)

/** GPS sample matching the video position (dashcams write one point per second). */
internal fun pointAt(track: List<GpsPoint>, positionMs: Long): GpsPoint {
    val start = track.first().timeMs
    val target = start + positionMs
    var best = track.first()
    for (p in track) {
        if (p.timeMs <= target) best = p else break
    }
    return best
}

/**
 * Reads the GPS track embedded in dashcam videos:
 *  - Novatek MP4/MOV: 'gps ' index atom inside 'moov' pointing to 'free' + "GPS " blocks
 *    (1 point/second), or the blocks found by scanning when the index is missing.
 *  - Side-car NMEA files (same base name, .NMEA / .nmea / .txt / .log).
 */
object GpsExtractor {

    fun extract(video: File): List<GpsPoint> {
        sidecar(video)?.let { s ->
            val pts = parseNmea(s.readLines())
            if (pts.isNotEmpty()) return pts
        }
        val ext = video.extension.lowercase()
        if (ext !in setOf("mp4", "mov", "m4v")) return emptyList()
        return runCatching { novatek(video) }.getOrDefault(emptyList())
    }

    internal fun sidecar(video: File): File? {
        val base = video.nameWithoutExtension
        val dir = video.parentFile ?: return null
        return listOf("NMEA", "nmea", "txt", "TXT", "log", "LOG").map { File(dir, "$base.$it") }.firstOrNull { it.exists() }
    }

    // ---------------- Novatek ----------------

    private fun novatek(file: File): List<GpsPoint> = RandomAccessFile(file, "r").use { raf ->
        val blocks = findGpsIndex(raf)
        val pts = ArrayList<GpsPoint>()
        if (blocks.isNotEmpty()) {
            for ((off, size) in blocks) {
                if (size <= 0 || size > 64 * 1024 || off + size > raf.length()) continue
                val data = ByteArray(size.toInt())
                raf.seek(off)
                raf.readFully(data)
                parseGpsBlock(data)?.let { pts += it }
            }
        } else {
            scanForBlocks(raf, pts)
        }
        dedupe(pts)
    }

    /** Walks top-level atoms, then 'moov' children, looking for the 'gps ' index atom. */
    private fun findGpsIndex(raf: RandomAccessFile): List<Pair<Long, Long>> {
        val len = raf.length()
        var pos = 0L
        while (pos + 8 <= len) {
            raf.seek(pos)
            var size = raf.readInt().toLong() and 0xffffffffL
            val type = readType(raf)
            var header = 8L
            if (size == 1L) {
                size = raf.readLong(); header = 16
            } else if (size == 0L) size = len - pos
            if (size < header) break
            if (type == "moov") {
                var p = pos + header
                val end = pos + size
                while (p + 8 <= end) {
                    raf.seek(p)
                    val s = raf.readInt().toLong() and 0xffffffffL
                    val t = readType(raf)
                    if (s < 8) break
                    if (t == "gps ") {
                        val out = ArrayList<Pair<Long, Long>>()
                        raf.seek(p + 8 + 8) // skip version + encoded date
                        val n = ((s - 16) / 8).toInt()
                        repeat(n) {
                            val o = raf.readInt().toLong() and 0xffffffffL
                            val z = raf.readInt().toLong() and 0xffffffffL
                            if (o > 0 && z > 0) out += o to z
                        }
                        return out
                    }
                    p += s
                }
            }
            pos += size
        }
        return emptyList()
    }

    private fun readType(raf: RandomAccessFile): String {
        val b = ByteArray(4)
        raf.readFully(b)
        return String(b, Charsets.ISO_8859_1)
    }

    private val MAGIC = "freeGPS ".toByteArray(Charsets.ISO_8859_1)

    /** When the index is missing: scan the file for "freeGPS " blocks. */
    private fun scanForBlocks(raf: RandomAccessFile, out: MutableList<GpsPoint>) {
        val len = raf.length()
        val chunk = 4 * 1024 * 1024
        val buf = ByteArray(chunk + 512)
        var pos = 0L
        while (pos < len) {
            raf.seek(pos)
            val n = raf.read(buf, 0, minOf(buf.size.toLong(), len - pos).toInt())
            if (n <= 0) break
            var i = 0
            while (i <= n - MAGIC.size) {
                if (buf[i] == MAGIC[0] && match(buf, i)) {
                    val start = pos + i - 4 // include the 4-byte size
                    if (start >= 0) {
                        val data = ByteArray(1024)
                        raf.seek(start)
                        val r = raf.read(data)
                        if (r > 64) parseGpsBlock(data.copyOf(r))?.let { out += it }
                        raf.seek(pos)
                    }
                    i += MAGIC.size
                } else i++
            }
            pos += chunk
        }
    }

    private fun match(b: ByteArray, at: Int): Boolean {
        for (k in MAGIC.indices) if (b[at + k] != MAGIC[k]) return false
        return true
    }

    /**
     * A block is: size(4,BE) 'free' 'GPS ' ... then (little endian)
     *  hour, min, sec, year, month, day (uint32 each), active 'A', lat 'N/S', lon 'E/W', pad,
     *  lat (float, NMEA ddmm.mmmm), lon (float), speed (float, knots), bearing (float).
     * The offset of that record differs between firmwares, so we search for a valid one.
     */
    private fun parseGpsBlock(data: ByteArray): GpsPoint? {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var off = 12
        while (off + 44 <= data.size && off <= 256) {
            val p = tryParse(bb, data, off)
            if (p != null) return p
            off += 4
        }
        return null
    }

    private fun tryParse(bb: ByteBuffer, d: ByteArray, o: Int): GpsPoint? {
        val hour = bb.getInt(o); val min = bb.getInt(o + 4); val sec = bb.getInt(o + 8)
        var year = bb.getInt(o + 12); val month = bb.getInt(o + 16); val day = bb.getInt(o + 20)
        if (hour !in 0..23 || min !in 0..59 || sec !in 0..60 || month !in 1..12 || day !in 1..31) return null
        if (year in 0..99) year += 2000
        if (year !in 2000..2100) return null
        val active = d[o + 24].toInt().toChar()
        val ns = d[o + 25].toInt().toChar()
        val ew = d[o + 26].toInt().toChar()
        if (active !in "AV" || ns !in "NS" || ew !in "EW") return null
        if (active == 'V') return null // no fix
        val latRaw = bb.getFloat(o + 28).toDouble()
        val lonRaw = bb.getFloat(o + 32).toDouble()
        val speedKn = bb.getFloat(o + 36)
        val bearing = if (o + 44 <= d.size) bb.getFloat(o + 40) else 0f
        var lat = nmeaToDeg(latRaw); var lon = nmeaToDeg(lonRaw)
        if (ns == 'S') lat = -lat
        if (ew == 'W') lon = -lon
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || (lat == 0.0 && lon == 0.0)) return null
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(year, month - 1, day, hour, min, sec)
        }
        val speed = if (speedKn.isFinite() && speedKn in 0f..500f) speedKn * 1.852f else 0f
        return GpsPoint(cal.timeInMillis, lat, lon, speed, if (bearing.isFinite()) bearing else 0f)
    }

    private fun nmeaToDeg(v: Double): Double {
        val deg = floor(v / 100.0)
        return deg + (v - deg * 100.0) / 60.0
    }

    private fun dedupe(pts: List<GpsPoint>) = pts.distinctBy { it.timeMs }.sortedBy { it.timeMs }

    // ---------------- NMEA ----------------

    fun parseNmea(lines: List<String>): List<GpsPoint> {
        val out = ArrayList<GpsPoint>()
        for (raw in lines) {
            val line = raw.substring(raw.indexOf('$').coerceAtLeast(0)).substringBefore('*')
            val f = line.split(',')
            if (f.size < 10 || !(f[0].endsWith("RMC"))) continue
            if (f[2] != "A") continue
            val lat = f[3].toDoubleOrNull()?.let { nmeaToDeg(it) * if (f[4] == "S") -1 else 1 } ?: continue
            val lon = f[5].toDoubleOrNull()?.let { nmeaToDeg(it) * if (f[6] == "W") -1 else 1 } ?: continue
            val kn = f[7].toFloatOrNull() ?: 0f
            val brg = f[8].toFloatOrNull() ?: 0f
            val t = f[1]; val d = f[9]
            val time = runCatching {
                Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                    clear()
                    set(2000 + d.substring(4, 6).toInt(), d.substring(2, 4).toInt() - 1, d.substring(0, 2).toInt(),
                        t.substring(0, 2).toInt(), t.substring(2, 4).toInt(), t.substring(4, 6).toInt())
                }.timeInMillis
            }.getOrDefault(out.size * 1000L)
            out += GpsPoint(time, lat, lon, kn * 1.852f, brg)
        }
        return dedupe(out)
    }

    /** The same track as NMEA lines, for a file next to a video; [parseNmea] reads it back. */
    fun toNmea(pts: List<GpsPoint>): String = buildString {
        val time = java.text.SimpleDateFormat("HHmmss", java.util.Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val date = java.text.SimpleDateFormat("ddMMyy", java.util.Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        fun degrees(v: Double, digits: Int): String {
            val a = kotlin.math.abs(v)
            val deg = floor(a).toInt()
            return String.format(java.util.Locale.US, "%0${digits}d%08.5f", deg, (a - deg) * 60)
        }
        pts.forEach { p ->
            val line = "GPRMC,${time.format(p.timeMs)}.00,A,${degrees(p.lat, 2)},${if (p.lat < 0) "S" else "N"}," +
                "${degrees(p.lon, 3)},${if (p.lon < 0) "W" else "E"}," +
                String.format(java.util.Locale.US, "%.2f,%.1f", p.speed / 1.852f, p.bearing) + ",${date.format(p.timeMs)},,"
            append("$").append(line).append(String.format(java.util.Locale.US, "*%02X\r\n", line.fold(0) { c, ch -> c xor ch.code }))
        }
    }

    /** Simple GPX export so tracks can be opened in any map app. */
    fun toGpx(name: String, pts: List<GpsPoint>): String = routeToGpx(name, listOf(pts))

    fun routeToGpx(name: String, parts: List<List<GpsPoint>>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<gpx version=\"1.1\" creator=\"Hoshyar Dashcam\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n<trk><name>")
        append(name.replace("&", "&amp;").replace("<", "&lt;"))
        append("</name>\n")
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        parts.forEach { pts ->
            append("<trkseg>\n")
            pts.forEach { p ->
                append("<trkpt lat=\"${p.lat}\" lon=\"${p.lon}\"><time>${fmt.format(p.timeMs)}</time><speed>${p.speed / 3.6f}</speed></trkpt>\n")
            }
            append("</trkseg>\n")
        }
        append("</trk></gpx>\n")
    }
}
