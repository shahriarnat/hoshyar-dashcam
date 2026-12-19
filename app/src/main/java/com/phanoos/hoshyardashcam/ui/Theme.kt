package com.phanoos.hoshyardashcam.ui

import android.text.format.Formatter
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import java.text.DateFormat
import java.util.Date

val Amber = Color(0xFFFFB300)
val RecRed = Color(0xFFE53935)
val EventOrange = Color(0xFFFF7043)
val OkGreen = Color(0xFF43A047)

private val scheme = darkColorScheme(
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
    MaterialTheme(colorScheme = scheme, content = content)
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
    if (ms <= 0) "" else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

fun fmtDate(ms: Long): String =
    if (ms <= 0) "" else DateFormat.getDateInstance(DateFormat.FULL).format(Date(ms))

fun fmtTime(ms: Long): String =
    if (ms <= 0) "" else DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))
