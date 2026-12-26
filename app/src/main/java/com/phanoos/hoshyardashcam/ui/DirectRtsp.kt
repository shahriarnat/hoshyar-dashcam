package com.phanoos.hoshyardashcam.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.phanoos.hoshyardashcam.net.RtspReader
import com.phanoos.hoshyardashcam.net.TsWriter
import java.io.ByteArrayOutputStream

/** An RTSP stream read by a [RtspReader] and handed to the player as a transport stream. No sound. */
@OptIn(UnstableApi::class)
internal fun directSource(url: String, newReader: () -> RtspReader): MediaSource =
    ProgressiveMediaSource.Factory(DataSource.Factory { DirectRtsp(url, newReader) })
        .setLoadErrorHandlingPolicy(NoSecondTry)
        .createMediaSource(MediaItem.fromUri(url))

/** The player would connect again at once, while the screen is already doing something else about the error. */
@OptIn(UnstableApi::class)
private object NoSecondTry : DefaultLoadErrorHandlingPolicy(0) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
}

@OptIn(UnstableApi::class)
private class DirectRtsp(private val url: String, private val newReader: () -> RtspReader) : BaseDataSource(true) {
    private var reader: RtspReader? = null
    private var writer: TsWriter? = null
    private val packed = ByteArrayOutputStream()
    private var data = ByteArray(0)
    private var at = 0
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val r = newReader().also { reader = it }
        r.open()
        packed.reset()
        data = ByteArray(0)
        at = 0
        writer = TsWriter(packed, r.isHevc)
        opened = true
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (at == data.size) {
            val p = reader!!.next()
            packed.reset()
            writer!!.write(p.data, p.timeUs + 100_000, p.isKey)
            data = packed.toByteArray()
            at = 0
        }
        val n = minOf(length, data.size - at)
        data.copyInto(buffer, offset, at, at + n)
        at += n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri = Uri.parse(url)

    override fun close() {
        reader?.close()
        reader = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}