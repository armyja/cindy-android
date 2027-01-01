package dev.armyja.cindylite.ui

import org.junit.Assert.*
import org.junit.Test

class TimelineGrowthTest {
    private val anchor = "history/old/0"
    private val kinds = listOf("live/stream/0", "history/tools/a", "history/media/p/images",
        "history/delivery/f/0/file", "history/dispatch/d/0/0", "history/worker/0", "history/pending/me/0",
        "history/card/0", "history/reply/0", "waiting")

    @Test fun allNewRowsStartAtZeroAboveTheComposer() {
        for (key in kinds) assertEquals(mapOf(key to 0),
            arrivalHeights(listOf(anchor to 95), listOf(key, anchor)))
        assertEquals(mapOf("file" to 0, "tool" to 0),
            arrivalHeights(listOf(anchor to 95), listOf("file", "tool", anchor)))
    }

    @Test fun confirmationAndStreamHandoffReuseVisiblePixels() {
        for (key in listOf("live/stream/0", "history/pending/me/0", "waiting")) {
            val before = listOf(key to 103, anchor to 55)
            assertEquals(mapOf("answer" to 103), arrivalHeights(before, listOf("answer", anchor)))
            assertEquals(mapOf("file" to 0, "answer" to 103),
                arrivalHeights(before, listOf("file", "answer", anchor)))
        }
        assertEquals(mapOf("answer" to 175), arrivalHeights(listOf(
            "live/stream/1" to 72, "live/stream/0" to 103, anchor to 55), listOf("answer", anchor)))
    }

    @Test fun neverReplayColdHistoryPagingRemovalAndRechunking() {
        assertTrue(arrivalHeights(emptyList(), kinds).isEmpty())
        val old = listOf("live/stream/0" to 40, anchor to 95)
        assertTrue(arrivalHeights(old, listOf("live/stream/0", anchor, "older")).isEmpty())
        assertTrue(arrivalHeights(old, listOf("other")).isEmpty())
        assertTrue(arrivalHeights(old, listOf(anchor)).isEmpty())
        assertTrue(arrivalHeights(old, listOf("live/stream/1", "live/stream/0", anchor)).isEmpty())
    }

    @Test fun firstMeasurementIsImmediateButNewRowsCanStartAtZeroAndRetarget() {
        val cold = StreamGrowth()
        cold.measure(1024, true, 0)
        assertEquals(1024, cold.pixels)
        for (hz in listOf(60, 90, 120)) for (height in listOf(40, 200, 800)) {
            val spring = StreamGrowth()
            spring.measure(0, false, 0)
            spring.measure(height, true, 0)
            assertEquals(0, spring.pixels)
            val seen = mutableSetOf(0)
            for (frame in 1..(hz / 3)) {
                val now = frame * 1000L / hz
                val target = if (now < 35) height else height * 2
                val prior = spring.pixels
                spring.measure(target, true, now)
                spring.advance(now)
                assertTrue(spring.pixels in prior..target)
                seen.add(spring.pixels)
            }
            assertTrue(seen.size > 6)
            assertEquals(height * 2, spring.pixels)
            assertFalse(spring.pending)
        }
    }
}
