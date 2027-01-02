package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.catalogue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSummaryLabelsTest : LocalizedTest() {
    @Test fun namespacePrecedesLeafToolNameWithoutChangingToolKeyOf() {
        assertEquals("read", toolKeyOf("mcp__demo__read"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用外部工具"), genericToolLabel("mcp__demo__read"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用外部工具"), genericToolLabel("MCP__DEMO__EDIT"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用外部工具"), genericToolLabel("mcp:demo:write"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用插件"), genericToolLabel("dynamic:read"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用插件"), genericToolLabel("ghost_call"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用插件"), genericToolLabel("CALL_TOOL"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用插件"), genericToolLabel("Cindy_MCP_Call_Tool"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用插件"), genericToolLabel("mcp__cindy__call_tool"))
        assertEquals(ToolLabel(ToolKind.WAIT, "等待结果"), genericToolLabel("collab:wait"))
        assertEquals(ToolLabel(ToolKind.TEAM, "协调任务"), genericToolLabel("collab:read"))

        val fakeRead = ToolCall("r1", "u1", "mcp__demo__read", """{"file_path":"/repo/src/App.kt"}""",
            toolSummary = null)
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用外部工具"), fakeRead.label())
        val fakeCollabRead = ToolCall("r2", "u2", "collab:read", """{"file_path":"/repo/src/App.kt"}""",
            toolSummary = null)
        assertEquals(ToolLabel(ToolKind.TEAM, "协调任务"), fakeCollabRead.label())
    }

    @Test fun labelUsesOnlyPreextractedSummaryAndNeverReparsesInput() {
        val rawInput = """{"toolSummary":"忽略未提取摘要","query":"example"}"""
        val unextracted = ToolCall("r1", "u1", "mcp__demo__search", rawInput, toolSummary = null)
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用外部工具"), unextracted.label())

        val partialWithSummary = ToolCall("r2", "u2", "mcp__demo__read", """{"toolSummary":"半截""",
            inputPartial = true, toolSummary = "查看示例文档")
        assertEquals(ToolLabel(ToolKind.PLUGIN, "查看示例文档"), partialWithSummary.label())
        assertEquals("正在查看示例文档", partialWithSummary.label().title(true))
        assertEquals("查看示例文档", partialWithSummary.label().title(false))

        val partialWithoutSummary = ToolCall("r3", "u3", "Read", """{"path":"/repo/App.kt"}""",
            inputPartial = true, toolSummary = null)
        assertEquals(ToolLabel(ToolKind.READ, "读取文件"), partialWithoutSummary.label())
    }

    @Test fun directlyPassedSummaryIsSanitizedAndUnsafeValuesFallback() {
        val dirty = ToolCall("r1", "u1", "mcp__demo__mail", null, toolSummary = "  搜索\n未读  邮件  ")
        assertEquals(ToolLabel(ToolKind.PLUGIN, "搜索 未读 邮件"), dirty.label())

        val unsafe = listOf(
            "",
            "   \n\t  ",
            "sk-example1234567890abcdef",
            "https://example.invalid/item?token=demo",
            """{"query":"raw"}""",
            "<b>标签</b>",
            "查看\u202e伪装"
        )
        for (value in unsafe) {
            val call = ToolCall("r", "u", "mcp__demo__op", null, toolSummary = value)
            assertEquals("rejected=$value", ToolLabel(ToolKind.PLUGIN, "调用外部工具"), call.label())
        }

        val long = ToolCall("r2", "u2", "mcp__demo__op", null, toolSummary = "查".repeat(45))
        val action = long.label().action
        assertNotEquals("调用外部工具", action)
        assertTrue(action.endsWith("…"))
        assertTrue(action.codePointCount(0, action.length) <= 30)
    }

    @Test fun localInferenceWinsAndSummaryAppliesToGenericFallbackAndEnglishTense() {
        val concrete = ToolCall("r1", "u1", "Read", """{"path":"/repo/src/Main.kt"}""",
            toolSummary = "浏览示例")
        assertEquals(ToolLabel(ToolKind.READ, "读取 Main.kt"), concrete.label())

        val unknown = ToolCall("r2", "u2", "custom_vendor_tool", null, toolSummary = "整理待办")
        assertEquals(ToolLabel(ToolKind.OTHER, "整理待办"), unknown.label())

        val partialRead = ToolCall("r3", "u3", "Read", null, inputPartial = true, toolSummary = "查看配置")
        assertEquals(ToolLabel(ToolKind.READ, "查看配置"), partialRead.label())

        try {
            catalogue = loadLanguage("en", "values-en")
            val mcp = ToolCall("r4", "u4", "mcp__demo__calendar", null, toolSummary = "List events")
            assertEquals(ToolLabel(ToolKind.PLUGIN, "List events"), mcp.label())
            assertEquals("List events", mcp.label().title(false))
            assertTrue(mcp.label().title(true).contains("List events"))
        } finally {
            catalogue = chinese
        }
    }

    @Test fun originalCommandAppliesOnlyToLocalCommandsAndToolLabelToStringRedactsAction() {
        val rawCmd = """{"command":"echo example"}"""
        val bash = ToolCall("r1", "u1", "Bash", rawCmd)
        assertEquals("echo example", bash.originalCommand())

        for (name in listOf("mcp__demo__bash", "MCP:demo:bash", "dynamic:bash", "collab:bash",
            "mcp__" + "x".repeat(150) + "__bash")) {
            val wrapped = ToolCall("r2", "u2", name, rawCmd, toolSummary = "执行远程步骤")
            assertNull(name, wrapped.originalCommand())
            val label = wrapped.label()
            assertNotEquals(ToolKind.COMMAND, label.kind)
            assertEquals("执行远程步骤", label.action)
            assertFalse(label.toString().contains("执行远程步骤"))
            assertEquals("ToolLabel(kind=${label.kind})", label.toString())
        }
    }
}
