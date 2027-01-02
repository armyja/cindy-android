package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.catalogue
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecentToolPreviewTest : LocalizedTest() {
    private fun workPayload(
        session: String = "s1",
        key: String = "g1",
        firstId: String = "f1",
        lastId: String = "l1",
        revision: String = "r2",
        lines: JSONArray,
        streaming: Boolean = true,
        liveIds: List<String> = emptyList()
    ): WorkPatch {
        val summary = JSONObject()
            .put("key", key)
            .put("firstMessageId", firstId)
            .put("lastMessageId", lastId)
            .put("startedAtMs", 10L)
            .put("endedAtMs", if (streaming) 0L else 20L)
            .put("isStreaming", streaming)
            .put("toolCount", 1)
            .put("revision", revision)
            .put("lines", lines)
        if (liveIds.isNotEmpty()) summary.put("liveMessageIds", JSONArray(liveIds))
        val payload = JSONObject()
            .put("version", 1)
            .put("baseRevision", "r1")
            .put("item", JSONObject().put("type", "work").put("key", key).put("summary", summary))
        return requireNotNull(payload.workPatch(session))
    }

    @Test fun genericToolFallbackUnifiesDescriptorMissingLiveCallAndHistoryPreview() {
        val status = JSONObject("""{"kind":"generic","toolName":"get_status"}""")
        assertEquals("调用 get_status", workToolLabel("get_status", status))
        assertEquals("调用 get_status", workLineLabel("get_status", null))
        assertEquals("调用 get_status", ToolCall("r1", "u1", "get_status", null).label().action)
        assertEquals("调用 get_status", HistoryWork(
            "s1", "g1", "f1", "l1", 10L, 0L, true, 1, "r1",
            null, null, emptyList(), null, lastToolName = "get_status", lastToolLabel = null
        ).previewTextOrDirect())
        assertEquals(ToolLabel(ToolKind.OTHER, "调用工具"), genericToolLabel("unknown_tool"))

        try {
            catalogue = loadLanguage("en", "values-en")
            assertEquals("Use get_status", workToolLabel("get_status", status))
            assertEquals("Use get_status", workLineLabel("get_status", null))
            assertEquals("Use get_status", ToolCall("r1", "u1", "get_status", null).label().action)
        } finally {
            catalogue = chinese
        }

        val withExplicit = JSONObject("""{"kind":"generic","toolName":"get_status","toolSummary":"检查状态"}""")
        assertEquals("检查状态", workToolLabel("get_status", withExplicit))
        assertEquals("检查状态", workLineLabel("get_status", withExplicit, "查看服务状态"))
        assertEquals("查看服务状态", workLineLabel("get_status", status, "查看服务状态"))
        assertEquals("检查状态", ToolCall("r1", "u1", "get_status", null, toolSummary = "检查状态").label().action)

        // Unsafe, sensitive (including private/internal/hidden), path-like, URL, spaced, truncated,
        // or reserved names never surface.
        for (bad in listOf(
            "private",
            "private_tool",
            "internal",
            "hidden_state",
            "secret_token_tool",
            "api_key_read",
            "../../etc/passwd",
            "https://example.invalid/x",
            "unmapped private output",
            "get_status…",
            "mcp:foo:bar"
        )) {
            assertNull(bad, safeGenericToolName(bad))
            assertNull(bad, workToolLabel(bad, JSONObject().put("kind", "generic").put("toolName", bad)))
            assertNull(bad, workLineLabel(bad, null))
        }
    }

    @Test fun genericNameNeverOverwritesRicherMatchedSummary() {
        val cache = TaskPreviews()
        val key = RecentHistory.Key("owner", "host", "s1")
        val task = Task("s1", "Demo", null, "codex", "m", 40L, true, "")

        val rich = ToolCall("p1", "u1", "get_status", null, inputPartial = true, toolSummary = "检查服务状态")
        cache.push(key, task, listOf(TaskChange("s1", previewTool = rich)))
        assertEquals("检查服务状态", cache.displayed(key, task))

        val genericPatch = workPayload(
            key = "g1", firstId = "p1", lastId = "p1", revision = "r1",
            lines = JSONArray().put(
                JSONObject().put("kind", "tool").put("key", "u1").put("toolName", "get_status")
                    .put("descriptor", JSONObject().put("kind", "generic").put("toolName", "get_status"))
            )
        )
        assertEquals("调用 get_status", genericPatch.work.lastToolLabel)
        cache.push(key, task, listOf(TaskChange("s1", workPatch = genericPatch, historyOnly = true)))
        assertEquals("检查服务状态", cache.displayed(key, task))

        // A distinct call with no summary shows the generic localized name.
        val other = workPayload(
            key = "g1", firstId = "p2", lastId = "p2", revision = "r2",
            lines = JSONArray().put(
                JSONObject().put("kind", "tool").put("key", "u2").put("toolName", "get_status")
                    .put("descriptor", JSONObject().put("kind", "generic").put("toolName", "get_status"))
            )
        )
        cache.push(key, task, listOf(TaskChange("s1", workPatch = other, historyOnly = true)))
        assertEquals("调用 get_status", cache.displayed(key, task))
    }

    @Test fun summarySetsThinkingTailOnlyForPureThinkingAndBlocksBadTails() {
        val toolPlusThinking = JSONArray()
            .put(JSONObject().put("kind", "tool").put("key", "k1").put("toolName", "Edit")
                .put("descriptor", JSONObject().put("kind", "file").put("action", "edit").put("fileName", "App.kt")))
            .put(JSONObject().put("kind", "thinking").put("text", "internal reasoning 1"))
            .put(JSONObject().put("kind", "tool").put("key", "k2").put("toolName", "Bash")
                .put("descriptor", JSONObject().put("kind", "command").put("command", "git status")))
            .put(JSONObject().put("kind", "thinking").put("text", "internal reasoning 2"))
        val resolved = workPayload(lines = toolPlusThinking).work
        assertEquals("Bash", resolved.lastToolName)
        assertEquals("git status", resolved.lastToolLabel)
        assertFalse(resolved.hasThinkingTail)

        val pureThinking = JSONArray().put(JSONObject().put("kind", "thinking").put("text", "only thinking"))
        val pureWork = workPayload(lines = pureThinking).work
        assertNull(pureWork.lastToolName)
        assertTrue(pureWork.hasThinkingTail)

        // [invalid tool, thinking] MUST NOT set hasThinkingTail or fall back to older tool.
        val invalidTail = JSONArray()
            .put(JSONObject().put("kind", "tool").put("key", "k1").put("toolName", "Bash")
                .put("descriptor", JSONObject().put("kind", "command").put("command", "git status")))
            .put(JSONObject().put("kind", "tool").put("key", "k2").put("toolName", ""))
            .put(JSONObject().put("kind", "thinking").put("text", "after invalid"))
        val invalidWork = workPayload(lines = invalidTail).work
        assertNull(invalidWork.lastToolName)
        assertFalse(invalidWork.hasThinkingTail)

        // [unknown kind, thinking] MUST NOT set hasThinkingTail or fall back to older tool.
        val unknownTail = JSONArray()
            .put(JSONObject().put("kind", "status").put("text", "hidden"))
            .put(JSONObject().put("kind", "thinking").put("text", "after unknown"))
        val unknownWork = workPayload(lines = unknownTail).work
        assertNull(unknownWork.lastToolName)
        assertFalse(unknownWork.hasThinkingTail)

        // Corrupt descriptor must NOT bypass validation via row toolSummary.
        val corrupt = JSONArray().put(
            JSONObject().put("kind", "tool").put("key", "k3").put("toolName", "get_status")
                .put("descriptor", "corrupt").put("toolSummary", "不应绕过")
        )
        assertNull(workPayload(lines = corrupt).work.lastToolLabel)
    }

    @Test fun unboundCacheAndBadTailsCannotInheritAcrossWorksInPushOrResolve() {
        val cache = TaskPreviews()
        val key = RecentHistory.Key("owner", "host", "s1")
        val task = Task("s1", "Demo", null, "codex", "m", 40L, true, "")

        // Cached unbound tool_use (workKey == null) MUST NOT leak into an unrelated pure-thinking work.
        val liveCall = ToolCall("p1", "u1", "Bash", """{"command":"git status"}""")
        cache.resolve(key, task, listOf(Message("p1", "tool_use", "", 40L, tool = liveCall)))
        val unrelatedThinking = workPayload(
            key = "g2", firstId = "other1", lastId = "other2", revision = "r1",
            lines = JSONArray().put(JSONObject().put("kind", "thinking").put("text", "hidden"))
        )
        assertEquals("正在工作", cache.resolve(key, task.copy(activityAt = 41L),
            listOf(Message("other1", "work", "", 41L, work = unrelatedThinking.work))).preview)

        // Push with active unbound tool_use only inherits when the pure-thinking work covers it.
        cache.clear()
        cache.push(key, task, listOf(TaskChange("s1", previewTool = liveCall)))
        cache.push(key, task, listOf(TaskChange("s1", workPatch = unrelatedThinking, historyOnly = true)))
        assertEquals("正在工作", cache.displayed(key, task))

        cache.clear()
        cache.push(key, task, listOf(TaskChange("s1", previewTool = liveCall)))
        val sameLiveThinking = workPayload(
            key = "g1", firstId = "p1", lastId = "p1", revision = "r1",
            lines = JSONArray().put(JSONObject().put("kind", "thinking").put("text", "hidden")),
            liveIds = listOf("p1")
        )
        cache.push(key, task, listOf(TaskChange("s1", workPatch = sameLiveThinking, historyOnly = true)))
        assertEquals("git status", cache.displayed(key, task))

        // Once bound to g1, a later pure-thinking resolve for g1 inherits.
        assertEquals("git status", cache.resolve(key, task.copy(activityAt = 42L),
            listOf(Message("p1", "work", "", 42L, work = sameLiveThinking.work))).preview)

        // [invalid tool, thinking] patch clears instead of inheriting g1.
        val badTail = workPayload(
            key = "g1", firstId = "p1", lastId = "p1", revision = "r2",
            lines = JSONArray()
                .put(JSONObject().put("kind", "tool").put("key", "bad").put("toolName", ""))
                .put(JSONObject().put("kind", "thinking").put("text", "hidden"))
        )
        cache.push(key, task, listOf(TaskChange("s1", workPatch = badTail, historyOnly = true)))
        assertEquals("正在工作", cache.displayed(key, task))

        // Different work key g2 must not inherit g1 either.
        cache.clear()
        cache.push(key, task, listOf(TaskChange("s1", previewTool = liveCall)))
        cache.push(key, task, listOf(TaskChange("s1", workPatch = sameLiveThinking, historyOnly = true)))
        assertEquals("git status", cache.resolve(key, task.copy(activityAt = 42L),
            listOf(Message("p1", "work", "", 42L, work = sameLiveThinking.work))).preview)
        val otherWorkThinking = sameLiveThinking.work.copy(key = "g2", firstId = "x1", lastId = "x2", revision = "r1")
        assertEquals("正在工作", cache.resolve(key, task.copy(activityAt = 43L),
            listOf(Message("x1", "work", "", 43L, work = otherWorkThinking))).preview)
    }

    private fun HistoryWork.previewTextOrDirect(): String =
        Message(firstId, "work", "", start, work = this).previewText()
}
