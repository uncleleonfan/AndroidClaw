package com.androidclaw.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F5BEA),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE4FF),
    onPrimaryContainer = Color(0xFF0B1F5C),
    secondary = Color(0xFF5A6478),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE3E8F4),
    onSecondaryContainer = Color(0xFF1A2233),
    background = Color(0xFFF8F9FD),
    surface = Color(0xFFF8F9FD),
    onSurface = Color(0xFF171A21),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFECEFF6),
    onSurfaceVariant = Color(0xFF4A5261),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB4C5FF),
    onPrimary = Color(0xFF0E2A78),
    primaryContainer = Color(0xFF2848B8),
    onPrimaryContainer = Color(0xFFDCE4FF),
    secondary = Color(0xFFBEC6DC),
    onSecondary = Color(0xFF283141),
    secondaryContainer = Color(0xFF3A4357),
    onSecondaryContainer = Color(0xFFDCE4F7),
    background = Color(0xFF101218),
    surface = Color(0xFF101218),
    onSurface = Color(0xFFE3E6EF),
    surfaceContainerLow = Color(0xFF1A1D25),
    surfaceVariant = Color(0xFF2A2F3B),
    onSurfaceVariant = Color(0xFFC0C6D4),
)

@Composable
fun AndroidClawTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> DarkColors
        else -> LightColors
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
