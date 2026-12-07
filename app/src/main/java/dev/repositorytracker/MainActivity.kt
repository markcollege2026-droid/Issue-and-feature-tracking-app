package dev.repositorytracker

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.viewmodel.compose.viewModel
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Account and private repository data should not appear in screenshots or the recents thumbnail.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { LedgerTheme { LedgerApp(viewModel()) } }
    }
}

private val Light = lightColorScheme(
    primary = Color(0xFF584394), onPrimary = Color.White, primaryContainer = Color(0xFFE9DFFF), onPrimaryContainer = Color(0xFF271451),
    background = Color(0xFFF7F6FC), onBackground = Color(0xFF221E32), surface = Color(0xFFFEFCFF),
    onSurface = Color(0xFF221E32), surfaceVariant = Color(0xFFECE8F4), onSurfaceVariant = Color(0xFF514B62),
    outline = Color(0xFF746E85), outlineVariant = Color(0xFFDAD4E5), tertiary = Color(0xFF23644F),
    tertiaryContainer = Color(0xFFD5F3E5), onTertiaryContainer = Color(0xFF153D30),
)
private val Dark = darkColorScheme(
    primary = Color(0xFFD0BFFF), onPrimary = Color(0xFF2D1957), primaryContainer = Color(0xFF453371), onPrimaryContainer = Color(0xFFEDE3FF),
    background = Color(0xFF161422), onBackground = Color(0xFFEFE8FA), surface = Color(0xFF201D30),
    onSurface = Color(0xFFEFE8FA), surfaceVariant = Color(0xFF332F46), onSurfaceVariant = Color(0xFFD2C9E1),
    outline = Color(0xFFA29AB4), outlineVariant = Color(0xFF494358), tertiary = Color(0xFF9BD6BE),
    tertiaryContainer = Color(0xFF244C40), onTertiaryContainer = Color(0xFFBCF1DA),
)
@Composable fun LedgerTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
