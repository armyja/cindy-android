package dev.armyja.cindylite.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class FloatingBarsTest {
    @Test fun singleRowOnlyWhenEnoughWidthAndBothPillsPresent() {
        assertTrue(floatingBarsSingleRow(widthDp = 200f, fontScale = 1f, hasCollab = false, hasMetrics = false))
        assertTrue(floatingBarsSingleRow(widthDp = 200f, fontScale = 1f, hasCollab = true, hasMetrics = false))
        assertTrue(floatingBarsSingleRow(widthDp = 200f, fontScale = 1f, hasCollab = false, hasMetrics = true))
        assertTrue(floatingBarsSingleRow(widthDp = 360f, fontScale = 1f, hasCollab = true, hasMetrics = true))
        assertFalse(floatingBarsSingleRow(widthDp = 359f, fontScale = 1f, hasCollab = true, hasMetrics = true))
        assertFalse(floatingBarsSingleRow(widthDp = 320f, fontScale = 1f, hasCollab = true, hasMetrics = true))
        assertFalse(floatingBarsSingleRow(widthDp = 400f, fontScale = 1.3f, hasCollab = true, hasMetrics = true))
    }

    @Test fun metricsAreaIsReservedByRunningStateBeforeStartTimeArrives() {
        assertTrue(floatingMetricsVisible(
            floatingAllowed = true, hasRateSlot = false, hasController = true,
            running = true, needsInput = false
        ))
        assertFalse(floatingMetricsVisible(
            floatingAllowed = true, hasRateSlot = false, hasController = true,
            running = false, needsInput = false
        ))
        assertFalse(floatingMetricsVisible(
            floatingAllowed = true, hasRateSlot = false, hasController = true,
            running = true, needsInput = true
        ))
        assertTrue(floatingMetricsVisible(
            floatingAllowed = true, hasRateSlot = true, hasController = false,
            running = false, needsInput = false
        ))
        assertFalse(floatingMetricsVisible(
            floatingAllowed = false, hasRateSlot = false, hasController = true,
            running = true, needsInput = false
        ))
    }

    @Test fun reservedFloatingHeightIsZeroWithoutPillsAndExactForOneOrTwoRows() {
        assertEquals(0.dp, floatingBarsHeight(false, false, true, 32.dp, 6.dp))
        assertEquals(32.dp, floatingBarsHeight(true, false, true, 32.dp, 6.dp))
        assertEquals(32.dp, floatingBarsHeight(false, true, true, 32.dp, 6.dp))
        assertEquals(32.dp, floatingBarsHeight(true, true, true, 32.dp, 6.dp))
        assertEquals(70.dp, floatingBarsHeight(true, true, false, 32.dp, 6.dp))
        assertEquals(88.dp, floatingBarsHeight(true, true, false, 41.dp, 6.dp))
    }
}
