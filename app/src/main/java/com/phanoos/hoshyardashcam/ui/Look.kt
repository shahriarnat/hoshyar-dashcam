package com.phanoos.hoshyardashcam.ui

import android.icu.text.DateFormat
import android.icu.text.SimpleDateFormat
import android.icu.util.ULocale
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.phanoos.hoshyardashcam.data.Prefs
import java.util.Date
import java.util.Locale

/** How things are shown: calendar, unit of speed, picture mirrored or turned. Follows the settings at once. */
object Look {
    private var calendar by mutableStateOf("auto")
    var miles by mutableStateOf(false)
        private set
    /** The picture is shown mirrored, e.g. from a camera that looks backwards. */
    var mirror by mutableStateOf(false)
        private set
    /** The picture is shown upside down, for a camera that is mounted that way. */
    var turned by mutableStateOf(false)
        private set

    fun load(p: Prefs) {
        calendar = p.calendar
        miles = p.miles
        mirror = p.mirrorPicture
        turned = p.turnPicture
        val mode = when (p.theme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "system" -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> AppCompatDelegate.MODE_NIGHT_YES
        }
        if (AppCompatDelegate.getDefaultNightMode() != mode) AppCompatDelegate.setDefaultNightMode(mode)
    }

    private val calendarName get() = when (calendar) {
        "auto" -> if (Locale.getDefault().language == "fa") "persian" else "gregorian"
        else -> calendar
    }

    private fun locale(l: Locale) = ULocale.forLocale(l).setKeywordValue("calendar", calendarName)

    /** [date] and [time]: one of the styles of [DateFormat], or -1 for none. */
    fun format(ms: Long, date: Int, time: Int = -1): String =
        DateFormat.getDateTimeInstance(date, time, locale(Locale.getDefault())).format(Date(ms))

    /** For the pictures of a clip: digits everybody can read. */
    fun stampFormat(): (Long) -> String {
        val f = SimpleDateFormat("yyyy/MM/dd  HH:mm:ss", locale(Locale.US))
        return { f.format(Date(it)) }
    }
}

private const val KM_PER_MILE = 1.609344

/** A speed in km/h or, if wanted, miles per hour. */
internal fun speedText(kmh: Double, miles: Boolean, locale: Locale): String =
    if (miles) String.format(locale, "%.0f mph", kmh / KM_PER_MILE) else String.format(locale, "%.0f km/h", kmh)

internal fun distanceText(meters: Double, miles: Boolean, digits: Int, locale: Locale): String =
    if (miles) String.format(locale, "%.${digits}f mi", meters / 1000 / KM_PER_MILE) else String.format(locale, "%.${digits}f km", meters / 1000)

fun fmtSpeed(kmh: Double): String = speedText(kmh, Look.miles, Locale.getDefault())
fun fmtDistance(meters: Double, digits: Int = 1): String = distanceText(meters, Look.miles, digits, Locale.getDefault())