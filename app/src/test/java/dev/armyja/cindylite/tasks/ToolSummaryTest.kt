package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSummaryTest : LocalizedTest() {

    private fun toolUseRow(
        name: String,
        input: Any?,
        id: String = "row-1",
        useId: String = "call-1",
        remoteTruncated: Boolean = false,
        projected: Boolean = false,
        projectionObject: Boolean = false,
        mcpToolName: String? = null
    ): JSONObject {
        val content = JSONObject().put("toolName", name).put("toolUseId", useId)
        if (input != null) content.put("input", input)
        if (projected) content.put("mobilePayloadProjected", true)
        if (mcpToolName != null) content.put("mcpToolName", mcpToolName)
        val meta = JSONObject()
        if (remoteTruncated) meta.put("remoteContentTruncated", true)
        return JSONObject()
            .put("sessionId", "s-1")
            .put("id", id)
            .put("role", "tool_use")
            .put("toolUseId", useId)
            .put("content", content)
            .put("agentMeta", meta)
            .apply {
                if (projectionObject) {
                    put("mobileToolInputProjection", JSONObject().put("projected", true).put("summary", "执行命令"))
                }
            }
    }

    private fun pushTool(
        type: String,
        name: String,
        input: Any?,
        eventTruncated: Boolean = false,
        dataTruncated: Boolean = false,
        wrapperTruncated: Boolean = false,
        remoteTruncated: Boolean = false,
        projected: Boolean = false,
        mcpToolName: String? = null
    ): ToolCall {
        val data = JSONObject()
            .put("toolUseId", "use-1")
            .put("toolName", name)
        if (input != null) data.put("input", input)
        if (dataTruncated) data.put("__deviceLinkTruncated", true)
        if (projected) data.put("mobilePayloadProjected", true)
        if (mcpToolName != null) data.put("mcpToolName", mcpToolName)
        val event = JSONObject().put("type", type).put("data", data)
        if (eventTruncated) event.put("__deviceLinkTruncated", true)
        if (remoteTruncated) event.put("agentMeta", JSONObject().put("remoteContentTruncated", true))
        val wrapper = JSONObject()
            .put("sessionId", "s-1")
            .put("persistId", "p-1")
            .put("event", event)
        if (wrapperTruncated) wrapper.put("__deviceLinkTruncated", true)
        return requireNotNull(TaskPush.parse("maker:event", wrapper).single().previewTool)
    }

    @Test fun identifiesSummaryEnvelopesCaseInsensitively() {
        assertTrue(isSummaryEnvelope("mcp:mail:search"))
        assertTrue(isSummaryEnvelope("MCP__google__read"))
        assertTrue(isSummaryEnvelope("dynamic:calendar"))
        assertTrue(isSummaryEnvelope("COLLAB:delegate"))
        assertTrue(isSummaryEnvelope("ghost_call"))
        assertTrue(isSummaryEnvelope("CALL_TOOL"))
        assertTrue(isSummaryEnvelope("cindy_mcp_call_tool"))
        assertTrue(isSummaryEnvelope("mcp__cindy__call_tool"))
        assertFalse(isSummaryEnvelope("Read"))
        assertFalse(isSummaryEnvelope("Bash"))
        assertFalse(isSummaryEnvelope("Edit"))
        assertFalse(isSummaryEnvelope(""))
    }

    @Test fun extractsTopLevelAndWrappedSummariesWithinDepthBudget() {
        assertEquals(
            "搜索未读邮件",
            extractToolSummary("mcp__mail__search", JSONObject().put("toolSummary", "搜索未读邮件").put("query", "secret"))
        )
        assertEquals(
            "查看日历事件",
            extractToolSummary("custom_plugin", JSONObject().put("tool_summary", "查看日历事件"))
        )
        assertEquals(
            "读取云文档",
            extractToolSummary(
                "ghost_call",
                JSONObject()
                    .put("ghost_id", "docs")
                    .put("tool", "read")
                    .put("args", JSONObject().put("toolSummary", "读取云文档"))
            )
        )
        assertEquals(
            "查询日程",
            extractToolSummary(
                "cindy_mcp_call_tool",
                JSONObject()
                    .put("server", "calendar")
                    .put("tool", "list")
                    .put("args", JSONObject().put("toolSummary", "查询日程").toString())
            )
        )
        val nested = JSONObject().put(
            "arguments",
            JSONObject().put(
                "input",
                JSONObject().put(
                    "args",
                    JSONObject().put("toolSummary", "三级包装摘要")
                )
            )
        )
        assertEquals("三级包装摘要", extractToolSummary("call_tool", nested))

        // Depth 4 exceeds MAX_ENVELOPE_DEPTH=3 and must not be extracted.
        val tooDeep = JSONObject().put(
            "args", JSONObject().put(
                "args", JSONObject().put(
                    "args", JSONObject().put(
                        "args", JSONObject().put("toolSummary", "过深摘要")
                    )
                )
            )
        )
        assertNull(extractToolSummary("ghost_call", tooDeep))

        // Non-envelope tools must not descend into args.
        assertNull(extractToolSummary("Bash", JSONObject().put("args", JSONObject().put("toolSummary", "不应提取"))))

        // Unrelated descriptive fields must never be treated as toolSummary.
        val unrelated = JSONObject()
            .put("description", "desc")
            .put("title", "title")
            .put("prompt", "prompt")
            .put("query", "query")
            .put("summary", "generic summary")
            .put("url", "https://example.invalid")
        assertNull(extractToolSummary("mcp__mail__search", unrelated))
    }

    @Test fun cleansWhitespaceCapsIdempotentlyAndRejectsUnsafeSummaries() {
        assertEquals("搜索 未读 邮件", cleanToolSummary("  搜索\n  未读\t邮件  "))
        val long = "查看今天下午项目评审会的会议纪要和所有参会人员确认后的待办清单内容"
        val capped = cleanToolSummary(long)
        assertNotNull(capped)
        assertEquals(30, capped!!.codePointCount(0, capped.length))
        assertTrue(capped.endsWith("…"))
        assertEquals(capped, cleanToolSummary(capped))

        val rejected = listOf<Any?>(
            null,
            123,
            JSONObject(),
            JSONArray(),
            "",
            "   \n\t  ",
            "搜索\u202E邮件",
            "搜索\u200B邮件",
            "搜索\u0000邮件",
            "搜索\u00AD邮件",
            "搜索\u2028邮件",
            "{\"toolSummary\":\"x\"}",
            "[\"a\"]",
            "查看 {\"query\":\"abc\"}",
            "打开 https://example.invalid/doc",
            "打开 javascript:alert(1)",
            "<b>加粗</b>",
            "<script>alert(1)</script>",
            "读取 token=demo-value-1234",
            "Bearer abc.def.ghi",
            "联系 user@example.invalid",
            "查看 sk-fakevalue12345678",
            "读取 xoxb-123-456-789",
            "查看前面正常的文字但后面包含敏感字段 password=demo-secret",
            "正常".repeat(300)
        )
        for (value in rejected) {
            assertNull("Expected null for: $value", cleanToolSummary(value))
        }
        for (kind in listOf("PRIVATE", "RSA PRIVATE", "EC PRIVATE")) {
            assertNull(cleanToolSummary("查看 -----BEGIN $kind KEY-----"))
        }

        // Reject lone UTF-16 surrogates.
        assertNull(cleanToolSummary("bad\uD800text"))
        assertNull(cleanToolSummary("bad\uDC00text"))
    }

    @Test fun handlesMalformedOversizedAndDeeplyNestedJsonStringsSafely() {
        assertNull(extractToolSummary("mcp__a__b", "{\"toolSummary\":\"半截"))
        assertNull(extractToolSummary("mcp__a__b", "{\"toolSummary\":\"正常\"} trailing"))
        assertNull(extractToolSummary("mcp__a__b", "plain text summary"))

        val deep = "{\"a\":".repeat(30) + "1" + "}".repeat(30)
        assertNull(extractToolSummary("mcp__a__b", deep))

        val huge = "{\"toolSummary\":\"搜索邮件\",\"body\":\"" + "x".repeat(70_000) + "\"}"
        assertNull(extractToolSummary("mcp__a__b", huge))

        val manyContainers = "{\"a\":[" + "{},".repeat(2_200) + "{}]}"
        assertNull(extractToolSummary("mcp__a__b", manyContainers))

        // Invalid explicit toolSummary must fail closed without falling back to tool_summary or args.
        val poisoned = JSONObject()
            .put("toolSummary", "token=demo")
            .put("tool_summary", "安全备用")
            .put("args", JSONObject().put("toolSummary", "更深备用"))
        assertNull(extractToolSummary("ghost_call", poisoned))

        // Reject ambiguous JSON even on platforms with a lenient JSONObject.
        assertNull(extractToolSummary("ghost_call", """{"toolSummary":"A","toolSummary":"B"}"""))
        assertNull(extractToolSummary("ghost_call", """{"toolSummary":"A",}"""))
        assertNull(extractToolSummary("ghost_call", """{"toolSummary":"A","data":[,]}"""))
        assertEquals("安全标签", extractToolSummary("ghost_call", """{"tool\u0053ummary":"安全标签"}"""))
        assertNull(extractToolSummary("mcp__a__b", "{'toolSummary':'单引号'}"))
        assertNull(extractToolSummary("mcp__a__b", "{/*comment*/\"toolSummary\":\"注释\"}"))
        assertNull(extractToolSummary("mcp__a__b", "{//line\n\"toolSummary\":\"注释\"}"))
        assertNull(extractToolSummary("mcp__a__b", "{toolSummary:\"无引号键\"}"))
        assertNull(extractToolSummary("mcp__a__b", "{\"toolSummary\"=\"等号\"}"))
        assertNull(extractToolSummary("mcp__a__b", "{\"a\":1;\"toolSummary\":\"分号\"}"))
        assertNull(extractToolSummary("mcp__a__b", "{\"a\":truefalse,\"toolSummary\":\"连接词\"}"))
        assertNull(extractToolSummary("mcp__a__b", "{\"a\":123\"b\",\"toolSummary\":\"数字\"}"))

        // Oversized nestedName stays bounded and halts deeper descent; failed string probes consume parse budget.
        assertFalse(isSummaryEnvelope("mcp__" + "a".repeat(300)))
        val hugeNestedName = JSONObject()
            .put("tool", "mcp__" + "a".repeat(300))
            .put("args", JSONObject().put("toolSummary", "边界测试"))
        assertEquals("边界测试", extractToolSummary("ghost_call", hugeNestedName))
        val hugeNestedDeep = JSONObject()
            .put("tool", "mcp__" + "a".repeat(300))
            .put("args", JSONObject().put("args", JSONObject().put("toolSummary", "不应继续")))
        assertNull(extractToolSummary("ghost_call", hugeNestedDeep))

        val threeFailedProbes = JSONObject()
            .put("args", "{bad")
            .put("arguments", "{bad")
            .put("input", "{bad")
        assertNull(extractToolSummary("ghost_call", threeFailedProbes))
    }

    @Test fun preservesSummaryOnLocalTruncationAndRejectsRemoteTruncationOrResults() {
        val largeInput = JSONObject()
            .put("toolSummary", "发送周报邮件")
            .put("body", "内容".repeat(3_000))
        val localCall = requireNotNull(toolUseRow("mcp__mail__send", largeInput).toolCall(preview = true))
        assertTrue(localCall.inputPartial)
        assertEquals("发送周报邮件", localCall.toolSummary)

        val largeJsonString = largeInput.toString()
        assertTrue(largeJsonString.length > 4096)
        val localStringCall = requireNotNull(toolUseRow("mcp__mail__send", largeJsonString).toolCall(preview = true))
        assertTrue(localStringCall.inputPartial)
        assertEquals("发送周报邮件", localStringCall.toolSummary)

        assertNull(requireNotNull(toolUseRow("mcp__mail__send", largeInput, remoteTruncated = true).toolCall()).toolSummary)
        assertNull(requireNotNull(toolUseRow("mcp__mail__send", largeInput, projected = true).toolCall()).toolSummary)
        assertNull(requireNotNull(toolUseRow("mcp__mail__send", largeInput, projectionObject = true).toolCall()).toolSummary)

        val direct = ToolCall("r", "u", "mcp__mail__send", """{"toolSummary":"直接构造"}""")
        assertEquals("直接构造", direct.toolSummary)
        val directPartial = ToolCall("r", "u", "mcp__mail__send", """{"toolSummary":"不应猜测"}""", inputPartial = true)
        assertNull(directPartial.toolSummary)

        val pushLocal = pushTool("tool_use", "mcp__mail__send", largeInput)
        assertTrue(pushLocal.inputPartial)
        assertEquals("发送周报邮件", pushLocal.toolSummary)

        val pushWithMcpFallback = pushTool("tool_use", "", JSONObject().put("args", JSONObject().put("toolSummary", "读取表格")), mcpToolName = "mcp__sheets__read")
        assertEquals("mcp__sheets__read", pushWithMcpFallback.name)
        assertEquals("读取表格", pushWithMcpFallback.toolSummary)

        val resultWithoutName = pushTool("tool_result", "", JSONObject().put("toolSummary", "不应提取"), mcpToolName = "mcp__sheets__read")
        assertEquals("", resultWithoutName.name)
        assertNull(resultWithoutName.toolSummary)

        // History row checks the same unified partial flags on both top-level row and content.
        val rowDeviceLink = toolUseRow("mcp__mail__send", largeInput).put("__deviceLinkTruncated", true)
        assertNull(requireNotNull(rowDeviceLink.toolCall()).toolSummary)
        val contentDeviceLink = toolUseRow("mcp__mail__send", largeInput).apply {
            getJSONObject("content").put("__deviceLinkTruncated", true)
        }
        assertNull(requireNotNull(contentDeviceLink.toolCall()).toolSummary)
        val contentProjection = toolUseRow("mcp__mail__send", largeInput).apply {
            getJSONObject("content").put("mobileToolInputProjection", JSONObject().put("projected", true))
        }
        assertNull(requireNotNull(contentProjection.toolCall()).toolSummary)

        // Live push checks wrapper/event/data flags identically.
        val wrapperProj = JSONObject()
            .put("sessionId", "s-1")
            .put("persistId", "p-1")
            .put("mobileToolInputProjection", JSONObject().put("projected", true))
            .put("event", JSONObject().put("type", "tool_use").put("data", JSONObject().put("toolName", "mcp__mail__send").put("input", largeInput)))
        assertNull(requireNotNull(TaskPush.parse("maker:event", wrapperProj).single().previewTool).toolSummary)

        assertNull(pushTool("tool_use", "mcp__mail__send", largeInput, eventTruncated = true).toolSummary)
        assertNull(pushTool("tool_use", "mcp__mail__send", largeInput, dataTruncated = true).toolSummary)
        assertNull(pushTool("tool_use", "mcp__mail__send", largeInput, wrapperTruncated = true).toolSummary)
        assertNull(pushTool("tool_use", "mcp__mail__send", largeInput, remoteTruncated = true).toolSummary)
        assertNull(pushTool("tool_use", "mcp__mail__send", largeInput, projected = true).toolSummary)
        assertNull(pushTool("tool_result", "mcp__mail__send", largeInput).toolSummary)
        assertNull(pushTool("tool_result_full", "mcp__mail__send", largeInput).toolSummary)
    }
}
