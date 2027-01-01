package dev.armyja.cindylite

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive

/** Safety reads supplement immediate push updates. Subscribe failures keep the previous
 * cadence so an older host without events does not leave an approval waiting. */
internal enum class RefreshMode(val interval: Long) {
    PAUSED(0), LIST(60_000), CHAT_IDLE(120_000), CHAT_ACTIVE(15_000),
    LIST_FALLBACK(25_000), CHAT_FALLBACK(25_000), ACTIVE_FALLBACK(5_000)
}

internal fun refreshMode(
    visible: Boolean, page: Page, tab: Tab, allDevices: Boolean,
    subscribed: Boolean, busy: Boolean
): RefreshMode = when {
    !visible -> RefreshMode.PAUSED
    page == Page.TASKS && tab == Tab.TASKS && !allDevices ->
        if (subscribed) RefreshMode.LIST else RefreshMode.LIST_FALLBACK
    page != Page.CHAT -> RefreshMode.PAUSED
    subscribed -> if (busy) RefreshMode.CHAT_ACTIVE else RefreshMode.CHAT_IDLE
    busy -> RefreshMode.ACTIVE_FALLBACK
    else -> RefreshMode.CHAT_FALLBACK
}

internal suspend fun observeRefreshMode(modes: Flow<RefreshMode>, tick: (RefreshMode) -> Unit) {
    modes.distinctUntilChanged().collectLatest { mode ->
        if (mode == RefreshMode.PAUSED) return@collectLatest
        while (currentCoroutineContext().isActive) {
            delay(mode.interval)
            tick(mode)
        }
    }
}

/** A push-triggered or manual read counts toward the safety interval too. Do not
 * starve the fallback if a single update arrives just before the next timer. */
internal class RefreshWindow {
    private var startedAt: Long? = null

    fun started(now: Long) { startedAt = now }

    fun due(now: Long, mode: RefreshMode): Boolean =
        mode != RefreshMode.PAUSED && (startedAt?.let { now - it >= mode.interval / 2 } ?: true)
}
