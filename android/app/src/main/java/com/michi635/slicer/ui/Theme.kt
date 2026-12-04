package com.michi635.slicer.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Orange = Color(0xFFFF8A3D)

// A fixed scheme instead of the wallpaper colours, so the app looks the same everywhere: warm orange on graphite.
private val DarkScheme = darkColorScheme(
    primary = Orange,
    onPrimary = Color(0xFF3A1600),
    primaryContainer = Color(0xFF5A2A08),
    onPrimaryContainer = Color(0xFFFFDBC8),
    secondary = Color(0xFF7FD3C8),
    onSecondary = Color(0xFF00332E),
    secondaryContainer = Color(0xFF1E4B46),
    onSecondaryContainer = Color(0xFFA6F2E6),
    background = Color(0xFF141518),
    onBackground = Color(0xFFE6E2DF),
    surface = Color(0xFF141518),
    onSurface = Color(0xFFE6E2DF),
    surfaceVariant = Color(0xFF2A2C31),
    onSurfaceVariant = Color(0xFFBFC2C9),
    surfaceContainerLowest = Color(0xFF0F1012),
    surfaceContainerLow = Color(0xFF1A1B1F),
    surfaceContainer = Color(0xFF1E2024),
    surfaceContainerHigh = Color(0xFF25272C),
    surfaceContainerHighest = Color(0xFF2E3036),
    outline = Color(0xFF8A8D95),
    outlineVariant = Color(0xFF3A3D44),
)

private val LightScheme = lightColorScheme(
    primary = Color(0xFFC2510C),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDBC8),
    onPrimaryContainer = Color(0xFF3A1600),
    secondary = Color(0xFF00695F),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFB8EFE6),
    onSecondaryContainer = Color(0xFF00201C),
    background = Color(0xFFFAF8F6),
    surface = Color(0xFFFAF8F6),
    surfaceVariant = Color(0xFFEDE7E3),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF6F2EF),
    surfaceContainer = Color(0xFFF1EDEA),
    surfaceContainerHigh = Color(0xFFEBE7E4),
    surfaceContainerHighest = Color(0xFFE5E1DE),
    outlineVariant = Color(0xFFD8D2CD),
)

@Composable
fun SlicerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme, content = content)
}

/** "#RRGGBB" or "#AARRGGBB" to a colour; white when unreadable. */
fun parseColor(text: String): Color {
    val s = text.removePrefix("#")
    val v = s.toLongOrNull(16) ?: return Color.White
    return when (s.length) {
        6 -> Color(0xFF000000 or v)
        8 -> Color(v)
        else -> Color.White
    }
}

fun Color.toHex(): String {
    val r = (red * 255).toInt(); val g = (green * 255).toInt(); val b = (blue * 255).toInt()
    return "#%02X%02X%02X".format(r, g, b)
}
