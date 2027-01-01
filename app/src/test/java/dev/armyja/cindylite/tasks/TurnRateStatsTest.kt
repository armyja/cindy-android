package dev.armyja.cindylite.tasks

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TurnRateStatsTest {
    private fun status(json: String): TaskChange? = TaskPush.parse(
        "maker:event",
        JSONObject("""{"sessionId":"s","event":{"type":"status","data":$json}}""")
    ).singleOrNull()

    private fun counters(tokens: Int, duration: Int) = checkNotNull(status(
        """{"isRunning":true,"outputTokens":$tokens,"generationDurationMs":$duration}"""
    ))

    @Test fun exposesOnlyMeasuredValuesIncludingAverageOutputAndThinkingShare() {
        val tracker = TurnRateTracker()
        val change = checkNotNull(status("""{"isRunning":true,"tokenSpeed":{
            "rate":12,"average":22,"tokens":120,"elapsedMs":10000,"totalOutputTokens":1500,
            "peak":40,"streaming":true,
            "measurement":{"latest":{"id":"measure-1","kind":"request","rate":33.5,
                "atMs":1000,"measuredAt":2000},"average":24.5},
            "trace":{"requests":2,"reportedThinkingTokens":800,"reportedOutputTokens":2000}
        }}"""))
        assertEquals(33.5, checkNotNull(tracker.update(change)), 0.0)
        val stats = tracker.stats()
        assertEquals(33.5, checkNotNull(stats.latest), 0.0)
        assertEquals(24.5, checkNotNull(stats.average), 0.0)
        assertEquals(1500L, stats.outputTokens)
        assertEquals(40.0, checkNotNull(stats.peak), 0.0)
        assertEquals(listOf(33.5), stats.samples)
        assertTrue(stats.lastRequest)
        assertEquals(40, stats.thinkingPercent)
        assertTrue(change.tokenSpeed?.hasData == true)
    }

    @Test fun measurementNullClearsLatestAndKeepsBoundedIndependentSamples() {
        val tracker = TurnRateTracker()
        fun measurement(id: String, rate: Double, kind: String = "stream") = checkNotNull(status(
            """{"isRunning":true,"tokenSpeed":{"measurement":{
                "latest":{"id":"$id","kind":"$kind","rate":$rate,"atMs":1000,"measuredAt":2000}
            }}}"""
        ))
        tracker.update(measurement("m1", 20.0))
        assertEquals(listOf(20.0), tracker.stats().samples)
        // The same measurement repeated is not a second sample; an updated value for it replaces the tail.
        tracker.update(measurement("m1", 20.0))
        assertEquals(listOf(20.0), tracker.stats().samples)
        tracker.update(measurement("m1", 25.0, "request"))
        assertEquals(25.0, checkNotNull(tracker.stats().latest), 0.0)
        assertEquals(listOf(25.0), tracker.stats().samples)
        assertTrue(tracker.stats().lastRequest)
        tracker.update(measurement("m2", 40.0))
        assertEquals(listOf(25.0, 40.0), tracker.stats().samples)
        assertEquals(40.0, checkNotNull(tracker.stats().peak), 0.0)
        assertFalse(tracker.stats().lastRequest)

        val cleared = checkNotNull(status(
            """{"isRunning":true,"tokenSpeed":{"measurement":{"latest":null,"average":30}}}"""
        ))
        tracker.update(cleared)
        val clearedStats = tracker.stats()
        assertNull(clearedStats.latest)
        assertEquals(30.0, checkNotNull(clearedStats.average), 0.0)
        assertFalse(clearedStats.lastRequest)
        assertEquals(listOf(25.0, 40.0), clearedStats.samples)
        assertEquals(40.0, checkNotNull(clearedStats.peak), 0.0)

        val fresh = TurnRateTracker()
        for (i in 0 until 65) fresh.update(measurement("m$i", (i + 1).toDouble()))
        assertEquals(60, fresh.stats().samples.size)
        assertEquals(6.0, fresh.stats().samples.first(), 0.0)
        assertEquals(65.0, fresh.stats().samples.last(), 0.0)
    }

    @Test fun legacySpeedNeedsIndependentElapsedSamplesWhilePreservingLastReading() {
        val tracker = TurnRateTracker()
        fun legacy(rate: Double, elapsed: Double?, average: Double? = null, streaming: Boolean = true): TaskChange {
            val speed = JSONObject().put("streaming", streaming).put("rate", rate)
                .put("tokens", 100).put("totalOutputTokens", 120)
            if (elapsed != null) speed.put("elapsedMs", elapsed)
            if (average != null) speed.put("average", average)
            return checkNotNull(status(JSONObject().put("isRunning", true).put("tokenSpeed", speed).toString()))
        }

        assertEquals(17.0, checkNotNull(tracker.update(legacy(17.0, 1000.0, 15.0))), 0.0)
        var stats = tracker.stats()
        assertEquals(17.0, checkNotNull(stats.latest), 0.0)
        assertEquals(15.0, checkNotNull(stats.average), 0.0)
        assertEquals(120L, stats.outputTokens)
        assertEquals(listOf(17.0), stats.samples)
        assertFalse(stats.lastRequest)

        assertEquals(17.0, checkNotNull(tracker.update(legacy(17.0, 1000.0, 15.0))), 0.0)
        assertEquals(listOf(17.0), tracker.stats().samples)

        assertEquals(20.0, checkNotNull(tracker.update(legacy(20.0, 1500.0, 18.0))), 0.0)
        assertEquals(listOf(17.0), tracker.stats().samples)
        assertEquals(20.0, checkNotNull(tracker.stats().peak), 0.0)
        assertEquals(20.0, checkNotNull(tracker.stats().latest), 0.0)

        assertEquals(25.0, checkNotNull(tracker.update(legacy(25.0, 2100.0, 20.0))), 0.0)
        assertEquals(listOf(17.0, 25.0), tracker.stats().samples)
        assertEquals(25.0, checkNotNull(tracker.stats().peak), 0.0)

        // A non-streaming legacy report cannot lower the current reading, but is not a live stream either.
        assertEquals(25.0, checkNotNull(tracker.update(legacy(40.0, 3000.0, 20.0, streaming = false))), 0.0)
        assertEquals(25.0, checkNotNull(tracker.stats().latest), 0.0)
        assertFalse(tracker.stats().lastRequest)

        // Missing elapsed time keeps the live reading for compatibility, without entering the sample history.
        val before = tracker.stats().samples
        assertEquals(31.0, checkNotNull(tracker.update(legacy(31.0, null))), 0.0)
        assertEquals(31.0, checkNotNull(tracker.stats().latest), 0.0)
        assertEquals(before, tracker.stats().samples)
    }

    @Test fun malformedOrUnreliableValuesNeverInventOutputOrRate() {
        val tracker = TurnRateTracker()
        val malformed = checkNotNull(status("""{"isRunning":true,"contextTokens":900000,
            "outputTokens":"99","generationDurationMs":-5,"tokenSpeed":{
                "streaming":true,"rate":-12,"average":"bad","tokens":-1,
                "elapsedMs":"bad","totalOutputTokens":-2,"peak":"high",
                "measurement":{"latest":{"kind":"bogus","rate":99},"average":-5}
            }}"""))
        assertNull(tracker.update(malformed))
        assertNull(malformed.tokenRate)
        val stats = tracker.stats()
        assertNull(stats.latest)
        assertNull(stats.average)
        assertNull(stats.outputTokens)
        assertNull(stats.peak)
        assertTrue(stats.samples.isEmpty())
        assertNull(stats.thinkingPercent)
        assertFalse(stats.lastRequest)

        val counted = TurnRateTracker()
        counted.update(checkNotNull(status("""{"isRunning":true,"outputTokens":100,"generationDurationMs":4000,
            "contextTokens":800000}""")))
        assertEquals(100L, counted.stats().outputTokens)
        assertEquals(25.0, checkNotNull(counted.stats().average), 0.0)
        assertNull(counted.stats().latest)
        assertTrue(counted.stats().samples.isEmpty())

        val unreliable = TurnRateTracker()
        unreliable.update(checkNotNull(status("""{"isRunning":true,"generationReliable":false,
            "outputTokens":500,"generationDurationMs":2000,"contextTokens":800000}""")))
        assertNull(unreliable.stats().outputTokens)
        assertNull(unreliable.stats().average)
        assertTrue(unreliable.stats().samples.isEmpty())
        assertNull(unreliable.update(checkNotNull(status("""{"isRunning":true,"outputTokens":"bad",
            "generationDurationMs":-1}"""))))
    }

    @Test fun outputTotalFallsBackToTokensAndAverageUsesReliableCounters() {
        val tracker = TurnRateTracker()
        tracker.update(checkNotNull(status("""{"isRunning":true,"tokenSpeed":{
            "streaming":true,"rate":50,"tokens":80,"elapsedMs":2000,"totalOutputTokens":5300
        }}}""")))
        assertEquals(5300L, tracker.stats().outputTokens)
        assertEquals(40.0, checkNotNull(tracker.stats().average), 0.0)

        val tooSmall = TurnRateTracker()
        tooSmall.update(checkNotNull(status("""{"isRunning":true,"tokenSpeed":{
            "streaming":true,"rate":50,"tokens":80,"elapsedMs":2000,"totalOutputTokens":20
        }}}""")))
        assertEquals(80L, tooSmall.stats().outputTokens)

        val measurement = TurnRateTracker()
        measurement.update(checkNotNull(status("""{"isRunning":true,"tokenSpeed":{
            "tokens":80,"elapsedMs":2000,
            "measurement":{"latest":{"id":"m","kind":"stream","rate":40,"atMs":1,"measuredAt":2},
                "average":null}
        }}}""")))
        assertNull(measurement.stats().average)
        assertEquals(80L, measurement.stats().outputTokens)
    }

    @Test fun generationRollbackAndToolWaitsDoNotCrossContaminateSamples() {
        val tracker = TurnRateTracker()
        assertNull(tracker.update(counters(0, 0)))
        assertEquals(20.0, checkNotNull(tracker.update(counters(20, 1000))), 0.0)
        assertEquals(listOf(20.0), tracker.stats().samples)
        // A counter rollback starts a fresh baseline and never emits a negative or cross-rollback sample.
        assertEquals(20.0, checkNotNull(tracker.update(counters(1, 50))), 0.0)
        assertEquals(listOf(20.0), tracker.stats().samples)
        assertEquals(10.0, checkNotNull(tracker.update(counters(11, 1050))), 0.0)
        assertEquals(listOf(20.0, 10.0), tracker.stats().samples)

        val waiting = tracker.stats()
        assertEquals(10.0, checkNotNull(tracker.update(TaskChange("s"))), 0.0)
        assertEquals(waiting, tracker.stats())
        assertEquals(10.0, checkNotNull(tracker.update(counters(11, 1050))), 0.0)
        assertEquals(waiting, tracker.stats())

        val next = 154.0 * 1000.0 / 5950.0
        val stopped = checkNotNull(tracker.update(checkNotNull(status(
            """{"generationActive":false,"outputTokens":165,"generationDurationMs":7000}"""
        ))))
        assertEquals(next, stopped, 0.0001)
        assertEquals(next, checkNotNull(tracker.stats().latest), 0.0001)
        assertEquals(165L, tracker.stats().outputTokens)
        val updated = checkNotNull(tracker.update(checkNotNull(status(
            """{"tokenSpeed":{"measurement":{"latest":{"id":"m","kind":"stream","rate":22,"atMs":1,"measuredAt":2}}}}"""
        ))))
        assertEquals(22.0, updated, 0.0)
        assertEquals(22.0, checkNotNull(tracker.stats().latest), 0.0)
        assertEquals(165L, tracker.stats().outputTokens)
        assertNull(tracker.update(TaskChange("s", running = false)))
        assertEquals(TurnRateStats(), tracker.stats())
    }

    @Test fun hostTurnChangesIsolateHistoryAndThinkingCounts() {
        val tracker = TurnRateTracker()
        val first = checkNotNull(status("""{"isRunning":true,"tokenSpeed":{
            "measurement":{"latest":{"id":"one","kind":"request","rate":10,"atMs":1,"measuredAt":2},
                "average":9},"totalOutputTokens":100,
            "trace":{"requests":1,"reportedThinkingTokens":30,"reportedOutputTokens":100}
        }}""")).copy(hostTurn = HostTurn("runtime-a", 1))
        tracker.update(first)
        assertEquals(10.0, checkNotNull(tracker.stats().latest), 0.0)
        assertEquals(100L, tracker.stats().outputTokens)
        assertEquals(30, tracker.stats().thinkingPercent)
        assertTrue(tracker.stats().lastRequest)

        val second = checkNotNull(status("""{"isRunning":true,"tokenSpeed":{
            "measurement":{"latest":{"id":"two","kind":"stream","rate":22,"atMs":1,"measuredAt":2},
                "average":21},"totalOutputTokens":200
        }}""")).copy(hostTurn = HostTurn("runtime-a", 2))
        tracker.update(second)
        val stats = tracker.stats()
        assertEquals(22.0, checkNotNull(stats.latest), 0.0)
        assertEquals(21.0, checkNotNull(stats.average), 0.0)
        assertEquals(200L, stats.outputTokens)
        assertEquals(22.0, checkNotNull(stats.peak), 0.0)
        assertEquals(listOf(22.0), stats.samples)
        assertNull(stats.thinkingPercent)
        assertFalse(stats.lastRequest)
    }

    @Test fun thinkingShareAccumulatesVerifiedRequestMarksThenFallsBackToTrace() {
        val tracker = TurnRateTracker()
        fun request(index: Int, thinking: Int?, output: Int?) = checkNotNull(status(
            """{"isRunning":true,"tokenSpeed":{"request":{"index":$index,
                ${if (thinking != null) "\"thinkingTokens\":$thinking," else ""}
                ${if (output != null) "\"outputTokens\":$output" else ""}
            }}}"""
        ))
        tracker.update(request(1, 100, 300))
        assertEquals(33, tracker.stats().thinkingPercent)
        // Repeated or out-of-order marks are ignored.
        tracker.update(request(1, 900, 900))
        assertEquals(33, tracker.stats().thinkingPercent)
        tracker.update(request(2, 200, 700))
        assertEquals(30, tracker.stats().thinkingPercent)
        tracker.update(request(1, 1, 1))
        assertEquals(30, tracker.stats().thinkingPercent)
        tracker.update(request(3, null, null))
        assertNull(tracker.stats().thinkingPercent)

        val traced = TurnRateTracker()
        traced.update(checkNotNull(status("""{"isRunning":true,"tokenSpeed":{
            "measurement":{"latest":{"id":"tr","kind":"stream","rate":52,"atMs":10000,"measuredAt":20000},
                "average":48},
            "trace":{"requests":2,"reportedThinkingTokens":2793,"reportedOutputTokens":3096}
        }}""")))
        assertEquals(90, traced.stats().thinkingPercent)
        traced.update(request(3, 100, 1000))
        assertEquals(71, traced.stats().thinkingPercent)
        traced.update(checkNotNull(status("""{"isRunning":true,"tokenSpeed":{
            "trace":{"requests":3,"reportedThinkingTokens":0,"reportedOutputTokens":0}
        }}""")))
        assertNull(traced.stats().thinkingPercent)
    }
}
