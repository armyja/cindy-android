package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TaskReadReceiptTest {
    @Test fun completionRevisionComesFromSnapshotOrLiveEventAndStaysOpaque() {
        val row = JSONObject().put("completionToken", "live:13")
        assertEquals("live:13", row.taskCompletionToken())
        row.put("activityCompletionToken", "manual:abc-123")
        assertEquals("manual:abc-123", row.taskCompletionToken())
        assertEquals("x".repeat(128), JSONObject().put("completionToken", "x".repeat(128)).taskCompletionToken())
        for (bad in listOf("", " ", "abc\n", "x".repeat(129), true, 7, JSONObject.NULL)) {
            assertNull(JSONObject().put("completionToken", bad).taskCompletionToken())
        }
    }

    @Test fun completedTasksIncludeTheRevisionWhileLegacyAndErrorReceiptsOmitIt() = runTest {
        val sent = mutableListOf<String>()
        val rpc = TaskRpc { channel, args ->
            assertEquals("notification:clear-session-attention", channel)
            sent.add(args.toString())
            null
        }
        assertTrue(rpc.markTaskRead("task", "completed", "manual:xyz") { true })
        assertTrue(rpc.markTaskRead("older-task", "completed") { true })
        assertTrue(rpc.markTaskRead("failed", "error", "unrelated:42") { true })
        assertEquals(listOf(
            """["task","explicit","manual:xyz"]""",
            """["older-task","explicit"]""",
            """["failed","explicit"]""",
        ), sent)
    }

    @Test fun aScheduleReceiptTargetsOnlyOneRun() = runTest {
        var calls = 0
        val rpc = TaskRpc { channel, args ->
            calls++
            assertEquals("maker:schedule:mark-run-read", channel)
            assertEquals("""["run-1"]""", args.toString())
            JSONObject.NULL
        }
        assertTrue(rpc.markScheduleRunRead("run-1") { true })
        assertEquals(1, calls)
    }

    @Test fun invalidTargetsNonterminalActivityAndStaleViewsSendNothing() = runTest {
        val rpc = TaskRpc { _, _ -> error("unexpected write") }
        for (id in listOf("", " ", "other\n", "x".repeat(513))) {
            assertFalse(rpc.markTaskRead(id, "completed") { true })
            assertFalse(rpc.markScheduleRunRead(id) { true })
        }
        assertFalse(rpc.markScheduleRunRead("x".repeat(257)) { true })
        for (token in listOf("", " ", "x\u0000", "x".repeat(129))) {
            assertFalse(rpc.markTaskRead("a", "completed", token) { true })
        }
        for (phase in listOf("needs-interaction", "running", "idle", "unknown", "")) {
            assertFalse(rpc.markTaskRead("a", phase) { true })
        }
        assertFalse(rpc.markTaskRead("a", "completed") { false })
        assertFalse(rpc.markScheduleRunRead("run") { false })
    }

    @Test fun changedOwnerOrNewActivityWhileAwaitingResponsePreventsLocalConfirmation() = runTest {
        var active = true
        val rpc = TaskRpc { _, _ ->
            active = false
            null
        }
        assertFalse(rpc.markTaskRead("a", "completed", "epoch:2") { active })
        active = true
        assertFalse(rpc.markScheduleRunRead("run") { active })
        for (bad in listOf(false, "error", JSONObject().put("ok", false))) {
            val unexpected = TaskRpc { _, _ -> bad }
            assertFalse(unexpected.markTaskRead("a", "error") { true })
            assertFalse(unexpected.markScheduleRunRead("run") { true })
        }
    }

    @Test fun lostReceiptAndCancellationPropagateWithoutRetrying() = runTest {
        for (failure in listOf(IOException(), CancellationException())) {
            var calls = 0
            val rpc = TaskRpc { _, _ -> calls++; throw failure }
            assertSame(failure, runCatching { rpc.markTaskRead("a", "completed") { true } }.exceptionOrNull())
            assertSame(failure, runCatching { rpc.markScheduleRunRead("r") { true } }.exceptionOrNull())
            assertEquals(2, calls)
        }
    }
}
