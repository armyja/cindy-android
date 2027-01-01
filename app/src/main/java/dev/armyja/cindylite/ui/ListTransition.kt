package dev.armyja.cindylite.ui

import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset

private val enterItem = tween<Float>(120)
private val moveItem = spring<IntOffset>(dampingRatio = 1f, stiffness = 580f)
private val exitItem = tween<Float>(80)

/** Stable keys let Compose animate only items that enter, leave or move. */
internal fun Modifier.listPlacement(scope: LazyItemScope, enabled: Boolean): Modifier {
    if (!enabled) return this
    return with(scope) {
        this@listPlacement.animateItem(fadeInSpec = enterItem, placementSpec = moveItem, fadeOutSpec = exitItem)
    }
}

@Composable
internal fun LazyItemScope.ListTransition(enabled: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.listPlacement(this, enabled)) { content() }
}
