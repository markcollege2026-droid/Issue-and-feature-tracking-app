package io.github.markcollege2026droid.issuetracker.agenta.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(
    primary = Color(0xFF1A365D),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD6E4FF),
    onPrimaryContainer = Color(0xFF001B3E),
    secondary = Color(0xFF2B6CB0),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCEBFF),
    onSecondaryContainer = Color(0xFF001D36),
    tertiary = Color(0xFF6B46C1),
    onTertiary = Color(0xFFFFFFFF),
    error = Color(0xFFC53030),
    onError = Color(0xFFFFFFFF),
    background = Color(0xFFF7F9FC),
    onBackground = Color(0xFF1A202C),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A202C),
    surfaceVariant = Color(0xFFEDF2F7),
    onSurfaceVariant = Color(0xFF4A5568)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF90CDF4),
    onPrimary = Color(0xFF002D4F),
    primaryContainer = Color(0xFF1A365D),
    onPrimaryContainer = Color(0xFFD6E4FF),
    secondary = Color(0xFF63B3ED),
    onSecondary = Color(0xFF003258),
    secondaryContainer = Color(0xFF1E4E8C),
    onSecondaryContainer = Color(0xFFDCEBFF),
    tertiary = Color(0xFFB794F4),
    onTertiary = Color(0xFF2E1065),
    error = Color(0xFFFEB2B2),
    onError = Color(0xFF690005),
    background = Color(0xFF0F172A),
    onBackground = Color(0xFFE2E8F0),
    surface = Color(0xFF1E293B),
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFF334155),
    onSurfaceVariant = Color(0xFFCBD5E1)
)

@Composable
fun IssueTrackerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography(),
        content = content
    )
}
