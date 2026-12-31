package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class MessageRevisionsTest : LocalizedTest() {
    private fun session(id: String = "task") = JSONObject().put("id", id)
        .put("source", "desktop").put("status", "active").put("agentKind", "codex").put("model", "m")
    private fun forked() = session("child").put("parentSessionId", "task").put("forkedAtMessageId", "client")
    private fun stored() = JSONObject().put("id", "db-row").put("role", "user")
        .put("sessionId", "task").put("clientId", "client").put("createdAt", 1000)
        .put("content", JSONObject().put("text", "原始 text").put("files", JSONArray()))
    private fun idle() = JSONObject().put("sessionId", "task").put("turnInProgress", false)
        .put("pendingQueue", JSONArray())
    private val task = session().task()
    private val input = checkNotNull(stored().message())

    private fun api(
        row: JSONObject = stored(), current: JSONObject = session(),
        preview: JSONObject = JSONObject().put("canRewind", true), queue: JSONObject = idle(),
        write: (String, JSONArray) -> Any? = { name, _ -> error("Unexpected write to $name") }
    ) = TaskApi { channel, args ->
        when (channel) {
            "local-db:sessions:get" -> current
            "local-db:messages:around" -> {
                assertEquals("task", args.getString(0))
                assertEquals("db-row", args.getString(1))
                assertEquals(0, args.getJSONObject(2).getInt("radius"))
                JSONArray().put(row)
            }
            "maker:rewind:preview" -> {
                assertEquals("task", args.getString(0))
                assertEquals("client", args.getString(1))
                preview
            }
            "maker:input:get-projection" -> queue
            else -> write(channel, args)
        }
    }

    private suspend fun rejected(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected an unsafe operation to fail")
        } catch (_: IOException) { }
    }

    @Test fun onlyStoredOwnerTextIsEditable() {
        assertTrue(input.canFork && input.canEdit)
        val desktop = JSONObject().put("origin", JSONObject().put("kind", "desktop"))
        assertTrue(stored().put("agentMeta", desktop).message()!!.canEdit)
        assertFalse(stored().put("clientId", "plugin-task:test").message()!!.canFork)
        for (field in listOf("files", "images", "sessionReferences", "slashCommandRanges")) {
            val rich = stored().also { it.getJSONObject("content").put(field, JSONArray().put(JSONObject())) }
            assertTrue(rich.message()!!.canFork)
            assertFalse(rich.message()!!.canEdit)
        }
        for (field in listOf("imSource", "hookSource", "sourcePlugin", "sharedTaskAuthor",
            "systemCardType", "queuedBatchHeadClientId")) {
            val row = stored().put("agentMeta", JSONObject().put(field, JSONObject()))
            assertFalse(row.message()!!.canFork)
        }
        for (kind in listOf("scheduler", "session", "orca")) {
            val meta = JSONObject().put("origin", JSONObject().put("kind", kind))
            assertFalse(stored().put("agentMeta", meta).message()!!.canFork)
        }
        assertFalse(stored().put("agentMeta", JSONObject().put("remoteContentTruncated", true)).message()!!.canFork)
        assertFalse(stored().put("clientId", "").message()!!.canFork)
        assertFalse(stored().put("role", "assistant").message()!!.canFork)
        assertFalse(Message("pending/client", "user", "x", 1000, "client").canEdit)
    }

    @Test fun changedTargetOrPrivateSessionNeverWrites() = runTest {
        for (row in listOf(stored().put("id", "wrong"), stored().put("clientId", "other"),
            stored().put("sessionId", "other"), stored().put("content", "replacement"),
            stored().put("agentMeta", JSONObject().put("parentUuid", "parent")))) {
            rejected { api(row).forkMessage(task, input) }
            rejected { api(row).rewindMessage(task, input) }
        }
        for (current in listOf(session().put("status", "archived"), session().put("orcaRole", "worker"),
            session().put("companion", JSONObject().put("role", "home")), session().put("clearedAt", 3000))) {
            rejected { api(current = current).forkMessage(task, input) }
            rejected { api(current = current).rewindMessage(task, input) }
        }
    }

    @Test fun forkUsesClientIdAndRecoversByStatusWithoutRepeatingCreate() = runTest {
        var id: String? = null
        val actions = mutableListOf<String>()
        val service = api { channel, args ->
            assertEquals("maker:fork", channel)
            val request = args.getJSONObject(0)
            val action = request.getString("action")
            actions.add(action)
            when (action) {
                "capabilities" -> JSONObject().put("forkRequestVersion", 1)
                "create" -> {
                    id = request.getString("requestId")
                    assertEquals("task", request.getString("sourceSessionId"))
                    assertEquals("client", request.getString("messageClientId"))
                    assertFalse(request.has("target"))
                    throw LinkError("TIMEOUT")
                }
                "status" -> {
                    assertEquals(id, request.getString("requestId"))
                    if (actions.size == 3) JSONObject().put("state", "pending")
                    else JSONObject().put("state", "complete").put("session", forked())
                }
                else -> error(action)
            }
        }
        rejected { service.forkMessage(task, input) }
        assertEquals("child", service.forkMessage(task, input).id)
        assertEquals(listOf("capabilities", "create", "status", "status"), actions)
    }

    @Test fun legacyForkRejectsAnUnrelatedChild() = runTest {
        for (child in listOf(forked(), forked().put("parentSessionId", "other"),
            forked().put("forkedAtMessageId", "db-row"), forked().put("id", "task"))) {
            val service = api { _, args ->
                if (args.optJSONObject(0) != null) throw LinkError("INVALID_PARAMS")
                assertEquals("task", args.getString(0))
                assertEquals("client", args.getString(1))
                child
            }
            if (child.toString() == forked().toString()) assertEquals("child", service.forkMessage(task, input).id)
            else rejected { service.forkMessage(task, input) }
        }
    }

    @Test fun rewindAlwaysRequiresLatestAndNeverRestoresFilesOrResends() = runTest {
        val preview = JSONObject().put("canRewind", true).put("filesChanged", JSONArray().put("project.txt"))
        var commits = 0
        val saved = api(preview = preview) { channel, args ->
            assertEquals("maker:rewind:commit", channel)
            commits++
            assertEquals("task", args.getString(0))
            assertEquals("client", args.getString(1))
            val opts = args.getJSONObject(2)
            assertTrue(opts.getBoolean("requireLatestUser"))
            assertFalse(opts.getBoolean("allowFileRestore"))
            assertFalse(opts.has("confirmedBatchClientIds"))
            session()
        }.rewindMessage(task, input)
        assertEquals(task.id, saved.id)
        assertEquals(1, commits)
    }

    @Test fun unsafePreviewRunningAndQueuesBlockCommit() = runTest {
        for (preview in listOf(JSONObject(), JSONObject().put("canRewind", false),
            JSONObject().put("canRewind", true).put("clientId", "other"),
            JSONObject().put("canRewind", true).put("queuedBatchMessages", JSONArray().put(JSONObject())))) {
            rejected { api(preview = preview).rewindMessage(task, input) }
        }
        for (queue in listOf(JSONObject(), idle().put("sessionId", "other"), idle().put("turnInProgress", true),
            idle().put("pendingQueue", JSONArray().put(JSONObject())), idle().put("queuePaused", true),
            idle().put("dispatchedInput", JSONObject().put("clientId", "running")))) {
            rejected { api(queue = queue).rewindMessage(task, input) }
        }
        rejected { api(current = session().put("activeTurnStartedAt", 1200)).rewindMessage(task, input) }
    }

    @Test fun commitDenialOrUnclearReceiptNeverRetries() = runTest {
        for (result in listOf(null, session("other"), session().put("accepted", false), LinkError("TIMEOUT"),
            LinkError("REWIND_TARGET_NOT_LATEST"))) {
            var count = 0
            val service = api { _, _ ->
                count++
                if (result is LinkError) throw result
                result
            }
            rejected { service.rewindMessage(task, input) }
            assertEquals(1, count)
        }
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotRecoveredAsAnotherRequest() = runTest {
        api { _, _ -> throw CancellationException() }.forkMessage(task, input)
        Unit
    }
}
