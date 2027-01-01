package dev.armyja.cindylite.tasks

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskContextPatchTest {
    private val task = Task("s", "Task", null, "codex", "model", 1L, true, "preview",
        contextTokens = 160_000, contextWindow = 200_000)

    private fun patch(values: String) = TaskPush.parse("local-db:sessions:patched",
        JSONObject("""{"sessionId":"s","patch":$values}""")).single()

    private fun status(data: String, source: String = "codex") = TaskPush.parse("maker:event",
        JSONObject("""{"sessionId":"s","event":{"type":"status","source":"$source","data":$data}}""")).single()

    @Test fun liveStatusUpdatesDuringToolsAndCompactionCanLowerTheReading() {
        assertEquals(80, task.contextPercent)
        val change = status("""{"isRunning":true,"status":"Tool","contextTokens":173000,
            "contextWindow":200000,"tokenUsage":994000,"tokenSpeed":{"rate":17}}""")
        assertFalse(change.refresh)
        assertEquals(17.0, change.tokenRate)
        val live = task.withContextPatch(change)
        assertEquals(87, live.contextPercent)
        val compact = status("""{"isRunning":true,"contextTokens":61000,"contextWindow":0}""")
        assertEquals(task.copy(contextTokens = 61_000), live.withContextPatch(compact))
        val end = status("""{"status":"Done","isRunning":false,"contextTokens":63000}""")
        assertTrue(end.refresh)
        assertEquals(32, live.withContextPatch(end).contextPercent)
    }

    @Test fun usageOnlyChangesSkipHistoryReadsAndMixedChangesStillRefresh() {
        val onlyWindow = patch("""{"contextWindow":400000,"totalTokenUsage":3000000,"totalMoney":5}""")
        assertFalse(onlyWindow.refresh)
        assertEquals(40, task.withContextPatch(onlyWindow).contextPercent)
        val mixed = patch("""{"contextTokens":40000,"title":"New title"}""")
        assertTrue(mixed.refresh)
        assertEquals(20, task.withContextPatch(mixed).contextPercent)
        assertTrue(patch("{}").refresh)
        assertTrue(patch("null").refresh)
        assertSame(task, task.withContextPatch(mixed.copy(sessionId = "different")))
        assertSame(task, task.withContextPatch(patch("""{"contextTokens":160000}""")))
    }

    @Test fun explicitClearsAndMissingFieldsAreDistinct() {
        val cleared = task.withContextPatch(patch("""{"contextWindow":null}"""))
        assertNull(cleared.contextPercent)
        assertEquals(task.copy(contextWindow = null), cleared)
        val reset = task.withContextPatch(patch("""{"contextTokens":null}"""))
        assertEquals(task.copy(contextTokens = null), reset)
        assertEquals(0, reset.withContextPatch(patch("""{"contextTokens":0}""")).contextPercent)
    }

    @Test fun ignoresCumulativeUsagePlaceholdersAndInvalidReports() {
        val usage = patch("""{"totalTokenUsage":250000,"totalCostUsd":0.5,"totalCostUsdIsApproximate":true}""")
        assertFalse(usage.refresh)
        assertNull(usage.context)
        assertNull(status("""{"isRunning":true,"outputTokens":12345,"tokenUsage":97023}""").context)
        assertNull(status("""{"isRunning":true,"contextTokens":0,"contextWindow":200000}""").context)
        assertNull(status("""{"isRunning":true,"skipTurnReset":true,"contextTokens":88000}""").context)
        assertNull(status("""{"isRunning":false,"status":"Cancelled","contextTokens":88000}""").context)
        for (value in listOf("-1", "0.5", "true", "\"80\"", "9007199254740992")) {
            assertNull(patch("""{"contextTokens":$value,"contextWindow":50000}""").context)
            assertNull(patch("""{"contextTokens":10000,"contextWindow":$value}""").context)
            assertNull(status("""{"isRunning":true,"contextTokens":$value}""").context)
            assertNull(status("""{"isRunning":true,"contextTokens":10000,"contextWindow":$value}""").context)
            assertNull(JSONObject("""{"id":"s","title":"Task","contextTokens":$value}""").task().contextTokens)
        }
    }

    @Test fun anExplicitSnapshotCanResetTheReadingEvenWithoutAnEngineName() {
        val reset = TaskPush.parse("maker:event", JSONObject("""{"sessionId":"s",
            "event":{"type":"status","data":{"contextSnapshotAuthoritative":true,
                "contextTokens":0,"contextWindow":200000,"isRunning":true}}}""")).single()
        assertEquals(0, task.withContextPatch(reset).contextPercent)
    }

    @Test fun piRequiresAnAuthoritativeSnapshotForZeroAfterCompaction() {
        val warm = status("""{"status":"Done","isRunning":false,"contextTokens":0,"contextWindow":200000}""", "pi")
        assertNull(warm.context)
        val reset = status("""{"isRunning":true,"contextTokens":0,"contextWindow":200000,
            "contextSnapshotAuthoritative":true}""", "pi")
        assertEquals(0, task.withContextPatch(reset).contextPercent)
    }

    @Test fun onlyForegroundRootStatusInSameSessionAppliesToBatch() {
        val changes = TaskPush.parse("maker:event:batch", JSONObject("""{"sessionId":"s","events":[
            {"sessionId":"other","event":{"type":"status","data":{"isRunning":true,"contextTokens":11}}},
            {"sessionId":"s","event":{"type":"status","turnScope":"background","data":{"isRunning":true,"contextTokens":22}}},
            {"sessionId":"s","event":{"type":"status","agentMeta":{"parentUuid":"other"},"data":{"isRunning":true,"contextTokens":33}}},
            {"sessionId":"s","event":{"type":"status","turnContinuationId":0,"data":{"isRunning":false,"status":"Done","contextTokens":44}}},
            {"sessionId":"s","event":{"type":"status","hostTurn":{"runtime":"r","seq":8},"data":{"isRunning":true,"contextTokens":78000}}}
        ]}"""))
        assertEquals(HostTurn("r", 8), changes.single().hostTurn)
        assertEquals(39, task.withContextPatch(changes.single()).contextPercent)
    }
}
