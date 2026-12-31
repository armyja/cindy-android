package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.Instant

class TaskActionsTest : LocalizedTest() {
    private val time = "2026-12-15T03:04:05.123Z"
    private val marked = "2026-12-15T03:04:06.456Z"
    private val base = JSONObject("""{
        "id":"a", "status":"active", "title":"任务", "lastActivityAt":"$time",
        "userSendAt":"2026-12-14T00:00:00Z", "lastTurnEndedAt":"$time",
        "inboxHandledAt":null, "pinnedAt":null
    }""").task()

    private fun reply() = JSONObject().put("id", "a").put("status", "active")

    private fun rpc(accept: (JSONObject) -> Any?) = TaskRpc { channel, args ->
        assertEquals("local-db:sessions:patch-meta", channel)
        assertEquals(2, args.length())
        assertEquals("a", args.getString(0))
        val patch = args.getJSONObject(1)
        assertEquals(1, patch.length())
        assertFalse(patch.has("status"))
        assertFalse(patch.has("completeInbox"))
        accept(patch)
    }

    @Test fun completionIsIndependentOfTurnEndAndExpiresOnNewActivity() {
        assertTrue(base.completed)
        assertFalse(base.manuallyCompleted)
        val row = reply().put("inboxHandledAt", marked).put("pinnedAt", time)
            .put("lastActivityAt", JSONObject.NULL).put("userSendAt", marked)
        val completed = row.task()
        assertFalse(completed.completed)
        assertTrue(completed.manuallyCompleted)
        assertEquals(Instant.parse(time).toEpochMilli(), completed.pinnedAt)
        assertEquals(Instant.parse(marked).toEpochMilli(), completed.activityAt)
        row.put("lastActivityAt", "2026-12-15T03:04:06.457Z")
        assertFalse(row.task().manuallyCompleted)
    }

    @Test fun pinAndUnpinUseDesktopReceiptAndPreserveOtherFields() = runTest {
        val original = base.copy(buddyId = "bot", needsInput = true)
        val pinned = rpc { patch ->
            Instant.parse(patch.getString("pinnedAt"))
            reply().put("pinnedAt", marked)
        }.changeTask(original, TaskAction.PIN)
        assertEquals(original.copy(pinnedAt = Instant.parse(marked).toEpochMilli()), pinned)
        val unpinned = rpc { patch ->
            assertTrue(patch.has("pinnedAt") && patch.isNull("pinnedAt"))
            reply().put("pinnedAt", JSONObject.NULL)
        }.changeTask(pinned, TaskAction.UNPIN)
        assertEquals(original, unpinned)
    }

    @Test fun completeAndReopenUseDifferentDesktopTimestampsAndNeverArchive() = runTest {
        val completed = rpc { patch ->
            assertEquals(time, patch.getString("inboxHandled"))
            reply().put("lastActivityAt", time).put("inboxHandledAt", marked)
        }.changeTask(base, TaskAction.COMPLETE)
        assertTrue(completed.manuallyCompleted)
        val reopened = rpc { patch ->
            val guard = patch.getJSONObject("inboxHandled")
            assertEquals(1, guard.length())
            assertEquals(marked, guard.getString("reopen"))
            reply().put("inboxHandledAt", JSONObject.NULL)
        }.changeTask(completed, TaskAction.REOPEN)
        assertEquals(base, reopened)
    }

    @Test fun noActivityUsesAnExplicitNullGuard() = runTest {
        val task = reply().put("inboxHandledAt", JSONObject.NULL).task()
        val handled = rpc { patch ->
            assertTrue(patch.has("inboxHandled") && patch.isNull("inboxHandled"))
            reply().put("inboxHandledAt", marked)
        }.changeTask(task, TaskAction.COMPLETE)
        assertTrue(handled.manuallyCompleted)
    }

    @Test fun staleReceiptsMissingFieldsAndFailuresNeverConfirmOrRepeatWrites() = runTest {
        val invalid = listOf(
            reply(),
            reply().put("inboxHandledAt", JSONObject.NULL),
            reply().put("inboxHandledAt", marked).put("id", "other"),
            reply().put("inboxHandledAt", marked).put("status", "archived"),
            reply().put("inboxHandledAt", marked).put("lastActivityAt", marked),
            reply().put("inboxHandledAt", "invalid"),
            LinkError("PRECONDITION_FAILED"), IOException("lost receipt")
        )
        for (value in invalid) {
            var calls = 0
            val remote = rpc {
                calls++
                if (value is IOException) throw value
                value
            }
            val failure = runCatching { remote.changeTask(base, TaskAction.COMPLETE) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(1, calls)
        }
        val remote = rpc { error("a missing completion timestamp cannot be undone") }
        assertTrue(runCatching { remote.changeTask(base, TaskAction.REOPEN) }.exceptionOrNull() is IOException)
    }

    @Test fun missingFieldsAreNotServerAcknowledgementOfRemoval() = runTest {
        val task = base.copy(pinnedAt = 1, inboxHandledAt = Instant.parse(marked).toEpochMilli())
        for (action in listOf(TaskAction.UNPIN, TaskAction.REOPEN)) {
            val remote = rpc { reply() }
            assertTrue(runCatching { remote.changeTask(task, action) }.exceptionOrNull() is IOException)
        }
    }
}
