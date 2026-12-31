package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ToolCallTest : LocalizedTest() {
    private fun row(id: String, role: String, useId: String) = JSONObject()
        .put("sessionId", "s").put("id", id).put("clientId", "persist-$id")
        .put("role", role).put("toolUseId", useId).put("agentMeta", JSONObject())

    private fun use(
        id: String = "u", useId: String = "call", name: String = "Bash",
        command: String = "echo ok", partial: Boolean = false
    ): JSONObject {
        val content = JSONObject().put("toolName", name).put("toolUseId", useId)
            .put("input", JSONObject().put("command", command))
        val message = row(id, "tool_use", useId).put("content", content)
        if (partial) {
            content.put("mobilePayloadProjected", true)
            message.put("mobileToolInputProjection", JSONObject()
                .put("projected", true).put("version", 1).put("summary", "执行命令")
                .put("toolName", name).put("toolUseId", useId).put("toolUseMessageId", id))
        }
        return message
    }

    private fun result(
        id: String = "r", useId: String = "call", text: String = "ok",
        failed: Boolean? = null, partial: Boolean = false
    ): JSONObject {
        val message = row(id, "tool_result", useId).put("content", text)
        val meta = message.getJSONObject("agentMeta")
        if (failed != null) meta.put("toolResultIsError", failed)
        if (partial) meta.put("mobileToolResultProjected", true)
        return message
    }

    private fun nested(row: JSONObject) = row.apply {
        getJSONObject("agentMeta").put("parentUuid", "subagent")
    }

    // Desktop list pages run newest first. Around windows run oldest first.
    private fun api(
        vararg chronological: JSONObject,
        around: (String, Int) -> JSONArray = { _, _ -> error("unexpected detail request") }
    ) = TaskApi { channel, args ->
        assertEquals("s", args.getString(0))
        when (channel) {
            "local-db:messages:list" -> JSONArray(chronological.reversed())
            "local-db:messages:around" -> around(args.getString(1), args.getJSONObject(2).getInt("radius"))
            else -> error("unexpected RPC $channel")
        }
    }

    private suspend fun TaskApi.singleCall(): ToolCall =
        requireNotNull(history("s").messages.single().tool)

    @Test fun interleavedCallsPairByIdWithoutExtraMessagesOrSubagentData() = runBlocking {
        val second = use("u2", "parallel", command = "echo next").apply { remove("toolUseId") }
        val api = api(
            use(), second, nested(use("nested", "hidden")),
            result(text = "command failed", failed = true),
            result("r2", "parallel", "next", failed = false),
            nested(result("nested-result", text = "hidden")),
            result("foreign", text = "hidden").put("sessionId", "other")
        )
        val messages = api.history("s").messages
        assertEquals(2, messages.size)
        val calls = messages.map { requireNotNull(it.tool) }
        assertEquals(listOf("u", "u2"), calls.map { it.rowId })
        assertEquals(listOf("call", "parallel"), calls.map { it.useId })
        assertEquals(listOf("r", "r2"), calls.map { it.result?.rowId })
        assertEquals(listOf("command failed", "next"), calls.map { it.result?.text })
        assertEquals(listOf(true, false), calls.map { it.result?.failed })
        assertEquals("Bash", calls.first().name)
        assertTrue(calls.first().input.orEmpty().contains("echo ok"))
        assertFalse(calls.first().inputPartial)
    }

    @Test fun projectedBodiesLoadOnDemandByDatabaseRowId() = runBlocking {
        val reads = mutableListOf<String>()
        val api = api(use(command = "preview", partial = true), result(text = "preview", partial = true)) { id, radius ->
            reads.add(id)
            assertEquals(0, radius)
            JSONArray().put(when (id) {
                "u" -> use(command = "echo complete")
                "r" -> result(text = "complete", failed = true)
                else -> error("expected row ID")
            })
        }
        val call = api.singleCall()
        assertTrue(reads.isEmpty())
        assertTrue(call.inputPartial)
        assertTrue(requireNotNull(call.result).partial)
        val loaded = api.toolDetails("s", call)
        assertEquals(setOf("u", "r"), reads.toSet())
        assertFalse(loaded.inputPartial)
        assertTrue(loaded.input.orEmpty().contains("echo complete"))
        val output = requireNotNull(loaded.result)
        assertFalse(output.partial)
        assertEquals("complete", output.text)
        assertEquals(true, output.failed)
    }

    @Test fun structuredOutputCanCarryItsOwnUseIdAndUnknownErrorStatus() = runBlocking {
        val body = JSONObject().put("toolUseId", "call").put("text", "structured output")
        val row = result().put("content", body).apply { remove("toolUseId") }
        val output = requireNotNull(api(use(), row).singleCall().result)
        assertTrue(output.text.orEmpty().contains("structured output"))
        assertNull(output.failed)
    }

    @Test fun desktopTruncationIsStillPartialAfterDetailRead() = runBlocking {
        val api = api(use(), result(text = "preview", partial = true)) { _, _ ->
            val limited = result(text = "some more output")
            limited.getJSONObject("agentMeta").put("remoteContentTruncated", true)
            JSONArray().put(limited)
        }
        val preview = api.singleCall()
        val detail = try {
            api.toolDetails("s", preview)
        } catch (_: IOException) {
            preview
        }
        assertTrue(requireNotNull(detail.result).partial)
    }

    @Test fun resultOutsideLoadedPageMustFollowTheUseAnchorAndMatchItsId() = runBlocking {
        val api = api(use()) { id, radius ->
            assertEquals("u", id)
            assertTrue(radius > 0)
            JSONArray().put(result("older", text = "old")).put(use())
                .put(result("other", "unrelated", "different"))
                .put(result("r", text = "new"))
                .put(nested(result("nested", text = "hidden")))
                .put(result("foreign", text = "foreign").put("sessionId", "other"))
        }
        val call = requireNotNull(api.history("s", before = "next-page").messages.single().tool)
        assertNull(call.result)
        val output = requireNotNull(api.toolDetails("s", call).result)
        assertEquals("r", output.rowId)
        assertEquals("new", output.text)
    }

    private suspend fun assertNoForeignBody(api: TaskApi) {
        val call = api.singleCall()
        val loaded = try {
            api.toolDetails("s", call)
        } catch (_: IOException) {
            return
        }
        assertEquals(call.rowId, loaded.rowId)
        assertEquals(call.useId, loaded.useId)
        assertEquals(call.name, loaded.name)
        assertFalse(loaded.input.orEmpty().contains("foreign"))
        assertFalse(loaded.result?.text.orEmpty().contains("foreign"))
    }

    @Test fun projectedInputRejectsMismatchedIdentityOrNestedRows() = runBlocking {
        val candidates = listOf(
            use(command = "foreign").put("sessionId", "other"),
            use(id = "other", command = "foreign"),
            use(useId = "other", command = "foreign"),
            use(name = "Other", command = "foreign"),
            use(command = "foreign").put("role", "assistant"),
            nested(use(command = "foreign"))
        )
        for (candidate in candidates) {
            assertNoForeignBody(api(use(partial = true), result()) { _, _ -> JSONArray().put(candidate) })
        }
    }

    @Test fun projectedResultRejectsMismatchedIdentityOrNestedRows() = runBlocking {
        val candidates = listOf(
            result(text = "foreign").put("sessionId", "other"),
            result(id = "other", text = "foreign"),
            result(useId = "other", text = "foreign"),
            result(text = "foreign").put("role", "assistant"),
            nested(result(text = "foreign"))
        )
        for (candidate in candidates) {
            assertNoForeignBody(api(use(), result(partial = true)) { _, _ -> JSONArray().put(candidate) })
        }
    }

    @Test fun missingResultRequiresTheOriginalAnchorAndRejectsEarlierRows() = runBlocking {
        val foreign = result(text = "foreign")
        val windows = listOf(
            JSONArray().put(foreign),
            JSONArray().put(foreign).put(use()),
            JSONArray().put(use().put("sessionId", "other")).put(foreign),
            JSONArray().put(use(id = "other")).put(foreign),
            JSONArray().put(use(useId = "other")).put(foreign),
            JSONArray().put(use(name = "Other")).put(foreign),
            JSONArray().put(nested(use())).put(foreign)
        )
        for (window in windows) assertNoForeignBody(api(use()) { _, _ -> window })
    }
}
