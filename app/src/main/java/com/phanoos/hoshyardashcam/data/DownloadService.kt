package com.phanoos.hoshyardashcam.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.text.format.Formatter
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.phanoos.hoshyardashcam.HoshyarApp
import com.phanoos.hoshyardashcam.MainActivity
import com.phanoos.hoshyardashcam.R
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.text.NumberFormat

/**
 * Keeps downloads running while the app is not on screen: Android cuts the network of a background
 * app within seconds unless it runs a foreground service. [DownloadNotifier] starts and stops it.
 */
class DownloadService : Service() {
    private val app get() = application as HoshyarApp

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            app.downloads.cancelAll()
            app.maps.cancel()
        }
        app.downloadNotifier.onServiceStarted(this)
        return START_NOT_STICKY
    }

    /** Android 15+: map downloads (type dataSync) may run 6 hours a day. The part file is kept for later. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        app.maps.cancel()
    }

    override fun onDestroy() {
        app.downloadNotifier.onServiceDestroyed(this)
        super.onDestroy()
    }

    companion object {
        const val ACTION_CANCEL = "com.phanoos.hoshyardashcam.CANCEL_DOWNLOADS"
    }
}

/** Follows the camera and map downloads and shows them as a notification. Runs on the main thread. */
class DownloadNotifier(private val app: HoshyarApp) {
    private data class State(val batch: DownloadBatch?, val map: MapJob?) {
        val filesActive get() = batch?.active == true
        val mapActive get() = map?.status == MapJobStatus.RUNNING
        val active get() = filesActive || mapActive

        /** Camera files need the camera's network connection; maps are plain internet downloads. */
        val serviceType: Int
            get() = if (Build.VERSION.SDK_INT < 29) 0 else
                (if (filesActive) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0) or
                    (if (mapActive) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
    }

    private val manager = NotificationManagerCompat.from(app)
    private var state = State(null, null)
    private var service: DownloadService? = null
    private var shownType = 0

    private val _permissionRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** The activity asks for the notification permission (Android 13+) when the first download starts. */
    val permissionRequests: SharedFlow<Unit> = _permissionRequests

    fun watch() {
        MainScope().launch {
            combine(app.downloads.items, app.maps.currentJob) { items, map -> State(DownloadBatch.of(items), map) }
                .distinctUntilChanged()
                .conflate()
                .collect {
                    update(it)
                    delay(UPDATE_MS) // Android drops notification updates that come too often
                }
        }
    }

    private fun update(new: State) {
        val old = state
        state = new
        if (new.active) {
            if (!old.active) {
                manager.cancel(ID_FINISHED)
                askForPermission()
            }
            val s = service
            when {
                // Fails while the app is in the background; the next update after it returns tries again.
                s == null -> runCatching { app.startService(Intent(app, DownloadService::class.java)) }
                shownType != new.serviceType -> goForeground(s)
                else -> show(ID_PROGRESS, progress(new))
            }
        } else if (old.active) {
            stop()
            if (!isAppVisible()) finished(old, new)?.let { show(ID_FINISHED, it) }
        }
    }

    fun onServiceStarted(s: DownloadService) {
        service = s
        if (state.active) goForeground(s) else stop()
    }

    fun onServiceDestroyed(s: DownloadService) {
        if (service === s) service = null
    }

    private fun goForeground(s: DownloadService) {
        createChannel()
        shownType = state.serviceType
        // Not allowed from the background or after the daily limit: the download then goes on unprotected.
        runCatching { ServiceCompat.startForeground(s, ID_PROGRESS, progress(state), shownType) }.onFailure { stop() }
    }

    private fun stop() {
        val s = service ?: return
        service = null
        shownType = 0
        ServiceCompat.stopForeground(s, ServiceCompat.STOP_FOREGROUND_REMOVE)
        s.stopSelf()
    }

    // ---------------- Notifications ----------------

    /** The app context in the language chosen in the app. */
    private val ctx get() = ContextCompat.getContextForLanguage(app)

    /** File names and sizes stay left-to-right inside Persian text. */
    private fun ltr(s: String) = "\u2066$s\u2069"

    /** In the digits of the app's language, like the speed next to it. */
    private fun percent(p: Int): String = NumberFormat.getPercentInstance(ctx.resources.configuration.locales[0]).format(p / 100.0)

    private fun createChannel() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(ctx.getString(R.string.downloads)).build(),
        )
    }

    private fun progress(st: State): Notification {
        val c = ctx
        val b = st.batch?.takeIf { it.active }
        val map = st.map?.takeIf { st.mapActive }
        val n = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp(if (b != null) MainActivity.ACTION_DOWNLOADS else MainActivity.ACTION_MAPS))
        if (b != null) {
            val speed = b.current?.bytesPerSec ?: 0
            n.setContentTitle(c.getString(R.string.notif_downloading, b.position, b.total))
                .setContentText(b.current?.let { if (it.waiting) c.getString(R.string.dl_waiting) else ltr(it.file.name) } ?: c.getString(R.string.dl_queued))
                .setSubText(ltr(percent(b.percent) + if (speed > 0) " · ${Formatter.formatShortFileSize(c, speed)}/s" else ""))
                .setProgress(100, b.percent, false)
                .addAction(0, c.getString(R.string.cancel_all), cancelIntent())
        } else if (map != null) {
            val percent = (map.progress * 100).toInt()
            n.setContentTitle(c.getString(R.string.notif_map, mapName(map)))
                .setSubText(ltr(percent(percent)))
                .setProgress(100, percent, map.total <= 0)
                .addAction(0, c.getString(if (map.kind == MapJobKind.DOWNLOAD) R.string.map_pause else R.string.cancel), cancelIntent())
        }
        return n.build()
    }

    /** What to say when everything is over, or null if there is nothing to report (all of it canceled). */
    private fun finished(old: State, new: State): Notification? {
        val c = ctx
        val b = new.batch
        val map = new.map
        val title: String
        val text: String?
        val ok: Boolean
        if (old.filesActive && b != null) {
            ok = b.failed == 0
            title = c.getString(if (ok || b.finished > 0) R.string.notif_done else R.string.dl_failed, b.finished)
            text = if (ok) null else c.getString(R.string.notif_failed, b.failed)
        } else if (old.mapActive && (map?.status == MapJobStatus.DONE || map?.status == MapJobStatus.FAILED)) {
            ok = map.status == MapJobStatus.DONE
            title = c.getString(if (ok) R.string.notif_map_done else R.string.notif_map_failed, mapName(map))
            text = null
        } else return null
        return NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openApp(if (old.filesActive) MainActivity.ACTION_DOWNLOADS else MainActivity.ACTION_MAPS))
            .build()
    }

    private fun mapName(j: MapJob) = mapRegionName(j.name)?.let { ctx.getString(it) } ?: ltr(j.name)

    private fun openApp(action: String): PendingIntent = PendingIntent.getActivity(
        app, 0,
        Intent(app, MainActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun cancelIntent(): PendingIntent = PendingIntent.getService(
        app, 0, Intent(app, DownloadService::class.java).setAction(DownloadService.ACTION_CANCEL),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    @SuppressLint("MissingPermission") // without the permission Android just does not show it
    private fun show(id: Int, n: Notification) {
        runCatching { manager.notify(id, n) }
    }

    private fun askForPermission() {
        if (Build.VERSION.SDK_INT < 33 || app.prefs.notificationsAsked) return
        if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (_permissionRequests.subscriptionCount.value > 0 && _permissionRequests.tryEmit(Unit)) app.prefs.notificationsAsked = true
    }

    private fun isAppVisible(): Boolean {
        val i = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(i)
        return i.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private companion object {
        const val CHANNEL = "downloads"
        const val ID_PROGRESS = 1
        const val ID_FINISHED = 2
        const val UPDATE_MS = 700L
    }
}

/** Display name of a map offered in the app, or null for an imported one. */
fun mapRegionName(id: String): Int? = when (id) {
    "iran" -> R.string.map_region_iran
    "turkey" -> R.string.map_region_turkey
    "iraq" -> R.string.map_region_iraq
    "armenia" -> R.string.map_region_armenia
    "azerbaijan" -> R.string.map_region_azerbaijan
    "turkmenistan" -> R.string.map_region_turkmenistan
    "afghanistan" -> R.string.map_region_afghanistan
    "pakistan" -> R.string.map_region_pakistan
    "gcc-states" -> R.string.map_region_gcc
    else -> null
}
