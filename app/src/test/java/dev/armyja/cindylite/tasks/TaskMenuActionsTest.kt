package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskMenuActionsTest : LocalizedTest() {
    @Test fun messageLinkPointsAtTheOriginalMessageOnItsDevice() {
        val id = "draft/对象?+&message=other"
        val link = requireNotNull(taskLink("session", "work+pc", id))
        assertEquals(TaskReference("session", "work+pc", messageId = id), parseTaskReference(link))
        for (bad in listOf("", " ", "..", "id\n", "a".repeat(8192))) {
            assertNull(taskLink("session", "work+pc", bad))
        }
    }

    private fun row(status: String = "active") = JSONObject().put("id", "s")
        .put("status", status).put("title", "Task").put("source", "desktop").put("lastActivityAt", 9)

    private val task = row().task()

    private inner class Remote(val current: JSONObject = row()) : TaskRpc {
        val patches = mutableListOf<JSONObject>()
        var reads = 0
        var confirmations = 0
        var patch: (JSONObject) -> Any? = { row(it.getString("status")) }
        var status: () -> Any? = { error("Unexpected deletion probe") }

        override suspend fun invoke(channel: String, args: JSONArray): Any? {
            assertEquals("s", args.getString(0))
            assertEquals(if (channel == "local-db:sessions:patch-meta") 2 else 1, args.length())
            return when (channel) {
                "local-db:sessions:get" -> { reads++; current }
                "local-db:sessions:patch-meta" -> {
                    assertEquals(1, reads)
                    patches.add(args.getJSONObject(1))
                    patch(patches.single())
                }
                "local-db:sessions:delete-status:v1" -> { confirmations++; status() }
                else -> error("Unexpected channel $channel")
            }
        }
    }

    @Test fun archiveRestoreAndDeleteOnlyPatchTheStatusOfTheSelectedTask() = runTest {
        for ((before, action, after) in listOf(
            Triple("active", TaskMenuAction.ARCHIVE, "archived"),
            Triple("archived", TaskMenuAction.RESTORE, "active"),
            Triple("active", TaskMenuAction.DELETE, "deleted"),
            Triple("archived", TaskMenuAction.DELETE, "deleted")
        )) {
            val remote = Remote(row(before))
            remote.applyTaskMenu(row(before).task(), action)
            val patch = remote.patches.single()
            assertEquals(1, patch.length())
            assertEquals(after, patch.getString("status"))
            assertEquals(0, remote.confirmations)
        }
    }

    @Test fun promotedFollowupUsesTheIndependentTaskGuardWithoutWeakerFallback() = runTest {
        val remote = Remote(row().put("source", "side-chat").put("sideChatPromoted", true))
        remote.patch = { throw LinkError("INVALID_PARAMS") }
        val error = runCatching { remote.applyTaskMenu(task, TaskMenuAction.DELETE) }.exceptionOrNull()
        assertTrue(error is LinkError)
        val patch = remote.patches.single()
        assertEquals(2, patch.length())
        assertEquals("deleted", patch.getString("status"))
        assertEquals("task", patch.getString("deleteTarget"))
    }

    @Test fun privateOrChangedTasksAreNeverDeleted() = runTest {
        for (current in listOf(
            row().put("id", "other"), row("deleted"), row("archived"), row().put("title", "New"),
            row().put("source", JSONObject.NULL), row().put("status", JSONObject.NULL),
            row().put("hiddenAt", 4), row().put("source", "review"), row().put("orcaRole", "worker"),
            row().put("companion", JSONObject().put("role", "home")), row().put("source", "bot"),
            row().put("source", "side-chat"), row().put("sideChatClosePending", true),
            row().put("activeTurnStartedAt", 11), row().put("lastActivityAt", 11), row().put("clearedAt", 10)
        )) {
            val remote = Remote(current)
            val error = runCatching { remote.applyTaskMenu(task, TaskMenuAction.DELETE) }.exceptionOrNull()
            assertTrue(current.toString(), error is IOException)
            assertTrue(remote.patches.isEmpty())
        }
    }

    @Test fun staleArchiveAndRestoreRequestsAreRejected() = runTest {
        for ((current, action) in listOf(
            row("archived") to TaskMenuAction.ARCHIVE,
            row().put("activeTurnStartedAt", 12) to TaskMenuAction.ARCHIVE,
            row() to TaskMenuAction.RESTORE
        )) {
            val remote = Remote(current)
            val error = runCatching { remote.applyTaskMenu(task, action) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(remote.patches.isEmpty())
        }
    }

    @Test fun archiveRequiresAnExplicitReceiptAndNeverRetries() = runTest {
        for (response in listOf(null, row(), row("archived").put("id", "other"),
            row("archived").put("ok", false), LinkError("TIMEOUT"))) {
            val remote = Remote()
            remote.patch = { if (response is IOException) throw response else response }
            assertTrue(runCatching { remote.applyTaskMenu(task, TaskMenuAction.ARCHIVE) }
                .exceptionOrNull() is IOException)
            assertEquals(1, remote.patches.size)
        }
    }

    @Test fun ambiguousDeleteUsesReadOnlyProofAndDoesNotRetryTheWrite() = runTest {
        for (proof in listOf(null, row("archived"), row("deleted").put("id", "other"),
            row("deleted").put("ok", false), row("deleted"))) {
            val remote = Remote()
            remote.patch = { throw LinkError("TIMEOUT") }
            remote.status = { proof }
            val result = runCatching { remote.applyTaskMenu(task, TaskMenuAction.DELETE) }
            val confirmed = proof?.string("id") == "s" && proof.string("status") == "deleted" && !proof.has("ok")
            assertEquals(confirmed, result.isSuccess)
            assertEquals(1, remote.patches.size)
            assertEquals(1, remote.confirmations)
        }
        val remote = Remote()
        remote.patch = { null }
        remote.status = { JSONObject().put("id", "s").put("status", "deleted") }
        remote.applyTaskMenu(task, TaskMenuAction.DELETE)
        assertEquals(1, remote.patches.size)
        assertEquals(1, remote.confirmations)
    }

    @Test fun cancellationOrLostPermissionStopsAllFurtherRequests() = runTest {
        for (failure in listOf(LoginRequired(), CancellationException(), LinkError("ACCESS_REVOKED"),
            LinkError("PERMISSION_DENIED"), LinkError("PRECONDITION_FAILED"))) {
            val remote = Remote()
            remote.patch = { throw failure }
            assertSame(failure, runCatching { remote.applyTaskMenu(task, TaskMenuAction.DELETE) }.exceptionOrNull())
            assertEquals(1, remote.patches.size)
            assertEquals(0, remote.confirmations)
        }
    }

    @Test fun officialTaskLinkKeepsDeviceAndEscapesMarkdownPunctuation() {
        val id = "s/.!'()* ~%+"
        val device = "电脑&device=wrong"
        val expected = "cindy://session/s%2F%2E%21%27%28%29%2A%20~%25%2B?device=%E7%94%B5%E8%84%91%26device%3Dwrong"
        assertEquals(expected, taskLink(id, device))
        assertEquals(TaskReference(id, device), parseTaskReference(expected))
        for (invalid in listOf("", " ", "..", "s\n", "a\u202eb", "a".repeat(8192))) {
            assertNull(taskLink(invalid, "pc"))
            assertNull(taskLink("s", invalid))
        }
    }
}
