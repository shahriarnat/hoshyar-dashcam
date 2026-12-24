package com.phanoos.hoshyardashcam.ui

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/** More patient than the default: jumping ahead in a video that is still arriving takes a while. */
@OptIn(UnstableApi::class)
internal fun mediaSources(context: Context) =
    DefaultMediaSourceFactory(DefaultDataSource.Factory(context, DefaultHttpDataSource.Factory().setReadTimeoutMs(30_000)))

/** Player for recorded videos, on the phone or on the camera. */
@OptIn(UnstableApi::class)
internal fun videoPlayer(context: Context): ExoPlayer =
    ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true)).setMediaSourceFactory(mediaSources(context)).build()