package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.TurnRateStats
import org.junit.Assert.*
import org.junit.Test

class TokenRatePopoverTest {
    @Test fun speedOnlyHasNoBlankRowsAndRealZeroesRemainVisible() {
        val speedOnly = TurnRateStats(latest = 32.5)
        assertTrue(rateMetrics(speedOnly, "tok/s", "token").isEmpty())
        val partial = speedOnly.copy(average = Double.NaN, outputTokens = 0, peak = -1.0, thinkingPercent = 0)
        assertEquals(listOf("0 token", "0%"), rateMetrics(partial, "tok/s", "token").map { it.second })
        val full = speedOnly.copy(average = 0.0, peak = 48.6, outputTokens = 1680)
        assertEquals(listOf("0 tok/s", "1.7k token", "48.6 tok/s"),
            rateMetrics(full, "tok/s", "token").map { it.second })
    }

    @Test fun formatsOnlyRealRatesWithoutInventingValues() {
        assertEquals("—", formatTokenRate(null))
        assertEquals("—", formatTokenRate(Double.NaN))
        assertEquals("—", formatTokenRate(Double.POSITIVE_INFINITY))
        assertEquals("—", formatTokenRate(-1.0))
        assertEquals("0", formatTokenRate(0.0))
        assertEquals("<0.1", formatTokenRate(0.05))
        assertEquals("0.1", formatTokenRate(0.1))
        assertEquals("32.5", formatTokenRate(32.54))
        assertEquals("50", formatTokenRate(50.0))
        assertEquals("99.9", formatTokenRate(99.94))
        assertEquals("100", formatTokenRate(99.96))
        assertEquals("100", formatTokenRate(100.0))
        assertEquals("124", formatTokenRate(123.6))
    }

    @Test fun formatsCountsAndThinkingShareAndOmitsInvalidShare() {
        assertEquals("—", formatTokenCount(null))
        assertEquals("—", formatTokenCount(-3))
        assertEquals("0", formatTokenCount(0))
        assertEquals("999", formatTokenCount(999))
        assertEquals("1.0k", formatTokenCount(1000))
        assertEquals("5.3k", formatTokenCount(5300))

        assertNull(formatThinkingPercent(null))
        assertNull(formatThinkingPercent(-1))
        assertNull(formatThinkingPercent(101))
        assertEquals("0%", formatThinkingPercent(0))
        assertEquals("90%", formatThinkingPercent(90))
        assertEquals("100%", formatThinkingPercent(100))

        assertEquals("—", formatRateWithUnit(null, "tok/s"))
        assertEquals("—", formatRateWithUnit(Double.NaN, "tok/s"))
        assertEquals("—", formatRateWithUnit(-2.0, "tok/s"))
        assertEquals("0 tok/s", formatRateWithUnit(0.0, "tok/s"))
        assertEquals("32.5 tok/s", formatRateWithUnit(32.5, "tok/s"))
    }

    @Test fun chartUsesOnlyMeasuredValidSamplesAndNeverFabricatesPoints() {
        assertTrue(rateChartPoints(emptyList()).isEmpty())
        assertTrue(rateChartPoints(listOf(Double.NaN, -1.0, Double.POSITIVE_INFINITY)).isEmpty())

        val points = rateChartPoints(listOf(45.0, 62.0, 58.0))
        assertEquals(3, points.size)
        assertEquals(4f, points[0].x, 0.001f)
        assertEquals(58f, points[1].x, 0.001f)
        assertEquals(112f, points[2].x, 0.001f)
        assertEquals(44f - (45.0 / 62.0 * 36f).toFloat(), points[0].y, 0.001f)
        assertEquals(8f, points[1].y, 0.001f)
        assertEquals(44f - (58.0 / 62.0 * 36f).toFloat(), points[2].y, 0.001f)

        val single = rateChartPoints(listOf(0.5))
        assertEquals(1, single.size)
        assertEquals(112f, single[0].x, 0.001f)
        assertEquals(26f, single[0].y, 0.001f)
        val zero = rateChartPoints(listOf(0.0, 0.0))
        assertTrue(zero.all { it.y == 44f })
        val filtered = rateChartPoints(listOf(Double.NaN, 45.0, -1.0, 62.0))
        assertEquals(2, filtered.size)
        assertEquals(4f, filtered[0].x, 0.001f)
        assertEquals(112f, filtered[1].x, 0.001f)
    }

    @Test fun tapTogglesPinAndLongPressOnlyHoldsUntilRelease() {
        var mode = RatePopoverMode.CLOSED
        mode = ratePopoverTapped(mode)
        assertEquals(RatePopoverMode.PINNED, mode)
        mode = ratePopoverTapped(mode)
        assertEquals(RatePopoverMode.CLOSED, mode)
        mode = ratePopoverHeld()
        assertEquals(RatePopoverMode.HELD, mode)
        val afterLongPressRelease = ratePopoverReleased(mode)
        assertEquals(RatePopoverMode.CLOSED, afterLongPressRelease)
        assertNotEquals(RatePopoverMode.PINNED, afterLongPressRelease)
        assertEquals(RatePopoverMode.PINNED, ratePopoverTapped(afterLongPressRelease))
        // A separate release must never turn a hold into a pinned tap.
        assertEquals(RatePopoverMode.PINNED, ratePopoverTapped(RatePopoverMode.CLOSED))
        // Releasing after a normal tap keeps the pinned card open.
        assertEquals(RatePopoverMode.PINNED, ratePopoverReleased(RatePopoverMode.PINNED))
        assertEquals(RatePopoverMode.CLOSED, ratePopoverTapped(RatePopoverMode.HELD))
    }

    @Test fun popoverStaysAboveTheTriggerAndInsideNarrowWindowBounds() {
        val above = ratePopoverPosition(
            anchorLeft = 220, anchorTop = 600, anchorRight = 300, anchorBottom = 622,
            popupWidth = 200, popupHeight = 180,
            windowWidth = 320, windowHeight = 800, margin = 12, gap = 6
        )
        assertEquals(100, above.x)
        assertEquals(414, above.y)

        val nearTop = ratePopoverPosition(
            anchorLeft = 200, anchorTop = 30, anchorRight = 300, anchorBottom = 52,
            popupWidth = 296, popupHeight = 180,
            windowWidth = 360, windowHeight = 360, margin = 12, gap = 6
        )
        assertTrue(nearTop.x >= 12)
        assertTrue(nearTop.x + 296 <= 360 - 12)
        assertTrue(nearTop.y >= 12)
        assertTrue(nearTop.y + 180 <= 360 - 12)

        val rightEdge = ratePopoverPosition(
            anchorLeft = 760, anchorTop = 180, anchorRight = 800, anchorBottom = 204,
            popupWidth = 304, popupHeight = 220,
            windowWidth = 800, windowHeight = 360, margin = 12, gap = 6
        )
        assertTrue(rightEdge.x >= 12)
        assertTrue(rightEdge.x + 304 <= 800 - 12)
        assertTrue(rightEdge.y >= 12)
        assertTrue(rightEdge.y + 220 <= 360 - 12)

        val tiny = ratePopoverPosition(
            anchorLeft = 10, anchorTop = 10, anchorRight = 50, anchorBottom = 30,
            popupWidth = 500, popupHeight = 500,
            windowWidth = 320, windowHeight = 320, margin = 12, gap = 6
        )
        assertEquals(12, tiny.x)
        assertEquals(12, tiny.y)
    }
}
