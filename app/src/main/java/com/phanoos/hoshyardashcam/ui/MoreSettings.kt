package com.phanoos.hoshyardashcam.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.R
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

@Composable
private fun Row2(title: String, desc: String?, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = desc?.let { { Text(it) } },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

/** A row that shows its value and lets the user choose another one. */
@Composable
private fun ChoiceRow(title: String, options: List<Pair<String, String>>, current: String, desc: String? = null, onPick: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    val label = options.firstOrNull { it.first == current }?.second ?: current
    Row2(title, listOfNotNull(label, desc).joinToString("\n")) { show = true }
    if (show) ChoiceDialog(title, options, current, onDismiss = { show = false }, onPick = onPick)
}

@Composable
fun TextDialog(title: String, hint: String, text0: String, keyboard: KeyboardType, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(text0) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(text, { text = it.take(60) }, label = { Text(hint) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = keyboard)) },
        confirmButton = { TextButton(onClick = { onDismiss(); onDone(text.trim()) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
fun PictureSettings(vm: AppViewModel) {
    val p = vm.prefs
    var plate by remember { mutableStateOf(p.plate) }
    var editPlate by remember { mutableStateOf(false) }
    SwitchRow(stringResource(R.string.mirror_picture), stringResource(R.string.mirror_picture_desc), Look.mirror) { p.mirrorPicture = it; Look.load(p) }
    SwitchRow(stringResource(R.string.turn_picture), stringResource(R.string.turn_picture_desc), Look.turned) { p.turnPicture = it; Look.load(p) }
    Row2(stringResource(R.string.plate), plate.ifBlank { stringResource(R.string.not_set) } + "\n" + stringResource(R.string.plate_desc)) { editPlate = true }
    if (editPlate) TextDialog(stringResource(R.string.plate), stringResource(R.string.plate_hint), plate, KeyboardType.Text, { editPlate = false }) { p.plate = it; plate = it }
}

@Composable
fun SafetySettings(vm: AppViewModel) {
    val p = vm.prefs
    val context = LocalContext.current
    val off = stringResource(R.string.off)
    var limit by remember { mutableStateOf(p.speedLimit) }
    var hours by remember { mutableStateOf(p.breakHours) }
    var sos by remember { mutableStateOf(p.sosNumber) }
    var editSos by remember { mutableStateOf(false) }
    val noLocation = stringResource(R.string.alerts_need_location)
    val limits = if (Look.miles) (20..80 step 5).map { (it * 1.609344).roundToInt() } else (30..130 step 10).toList()

    SectionTitle(stringResource(R.string.sec_safety))
    ChoiceRow(
        stringResource(R.string.speed_alert),
        // A limit chosen in the other unit stays as it is.
        (listOf(0) + (limits + limit).filter { it > 0 }.distinct().sorted()).map { "$it" to if (it == 0) off else ltr(fmtSpeed(it.toDouble())) },
        "$limit", stringResource(R.string.speed_alert_desc),
    ) { limit = it.toInt(); p.speedLimit = limit; if (limit > 0 && !mayLocate(context)) vm.toast(noLocation) }
    ChoiceRow(
        stringResource(R.string.break_alert),
        listOf(0, 1, 2, 3, 4).map { "$it" to if (it == 0) off else pluralStringResource(R.plurals.n_hours, it, it) },
        "$hours", stringResource(R.string.break_alert_desc),
    ) { hours = it.toInt(); p.breakHours = hours; if (hours > 0 && !mayLocate(context)) vm.toast(noLocation) }
    Row2(stringResource(R.string.sos_contact), (if (sos.isBlank()) stringResource(R.string.not_set) else ltr(sos)) + "\n" + stringResource(R.string.sos_contact_desc)) { editSos = true }
    if (editSos) TextDialog(stringResource(R.string.sos_contact), stringResource(R.string.phone_number), sos, KeyboardType.Phone, { editSos = false }) { p.sosNumber = it; sos = it }
}

@Composable
fun PrivacySettings(vm: AppViewModel) {
    val p = vm.prefs
    val context = LocalContext.current
    var lock by remember { mutableStateOf(p.appLock) }
    val noLock = stringResource(R.string.phone_has_no_lock)
    SectionTitle(stringResource(R.string.sec_privacy))
    SwitchRow(stringResource(R.string.app_lock), stringResource(R.string.app_lock_desc), lock) { on ->
        if (on && !context.getSystemService(KeyguardManager::class.java).isDeviceSecure) vm.toast(noLock)
        else {
            lock = on
            p.appLock = on
            if (Build.VERSION.SDK_INT >= 33) (context as? Activity)?.setRecentsScreenshotEnabled(!on)
        }
    }
    Row2(stringResource(R.string.permissions), stringResource(R.string.permissions_desc)) { context.openAppPage(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) }
    Row2(stringResource(R.string.notifications), stringResource(R.string.notifications_desc)) {
        context.openAppPage(if (Build.VERSION.SDK_INT >= 26) Settings.ACTION_APP_NOTIFICATION_SETTINGS else Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
    }
}

private fun Context.openAppPage(action: String) {
    val i = Intent(action)
    if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) i.data = Uri.fromParts("package", packageName, null)
    else i.putExtra("android.provider.extra.APP_PACKAGE", packageName)
    runCatching { startActivity(i) }
}

@Composable
fun LookSettings(vm: AppViewModel) {
    val p = vm.prefs
    var theme by remember { mutableStateOf(p.theme) }
    var calendar by remember { mutableStateOf(p.calendar) }
    ChoiceRow(
        stringResource(R.string.theme),
        listOf("dark" to stringResource(R.string.theme_dark), "light" to stringResource(R.string.theme_light), "system" to stringResource(R.string.theme_system)), theme,
    ) { theme = it; p.theme = it; Look.load(p) }
    ChoiceRow(
        stringResource(R.string.calendar),
        listOf("auto" to stringResource(R.string.calendar_auto), "persian" to stringResource(R.string.calendar_persian), "gregorian" to stringResource(R.string.calendar_gregorian)), calendar,
    ) { calendar = it; p.calendar = it; Look.load(p) }
    ChoiceRow(
        stringResource(R.string.speed_unit),
        listOf("km" to stringResource(R.string.unit_km), "mi" to stringResource(R.string.unit_miles)), if (Look.miles) "mi" else "km",
    ) { p.miles = it == "mi"; Look.load(p) }
}

@Composable
fun KeepDaysSetting(vm: AppViewModel) {
    val scope = rememberCoroutineScope()
    var days by remember { mutableStateOf(vm.prefs.keepDays) }
    var newDays by remember { mutableStateOf<Pair<Int, List<File>>?>(null) }
    ChoiceRow(
        stringResource(R.string.keep_days),
        listOf(0, 3, 7, 14, 30, 60, 90).map { "$it" to if (it == 0) stringResource(R.string.keep_forever) else pluralStringResource(R.plurals.n_days, it, it) },
        "$days", stringResource(R.string.keep_days_desc),
    ) { choice ->
        val d = choice.toInt()
        scope.launch {
            val old = vm.media.expired(d)
            if (old.isEmpty()) { days = d; vm.setKeepDays(d, old) } else newDays = d to old
        }
    }
    newDays?.let { (d, old) ->
        ConfirmDialog(
            stringResource(R.string.keep_days),
            stringResource(R.string.keep_days_confirm, old.size, ltr(fmtSize(old.sumOf { it.length() }))),
            stringResource(R.string.delete),
            onConfirm = { days = d; vm.setKeepDays(d, old) },
            onDismiss = { newDays = null },
        )
    }
}

@Composable
fun HelpSettings(vm: AppViewModel) {
    val context = LocalContext.current
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val noApp = stringResource(R.string.no_app_for_this)
    var help by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    Row2(stringResource(R.string.help), stringResource(R.string.help_desc)) { help = true }
    Row2(stringResource(R.string.check_update), stringResource(R.string.check_update_desc)) {
        if (runCatching { uri.openUri("https://github.com/$GITHUB_REPO/releases") }.isFailure) vm.toast(noApp)
    }
    Row2(stringResource(R.string.reset_settings), stringResource(R.string.reset_settings_desc)) { reset = true }
    if (help) AlertDialog(
        onDismissRequest = { help = false },
        title = { Text(stringResource(R.string.help)) },
        text = { Text(stringResource(R.string.connect_steps) + "\n\n" + stringResource(R.string.help_text), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { help = false }) { Text(stringResource(R.string.close)) } },
    )
    if (reset) ConfirmDialog(
        stringResource(R.string.reset_settings), stringResource(R.string.reset_settings_confirm), stringResource(R.string.reset_now),
        onConfirm = {
            vm.resetSettings()
            // The switches on this screen have to show the new values.
            (context as? Activity)?.recreate()
        },
        onDismiss = { reset = false },
    )
}