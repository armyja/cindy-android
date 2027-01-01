package dev.armyja.cindylite.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TurnRateStats
import dev.armyja.cindylite.tr

// Keep the 1 Hz invalidation local to this row. Only a desktop reading supplies the rate.
@Composable
internal fun TurnActivity(task: Task, vm: LiteModel, connected: Boolean) {
    if (!connected) return
    key(task.id) { TurnMetrics(task, vm) }
}

internal fun sessionPillHeight(density: Density): androidx.compose.ui.unit.Dp =
    with(density) { maxOf(32.dp, 17.sp.toDp() + 12.dp) }

// Reserve the same space before connection, during streaming and after the turn.
// Only a change to available width or font scale may change the number of lines.
@Composable
internal fun TurnActivitySlot(content: @Composable () -> Unit) {
    val pillHeight = sessionPillHeight(LocalDensity.current)
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.fillMaxWidth().height(pillHeight), contentAlignment = Alignment.CenterStart) {
            content()
        }
    }
}

@Composable
private fun TurnMetrics(task: Task, vm: LiteModel) {
    val start = if (task.running && !task.needsInput) vm.observedStart(task) else null
    if (start == null) return
    val stats = vm.turnRateStats(task)
    val rate = vm.lastRate(task)
    val time by durationLabel(start, monotonic = true)
    TurnReadout(time, rate, Modifier, stats)
}

@Composable
internal fun turnLabelStyle() = MaterialTheme.typography.labelMedium.copy(
    fontSize = 12.sp,
    lineHeight = 16.sp,
    fontFeatureSettings = "tnum"
)

@Composable
internal fun TurnReadout(
    time: String,
    rate: Double?,
    modifier: Modifier = Modifier,
    stats: TurnRateStats = TurnRateStats(latest = rate)
) {
    val colors = MaterialTheme.colorScheme
    val style = turnLabelStyle()
    val shownRate = (stats.latest ?: rate)?.takeIf { it.isFinite() && it >= 0.0 }
    val rateText = shownRate?.let { tr(R.string.chat_token_rate, formatTokenRate(it)) }
    val popoverMode = remember { mutableStateOf(RatePopoverMode.CLOSED) }
    val pillHeight = sessionPillHeight(LocalDensity.current)
    if (rateText == null) {
        LaunchedEffect(Unit) { popoverMode.value = RatePopoverMode.CLOSED }
        Surface(
            modifier = modifier.height(pillHeight),
            shape = CircleShape,
            color = colors.timelinePill
        ) {
            Row(
                Modifier.fillMaxHeight().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    time,
                    style = style,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        return
    }
    val mode = popoverMode.value
    BackHandler(enabled = mode != RatePopoverMode.CLOSED) {
        popoverMode.value = RatePopoverMode.CLOSED
    }
    Surface(
        modifier = modifier.height(pillHeight),
        shape = CircleShape,
        color = colors.timelinePill
    ) {
        Row(
            Modifier.fillMaxHeight().padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                time,
                modifier = Modifier.weight(1f, fill = false),
                style = style,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "·",
                Modifier.padding(horizontal = 6.dp),
                style = style,
                color = colors.onSurfaceVariant,
                maxLines = 1
            )
            Box {
                Box(
                    Modifier.fillMaxHeight()
                        .semantics {
                            role = Role.Button
                            contentDescription = tr(R.string.turn_rate_trigger_description, rateText)
                            stateDescription = tr(if (mode == RatePopoverMode.CLOSED) {
                                R.string.turn_rate_collapsed
                            } else {
                                R.string.turn_rate_expanded
                            })
                            onClick(tr(R.string.turn_rate_open)) {
                                popoverMode.value = ratePopoverTapped(popoverMode.value)
                                true
                            }
                        }
                        .pointerInput(Unit) {
                            detectRateTrigger(
                                onTap = { popoverMode.value = ratePopoverTapped(popoverMode.value) },
                                onHoldStart = { popoverMode.value = ratePopoverHeld() },
                                onHoldEnd = { popoverMode.value = ratePopoverReleased(popoverMode.value) }
                            )
                        }
                        .padding(horizontal = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        rateText,
                        style = style,
                        color = colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (mode != RatePopoverMode.CLOSED) {
                    val density = LocalDensity.current
                    val windowSize = LocalWindowInfo.current.containerSize
                    val marginPx = with(density) { 12.dp.roundToPx() }
                    val gapPx = with(density) { 6.dp.roundToPx() }
                    val minimumWidthPx = with(density) { 120.dp.roundToPx() }
                    val minimumHeightPx = with(density) { 120.dp.roundToPx() }
                    val widthPx = with(density) { 304.dp.roundToPx() }
                        .coerceAtMost((windowSize.width - marginPx * 2).coerceAtLeast(minimumWidthPx))
                    val maxHeightPx = (windowSize.height - marginPx * 2).coerceAtLeast(minimumHeightPx)
                    val cardWidth = with(density) { widthPx.toDp() }
                    val cardMaxHeight = with(density) { maxHeightPx.toDp() }
                    val provider = remember(windowSize, marginPx, gapPx) {
                        object : PopupPositionProvider {
                            override fun calculatePosition(
                                anchorBounds: IntRect,
                                windowSize: IntSize,
                                layoutDirection: LayoutDirection,
                                popupContentSize: IntSize
                            ): IntOffset {
                                val position = ratePopoverPosition(
                                    anchorLeft = anchorBounds.left,
                                    anchorTop = anchorBounds.top,
                                    anchorRight = anchorBounds.right,
                                    anchorBottom = anchorBounds.bottom,
                                    popupWidth = popupContentSize.width,
                                    popupHeight = popupContentSize.height,
                                    windowWidth = windowSize.width,
                                    windowHeight = windowSize.height,
                                    margin = marginPx,
                                    gap = gapPx
                                )
                                return IntOffset(position.x, position.y)
                            }
                        }
                    }
                    val pinned = mode == RatePopoverMode.PINNED
                    Popup(
                        popupPositionProvider = provider,
                        onDismissRequest = {
                            if (pinned) popoverMode.value = RatePopoverMode.CLOSED
                        },
                        properties = PopupProperties(
                            focusable = pinned,
                            dismissOnBackPress = pinned,
                            dismissOnClickOutside = pinned
                        )
                    ) {
                        TokenRatePopoverCard(
                            stats = stats,
                            rate = shownRate,
                            modifier = Modifier.width(cardWidth).heightIn(max = cardMaxHeight)
                        )
                    }
                }
            }
        }
    }
}

private enum class TriggerEnd { RELEASE, CANCEL }

/** Tap toggles the pinned card; holding shows it only until release and never becomes a tap. */
private suspend fun PointerInputScope.detectRateTrigger(
    onTap: () -> Unit,
    onHoldStart: () -> Unit,
    onHoldEnd: () -> Unit
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        val early = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            var end = TriggerEnd.CANCEL
            var active = true
            while (active) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id }
                if (change == null) {
                    active = false
                    end = TriggerEnd.CANCEL
                } else if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                    change.consume()
                    active = false
                    end = TriggerEnd.CANCEL
                } else if (!change.pressed) {
                    change.consume()
                    active = false
                    end = TriggerEnd.RELEASE
                }
            }
            end
        }
        when (early) {
            TriggerEnd.RELEASE -> onTap()
            TriggerEnd.CANCEL -> Unit
            null -> {
                onHoldStart()
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null || !change.pressed) {
                            change?.consume()
                            break
                        }
                    }
                } finally {
                    onHoldEnd()
                }
            }
        }
    }
}

@Composable
internal fun durationLabel(start: Long, monotonic: Boolean): State<String> {
    fun elapsed() = ((if (monotonic) SystemClock.elapsedRealtime() else System.currentTimeMillis()) - start)
        .coerceAtLeast(0)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(start, monotonic) {
        val initial = remember { formatDuration(elapsed()) }
        produceState(initial, lifecycle) {
            lifecycle.visibleTimer(Lifecycle.State.STARTED) {
                val now = elapsed()
                value = formatDuration(now)
                1000 - now % 1000
            }
        }
    }
}

internal fun formatDuration(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1000
    if (seconds < 60) return tr(R.string.chat_seconds, seconds)
    val mins = seconds / 60
    val rest = (seconds % 60).toString().padStart(2, '0')
    return if (mins < 60) tr(R.string.chat_minutes, mins, rest) else tr(R.string.chat_hours, mins / 60, mins % 60, rest)
}
