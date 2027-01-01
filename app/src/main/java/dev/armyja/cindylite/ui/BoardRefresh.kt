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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Only the indicator moves. Drag and release update layer properties without
 * remeasuring the board. The list keeps its normal fling away from the top. */
@Composable
internal fun BoardRefresh(busy: Boolean, onRefresh: () -> Unit, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val latest = rememberUpdatedState(onRefresh)
    val inFlight = rememberUpdatedState(busy)
    val motion = LocalMotion.current
    val scope = rememberCoroutineScope()
    val trigger = with(density) { 82.dp.toPx() }
    val pull = remember { mutableFloatStateOf(0f) }
    var manual by remember { mutableStateOf(false) }
    val armed by remember(trigger) { derivedStateOf { pull.floatValue >= trigger } }
    val connection = remember(trigger, motion) {
        object : NestedScrollConnection {
            var settling: Job? = null
            var dragging = false

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || !dragging || available.y >= 0) return Offset.Zero
                val taken = maxOf(available.y, -pull.floatValue)
                pull.floatValue += taken
                return Offset(0f, taken)
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y <= 0f ||
                    inFlight.value || available.y < kotlin.math.abs(available.x)) return Offset.Zero
                settling?.cancel()
                dragging = true
                pull.floatValue = (pull.floatValue + available.y).coerceAtMost(trigger * 1.25f)
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (!dragging) return Velocity.Zero
                dragging = false
                val refresh = pull.floatValue >= trigger && !inFlight.value
                if (refresh) {
                    manual = true
                    latest.value()
                }
                val target = if (refresh) trigger * .72f else 0f
                if (!motion) pull.floatValue = target
                else settling = scope.launch {
                    Animatable(pull.floatValue).animateTo(target, tween(120)) { pull.floatValue = value }
                }
                return if (available.y > 0) Velocity(0f, available.y) else Velocity.Zero
            }
        }
    }
    LaunchedEffect(manual, busy) {
        if (manual && !busy) {
            connection.settling?.cancel()
            if (motion) Animatable(pull.floatValue).animateTo(0f, tween(115)) { pull.floatValue = value }
            pull.floatValue = 0f
            manual = false
        }
    }
    Box(Modifier.fillMaxSize().nestedScroll(connection).semantics {
        customActions = listOf(CustomAccessibilityAction(tr(R.string.wb_refresh_tasks)) {
            if (!inFlight.value) latest.value()
            true
        })
    }) {
        content()
        // A Surface consumes pointer hits even at alpha zero. At rest this translated
        // layer sits over the status filter, so draw the badge without an input node.
        Row(Modifier.align(Alignment.TopCenter).clearAndSetSemantics { }.graphicsLayer {
            val progress = (pull.floatValue / trigger).coerceIn(0f, 1f)
            alpha = (progress * 2).coerceAtMost(1f)
            translationY = -size.height + (size.height + 8.dp.toPx()) * (progress * 1.5f).coerceAtMost(1f)
        }.background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(if (manual) Icons.Rounded.Sync else Icons.Rounded.ArrowDownward, null,
                Modifier.size(15.dp).graphicsLayer {
                    rotationZ = if (manual) 0f else 180f * (pull.floatValue / trigger).coerceAtMost(1f)
                })
            Text(if (manual) tr(R.string.wb_syncing) else if (armed) tr(R.string.wb_release_refresh) else tr(R.string.wb_pull_refresh),
                style = MaterialTheme.typography.labelMedium)
        }
    }
}
