package dev.armyja.cindylite.ui

import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val light = lightColorScheme(
    primary = Color(0xFF295FE0), onPrimary = Color.White,
    primaryContainer = Color(0xFFDFE9FF), onPrimaryContainer = Color(0xFF0B285C),
    secondary = Color(0xFF087858), secondaryContainer = Color(0xFFD6F5E8),
    onSecondaryContainer = Color(0xFF083F31), tertiary = Color(0xFF965A00),
    tertiaryContainer = Color(0xFFFFEAC0), onTertiaryContainer = Color(0xFF54360B),
    background = Color(0xFFF7F8FA), onBackground = Color(0xFF121418),
    surface = Color.White, onSurface = Color(0xFF141619),
    onSurfaceVariant = Color(0xFF626771), surfaceVariant = Color(0xFFEBEEF4),
    surfaceContainer = Color(0xFFEEF0F4), surfaceContainerLow = Color(0xFFF1F3F6),
    surfaceContainerHigh = Color(0xFFECEEF2), surfaceContainerHighest = Color(0xFFE5E8EC),
    outline = Color(0xFF797F8B), outlineVariant = Color(0xFFDCDFE6)
)
private val night = darkColorScheme(
    primary = Color(0xFF85AAFF), onPrimary = Color(0xFF061936),
    primaryContainer = Color(0xFF1E3359), onPrimaryContainer = Color(0xFFDCE8FF),
    secondary = Color(0xFF5DDFB4), secondaryContainer = Color(0xFF16382E),
    onSecondaryContainer = Color(0xFFBDEFD9), tertiary = Color(0xFFFFC858),
    tertiaryContainer = Color(0xFF473416), onTertiaryContainer = Color(0xFFFFE7B4),
    background = Color(0xFF0C0D10), onBackground = Color(0xFFF5F6FA),
    surface = Color(0xFF17191E), onSurface = Color(0xFFF5F6FA),
    onSurfaceVariant = Color(0xFFA1A5B0), surfaceVariant = Color(0xFF23262D),
    surfaceContainer = Color(0xFF1A1C21), surfaceContainerLow = Color(0xFF15171B),
    surfaceContainerHigh = Color(0xFF23252A), surfaceContainerHighest = Color(0xFF2A2D34),
    outline = Color(0xFF797F8D), outlineVariant = Color(0xFF2B2E35)
)

@Composable
fun LiteTheme(dark: Boolean = true, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) night else light, content = content)
}
