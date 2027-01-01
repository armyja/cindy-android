package dev.armyja.cindylite.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearOutSlowInEasing
import dev.armyja.cindylite.ChatVisit
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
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

internal val LocalMotion = staticCompositionLocalOf { true }

// Match the timeline exactly in empty space. Only scrolling content reveals the pill.
internal val ColorScheme.timelinePill: Color
    get() = background.copy(alpha = 0.88f)

@Composable
internal fun sendButtonColors() = IconButtonDefaults.filledIconButtonColors(
    containerColor = light.primary,
    contentColor = Color.White,
    disabledContainerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f),
    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .65f)
)

@Composable
fun LiteTheme(dark: Boolean = true, motion: Boolean = true, fontStep: Int = 2,
              content: @Composable () -> Unit) {
    val system = androidx.compose.ui.platform.LocalDensity.current
    val scaled = remember(system, fontStep) {
        androidx.compose.ui.unit.Density(system.density, system.fontScale * fontFactor(fontStep))
    }
    CompositionLocalProvider(LocalMotion provides motion, LocalContinuousMotion provides continuousMotionAllowed(motion),
        androidx.compose.ui.platform.LocalDensity provides scaled) {
        MaterialTheme(colorScheme = if (dark) night else light, content = content)
    }
}

internal val LocalChatVisit = staticCompositionLocalOf<ChatVisit?> { null }

@Composable
internal fun ChatArrival(visit: ChatVisit, content: @Composable () -> Unit) {
    key(visit) {
        CompositionLocalProvider(LocalChatVisit provides visit) {
            PageArrival(forward = !visit.back, restoring = visit.back, content = content)
        }
    }
}

// Only the arriving screen is drawn. There is no second live conversation behind it.
@Composable
internal fun PageArrival(forward: Boolean, restoring: Boolean = false, content: @Composable () -> Unit) {
    val enabled = LocalMotion.current
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    val progress = remember { Animatable(if (enabled) 0f else 1f) }
    LaunchedEffect(enabled) {
        when {
            !enabled -> progress.snapTo(1f)
            restoring -> progress.animateTo(1f, tween(155, easing = LinearOutSlowInEasing))
            else -> progress.animateTo(1f, spring(dampingRatio = 1f, stiffness = 560f))
        }
    }
    Box(Modifier.fillMaxSize().graphicsLayer {
        val remaining = 1f - progress.value
        translationX = direction * (if (forward) 24.dp else (-12).dp).toPx() * remaining
        alpha = 1f - (if (restoring) .06f else .24f) * remaining
    }) { content() }
}
