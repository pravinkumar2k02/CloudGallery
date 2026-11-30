package app.ptgallery.ui.theme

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
import app.ptgallery.data.settings.ThemeMode

// Dark-on-light and light-on-dark pairs chosen for at least 4.5:1 text contrast.
private val LightColors = lightColorScheme(
    primary = Color(0xFF14497B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD1E4FF),
    onPrimaryContainer = Color(0xFF001D36),
    secondary = Color(0xFF4A5F73),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCDE5FC),
    onSecondaryContainer = Color(0xFF051D2D),
    tertiary = Color(0xFF6C4E00),
    tertiaryContainer = Color(0xFFFFDF9E),
    onTertiaryContainer = Color(0xFF261A00),
    background = Color(0xFFFAFBFF),
    surface = Color(0xFFFAFBFF),
    onSurface = Color(0xFF191C20),
    onSurfaceVariant = Color(0xFF3F4750),
    error = Color(0xFFA4151A),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9CCBFF),
    onPrimary = Color(0xFF003257),
    primaryContainer = Color(0xFF00497C),
    onPrimaryContainer = Color(0xFFD1E4FF),
    secondary = Color(0xFFB1C9DF),
    onSecondary = Color(0xFF1C3244),
    secondaryContainer = Color(0xFF33495B),
    onSecondaryContainer = Color(0xFFCDE5FC),
    tertiary = Color(0xFFF3BE48),
    tertiaryContainer = Color(0xFF523A00),
    onTertiaryContainer = Color(0xFFFFDF9E),
    background = Color(0xFF101418),
    surface = Color(0xFF101418),
    onSurface = Color(0xFFE1E2E8),
    onSurfaceVariant = Color(0xFFC2C7D0),
    error = Color(0xFFFFB4AB),
)

@Composable
fun PtgTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (dark) DarkColors else LightColors
    }
    MaterialTheme(colorScheme = colors, content = content)
}
