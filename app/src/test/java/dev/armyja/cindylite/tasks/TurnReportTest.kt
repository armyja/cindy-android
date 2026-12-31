package dev.armyja.cindylite.tasks

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TurnReportTest {
    private fun event(json: String) = TaskPush.parse("maker:event", JSONObject(
        """{"sessionId":"s","event":{"type":"status","data":$json}}"""
    )).firstOrNull()

    private fun counters(tokens: Int, duration: Int) = checkNotNull(event(
        """{"isRunning":true,"outputTokens":$tokens,"generationDurationMs":$duration}"""
    ))

    @Test fun usesTheLastMeasurementAcrossToolWaitsInsteadOfWallTime() {
        val change = event("""{"isRunning":true,"tokenSpeed":{"streaming":false,"rate":0,
            "measurement":{"latest":{"kind":"stream","rate":33.5}}}}""")
        assertEquals(33.5, change?.tokenRate)
        assertEquals(17.0, event("""{"tokenSpeed":{"streaming":true,"rate":17}}""")?.tokenRate)
        assertNull(event("""{"isRunning":true,"tokenSpeed":{"rate":0}}""")?.tokenRate)
        assertNull(event("""{"isRunning":true,"tokenSpeed":{"streaming":false,"rate":40}}""")?.tokenRate)
    }

    @Test fun respectsUnreliableReportsAndIgnoresOtherTurns() {
        assertNull(event("""{"outputTokens":100,"generationDurationMs":4000}""")?.tokenRate)
        assertNull(event("""{"outputTokens":99,"generationDurationMs":-1}"""))
        assertNull(event("""{"outputTokens":"99","generationDurationMs":5000}"""))
        assertNull(event("""{"skipTurnReset":true,"tokenSpeed":{"rate":40}}"""))
        assertTrue(TaskPush.parse("maker:event", JSONObject("""{"sessionId":"s","event":{"type":"status",
            "turnScope":"background","data":{"tokenSpeed":{"rate":15}}}}""")).isEmpty())
        assertNull(event("""{"tokenSpeed":{"rate":-12}}"""))
    }

    @Test fun legacyCountersNeedAFullSecondOfGenerationAndAllowTheFinalInactiveReport() {
        val tracker = TurnRateTracker()
        assertNull(tracker.update(counters(100, 4000)))
        assertNull(tracker.update(counters(112, 4999)))
        assertEquals(15.0, tracker.update(counters(115, 5000)))
        assertEquals(15.0, tracker.update(counters(115, 5000)))
        assertEquals(15.0, tracker.update(TaskChange("s")))
        assertEquals(25.0, tracker.update(checkNotNull(event(
            """{"generationActive":false,"outputTokens":165,"generationDurationMs":7000}"""
        ))))
    }

    @Test fun legacyCountersRestartAfterRollbackOrUnreliableTiming() {
        val tracker = TurnRateTracker()
        assertNull(tracker.update(counters(0, 0)))
        assertEquals(20.0, tracker.update(counters(20, 1000)))
        assertEquals(20.0, tracker.update(counters(1, 50)))
        assertEquals(10.0, tracker.update(counters(11, 1050)))
        assertEquals(10.0, tracker.update(checkNotNull(event(
            """{"generationReliable":false,"outputTokens":700,"generationDurationMs":2100}"""
        ))))
        assertEquals(10.0, tracker.update(counters(800, 4000)))
        assertEquals(10.0, tracker.update(checkNotNull(event(
            """{"generationReliable":true,"outputTokens":900,"generationDurationMs":5000}"""
        ))))
        assertEquals(22.0, tracker.update(counters(922, 6000)))
    }

    @Test fun measuredRateSurvivesToolCallsAndTakesPrecedenceOverLegacyCounters() {
        val tracker = TurnRateTracker()
        tracker.update(counters(0, 0))
        assertEquals(14.0, tracker.update(counters(14, 1000)))
        val batch = TaskPush.parse("maker:event:batch", JSONObject("""{"sessionId":"s","events":[
            {"sessionId":"s","event":{"type":"status","data":{"isRunning":true,"tokenSpeed":{
                "streaming":true,"rate":80,"measurement":{"latest":{"kind":"request","rate":33.5}}}}}},
            {"sessionId":"s","event":{"type":"status","data":{"isRunning":false},"turnContinuationId":0}},
            {"sessionId":"s","event":{"type":"done","turnContinuationId":1}},
            {"sessionId":"s","event":{"type":"error","turnContinuationId":2}},
            {"sessionId":"s","event":{"type":"tool_use"}},
            {"sessionId":"s","event":{"type":"error","data":{"willRetry":true}}},
            {"sessionId":"s","event":{"type":"error","data":{"isTerminal":false}}},
            {"sessionId":"s","event":{"type":"tool_result"}},
            {"sessionId":"s","event":{"type":"status","turnContinuationId":3,"data":{
                "isRunning":true,"tokenSpeed":{"streaming":false,"rate":0}}}}
        ]}"""))
        assertEquals(4, batch.size)
        batch.forEach { assertEquals(33.5, tracker.update(it)) }
        assertEquals(33.5, tracker.update(counters(180, 2000)))
        assertEquals(33.5, tracker.update(counters(230, 3000)))
        assertEquals(40.0, tracker.update(checkNotNull(event("""{"tokenSpeed":{"rate":40,"streaming":true}}"""))))
        assertNull(tracker.update(checkNotNull(event("""{"isRunning":false}"""))))
        assertNull(tracker.update(counters(20, 1000)))
        assertEquals(30.0, tracker.update(counters(50, 2000)))
        tracker.reset()
        assertNull(tracker.update(counters(100, 3000)))
    }

    @Test fun onlyNonnegativeSafeIntegerContinuationIdsCanSuppressTurnEnd() {
        for (value in listOf("-1", "0.5", "9007199254740992", "null", "true", "\"0\"")) {
            val change = TaskPush.parse("maker:event", JSONObject(
                """{"sessionId":"s","event":{"type":"done","turnContinuationId":$value}}"""
            )).single()
            assertEquals(false, change.running)
        }
        val terminal = TaskPush.parse("maker:event", JSONObject(
            """{"sessionId":"s","event":{"type":"error","data":{"isTerminal":true,"willRetry":true}}}"""
        )).single()
        assertEquals(false, terminal.running)
    }

    @Test fun restoreTimeOnlyForAnActiveTurn() {
        val session = JSONObject("""{"id":"s","activeTurnStartedAt":12000}""")
        assertEquals(12000L, session.task().startedAt)
        assertNull(session.put("lastTurnEndedAt", 13000).task().startedAt)
        assertNull(session.put("activeTurnStartedAt", 14000).put("clearedAt", 15000).task().startedAt)
    }
}
