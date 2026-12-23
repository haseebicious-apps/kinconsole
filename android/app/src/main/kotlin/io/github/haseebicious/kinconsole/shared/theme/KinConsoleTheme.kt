package io.github.haseebicious.kinconsole.shared.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkPalette = darkColorScheme(
    primary = Color(0xFF4F8CFF),
    onPrimary = Color.White,
    secondary = Color(0xFF22C55E),
    onSecondary = Color(0xFF04140A),
    tertiary = Color(0xFFF59E0B),
    error = Color(0xFFEF4444),
    background = Color(0xFF0B0F17),
    onBackground = Color(0xFFE6EDF7),
    surface = Color(0xFF131A26),
    onSurface = Color(0xFFE6EDF7),
    surfaceVariant = Color(0xFF1B2435),
    onSurfaceVariant = Color(0xFF9FB0CB),
    outline = Color(0xFF2A3750),
)

@Composable
fun KinConsoleTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkPalette,
        content = content,
    )
}
