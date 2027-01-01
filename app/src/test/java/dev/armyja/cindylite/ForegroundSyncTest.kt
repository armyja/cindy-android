package dev.armyja.cindylite

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ForegroundSyncTest {
    @Test fun noPollingOnHiddenScreensOrForDisconnectedBoards() {
        for (page in Page.entries) for (tab in Tab.entries) {
            assertEquals(RefreshMode.PAUSED, refreshMode(false, page, tab, false, false, true))
            if (page != Page.CHAT && (page != Page.TASKS || tab != Tab.TASKS)) {
                assertEquals(RefreshMode.PAUSED, refreshMode(true, page, tab, false, true, true))
            }
        }
        assertEquals(RefreshMode.PAUSED, refreshMode(true, Page.TASKS, Tab.TASKS, true, true, true))
        assertEquals(RefreshMode.LIST, refreshMode(true, Page.TASKS, Tab.TASKS, false, true, true))
        assertEquals(RefreshMode.LIST_FALLBACK, refreshMode(true, Page.TASKS, Tab.TASKS, false, false, false))
    }

    @Test fun tenMinutesOfIdleChatHaveFiveFallbackTicksAndNoneInBackground() = runTest {
        val modes = MutableStateFlow(refreshMode(true, Page.CHAT, Tab.TASKS, true, true, false))
        var reads = 0
        backgroundScope.launch { observeRefreshMode(modes) { reads++ } }
        advanceTimeBy(600_001)
        assertEquals(5, reads)
        modes.value = RefreshMode.PAUSED
        advanceTimeBy(3_600_000)
        assertEquals(5, reads)
        modes.value = RefreshMode.CHAT_ACTIVE
        advanceTimeBy(60_001)
        assertEquals(9, reads)
    }

    @Test fun activityCancelsLongIdleDelayAndLegacyHostsKeepFastChecks() = runTest {
        val modes = MutableStateFlow(RefreshMode.CHAT_IDLE)
        val ticks = mutableListOf<RefreshMode>()
        backgroundScope.launch { observeRefreshMode(modes) { ticks += it } }
        advanceTimeBy(119_900)
        modes.value = refreshMode(true, Page.CHAT, Tab.PEOPLE, false, false, true)
        advanceTimeBy(5_001)
        assertEquals(listOf(RefreshMode.ACTIVE_FALLBACK), ticks)
        modes.value = RefreshMode.PAUSED
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals(1, ticks.size)
    }

    @Test fun recentPushRefreshIsNotImmediatelyRepeated() {
        val reads = RefreshWindow()
        assertTrue(reads.due(0, RefreshMode.CHAT_IDLE))
        reads.started(4_500)
        assertFalse(reads.due(5_000, RefreshMode.ACTIVE_FALLBACK))
        assertTrue(reads.due(10_000, RefreshMode.ACTIVE_FALLBACK))
        assertFalse(reads.due(60_000, RefreshMode.PAUSED))
    }
}
