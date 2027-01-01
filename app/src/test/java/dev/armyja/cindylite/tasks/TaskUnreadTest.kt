package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskUnreadTest : LocalizedTest() {
    private val task = Task("task", "Plan", null, "codex", "model", 20, false, "Ready")
    private val result = Attention(task.id, "Done", "completed")
    private val unread = UnreadRuns(listOf("run"))

    @Test fun completionRequiresAnUnreadSignalIndependentOfManualInboxCompletion() {
        val finished = JSONObject("""{"id":"task","lastTurnEndedAt":20,"userSendAt":10,"updatedAt":30}""").task()
        assertTrue(finished.completed)
        assertFalse(finished.hasUnreadResult(null))
        assertFalse(finished.hasUnreadResult(result.copy(taskId = "another")))
        assertTrue(finished.hasUnreadResult(result))
        assertTrue(task.hasUnreadResult(result))
        val handled = finished.copy(inboxHandledAt = 15)
        assertTrue(handled.manuallyCompleted)
        assertTrue(handled.hasUnreadResult(result))
        assertFalse(handled.hasUnreadResult(null))
        assertTrue(handled.hasUnreadResult(null, unread))
        assertFalse(handled.hasUnreadResult(null, UnreadRuns(emptyList())))
    }

    @Test fun pendingInputAndErrorsOutrankGreenWithoutDependingOnReadState() {
        for (kind in listOf("needs-interaction", "error")) {
            val alert = Attention(task.id, "", kind)
            assertTrue(task.requiresAttention(alert))
            assertFalse(task.hasUnreadResult(alert, unread))
            assertFalse(task.hasUnreadResult(alert))
        }
        val waiting = task.copy(needsInput = true)
        assertTrue(waiting.requiresAttention(result))
        assertTrue(waiting.requiresAttention(null))
        assertFalse(waiting.hasUnreadResult(result, unread))
        assertFalse(task.copy(running = true).hasUnreadResult(result, unread))
        assertFalse(task.copy(archived = true).hasUnreadResult(result, unread))
        assertFalse(task.hasUnreadResult(result, UnreadRuns(listOf("a", "b"), hasFailure = true)))
        assertFalse(task.requiresAttention(result))
        assertTrue(task.isPending(result, null))
        assertTrue(waiting.isPending(null, null))
    }

    private fun row(
        id: String, status: String = "success", at: Long = 10, session: String? = "task", schedule: String = "daily"
    ) = JSONObject().put("runId", id).put("sessionId", session).put("scheduleId", schedule)
        .put("scheduleName", "Daily").put("status", status).put("firedAt", at)

    @Test fun oneCompactRequestPerHostKeepsOnlyDistinctUnreadTerminalIds() = runTest {
        val rows = JSONArray().put(row("latest", at = 30)).put(row("latest", at = 30))
            .put(row("first").put("readAt", JSONObject.NULL))
            .put(row("old").put("readAt", 11)).put(row("else").put("readAt", "2026-12-12T00:00:00Z"))
            .put(row("failed", "failed", 40, "other")).put(row("interrupted", "interrupted", 35, "other"))
        for (status in listOf("aborted", "running", "skipped", "unknown")) rows.put(row(status, status))
        val replies = JSONObject().put("runs", rows)
        var calls = 0
        val rpc = TaskRpc { channel, args ->
            calls++
            assertEquals("maker:schedule:list-sidebar-index-runs", channel)
            assertEquals(1, args.length())
            assertEquals(1, args.getJSONObject(0).length())
            assertEquals(true, args.getJSONObject(0).get("compact"))
            replies
        }
        val results = rpc.unreadRunsBySession()
        assertEquals(1, calls)
        assertEquals(mapOf(
            "task" to UnreadRuns(listOf("latest", "first")),
            "other" to UnreadRuns(listOf("failed", "interrupted"), true)
        ), results)
        assertFalse(results.toString().contains("latest"))
    }

    @Test fun laterSuccessCanBeReadElsewhereAndClearsOnlyPreviousFailuresOfThatSchedule() {
        val rows = JSONArray().put(row("first", "failed", 5)).put(row("a", "interrupted"))
            .put(row("b").put("readAt", 11)).put(row("c", "failed")).put(row("older", "failed", 1, schedule = "weekly"))
            .put(row("recovered", "failed", 12).put("failureRecovered", true))
            .put(row("quiet", "failed", 13).put("preRunTransientQuiet", true))
            .put(row("silent", "failed", 14).put("preRunHookResult", JSONObject().put("transientQuiet", true)))
        assertEquals(mapOf("task" to UnreadRuns(listOf("c", "older"), true)), unreadScheduleRuns(rows))
    }

    @Test fun missingReboundAndConflictingSessionIdsNeverProduceReceiptsForAnotherTask() {
        val rows = JSONArray().put(row("unbound", session = null)).put(row("wrong", session = "former"))
            .put(row("conflict")).put(row("conflict", session = "different", schedule = "weekly"))
            .put(row("current")).put(row("invalid\n")).put(row(" ")).put(row("x".repeat(257)))
        assertEquals(mapOf("task" to UnreadRuns(listOf("current"))), unreadScheduleRuns(rows, mapOf("daily" to "task")))
        assertTrue(validUnreadRunId("x".repeat(256)))
        assertFalse(validUnreadRunId(" id"))
        assertFalse(validUnreadRunId("id\u0000test"))
    }

    @Test fun emptyIndexIsAuthoritativeAndFailuresArePropagated() = runTest {
        assertTrue(TaskRpc { _, _ -> JSONObject().put("runs", JSONArray()) }.unreadRunsBySession().isEmpty())
        val failure = IOException("unreachable")
        val error = runCatching { TaskRpc { _, _ -> throw failure }.unreadRunsBySession() }.exceptionOrNull()
        assertSame(failure, error)
        assertTrue(runCatching { TaskRpc { _, _ -> JSONObject() }.unreadRunsBySession() }.exceptionOrNull() is IOException)
    }
}
