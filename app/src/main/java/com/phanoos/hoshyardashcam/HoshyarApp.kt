package com.phanoos.hoshyardashcam

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.video.VideoFrameDecoder
import com.phanoos.hoshyardashcam.data.DownloadNotifier
import com.phanoos.hoshyardashcam.data.Downloads
import com.phanoos.hoshyardashcam.data.LocalMedia
import com.phanoos.hoshyardashcam.data.OfflineMaps
import com.phanoos.hoshyardashcam.data.Prefs
import com.phanoos.hoshyardashcam.gps.GpsTracks
import com.phanoos.hoshyardashcam.net.Net
import com.phanoos.hoshyardashcam.net.WifiBinder
import org.osmdroid.config.Configuration

class HoshyarApp : Application(), SingletonImageLoader.Factory {
    lateinit var prefs: Prefs
    lateinit var profiles: com.phanoos.hoshyardashcam.data.CameraProfiles
        private set
    lateinit var media: LocalMedia
        private set
    lateinit var downloads: Downloads
        private set
    lateinit var wifi: WifiBinder
        private set
    lateinit var maps: OfflineMaps
        private set
    lateinit var downloadNotifier: DownloadNotifier
        private set
    lateinit var tracks: GpsTracks
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        com.phanoos.hoshyardashcam.ui.Look.load(prefs)
        profiles = com.phanoos.hoshyardashcam.data.CameraProfiles(this)
        media = LocalMedia(this)
        tracks = GpsTracks(cacheDir.resolve("gps"))
        wifi = WifiBinder(this)
        downloads = Downloads(this, media, prefs, wifi)
        maps = OfflineMaps(this)
        downloadNotifier = DownloadNotifier(this).also { it.watch() }
        // Mapsforge needs its Android graphics factory before any offline tile source is created.
        runCatching { org.osmdroid.mapsforge.MapsForgeTileSource.createInstance(this) }
        Configuration.getInstance().apply {
            userAgentValue = packageName
            osmdroidBasePath = cacheDir.resolve("osmdroid")
            osmdroidTileCache = cacheDir.resolve("osmdroid/tiles")
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { Net.client }))
                add(VideoFrameDecoder.Factory())
            }
            .crossfade(true)
            .build()
}
