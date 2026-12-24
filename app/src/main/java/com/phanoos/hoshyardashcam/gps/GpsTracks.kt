package com.phanoos.hoshyardashcam.gps

import java.io.File
import java.security.MessageDigest

/**
 * GPS tracks of the videos on the phone. Finding out that a video has none can mean reading all of it,
 * so every result is kept (in the cache folder [dir]) until the video changes.
 */
class GpsTracks(private val dir: File) {

    fun of(video: File): List<GpsPoint> {
        val kept = File(dir, keyOf(video))
        runCatching { if (kept.exists()) return kept.readLines().map(::parse) }
        val track = GpsExtractor.extract(video)
        runCatching {
            dir.mkdirs()
            val part = File(kept.path + ".part")
            part.writeText(track.joinToString("\n") { "${it.timeMs},${it.lat},${it.lon},${it.speed},${it.bearing}" })
            part.renameTo(kept)
        }
        return track
    }

    private fun parse(line: String): GpsPoint {
        val v = line.split(',')
        return GpsPoint(v[0].toLong(), v[1].toDouble(), v[2].toDouble(), v[3].toFloat(), v[4].toFloat())
    }

    private fun keyOf(video: File): String {
        val nmea = GpsExtractor.sidecar(video)
        val id = "$FORMAT|${video.path}|${video.length()}|${video.lastModified()}|${nmea?.length()}|${nmea?.lastModified()}"
        return MessageDigest.getInstance("SHA-1").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        /** Raise it when GpsExtractor learns to read more. */
        const val FORMAT = 1
    }
}
