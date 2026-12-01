package io.github.markcollege2026droid.issuetracker.agentb.ui.theme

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
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.ThemeMode

private val LightColors = lightColorScheme(
    primary = Color(0xFF0F4C81),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD2E4FF),
    onPrimaryContainer = Color(0xFF001C37),
    secondary = Color(0xFF3E5F7A),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCDE5FF),
    onSecondaryContainer = Color(0xFF001D32),
    tertiary = Color(0xFF7B4E00),
    onTertiary = Color.White,
    error = Color(0xFFBA1A1A),
    background = Color(0xFFF8F9FC),
    surface = Color(0xFFF8F9FC)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFA0C9FF),
    onPrimary = Color(0xFF00325A),
    primaryContainer = Color(0xFF00487E),
    onPrimaryContainer = Color(0xFFD2E4FF),
    secondary = Color(0xFFB5C9DF),
    onSecondary = Color(0xFF1F3346),
    secondaryContainer = Color(0xFF36495D),
    onSecondaryContainer = Color(0xFFD1E5FC),
    tertiary = Color(0xFFFFB951),
    onTertiary = Color(0xFF452B00),
    error = Color(0xFFFFB4AB),
    background = Color(0xFF111418),
    surface = Color(0xFF111418)
)

@Composable
fun IssueTrackerTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val colorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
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
