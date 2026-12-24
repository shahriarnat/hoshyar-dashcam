package com.phanoos.hoshyardashcam.ui

import android.text.format.Formatter
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import android.icu.text.DateFormat
import java.util.Date

val Amber = Color(0xFFFFB300)
val RecRed = Color(0xFFE53935)
val EventOrange = Color(0xFFFF7043)
val OkGreen = Color(0xFF43A047)

private val light = lightColorScheme(
    primary = Color(0xFF8A5A00),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE0A3),
    onPrimaryContainer = Color(0xFF2B1B00),
    secondary = Color(0xFF00695C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCDE9E4),
    onSecondaryContainer = Color(0xFF00201D),
    background = Color(0xFFF7F8FA),
    onBackground = Color(0xFF1A1D22),
    surface = Color(0xFFF7F8FA),
    onSurface = Color(0xFF1A1D22),
    surfaceVariant = Color(0xFFE4E7EC),
    onSurfaceVariant = Color(0xFF4A515C),
    surfaceContainer = Color(0xFFECEFF3),
    surfaceContainerHigh = Color(0xFFE4E7EC),
    surfaceContainerHighest = Color(0xFFDCE0E6),
    surfaceContainerLow = Color(0xFFF1F3F6),
    outline = Color(0xFF7C8490),
    outlineVariant = Color(0xFFCDD2DA),
    error = Color(0xFFB3261E),
)

private val dark = darkColorScheme(
    primary = Amber,
    onPrimary = Color(0xFF1A1300),
    primaryContainer = Color(0xFF3D2E00),
    onPrimaryContainer = Color(0xFFFFE08A),
    secondary = Color(0xFF80CBC4),
    onSecondary = Color(0xFF00201D),
    secondaryContainer = Color(0xFF1F3533),
    onSecondaryContainer = Color(0xFFB2DFDB),
    background = Color(0xFF0E1116),
    onBackground = Color(0xFFE6E8EC),
    surface = Color(0xFF0E1116),
    onSurface = Color(0xFFE6E8EC),
    surfaceVariant = Color(0xFF1C2129),
    onSurfaceVariant = Color(0xFFB4BAC4),
    surfaceContainer = Color(0xFF161A21),
    surfaceContainerHigh = Color(0xFF1C2129),
    surfaceContainerHighest = Color(0xFF232933),
    surfaceContainerLow = Color(0xFF12161C),
    outline = Color(0xFF3A414D),
    outlineVariant = Color(0xFF2A303A),
    error = Color(0xFFFF6B6B),
)

@Composable
fun HoshyarTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) dark else light, content = content)
}

/**
 * Wraps text that must read left-to-right (file names, URLs, speeds) in a Unicode isolate so
 * it is not reordered inside the Persian (RTL) interface.
 */
fun ltr(s: String): String = "\u2066$s\u2069"

/** Media controls and maps are conventionally left-to-right, also in RTL languages. */
@Composable
fun ForceLtr(content: @Composable () -> Unit) {
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
        content = content,
    )
}

@Composable
fun fmtSize(bytes: Long): String =
    if (bytes <= 0) "" else Formatter.formatShortFileSize(LocalContext.current, bytes)

fun fmtDateTime(ms: Long): String =
    if (ms <= 0) "" else Look.format(ms, DateFormat.MEDIUM, DateFormat.SHORT)

fun fmtDate(ms: Long): String =
    if (ms <= 0) "" else Look.format(ms, DateFormat.FULL)

fun fmtTime(ms: Long): String =
    if (ms <= 0) "" else DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))

/** The day only, short enough for a chip. */
fun fmtDay(ms: Long): String = Look.format(ms, DateFormat.MEDIUM)
