package com.phanoos.hoshyardashcam.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.TextureView
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import com.phanoos.hoshyardashcam.cam.LiveSource
import com.phanoos.hoshyardashcam.cam.LiveType
import com.phanoos.hoshyardashcam.net.Net
import com.phanoos.hoshyardashcam.net.RtspReader
import com.phanoos.hoshyardashcam.net.RtspSockets
import com.phanoos.hoshyardashcam.net.withUserInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

private const val NO_PICTURE_MS = 12_000L
private const val DIRECT_PICTURE_MS = 35_000L // tries TCP and UDP

/** Who reads an RTSP stream: the player, or a [RtspReader], always or only if the description is no good for the player. */
private enum class Reader { PLAYER, OWN, OWN_IF_NEEDED }

/** Gives the screen access to the current live frame for snapshots. */
class FrameGrabber {
    var grab: (() -> Bitmap?)? = null
}

sealed interface LiveState {
    data object Loading : LiveState
    data object Playing : LiveState

    /** Not a data class: the same error once more is news, too. */
    class Error(val message: String) : LiveState
}

/**
 * Plays a camera live stream. RTSP and HTTP use ExoPlayer on a TextureView (so we can grab
 * frames); MJPEG streams are decoded frame by frame.
 */
@Composable
fun LiveStreamView(
    source: LiveSource,
    epoch: Int,
    forceTcp: Boolean,
    lowLatency: Boolean,
    muted: Boolean,
    grabber: FrameGrabber,
    onState: (LiveState) -> Unit,
    modifier: Modifier = Modifier,
    /** Camera login (user to password) for RTSP; HTTP logins go through [Net]'s authenticator. */
    login: Pair<String, String>? = null,
    /** See [NightVision]. */
    night: Int = 0,
    /** Gets the camera's description of an RTSP stream, for Diagnostics. Called on another thread. */
    onSdp: (String) -> Unit = {},
    /** Gets what else is worth knowing in Diagnostics. Called on another thread. */
    onNote: (String) -> Unit = {},
) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        when (source.type) {
            LiveType.MJPEG -> MjpegView(source.url, epoch, grabber, onState, night)
            else -> ExoLiveView(source, epoch, forceTcp, lowLatency, muted, grabber, onState, login, night, onSdp, onNote)
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun ExoLiveView(
    source: LiveSource,
    epoch: Int,
    forceTcp: Boolean,
    lowLatency: Boolean,
    muted: Boolean,
    grabber: FrameGrabber,
    onState: (LiveState) -> Unit,
    login: Pair<String, String>?,
    night: Int,
    onSdp: (String) -> Unit,
    onNote: (String) -> Unit,
) {
    val context = LocalContext.current
    val stateCb by rememberUpdatedState(onState)
    var ratio by remember { mutableFloatStateOf(16f / 9f) }
    // The player does not start with a stream whose description lacks something; then we read it ourselves. With cameras
    // known for that we begin there, so that they see one connection only, as they do from their own app.
    var reader by remember(source.url, epoch, forceTcp, lowLatency, login) {
        mutableStateOf(if (source.isBadlyDescribed) Reader.OWN_IF_NEEDED else Reader.PLAYER)
    }
    val described = remember(source.url, epoch, forceTcp, lowLatency, login) { AtomicBoolean() }
    val player = remember(source.url, epoch, forceTcp, lowLatency, login, reader) {
        val describe = { sdp: String -> if (!described.getAndSet(true)) onSdp(sdp) }
        val onlyIfNeeded = reader == Reader.OWN_IF_NEEDED
        val load = if (lowLatency) {
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(300, 1500, 100, 100)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
        } else DefaultLoadControl()
        ExoPlayer.Builder(context).setLoadControl(load).build().apply {
            if (reader != Reader.PLAYER) {
                setMediaSource(directSource(source.url) { RtspReader(source.url, login, forceTcp, onNote, describe, onlyIfNeeded) })
            } else if (source.type == LiveType.RTSP) {
                // The login only goes into the URI handed to the player: never shown or logged.
                val item = MediaItem.fromUri(login?.let { withUserInfo(source.url, it.first, it.second) } ?: source.url)
                setMediaSource(
                    RtspMediaSource.Factory()
                        .setForceUseRtpTcp(forceTcp)
                        .setTimeoutMs(6000)
                        .setSocketFactory(RtspSockets(describe))
                        .createMediaSource(item),
                )
            } else {
                setMediaSource(mediaSources(context).createMediaSource(MediaItem.fromUri(source.url)))
            }
            playWhenReady = true
        }
    }
    LaunchedEffect(player, muted) { player.volume = if (muted) 0f else 1f }
    /** Tries the other way to read the stream, once, if the camera has answered at all. */
    fun fail(message: String) {
        if (source.type == LiveType.RTSP && reader == Reader.PLAYER && described.get()) {
            onNote("The player refused the stream: $message")
            reader = Reader.OWN
        } else stateCb(LiveState.Error(message))
    }
    LaunchedEffect(player) {
        // A camera that hangs up in the middle of the greeting is no error for the player: it would wait forever.
        val limit = if (reader == Reader.PLAYER) NO_PICTURE_MS else DIRECT_PICTURE_MS
        delay(limit)
        if (player.playbackState == Player.STATE_BUFFERING && player.videoSize == VideoSize.UNKNOWN) fail("no picture after ${limit / 1000} s")
    }

    DisposableEffect(player) {
        stateCb(LiveState.Loading)
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(s: Int) {
                if (s == Player.STATE_READY) stateCb(LiveState.Playing)
                if (s == Player.STATE_BUFFERING) stateCb(LiveState.Loading)
            }

            override fun onPlayerError(error: PlaybackException) {
                val cause = error.cause
                if (cause is RtspReader.GoodEnough) {
                    reader = Reader.PLAYER
                    return
                }
                // Our own reader says in plain words what is wrong.
                val message = cause?.message?.takeIf { reader != Reader.PLAYER && cause is IOException } ?: (error.errorCodeName + (cause?.message?.let { ": $it" } ?: ""))
                // A stream that broke off is started anew by the screen, not read another way.
                if (player.videoSize == VideoSize.UNKNOWN) fail(message) else stateCb(LiveState.Error(message))
            }

            override fun onVideoSizeChanged(v: VideoSize) {
                if (v.width > 0 && v.height > 0) ratio = v.width * v.pixelWidthHeightRatio / v.height
            }
        }
        player.addListener(l)
        // Only now: the player before this one has been released, and with it its connection.
        player.prepare()
        onDispose {
            player.removeListener(l)
            player.release()
            grabber.grab = null
        }
    }

    AndroidView(
        factory = { ctx -> FrameLayout(ctx).apply { addView(TextureView(ctx)) } },
        update = { frame ->
            val tv = frame.getChildAt(0) as TextureView
            player.setVideoTextureView(tv)
            NightVision.show(tv, night)
            grabber.grab = { NightVision.grab(tv, night) }
        },
        modifier = Modifier.aspectRatio(ratio),
    )
}

@Composable
private fun MjpegView(url: String, epoch: Int, grabber: FrameGrabber, onState: (LiveState) -> Unit, night: Int) {
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    val stateCb by rememberUpdatedState(onState)
    val level by rememberUpdatedState(night)
    LaunchedEffect(url, epoch) {
        stateCb(LiveState.Loading)
        grabber.grab = { frame?.copy(Bitmap.Config.ARGB_8888, false)?.let { NightVision.brighten(NightVision.turn(it), level) } }
        try {
            withContext(Dispatchers.IO) {
                val req = Request.Builder().url(url).build()
                Net.streamClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val input = resp.body!!.byteStream().buffered(64 * 1024)
                    var first = true
                    while (isActive) {
                        val jpg = readJpeg(input) ?: break
                        val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size) ?: continue
                        frame = bmp
                        if (first) {
                            first = false
                            withContext(Dispatchers.Main) { stateCb(LiveState.Playing) }
                        }
                    }
                }
            }
            stateCb(LiveState.Error("stream ended"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            stateCb(LiveState.Error(e.message ?: e.toString()))
        }
    }
    frame?.let {
        Image(it.asImageBitmap(), null, Modifier.fillMaxSize().graphicsLayer { scaleX = if (Look.mirror != Look.turned) -1f else 1f; scaleY = if (Look.turned) -1f else 1f }, contentScale = ContentScale.Fit, colorFilter = remember(night) { NightVision.colorFilter(night) })
    }
}

/** Reads the next JPEG (FFD8 ... FFD9) from a multipart MJPEG stream. */
private fun readJpeg(input: InputStream): ByteArray? {
    var prev = -1
    while (true) {
        val b = input.read()
        if (b < 0) return null
        if (prev == 0xFF && b == 0xD8) break
        prev = b
    }
    val out = ByteArrayOutputStream(64 * 1024)
    out.write(0xFF); out.write(0xD8)
    prev = -1
    while (true) {
        val b = input.read()
        if (b < 0) return null
        out.write(b)
        if (prev == 0xFF && b == 0xD9) return out.toByteArray()
        prev = b
        if (out.size() > 8 * 1024 * 1024) return null
    }
}
