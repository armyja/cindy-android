package dev.armyja.cindylite.ui

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Short navigation transitions still follow the app preference. Continuous effects also
 * require a focused, resumed window with battery saver and reduced motion turned off. */
internal val LocalContinuousMotion = compositionLocalOf { false }

@Composable
internal fun continuousMotionAllowed(enabled: Boolean): Boolean {
    if (!enabled) return false
    val life by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (life != Lifecycle.State.RESUMED || !LocalWindowInfo.current.isWindowFocused ||
        !ValueAnimator.areAnimatorsEnabled()) return false
    val app = LocalContext.current.applicationContext
    val power = remember(app) { app.getSystemService(PowerManager::class.java) } ?: return false
    var saving by remember(power) { mutableStateOf(power.isPowerSaveMode) }
    DisposableEffect(app, power) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                saving = power.isPowerSaveMode
            }
        }
        ContextCompat.registerReceiver(app, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        saving = power.isPowerSaveMode
        onDispose { app.unregisterReceiver(receiver) }
    }
    return !saving
}

internal fun runningRowKeys(groups: Map<Group, List<BoardEntry>>, folded: Int): Set<String> = buildSet {
    for ((section, rows) in groups) {
        if (folded and (1 shl section.ordinal) != 0) continue
        for (row in rows) if (row.active) add(row.rowKey(section))
    }
}

// Maintain the same 2.4 s revolution at any refresh rate, without replaying missed frames.
internal fun ringDegrees(frameNanos: Long): Float =
    (frameNanos % 2_400_000_000L).toFloat() * 360f / 2_400_000_000f

/** All visible running rows sample one angle in their graphics layers. A prefetched
 * row outside the viewport must not keep the display drawing frames. */
@Composable
internal fun rememberRunningAngle(
    scroll: LazyListState, groups: Map<Group, List<BoardEntry>>, folded: Int
): State<Float>? {
    if (!LocalContinuousMotion.current) return null
    val keys = remember(groups, folded) { runningRowKeys(groups, folded) }
    if (keys.isEmpty()) return null
    val visible by remember(scroll, keys) {
        derivedStateOf {
            val layout = scroll.layoutInfo
            layout.visibleItemsInfo.any { item ->
                item.key in keys && item.offset < layout.viewportEndOffset &&
                    item.offset + item.size > layout.viewportStartOffset
            }
        }
    }
    if (!visible) return null
    return rememberRingPhase()
}

/** Call only for a visible moving indicator with continuous motion enabled. */
@Composable
internal fun rememberRingPhase(): State<Float> {
    val angle = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(angle) {
        while (isActive) {
            withFrameNanos { angle.floatValue = ringDegrees(it) }
            // Aim for ~30 updates/s for a small status icon even on 90/120 Hz panels.
            delay(29)
        }
    }
    return angle
}
