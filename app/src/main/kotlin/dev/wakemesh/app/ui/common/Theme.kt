package dev.wakemesh.app.ui.common

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val NightColors = darkColorScheme(
    background = Color.Black,
    onBackground = Color(0xFFD9A679),
    surface = Color.Black,
    onSurface = Color(0xFFE6D5C7),
    onSurfaceVariant = Color(0xFFB59F8E),
    primary = Color(0xFFFFB77C),
    onPrimary = Color(0xFF3A1D00),
    secondaryContainer = Color(0xFF26415C),
    onSecondaryContainer = Color(0xFFD5E7FF),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
)

/** Stations stay dark day and night, so nothing flashes in a bedroom when the system theme changes. */
@Composable
fun WakeMeshTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = NightColors, content = content)
}
