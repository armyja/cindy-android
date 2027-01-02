package dev.armyja.cindylite.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.*

/** Scoped to one list. The view model owns the reads, this gesture only awaits them. */
internal class RefreshGesture(
    private val scope: CoroutineScope,
    private val trigger: Float,
    private val motion: () -> Boolean,
    private val refresh: suspend () -> Unit
) : NestedScrollConnection {
    private var pull by mutableFloatStateOf(0f)
    private var action: Job? = null
    private var dragging = false
    var syncing by mutableStateOf(false)
        private set
    val progress get() = (pull / trigger).coerceIn(0f, 1f)

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || !dragging || available.y >= 0f) return Offset.Zero
        val taken = maxOf(available.y, -pull)
        pull += taken
        return Offset(0f, taken)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y <= 0f ||
            syncing || available.y < kotlin.math.abs(available.x)) return Offset.Zero
        action?.cancel()
        dragging = true
        pull = (pull + available.y).coerceAtMost(trigger * 1.25f)
        return Offset(0f, available.y)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (!dragging) return Velocity.Zero
        dragging = false
        if (pull >= trigger) start()
        else action = scope.launch { settle(0f) }
        return if (available.y > 0) Velocity(0f, available.y) else Velocity.Zero
    }

    private suspend fun settle(target: Float) {
        if (motion() && target != pull) {
            Animatable(pull).animateTo(target, tween(120)) { pull = value }
        }
        pull = target
    }

    /** A drag and an accessibility action can arrive within the same frame. */
    fun start(): Boolean {
        if (syncing || !scope.isActive) return false
        dragging = false
        action?.cancel()
        syncing = true
        action = scope.launch {
            try {
                coroutineScope {
                    launch { settle(trigger * .72f) }
                    launch { delay(300) }
                    refresh()
                }
                settle(0f)
            } finally {
                pull = 0f
                syncing = false
            }
        }
        return true
    }

    fun dispose() {
        action?.cancel()
    }
}

/** Translate only the badge. Adding a Surface here would block the middle filter chip
 * even when the translated layer is invisible. */
@Composable
internal fun BoardRefresh(
    onRefresh: suspend () -> Unit,
    scopeKey: Any? = null,
    actionLabel: String = tr(R.string.wb_refresh),
    content: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    val latest = rememberUpdatedState(onRefresh)
    val motion = rememberUpdatedState(LocalMotion.current && LocalContinuousMotion.current)
    val trigger = with(LocalDensity.current) { 82.dp.toPx() }
    val gesture = remember(scopeKey, trigger, scope) {
        RefreshGesture(scope, trigger, { motion.value }) { latest.value() }
    }
    DisposableEffect(gesture) { onDispose(gesture::dispose) }
    val armed by remember(gesture) { derivedStateOf { gesture.progress >= 1f } }
    val syncing = gesture.syncing
    val angle = if (syncing && motion.value) rememberRingPhase() else null
    val label = tr(when {
        syncing -> R.string.wb_syncing
        armed -> R.string.wb_release_refresh
        else -> R.string.wb_pull_refresh
    })
    Box(Modifier.fillMaxSize().nestedScroll(gesture).semantics {
        if (!syncing) customActions = listOf(CustomAccessibilityAction(actionLabel, gesture::start))
    }) {
        content()
        Row(Modifier.align(Alignment.TopCenter).clearAndSetSemantics {
            if (syncing || armed) {
                liveRegion = LiveRegionMode.Polite
                stateDescription = label
            }
        }.graphicsLayer {
            val progress = gesture.progress
            alpha = (progress * 2).coerceAtMost(1f)
            translationY = -size.height + (size.height + 8.dp.toPx()) * (progress * 1.5f).coerceAtMost(1f)
        }.background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(if (syncing) Icons.Rounded.Sync else Icons.Rounded.ArrowDownward, null,
                Modifier.size(15.dp).graphicsLayer {
                    rotationZ = if (syncing) (angle?.value ?: 0f) * 2f else 180f * gesture.progress
                })
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}
