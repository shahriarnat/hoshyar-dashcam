package com.phanoos.hoshyardashcam.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sos
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.data.DriveWatch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import java.util.Locale

internal fun mayLocate(context: Context) =
    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

/** Positions of the phone's own GPS, about one per second. */
@SuppressLint("MissingPermission")
private fun positions(context: Context) = callbackFlow {
    val lm = context.getSystemService(LocationManager::class.java)
    // Android 10 and older call the empty methods too; they have no default there.
    val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) { trySend(location) }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }
    runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener) }
    awaitClose { lm.removeUpdates(listener) }
}

/** Speed by the phone's GPS over the live picture, with a warning above the limit and a reminder to take a break. */
@Composable
fun DriveAlerts(vm: AppViewModel, modifier: Modifier = Modifier) {
    val limit = vm.prefs.speedLimit
    val breakHours = vm.prefs.breakHours
    val context = LocalContext.current
    if ((limit <= 0 && breakHours <= 0) || !mayLocate(context)) return
    var speed by remember { mutableStateOf<Float?>(null) }
    var takeBreak by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            positions(context).collect { p ->
                val kmh = if (p.hasSpeed()) p.speed * 3.6f else 0f
                speed = kmh
                val alerts = vm.driveWatch.feed(p.elapsedRealtimeNanos / 1_000_000, kmh, limit, breakHours)
                if (DriveWatch.Alert.BREAK in alerts) takeBreak = true
                if (alerts.isNotEmpty()) beep()
            }
        }
    }
    // An old speed is worse than none, e.g. in a tunnel.
    LaunchedEffect(speed) { delay(5000); speed = null }
    LaunchedEffect(takeBreak) { if (takeBreak) { delay(20_000); takeBreak = false } }

    val kmh = speed
    val over = kmh != null && limit > 0 && kmh > limit
    if (kmh == null && !takeBreak) return
    Column(
        modifier.background(if (over || takeBreak) Color(0xE6B71C1C) else Color.Black.copy(alpha = .55f), RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (kmh != null) Text(ltr(fmtSpeed(kmh.toDouble())), color = Color.White, fontWeight = FontWeight.Bold)
        if (over) Text(stringResource(R.string.too_fast, ltr(fmtSpeed(limit.toDouble()))), color = Color.White, style = MaterialTheme.typography.labelMedium)
        if (takeBreak) Text(stringResource(R.string.take_a_break), color = Color.White, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
    }
}

private suspend fun beep() {
    val tone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 100) }.getOrNull() ?: return
    try {
        tone.startTone(ToneGenerator.TONE_CDMA_ALERT_NETWORK_LITE, 700)
        delay(750)
    } finally {
        tone.release()
    }
}

/** Calls or writes to the emergency contact. The phone's own apps open; nothing is called or sent without the user. */
@Composable
fun SosButton(vm: AppViewModel) {
    val number = vm.prefs.sosNumber
    if (number.isBlank()) return
    val context = LocalContext.current
    var ask by remember { mutableStateOf(false) }
    IconButton(onClick = { ask = true }) { Icon(Icons.Filled.Sos, stringResource(R.string.sos), tint = RecRed) }
    if (!ask) return
    val helpText = stringResource(R.string.sos_message)
    val noApp = stringResource(R.string.no_app_for_this)
    fun open(i: Intent) {
        ask = false
        if (runCatching { context.startActivity(i) }.isFailure) vm.toast(noApp)
    }
    AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text(stringResource(R.string.sos)) },
        text = { Text(stringResource(R.string.sos_question, ltr(number))) },
        confirmButton = { TextButton(onClick = { open(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))) }) { Text(stringResource(R.string.sos_call)) } },
        dismissButton = {
            TextButton(onClick = {
                open(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)).putExtra("sms_body", listOfNotNull(helpText, whereAmI(context)).joinToString("\n")))
            }) { Text(stringResource(R.string.sos_sms)) }
        },
    )
}

/** Link to the last known position, with its time if it is not of just now. */
@SuppressLint("MissingPermission")
private fun whereAmI(context: Context): String? {
    if (!mayLocate(context)) return null
    val lm = context.getSystemService(LocationManager::class.java)
    val p = lm.allProviders.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.elapsedRealtimeNanos } ?: return null
    val age = SystemClock.elapsedRealtimeNanos() - p.elapsedRealtimeNanos
    return String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", p.latitude, p.longitude) +
        if (age > 180_000_000_000L) " (${fmtDateTime(p.time)})" else ""
}