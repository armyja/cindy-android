package dev.armyja.cindylite.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineOpeningTest {
    private fun phase(
        seen: Boolean = false, content: Boolean = false, loading: Boolean = true,
        failed: Boolean = false, shown: Boolean = false, motion: Boolean = true
    ) = timelineOpening(seen, content, loading, failed, shown, motion)

    @Test fun cachedHistoryAndFastLoadsNeverStartTheTransition() {
        assertEquals(TimelineOpening.DIRECT, phase(content = true))
        assertEquals(TimelineOpening.DELAY, phase())
        assertEquals(TimelineOpening.DIRECT, phase(content = true, loading = false))
        assertEquals(TimelineOpening.DIRECT, phase(loading = false))
    }

    @Test fun aSlowFirstPageRevealsContentEvenBeforeTheRefreshFlagClears() {
        assertEquals(TimelineOpening.PLACEHOLDER, phase(shown = true))
        assertEquals(TimelineOpening.REVEAL, phase(shown = true, content = true))
        assertEquals(TimelineOpening.REVEAL, phase(shown = true, content = true, seen = true))
        assertEquals(TimelineOpening.DIRECT, phase(content = true, seen = true))
    }

    @Test fun noReplayWhenRefreshingPagingOrBetweenLiveAndPersistedRows() {
        for (loading in listOf(true, false)) for (content in listOf(true, false)) {
            assertEquals(TimelineOpening.DIRECT, phase(seen = true, content = content, loading = loading))
        }
    }

    @Test fun anErrorOrEmptyResultEndsThePlaceholderAndRetryWaitsAgain() {
        assertEquals(TimelineOpening.REVEAL, phase(shown = true, failed = true))
        assertEquals(TimelineOpening.REVEAL, phase(shown = true, loading = false))
        assertEquals(TimelineOpening.DIRECT, phase(failed = true))
        assertEquals(TimelineOpening.DELAY, phase())
    }

    @Test fun reducedMotionShowsStaticPlaceholderAndSnapsOnArrivalOrFailure() {
        assertEquals(TimelineOpening.PLACEHOLDER, phase(shown = true, motion = false))
        assertEquals(TimelineOpening.DIRECT, phase(shown = true, motion = false, content = true))
        assertEquals(TimelineOpening.DIRECT, phase(shown = true, motion = false, failed = true))
    }
}
