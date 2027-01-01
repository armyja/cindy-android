package dev.armyja.cindylite.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

// Composition can outlive onStop. Cancel the suspended delay immediately and
// sample the clock again on return, without replaying missed ticks.
internal suspend fun Lifecycle.visibleTimer(state: Lifecycle.State, tick: () -> Long?) {
    repeatOnLifecycle(state) {
        while (true) {
            val next = tick() ?: break
            delay(next.coerceAtLeast(1L))
        }
    }
}

/** Display only. Each action still checks its actual deadline at the point of use. */
@Composable
internal fun ExpiryEffect(deadline: Long?, onExpired: () -> Unit) {
    if (deadline == null) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val expire by rememberUpdatedState(onExpired)
    LaunchedEffect(lifecycle, deadline) {
        lifecycle.visibleTimer(Lifecycle.State.RESUMED) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining > 0) remaining.coerceAtMost(60_000L) else {
                expire()
                null
            }
        }
    }
}
