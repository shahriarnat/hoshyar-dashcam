package com.phanoos.hoshyardashcam.media

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Cuts a part out of a video on the phone and saves it as MP4, with the codecs that come with Android.
 * [progress] gets values from 0 to 1; [checkCanceled] throws to stop the work.
 */
class ClipExporter(private val source: File, private val progress: (Float) -> Unit, private val checkCanceled: () -> Unit) {

    /** [startMs]: where the clip really begins; [soundLost]: the video has sound, but this phone cannot read it. */
    class Result(val startMs: Long, val soundLost: Boolean)

    /**
     * Takes over the pictures as they are: fast and without loss. Such a clip can only begin at a key
     * frame, so it may start up to a few seconds before [fromMs].
     */
    fun copy(fromMs: Long, toMs: Long, target: File): Result {
        val video = open("video/") ?: throw IOException("no video")
        try {
            val format = video.format
            if (format.getString(MediaFormat.KEY_MIME) !in COPYABLE) {
                video.extractor.release()
                return stamp(fromMs, toMs, target) { emptyList() }
            }
            val from = video.seek(fromMs * 1000)
            val to = video.origin + toMs * 1000
            val sound = Sound(from, to)
            Output(target, sound, format.int(MediaFormat.KEY_ROTATION) ?: 0).use { out ->
                out.start(format)
                val buffer = ByteBuffer.allocate(maxOf(format.int(MediaFormat.KEY_MAX_INPUT_SIZE) ?: 0, MAX_SAMPLE))
                val info = MediaCodec.BufferInfo()
                while (true) {
                    checkCanceled()
                    val n = video.extractor.readSampleData(buffer, 0)
                    if (n < 0) break
                    val time = video.extractor.sampleTime
                    val key = video.extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                    // Pictures shown before the first key frame need the ones that were left out.
                    if (time >= from) {
                        info.set(0, n, time - from, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        out.video(buffer, info)
                    }
                    progress((time - from).toFloat() / (to - from))
                    // Pictures may be stored out of order: the first one past the end is still needed.
                    if (time >= to) break
                    video.extractor.advance()
                }
            }
            return Result((from - video.origin) / 1000, sound.isLost)
        } finally {
            video.extractor.release()
        }
    }

    /** Writes [caption] (one string per line, for a position in the video) on the pictures, makes [hide] unrecognizable and encodes them again. */
    fun stamp(fromMs: Long, toMs: Long, target: File, hide: Area? = null, caption: (positionMs: Long) -> List<String>): Result {
        val video = open("video/") ?: throw IOException("no video")
        val format = video.format
        var encoder: MediaCodec? = null
        var encoderInput: android.view.Surface? = null
        var decoder: MediaCodec? = null
        var painter: FramePainter? = null
        try {
            val from = video.origin + fromMs * 1000
            val to = video.origin + toMs * 1000
            video.seek(fromMs * 1000)
            val sound = Sound(from, to)

            val (enc, size) = startEncoder(format)
            encoder = enc.first
            encoderInput = enc.second
            painter = FramePainter(enc.second, size.first, size.second, hide)
            enc.first.start()
            // A video that is stored turned (camera mounted upside down) is turned upright by the decoder.
            val dec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { decoder = it }
            dec.configure(format, painter.input, null, 0)
            dec.start()

            Output(target, sound, turn = 0).use { out ->
                val info = MediaCodec.BufferInfo()
                var allRead = false
                var allPainted = false
                var allWritten = false
                var idle = 0
                while (!allWritten) {
                    checkCanceled()
                    var busy = false
                    if (!allRead) {
                        val i = dec.dequeueInputBuffer(0)
                        if (i >= 0) {
                            busy = true
                            val n = video.extractor.readSampleData(dec.getInputBuffer(i)!!, 0)
                            if (n < 0) {
                                dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                allRead = true
                            } else {
                                dec.queueInputBuffer(i, 0, n, video.extractor.sampleTime, 0)
                                video.extractor.advance()
                            }
                        }
                    }
                    if (!allPainted) {
                        val i = dec.dequeueOutputBuffer(info, 0)
                        if (i >= 0) {
                            busy = true
                            val time = info.presentationTimeUs
                            val show = info.size > 0 && time in from until to
                            dec.releaseOutputBuffer(i, show)
                            if (show) {
                                painter.paint(caption((time - video.origin) / 1000), time - from)
                                progress((time - from).toFloat() / (to - from))
                            }
                            if (time >= to || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                enc.first.signalEndOfInputStream()
                                allPainted = true
                                allRead = true
                            }
                        }
                    }
                    val i = enc.first.dequeueOutputBuffer(info, if (busy) 0 else 10_000)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        busy = true
                        out.start(enc.first.outputFormat)
                    } else if (i >= 0) {
                        busy = true
                        // The codec's setup data is part of the output format already.
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) out.video(enc.first.getOutputBuffer(i)!!, info)
                        enc.first.releaseOutputBuffer(i, false)
                        allWritten = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                    idle = if (busy) 0 else idle + 1
                    if (idle > 1000) throw IOException("the video codec has stopped")
                }
            }
            return Result(fromMs, sound.isLost)
        } finally {
            decoder?.let { runCatching { it.stop() }; it.release() }
            encoder?.let { runCatching { it.stop() }; it.release() }
            painter?.release()
            encoderInput?.release()
            video.extractor.release()
        }
    }

    // ---------------- Reading ----------------

    private class Track(val extractor: MediaExtractor, val format: MediaFormat) {
        /** Time of the first sample: position 0 for the player. */
        val origin = extractor.sampleTime.coerceAtLeast(0)

        /** Goes to the key frame at or before [positionUs] and says where that is. */
        fun seek(positionUs: Long): Long {
            extractor.seekTo(origin + positionUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            return extractor.sampleTime.coerceAtLeast(0)
        }
    }

    private fun open(kind: String): Track? {
        val e = MediaExtractor()
        try {
            e.setDataSource(source.path)
            for (i in 0 until e.trackCount) {
                val f = e.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true) {
                    e.selectTrack(i)
                    return Track(e, f)
                }
            }
        } catch (x: Exception) {
            e.release()
            throw x
        }
        e.release()
        return null
    }

    /** The encoder with its input surface, and the size of its pictures (smaller if the phone can't do the original). */
    private fun startEncoder(source: MediaFormat): Pair<Pair<MediaCodec, android.view.Surface>, Pair<Int, Int>> {
        // Some cameras store e.g. 1440x1080 with wide pixels: the clip gets square ones.
        val wide = source.getInteger(MediaFormat.KEY_WIDTH).toLong() * (source.int("sar-width") ?: 1) / (source.int("sar-height") ?: 1).coerceAtLeast(1)
        val high = source.getInteger(MediaFormat.KEY_HEIGHT)
        val upright = (source.int(MediaFormat.KEY_ROTATION) ?: 0) % 180 == 0
        val w0 = if (upright) wide.toInt() else high
        val h0 = if (upright) high else wide.toInt()
        val fps = (source.int(MediaFormat.KEY_FRAME_RATE) ?: 30).coerceIn(10, 60)
        var error: Exception? = null
        for (h in listOf(h0) + listOf(1440, 1080, 720).filter { it < h0 }) {
            val w = (w0.toLong() * h / h0).toInt()
            val size = (w and 1.inv()) to (h and 1.inv())
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.first, size.second).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            // Number plates must stay readable.
            val rate = (size.first.toLong() * size.second * fps * 15 / 100).coerceIn(2_000_000, 40_000_000).toInt()
            val codec = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }.firstNotNullOfOrNull { info ->
                val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull()?.videoCapabilities
                if (caps?.isSizeSupported(size.first, size.second) == true) info.name to caps.bitrateRange.clamp(rate) else null
            } ?: continue
            format.setInteger(MediaFormat.KEY_BIT_RATE, codec.second)
            val encoder = MediaCodec.createByCodecName(codec.first)
            try {
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return (encoder to encoder.createInputSurface()) to size
            } catch (e: Exception) {
                encoder.release()
                error = e
            }
        }
        throw IOException("no video encoder", error)
    }

    // ---------------- Writing ----------------

    private inner class Output(target: File, private val sound: Sound, turn: Int) : AutoCloseable {
        private val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply { setOrientationHint(turn) }
        private var videoTrack = -1
        private var soundTrack = -1
        private var started = false
        private var finished = false
        private var pictures = 0

        fun start(format: MediaFormat) {
            videoTrack = muxer.addTrack(format)
            sound.format?.let { soundTrack = muxer.addTrack(it) }
            muxer.start()
            started = true
        }

        fun video(data: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (!started) throw IOException("no output format")
            sound(until = info.presentationTimeUs)
            muxer.writeSampleData(videoTrack, data, info)
            pictures++
        }

        private fun sound(until: Long) {
            if (soundTrack < 0) return
            while (true) {
                val s = sound.next(until) ?: break
                muxer.writeSampleData(soundTrack, ByteBuffer.wrap(s.data), MediaCodec.BufferInfo().apply { set(0, s.data.size, s.timeUs, s.flags) })
            }
        }

        fun finish() {
            if (pictures == 0) throw IOException("no pictures in this part")
            sound(until = Long.MAX_VALUE)
            muxer.stop()
            finished = true
        }

        override fun close() {
            sound.close()
            if (started && !finished) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    private inline fun Output.use(block: (Output) -> Unit) {
        try {
            block(this)
            finish()
        } finally {
            close()
        }
    }

    // ---------------- Sound ----------------

    private class Sample(val data: ByteArray, val timeUs: Long, val flags: Int)

    /** The sound between two times, as something an MP4 file can hold; times start at 0. */
    private inner class Sound(private val from: Long, private val to: Long) {
        private var track: Track? = runCatching { open("audio/") }.getOrNull()
        private var encoder: AacEncoder? = null
        private var waiting: Sample? = null
        val format: MediaFormat?

        /** There is sound, but nothing on this phone can read it. */
        var isLost = false
            private set

        init {
            val t = track
            var f: MediaFormat? = null
            if (t != null) {
                try {
                    t.extractor.seekTo(from, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    if (t.format.getString(MediaFormat.KEY_MIME) in SOUND_AS_IS) {
                        f = t.format
                        waiting = read()
                    } else {
                        // Many cameras record plain PCM sound, which has no place in an MP4 file.
                        val e = AacEncoder(Pcm(t, from, to))
                        encoder = e
                        waiting = e.next()
                        f = e.format
                    }
                } catch (_: Exception) {
                    f = null
                }
                isLost = f == null
            }
            format = f
        }

        /** The next piece if it belongs before [until]. */
        fun next(until: Long): Sample? {
            val s = waiting?.takeIf { it.timeUs <= until } ?: return null
            waiting = encoder?.next() ?: if (encoder == null) read() else null
            return s
        }

        private fun read(): Sample? {
            val e = track?.extractor ?: return null
            val buffer = ByteBuffer.allocate(256 * 1024)
            while (true) {
                val n = e.readSampleData(buffer, 0)
                val time = e.sampleTime
                if (n < 0 || time >= to) return null
                e.advance()
                if (time < from) continue
                return Sample(ByteArray(n).also { buffer.position(0); buffer.get(it) }, time - from, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            }
        }

        fun close() {
            encoder?.release()
            track?.extractor?.release()
            track = null
        }
    }

    /** Sound as 16-bit samples, decoded if necessary. */
    private class Pcm(private val track: Track, private val from: Long, private val to: Long) {
        var rate = track.format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            private set
        var channels = track.format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            private set
        private val decoder: MediaCodec?
        private var allRead = false
        private var ended = false
        private val info = MediaCodec.BufferInfo()

        init {
            val mime = track.format.getString(MediaFormat.KEY_MIME)!!
            val plain = mime == MediaFormat.MIMETYPE_AUDIO_RAW && encodingOf(track.format) == AudioFormat.ENCODING_PCM_16BIT &&
                track.format.int("pcm-big-endian") != 1
            decoder = if (plain) null else MediaCodec.createDecoderByType(mime).apply { configure(track.format, null, null, 0); start() }
        }

        private fun encodingOf(f: MediaFormat) = f.int(MediaFormat.KEY_PCM_ENCODING) ?: AudioFormat.ENCODING_PCM_16BIT

        /** Null at the end. */
        fun next(): ByteArray? {
            if (ended) return null
            val d = decoder ?: return plain()
            var idle = 0
            while (true) {
                if (!allRead) {
                    val i = d.dequeueInputBuffer(0)
                    if (i >= 0) {
                        val n = track.extractor.readSampleData(d.getInputBuffer(i)!!, 0)
                        if (n < 0 || track.extractor.sampleTime >= to) {
                            d.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            allRead = true
                        } else {
                            d.queueInputBuffer(i, 0, n, track.extractor.sampleTime, 0)
                            track.extractor.advance()
                        }
                    }
                }
                val i = d.dequeueOutputBuffer(info, 10_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = d.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (encodingOf(f) != AudioFormat.ENCODING_PCM_16BIT) throw IOException("sound format")
                } else if (i >= 0) {
                    idle = 0
                    val data = ByteArray(info.size)
                    d.getOutputBuffer(i)!!.apply { position(info.offset); get(data) }
                    val time = info.presentationTimeUs
                    d.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
                    cut(data, time)?.let { return it }
                    if (ended) return null
                } else if (++idle > 300) throw IOException("the sound codec has stopped")
            }
        }

        private fun plain(): ByteArray? {
            val buffer = ByteBuffer.allocate(256 * 1024)
            while (true) {
                val n = track.extractor.readSampleData(buffer, 0)
                val time = track.extractor.sampleTime
                if (n < 0 || time >= to) { ended = true; return null }
                track.extractor.advance()
                cut(ByteArray(n).also { buffer.position(0); buffer.get(it) }, time)?.let { return it }
            }
        }

        /** Only what lies between the two times. */
        private fun cut(data: ByteArray, time: Long): ByteArray? {
            val frame = 2 * channels
            fun offset(t: Long) = ((t - time) * rate / 1_000_000 * frame).coerceIn(0, data.size.toLong()).toInt()
            val a = offset(from)
            val b = offset(to)
            return if (b > a) data.copyOfRange(a, b) else null
        }

        fun release() {
            decoder?.let { runCatching { it.stop() }; it.release() }
        }
    }

    private class AacEncoder(private val pcm: Pcm) {
        private val codec: MediaCodec
        private var pending: ByteArray? = pcm.next() // also brings the decoder's real sample rate
        private var used = 0
        private var bytes = 0L
        private var allGiven = false
        private var ended = false
        private val info = MediaCodec.BufferInfo()

        /** Known once the first piece is out. */
        var format: MediaFormat? = null
            private set

        init {
            val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, pcm.rate, pcm.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                // More than 6 bits per sample is not allowed; cameras often record only 8 kHz.
                setInteger(MediaFormat.KEY_BIT_RATE, minOf(96_000, pcm.rate * 4) * pcm.channels)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        }

        fun next(): Sample? {
            var idle = 0
            while (!ended) {
                if (!allGiven) {
                    val i = codec.dequeueInputBuffer(0)
                    if (i >= 0) {
                        val time = bytes / (2 * pcm.channels) * 1_000_000 / pcm.rate
                        val data = pending
                        if (data == null) {
                            codec.queueInputBuffer(i, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            allGiven = true
                        } else {
                            val room = codec.getInputBuffer(i)!!
                            val n = minOf(room.remaining(), data.size - used)
                            room.put(data, used, n)
                            codec.queueInputBuffer(i, 0, n, time, 0)
                            bytes += n
                            used += n
                            if (used >= data.size) { pending = pcm.next(); used = 0 }
                        }
                    }
                }
                val i = codec.dequeueOutputBuffer(info, 10_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    format = codec.outputFormat
                } else if (i >= 0) {
                    idle = 0
                    val data = ByteArray(info.size)
                    codec.getOutputBuffer(i)!!.apply { position(info.offset); get(data) }
                    codec.releaseOutputBuffer(i, false)
                    // The last piece may carry the end mark itself: nothing comes after it.
                    ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (data.isNotEmpty() && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        return Sample(data, info.presentationTimeUs.coerceAtLeast(0), MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    }
                } else if (++idle > 300) throw IOException("the sound codec has stopped")
            }
            return null
        }

        fun release() {
            runCatching { codec.stop() }
            codec.release()
            pcm.release()
        }
    }

    private companion object {
        const val MAX_SAMPLE = 4 * 1024 * 1024
        val COPYABLE = setOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_MPEG4, MediaFormat.MIMETYPE_VIDEO_H263)
        val SOUND_AS_IS = setOf(MediaFormat.MIMETYPE_AUDIO_AAC, MediaFormat.MIMETYPE_AUDIO_AMR_NB, MediaFormat.MIMETYPE_AUDIO_AMR_WB)

        fun MediaFormat.int(key: String): Int? = if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null
    }
}
