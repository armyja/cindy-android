package dev.armyja.cindylite.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

/** Reuse the list's display list. Only the dock-sized copy is composited offscreen. */
internal class DockBackdrop(val content: GraphicsLayer) {
    var origin by mutableStateOf(Offset.Zero)
}

internal fun Modifier.captureDock(backdrop: DockBackdrop?): Modifier {
    if (backdrop == null) return this
    return onGloballyPositioned { backdrop.origin = it.positionInRoot() }
        .drawWithContent {
            backdrop.content.record { this@drawWithContent.drawContent() }
            drawLayer(backdrop.content)
        }
}

@Composable
internal fun dockBackdrop(enabled: Boolean): DockBackdrop? {
    if (!enabled || Build.VERSION.SDK_INT < 31) return null
    val content = rememberGraphicsLayer()
    return remember(content) { DockBackdrop(content) }
}

@Composable
internal fun Modifier.dockGlass(backdrop: DockBackdrop?): Modifier {
    val scheme = MaterialTheme.colorScheme
    val base = clip(CircleShape)
    if (backdrop == null) return base.background(scheme.surfaceContainerHigh)
        .border(1.dp, scheme.outlineVariant, CircleShape)

    val light = scheme.background.luminance() > .5f
    val tint = if (light) Color.White.copy(alpha = .61f) else scheme.surfaceContainer.copy(alpha = .70f)
    val layer = rememberGraphicsLayer()
    val radius = with(LocalDensity.current) { 13.dp.toPx() }
    val blur = remember(radius) { BlurEffect(radius, radius, TileMode.Clamp) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val rim = Brush.verticalGradient(listOf(Color.White.copy(alpha = if (light) .95f else .33f),
        scheme.outlineVariant.copy(alpha = .42f), scheme.outline.copy(alpha = .30f)))
    val sheen = Brush.verticalGradient(listOf(Color.White.copy(alpha = if (light) .28f else .10f),
        Color.Transparent, scheme.primary.copy(alpha = .035f)))
    return base.onGloballyPositioned { origin = it.positionInRoot() }
        .drawWithContent {
            val delta = backdrop.origin - origin
            layer.clip = true
            layer.renderEffect = blur
            layer.record {
                translate(delta.x, delta.y) { drawLayer(backdrop.content) }
            }
            drawLayer(layer)
            drawRect(tint)
            drawRect(sheen)
            drawContent()
        }.border(1.dp, rim, CircleShape)
}

@Composable
internal fun Modifier.dockLens(glass: Boolean): Modifier {
    val scheme = MaterialTheme.colorScheme
    if (!glass) return background(scheme.background, CircleShape)
    val light = scheme.background.luminance() > .5f
    return background(Brush.verticalGradient(listOf(
        Color.White.copy(alpha = if (light) .86f else .20f),
        scheme.primary.copy(alpha = if (light) .11f else .14f),
        Color.White.copy(alpha = if (light) .55f else .07f)
    )), CircleShape).border(1.dp, Brush.linearGradient(listOf(
        Color.White.copy(alpha = if (light) .94f else .42f),
        scheme.primary.copy(alpha = .12f), Color.White.copy(alpha = .58f)
    )), CircleShape)
}
