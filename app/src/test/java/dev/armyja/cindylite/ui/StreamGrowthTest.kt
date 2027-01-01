package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.Message
import org.junit.Assert.*
import org.junit.Test

class StreamGrowthTest {
    @Test fun oneLineGrowsSmoothlyAndComesToRestAcrossRefreshRates() {
        for (hz in listOf(60, 90, 120)) {
            val spring = StreamGrowth()
            spring.measure(360, false, 0)
            spring.measure(432, true, 1000)
            assertEquals(360, spring.pixels)
            val heights = mutableListOf(360)
            var elapsed = 0L
            for (frame in 1..hz) {
                elapsed = frame * 1000L / hz
                spring.advance(1000 + elapsed)
                heights += spring.pixels
                if (!spring.pending) break
            }
            assertTrue(heights.toString(), heights.distinct().size > 5)
            assertTrue(heights.zipWithNext().all { (a, b) -> a <= b && b <= 432 })
            assertTrue("settled in $elapsed ms at $hz Hz", elapsed in 100..150)
            assertFalse(spring.pending)
            assertEquals(432, heights.last())
        }
    }

    @Test fun retargetKeepsInFlightVelocityAndNeverReplaysMissedFrames() {
        val spring = StreamGrowth()
        spring.measure(100, false, 0)
        spring.measure(200, true, 10)
        spring.advance(30)
        val midway = spring.pixels
        spring.measure(300, true, 30)
        spring.advance(30)
        assertEquals(midway, spring.pixels)
        spring.advance(35)
        // A restart from zero velocity would only move about five pixels.
        assertTrue(spring.pixels >= midway + 9)
        for (time in 40L..200L step 5) {
            val previous = spring.pixels
            spring.measure(300 + time.toInt(), true, time)
            spring.advance(time)
            assertTrue(spring.pixels in previous..300 + time.toInt())
        }
        spring.advance(10000)
        assertEquals(500, spring.pixels)
        assertFalse(spring.pending)
    }

    @Test fun coldStartCorrectionAndWidthChangesApplyImmediately() {
        val spring = StreamGrowth()
        spring.measure(800, true, 10)
        assertEquals(800, spring.pixels)
        spring.measure(880, true, 1000)
        spring.advance(1016)
        assertTrue(spring.pending)
        spring.measure(810, true, 1016)
        assertEquals(810, spring.pixels)
        assertFalse(spring.pending)
        spring.measure(1234, false, 1017)
        spring.advance(1040)
        assertEquals(1234, spring.pixels)
        assertFalse(spring.pending)
    }

    @Test fun readerFollowsPreviousNeighborThroughWrapSplitAndHistoryHandoff() {
        val chunks = StreamChunks()
        val prefix = "字".repeat(745)
        val live = chunks.update(prefix)
        val key = "live/" + live.first().key
        assertEquals(CardScrollAnchor(1, -650), streamReadingAnchor(key, 650, live, live, emptyList(), false))
        val split = chunks.update(prefix + "字".repeat(50))
        assertEquals(CardScrollAnchor(2, -650), streamReadingAnchor(key, 650, live, split, emptyList(), false))
        assertNull(streamReadingAnchor(key, 650, split, split, emptyList(), false))
        val history = buildList { addParts(Message("final", "assistant", prefix, 1)) }.asReversed()
        assertEquals(CardScrollAnchor(1, -650), streamReadingAnchor(key, 650, live, emptyList(), history, false))
        assertEquals(CardScrollAnchor(2, -650), streamReadingAnchor(key, 650, live, emptyList(), history, true))
        assertNull(streamReadingAnchor("history/m/0", 50, live, split, history, false))
        assertNull(streamReadingAnchor("live/stream/9", 50, live, split, history, false))
        assertNull(streamReadingAnchor(key, 650, live, emptyList(), emptyList(), false))
        val other = listOf(history.first().copy(fullText = "previous unrelated reply"))
        assertNull(streamReadingAnchor(key, 650, live, emptyList(), other, false))
    }
}
