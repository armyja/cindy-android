package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSummaryPreviewsTest : LocalizedTest() {
    private fun task(id: String = "s1", preview: String = "", updatedAt: Long = 10L) = Task(
        id = id, title = "Sample", workingDir = null, agent = "codex", model = "m",
        updatedAt = updatedAt, running = true, preview = preview
    )

    @Test fun pluginDescriptorsUseExplicitSummaryThenSafeDetailOrToolLabelOnly() {
        val withSummary = JSONObject(
            """{"kind":"mcp","server":"mail","tool":"search","toolSummary":"搜索未读邮件",""" +
                """"detail":"旧详情","toolLabel":"Mail","query":"secret query","description":"raw desc","result":"raw result"}"""
        )
        assertEquals("搜索未读邮件", workToolLabel("mcp__mail__search", withSummary))

        val envelopeSummary = JSONObject(
            """{"kind":"generic","toolName":"ghost_call","server":"mail","tool":"search","args":{"toolSummary":"查看日历事件","query":"private"}}"""
        )
        assertEquals("查看日历事件", workToolLabel("ghost_call", envelopeSummary))
        val cindyWrapper = JSONObject(
            """{"kind":"mcp","toolName":"cindy_mcp_call_tool","server":"docs","tool":"read","args":{"toolSummary":"查看共享文档"}}"""
        )
        assertEquals("查看共享文档", workToolLabel("cindy_mcp_call_tool", cindyWrapper))
        val mcpCindyWrapper = JSONObject(
            """{"kind":"mcp","toolName":"mcp__cindy__call_tool","server":"docs","tool":"read","args":{"toolSummary":"查看云端文档"}}"""
        )
        assertEquals("查看云端文档", workToolLabel("mcp__cindy__call_tool", mcpCindyWrapper))

        val withDetail = JSONObject(
            """{"kind":"mcp","server":"mail","tool":"list","detail":"查看最近邮件","query":"ignore"}"""
        )
        assertEquals("查看最近邮件", workToolLabel("mcp__mail__list", withDetail))

        val withToolLabel = JSONObject(
            """{"kind":"dynamic","tool":"calendar","toolLabel":"Calendar","description":"ignore"}"""
        )
        assertEquals("Calendar", workToolLabel("dynamic:calendar", withToolLabel))

        // Unsafe, path-like, JSON, URL, truncated, or non-summary fields never pass through.
        val rejected = listOf(
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"mail","tool":"search","query":"secret","description":"desc","result":"res"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"mail","tool":"search","detail":"/repo/secret.kt"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"mail","tool":"search","detail":"https://example.invalid/a"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"mail","tool":"search","detail":"{\"q\":1}"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"mail","tool":"search","detail":"查看邮件…"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"mail","tool":"delete","toolSummary":"删除邮件"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","toolName":"mcp__calendar__search","server":"calendar","tool":"search","toolSummary":"跨服同叶"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"calendar","tool":"search","toolSummary":"错服"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"dynamic","tool":"search","toolSummary":"错类型"}"""),
            "mcp__mail__read" to JSONObject("""{"kind":"mcp","toolName":"Read","toolSummary":"伪装本地读取"}"""),
            "mcp__mail__read" to JSONObject("""{"kind":"file","action":"read","filePath":"/repo/App.kt","fileName":"App.kt"}"""),
            "mcp__mail__a__read" to JSONObject("""{"kind":"mcp","server":"mail","tool":"b__read","toolSummary":"同叶不同子名"}"""),
            "mcp__evil__call_tool" to JSONObject("""{"kind":"mcp","server":"docs","tool":"read","args":{"toolSummary":"伪装包装"}}"""),
            "Skill" to JSONObject("""{"kind":"mcp","server":"mail","tool":"search","toolSummary":"Skill伪装MCP"}"""),
            "Skill" to JSONObject("""{"kind":"dynamic","tool":"search","toolSummary":"Skill伪装Dynamic"}"""),
            "dynamic:search" to JSONObject("""{"kind":"mcp","toolName":"mcp__mail__search","toolSummary":"跨命名空间"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"mail","tool":"search","detail":"${"一".repeat(31)}/repo/secret.kt"}"""),
            "mcp__mail__search" to JSONObject("""{"kind":"mcp","server":"mail","tool":"search","toolLabel":"${"一".repeat(31)}/repo/secret.kt"}"""),
            "collab:wait" to JSONObject("""{"kind":"collab","tool":"wait","prompt":"secret prompt"}"""),
            "collab:wait" to JSONObject("""{"kind":"mcp","tool":"wait","toolSummary":"误标类型"}"""),
            "Bash" to JSONObject("""{"kind":"mcp","server":"s","tool":"t","toolSummary":"冒充命令"}"""),
            "Bash" to JSONObject("""{"kind":"generic","toolName":"Bash","detail":"git status"}""")
        )
        for ((tool, desc) in rejected) {
            assertNull("$tool -> $desc", workToolLabel(tool, desc))
        }
        // Existing command descriptor rule remains intact.
        val cmd = JSONObject("""{"kind":"command","toolName":"Bash","command":"git status --short"}""")
        assertEquals("git status", workToolLabel("Bash", cmd))
    }

    @Test fun historyViewReadsSafeDescriptorWithoutFetchingDetailsAndRejectsMalformedBypass() = runTest {
        val calls = mutableListOf<String>()
        val rpc = TaskRpc { channel, _ ->
            calls.add(channel)
            error("Unexpected detail RPC $channel")
        }
        val page = JSONObject().put("version", 1).put("hasMore", false).put(
            "items",
            JSONArray()
                .put(
                    JSONObject().put("type", "work").put(
                        "summary",
                        JSONObject()
                            .put("key", "w1")
                            .put("firstMessageId", "f1")
                            .put("lastMessageId", "l1")
                            .put("startedAtMs", 10L)
                            .put("endedAtMs", 20L)
                            .put("isStreaming", false)
                            .put("toolCount", 1)
                            .put("revision", "r1")
                            .put("lines", JSONArray().put(
                                JSONObject()
                                    .put("kind", "tool")
                                    .put("key", "u1")
                                    .put("toolName", "mcp__mail__search")
                                    .put("descriptor", JSONObject()
                                        .put("kind", "mcp")
                                        .put("server", "mail")
                                        .put("tool", "search")
                                        .put("toolSummary", "搜索未读邮件")
                                        .put("query", "private query"))
                            ))
                    )
                )
                .put(
                    JSONObject().put("type", "work").put(
                        "summary",
                        JSONObject()
                            .put("key", "w2")
                            .put("firstMessageId", "f2")
                            .put("lastMessageId", "l2")
                            .put("startedAtMs", 30L)
                            .put("endedAtMs", 40L)
                            .put("isStreaming", false)
                            .put("toolCount", 1)
                            .put("revision", "r1")
                            .put("lines", JSONArray().put(
                                JSONObject()
                                    .put("kind", "tool")
                                    .put("key", "u2")
                                    .put("toolName", "ghost_call")
                                    .put("descriptor", "corrupt")
                                    .put("toolSummary", "不应绕过")
                            ))
                    )
                )
                .put(
                    JSONObject().put("type", "work").put(
                        "summary",
                        JSONObject()
                            .put("key", "w3")
                            .put("firstMessageId", "f3")
                            .put("lastMessageId", "l3")
                            .put("startedAtMs", 50L)
                            .put("endedAtMs", 60L)
                            .put("isStreaming", false)
                            .put("toolCount", 1)
                            .put("revision", "r1")
                            .put("lines", JSONArray().put(
                                JSONObject()
                                    .put("kind", "tool")
                                    .put("key", "u3")
                                    .put("toolName", "ghost_call")
                                    .put("toolSummary", "查看待办")
                            ))
                    )
                )
                .put(
                    JSONObject().put("type", "work").put(
                        "summary",
                        JSONObject()
                            .put("key", "w4")
                            .put("firstMessageId", "f4")
                            .put("lastMessageId", "l4")
                            .put("startedAtMs", 70L)
                            .put("endedAtMs", 80L)
                            .put("isStreaming", false)
                            .put("toolCount", 1)
                            .put("revision", "r1")
                            .put("lines", JSONArray().put(
                                JSONObject()
                                    .put("kind", "tool")
                                    .put("key", "u4")
                                    .put("toolName", "mcp__mail__search")
                                    .put("descriptor", JSONObject()
                                        .put("kind", "mcp")
                                        .put("server", "calendar")
                                        .put("tool", "search")
                                        .put("toolSummary", "错服摘要"))
                                    .put("toolSummary", "不应旁路")
                            ))
                    )
                )
        )
        val result = rpc.viewPage("s1", page, before = null)
        assertTrue(calls.isEmpty())
        assertEquals("搜索未读邮件", result.messages[0].previewText())
        assertEquals("HistoryWork(redacted)", result.messages[0].work.toString())
        assertNull(result.messages[1].work?.lastToolLabel)
        assertEquals("调用插件", result.messages[1].previewText())
        assertEquals("查看待办", result.messages[2].previewText())
        assertNull(result.messages[3].work?.lastToolLabel)
        assertEquals("调用外部工具", result.messages[3].previewText())
    }

    @Test fun livePushTruncatedToolSummaryMergesResultAndIsolatesDistinctCalls() {
        val previews = TaskPreviews()
        val key = RecentHistory.Key("owner", "host", "s1")
        val item = task("s1", updatedAt = 10L)

        val truncatedCall = ToolCall(
            rowId = "r1", useId = "u1", name = "mcp__mail__search",
            input = null, inputPartial = true, toolSummary = "搜索未读邮件"
        )
        previews.push(key, item, listOf(TaskChange("s1", previewTool = truncatedCall)))
        assertEquals("搜索未读邮件", previews.displayed(key, item))

        // Tool result for the same invocation preserves the vetted label and never leaks result text.
        val resultOnly = ToolCall(
            rowId = "res1", useId = "u1", name = "", input = null,
            result = ToolResult("res1", "secret result payload", createdAt = 20L)
        )
        previews.push(key, item, listOf(TaskChange("s1", previewTool = resultOnly)))
        assertEquals("搜索未读邮件", previews.displayed(key, item))

        // Matching HistoryWork patch without label keeps the vetted summary for u1.
        val workSame = HistoryWork(
            "s1", "w1", "r1", "res1", 10L, 20L, false, 1, "rev1",
            null, null, emptyList(), null, lastToolName = "mcp__mail__search",
            lastToolKey = "u1", lastToolLabel = null
        )
        previews.push(key, item, listOf(TaskChange("s1", workPatch = WorkPatch("rev0", workSame))))
        assertEquals("搜索未读邮件", previews.displayed(key, item))

        // A distinct call u2 with no summary MUST NOT inherit u1's label.
        val otherCall = ToolCall(
            rowId = "r2", useId = "u2", name = "mcp__mail__search",
            input = "{}", inputPartial = false, toolSummary = null
        )
        previews.push(key, item, listOf(TaskChange("s1", previewTool = otherCall)))
        assertEquals("调用外部工具", previews.displayed(key, item))

        // Sensitive summary on a direct ToolCall is rejected and falls back cleanly.
        val dirtyCall = ToolCall(
            rowId = "r3", useId = "u3", name = "ghost_call",
            input = null, inputPartial = true, toolSummary = "Bearer supersecretvalue"
        )
        previews.push(key, item, listOf(TaskChange("s1", previewTool = dirtyCall)))
        val displayed = previews.displayed(key, item)
        assertFalse(displayed.contains("Bearer"))
        assertEquals("调用插件", displayed)
    }
}
