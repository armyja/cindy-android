package dev.armyja.cindylite.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class FloatingBarsTest {
    @Test fun measuredPillsShareTheNarrowPhoneRowWithoutEqualWidthCaps() {
        val available = (1240f / 3.5f - 24f).dp
        assertEquals(BarFit.FULL, floatingBarsFit(available, 147.dp, 119.dp, 162.dp))
        assertEquals(BarFit.FULL, floatingBarsFit(available, 142.dp, 119.dp, 180.dp))
        assertEquals(BarFit.COMPACT, floatingBarsFit(available, 180.dp, 119.dp, 169.dp))
        assertEquals(BarFit.COMPACT, floatingBarsFit(296.dp, 147.dp, 119.dp, 169.dp))
        assertEquals(BarFit.STACKED, floatingBarsFit(295.dp, 147.dp, 119.dp, 169.dp))
        assertEquals(BarFit.STACKED, floatingBarsFit(available, 192.dp, 151.dp, 203.dp))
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
