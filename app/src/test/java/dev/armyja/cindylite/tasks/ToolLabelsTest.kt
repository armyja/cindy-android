package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolLabelsTest : LocalizedTest() {
    private fun label(name: String, input: String? = null) = ToolCall("row", "u", name, input).label()

    @Test fun usesSafeBasenamesAcrossEngines() {
        val edit = label("Edit", """{"file_path":"/project/src/Main.kt","new_string":"private"}""")
        assertEquals("正在编辑 Main.kt", edit.title(true))
        assertEquals("编辑 Main.kt", edit.title(false))
        val view = label("view_file", """{"AbsolutePath":"C:\\project\\文档.md"}""")
        assertEquals("读取 文档.md", view.title(false))
        assertEquals("写入 task-board.kt", label("Write", """{"path":"src/task-board.kt"}""").action)
        val changes = """{"changes":[{"kind":{"type":"add"},"path":"src/test.kt","diff":"private"}]}"""
        assertEquals("创建 test.kt", label("file_change", changes).action)
        assertEquals("编辑文件", label("file_change", """{"changes":[{},{}]}""").action)
    }

    @Test fun neverUsesCommandsDescriptionsUrlsOrUnknownNamesAsLabels() {
        val params = """{"command":"curl --user example:private","path":"/project/file.txt","description":"private"}"""
        for (tool in listOf("exec", "Bash", "exec_command", "functions.exec", "run_shell_command")) {
            assertEquals("运行命令", label(tool, params).action)
        }
        assertEquals("调用外部工具", label("mcp__private__unmapped", params).action)
        assertEquals("调用工具", label("unmapped private output", params).action)
        assertEquals("搜索网页", label("WebSearch", """{"query":"private"}""").action)
        assertEquals("更新计划", label("update_plan", params).action)
    }

    @Test fun omitsSensitiveAndMalformedFilenames() {
        val paths = listOf("/repo/.env", "/repo/credentials.json", "/repo/key.pem", "/repo/api-key.txt",
            "file:///home/user/File.kt", "https://example.invalid/file.kt?key=hidden",
            "https://example.invalid/file.kt", "/src/hidden\nname.kt", "src/hidden\u202ename.kt",
            "/repo/../", "/repo/" + "z".repeat(100) + ".kt")
        for (path in paths) {
            assertEquals("读取文件", label("Read", JSONObject().put("path", path).toString()).action)
        }
        assertEquals("编辑文件", label("apply_patch", "*** Update File: /private/file.kt").action)
        assertEquals("读取文件", label("Read", """{"path":"/part""").action)
    }

    @Test fun takesTheMatchingResultTimestampWithoutGuessingWhenAbsent() {
        val use = JSONObject("""{"id":"a","role":"tool_use","toolUseId":"u","createdAt":1,
          "content":{"toolName":"exec"}}""")
        val result = JSONObject("""{"id":"b","role":"tool_result","toolUseId":"u",
          "createdAt":"2026-12-01T00:00:00Z","content":"ok"}""")
        fun time() = requireNotNull(visibleMessages(listOf(use, result)).single().tool?.result).createdAt
        assertEquals(java.time.Instant.parse("2026-12-01T00:00:00Z").toEpochMilli(), time())
        result.put("createdAt", 1234L)
        assertEquals(1234L, time())
        result.remove("createdAt")
        assertNull(time())
    }
}
