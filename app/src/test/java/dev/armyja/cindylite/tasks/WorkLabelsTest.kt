package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.catalogue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkLabelsTest : LocalizedTest() {
    @Test fun genericToolLabelProvidesUnifiedFallbackAcrossEngines() {
        assertEquals(ToolLabel(ToolKind.COMMAND, "运行命令"), genericToolLabel("Bash"))
        assertEquals(ToolLabel(ToolKind.COMMAND, "运行命令"), genericToolLabel("functions.exec"))
        assertEquals(ToolLabel(ToolKind.READ, "读取文件"), genericToolLabel("Read"))
        assertEquals(ToolLabel(ToolKind.EDIT, "编辑文件"), genericToolLabel("Edit"))
        assertEquals(ToolLabel(ToolKind.EDIT, "写入文件"), genericToolLabel("Write"))
        assertEquals(ToolLabel(ToolKind.EDIT, "创建文件"), genericToolLabel("create_file"))
        assertEquals(ToolLabel(ToolKind.EDIT, "删除文件"), genericToolLabel("delete_file"))
        assertEquals(ToolLabel(ToolKind.EDIT, "编辑文件"), genericToolLabel("file_change"))
        assertEquals(ToolLabel(ToolKind.DIRECTORY, "查看目录"), genericToolLabel("ls"))
        assertEquals(ToolLabel(ToolKind.SEARCH, "查找文件"), genericToolLabel("Glob"))
        assertEquals(ToolLabel(ToolKind.SEARCH, "搜索文件内容"), genericToolLabel("Grep"))
        assertEquals(ToolLabel(ToolKind.WEB, "搜索网页"), genericToolLabel("WebSearch"))
        assertEquals(ToolLabel(ToolKind.PLUGIN, "调用外部工具"), genericToolLabel("mcp__srv__tool"))
        assertEquals(ToolLabel(ToolKind.WAIT, "等待结果"), genericToolLabel("collab:wait"))
        assertEquals(ToolLabel(ToolKind.TEAM, "协调任务"), genericToolLabel("collab:coordinate"))
        assertEquals(ToolLabel(ToolKind.OTHER, "调用工具"), genericToolLabel("unknown_tool"))
        try {
            catalogue = loadLanguage("en", "values-en")
            assertEquals("Run command", genericToolLabel("Bash").action)
            assertEquals("Edit file", genericToolLabel("Edit").action)
            assertEquals("Write file", genericToolLabel("Write").action)
        } finally {
            catalogue = chinese
        }
    }

    @Test fun fileAndFileChangeDescriptorsReturnOnlySafeBasenames() {
        val read = JSONObject("""{"kind":"file","toolName":"Read","action":"read","filePath":"/repo/src/App.kt","fileName":"App.kt"}""")
        assertEquals("读取 App.kt", workToolLabel("Read", read))
        val write = JSONObject("""{"kind":"file","toolName":"Write","action":"create","filePath":"/repo/src/New.kt","fileName":"New.kt"}""")
        assertEquals("写入 New.kt", workToolLabel("Write", write))
        val create = JSONObject("""{"kind":"file","toolName":"create_file","action":"create","fileName":"Makefile"}""")
        assertEquals("创建 Makefile", workToolLabel("create_file", create))
        val edit = JSONObject("""{"kind":"file","toolName":"Edit","action":"edit","filePath":"C:\\repo\\文档.md","fileName":"文档.md"}""")
        assertEquals("编辑 文档.md", workToolLabel("Edit", edit))
        val changeAdd = JSONObject("""{"kind":"fileChange","toolName":"file_change","changes":[{"action":"add","path":"/repo/a.kt","fileName":"a.kt","diff":"secret diff"}]}""")
        assertEquals("创建 a.kt", workToolLabel("file_change", changeAdd))
        val changeDel = JSONObject("""{"kind":"fileChange","toolName":"file_change","changes":[{"action":"delete","path":"/repo/old.kt","fileName":"old.kt","diff":""}]}""")
        assertEquals("删除 old.kt", workToolLabel("file_change", changeDel))
        val changeMove = JSONObject("""{"kind":"fileChange","toolName":"file_change","changes":[{"action":"move","path":"/repo/a.kt","fileName":"a.kt","movePath":"/repo/b.kt","moveFileName":"b.kt","diff":""}]}""")
        assertEquals("编辑 a.kt", workToolLabel("file_change", changeMove))
    }

    @Test fun rejectsUnsafeMismatchedTruncatedOrMultiFileDescriptors() {
        val rejected = listOf(
            "Read" to JSONObject("""{"kind":"file","action":"read","filePath":"/repo/.env","fileName":".env"}"""),
            "Read" to JSONObject("""{"kind":"file","action":"read","filePath":"/repo/.env","fileName":"App.kt"}"""),
            "Read" to JSONObject("""{"kind":"file","action":"read","filePath":"/repo/credentials.json","fileName":"credentials.json"}"""),
            "Read" to JSONObject("""{"kind":"file","action":"read","filePath":"/home/u/.ssh/config","fileName":"config"}"""),
            "Read" to JSONObject("""{"kind":"file","action":"read","filePath":"/repo/a.kt","fileName":"b.kt"}"""),
            "Read" to JSONObject("""{"kind":"file","action":"read","filePath":"https://example.invalid/a.kt?token=1","fileName":"a.kt"}"""),
            "Read" to JSONObject("""{"kind":"file","action":"read","filePath":"/repo/App.kt…","fileName":"App.kt"}"""),
            "Read" to JSONObject("""{"kind":"file","action":"read","fileName":"hidden\u202ename.kt"}"""),
            "ls" to JSONObject("""{"kind":"file","action":"read","filePath":"/repo/src/App.kt","fileName":"App.kt"}"""),
            "file_change" to JSONObject("""{"kind":"fileChange","changes":[{"action":"add","path":"/repo/a.kt","fileName":"a.kt","diff":""},{}]}"""),
            "file_change" to JSONObject("""{"kind":"fileChange","changes":[{"action":"unknown","path":"/repo/a.kt","fileName":"a.kt","diff":""}]}"""),
            "file_change" to JSONObject("""{"kind":"fileChange","changes":[{"action":"move","path":"/repo/a.kt","fileName":"a.kt","movePath":"/repo/secret.pem","moveFileName":"secret.pem","diff":""}]}"""),
            "Edit" to JSONObject("""{"path":"private.txt","diff":"private"}"""),
            "Read" to JSONObject("""{"kind":"file","toolName":"Edit","action":"edit","fileName":"App.kt"}"""),
            "WebSearch" to JSONObject("""{"kind":"command","command":"git status"}""")
        )
        for ((tool, desc) in rejected) {
            assertNull("$tool -> $desc", workToolLabel(tool, desc))
        }
        assertNull(workToolLabel("Read…", JSONObject("""{"kind":"file","action":"read","fileName":"App.kt"}""")))
    }

    @Test fun searchDescriptorsExposeOnlyShortSafeKeywords() {
        val grep = JSONObject("""{"kind":"search","toolName":"Grep","mode":"grep","pattern":"timeout"}""")
        assertEquals("搜索 timeout", workToolLabel("Grep", grep))
        assertEquals("搜索 timeout", workToolLabel("Grep", grep.put("path", ".")))
        assertEquals("查看目录 ui/", workToolLabel("Bash", JSONObject(
            """{"kind":"command","command":"ls src/ui","intent":{"action":"list","target":"src/ui"}}""")))
        assertNull(workToolLabel("Read", JSONObject("""{"kind":"file","action":"edit","fileName":"Name.kt"}""")))
        val grepPath = JSONObject("""{"kind":"search","toolName":"Grep","mode":"grep","pattern":"withFrameNanos","path":"/repo/src/ui/"}""")
        assertEquals("搜索 ui/ · 逐帧动画", workToolLabel("Grep", grepPath))
        val glob = JSONObject("""{"kind":"search","toolName":"Glob","mode":"glob","pattern":"*.kt","path":"/repo/src"}""")
        assertEquals("搜索 src/ · *.kt", workToolLabel("Glob", glob))
        assertEquals("搜索 timeout", ToolCall("r", "u", "Grep", """{"pattern":"timeout"}""").label().action)
        assertEquals("搜索 *.kt", ToolCall("r", "u", "Glob", """{"pattern":"*.kt"}""").label().action)

        val unsafe = listOf(
            JSONObject("""{"kind":"search","mode":"grep","pattern":"private_key"}"""),
            JSONObject("""{"kind":"search","mode":"grep","pattern":"token=abc"}"""),
            JSONObject("""{"kind":"search","mode":"grep","pattern":"https://example.invalid/a"}"""),
            JSONObject("""{"kind":"search","mode":"grep","pattern":"user@example.invalid"}"""),
            JSONObject("""{"kind":"search","mode":"grep","pattern":"timeout…"}"""),
            JSONObject("""{"kind":"search","mode":"grep","pattern":"timeout","path":"/repo/.env"}"""),
            JSONObject("""{"kind":"search","mode":"grep","pattern":"timeout","glob":"*.pem"}"""),
            JSONObject("""{"kind":"search","mode":"grep","pattern":"\\s+"}"""),
            JSONObject("""{"kind":"search","mode":"grep","pattern":"${"a".repeat(129)}"}""")
        )
        for (desc in unsafe) assertNull(desc.toString(), workToolLabel("Grep", desc))
    }

    @Test fun commandDescriptorsPreferTrustedIntentThenReuseCommandSummary() {
        val gitIntent = JSONObject("""{"kind":"command","toolName":"Bash","command":"cd /repo && git status --short","intent":{"action":"gitStatus"}}""")
        assertEquals("git status", workToolLabel("Bash", gitIntent))
        val readIntent = JSONObject("""{"kind":"command","toolName":"exec","command":"cat /repo/src/App.kt","intent":{"action":"read","target":"App.kt","path":"/repo/src/App.kt"}}""")
        assertEquals("查看 App.kt", workToolLabel("exec", readIntent))
        val searchIntent = JSONObject("""{"kind":"command","toolName":"exec","command":"rg -n timeout /repo/src/App.kt","intent":{"action":"search","target":"timeout","path":"/repo/src/App.kt"}}""")
        assertEquals("搜索 App.kt · timeout", workToolLabel("exec", searchIntent))
        val gradleFallback = JSONObject("""{"kind":"command","toolName":"Bash","command":"./gradlew :app:test","intent":{"action":"test"}}""")
        assertEquals("gradle test", workToolLabel("Bash", gradleFallback))
        val plainGit = JSONObject("""{"kind":"command","toolName":"Bash","command":"git diff --stat","description":"ignore me"}""")
        assertEquals("git diff", workToolLabel("Bash", plainGit))
        val cleanCurl = JSONObject("""{"kind":"command","toolName":"Bash","command":"curl -fsSL -o demo.zip https://example.invalid/demo.zip","intent":{"action":"fetch","target":"https://example.invalid/demo.zip"}}""")
        assertEquals("curl demo.zip", workToolLabel("Bash", cleanCurl))
        val intentOnly = JSONObject("""{"kind":"command","toolName":"exec","command":"","intent":{"action":"gitLog"}}""")
        assertEquals("git log", workToolLabel("exec", intentOnly))
        try {
            catalogue = loadLanguage("en", "values-en")
            assertEquals("View App.kt", workToolLabel("exec", readIntent))
            assertEquals("Search App.kt · timeout", workToolLabel("exec", searchIntent))
        } finally {
            catalogue = chinese
        }
    }

    @Test fun rejectsUntrustedSensitiveTruncatedOrContradictoryCommands() {
        val bad = listOf(
            JSONObject("""{"kind":"command","command":"git status","intent":{"action":"gitDiff"}}"""),
            JSONObject("""{"kind":"command","command":"rm -rf /tmp/demo","intent":{"action":"gitStatus"}}"""),
            JSONObject("""{"kind":"command","command":"rm -rf /tmp/demo","intent":{"action":"read","target":"App.kt"}}"""),
            JSONObject("""{"kind":"command","command":"cat /repo/src/App.kt","intent":{"action":"read","target":"Other.kt"}}"""),
            JSONObject("""{"kind":"command","command":"cat ~/.env","intent":{"action":"read","target":"App.kt"}}"""),
            JSONObject("""{"kind":"command","command":"curl -H 'Authorization: Bearer dummy' https://example.invalid"}"""),
            JSONObject("""{"kind":"command","command":"curl -o demo.zip https://example.invalid/demo.zip?token=1","intent":{"action":"fetch","target":"https://example.invalid/demo.zip?token=1"}}"""),
            JSONObject("""{"kind":"command","command":"git status && cat $(pwd)"}"""),
            JSONObject("""{"kind":"command","command":"git status…"}"""),
            JSONObject("""{"kind":"command","command":"git status..."}"""),
            JSONObject("""{"kind":"command","command":"{\"cmd\":\"git status\"}"}"""),
            JSONObject("""{"kind":"command","command":"await tools.exec_command({cmd:\"git status\"})"}"""),
            JSONObject("""{"kind":"command","command":"echo hello","description":"git status"}"""),
            JSONObject("""{"kind":"command","command":"${"a".repeat(4097)}"}"""),
            JSONObject("""{"kind":"command","command":"ls src","intent":{"action":"list","target":"~/.ssh"}}""")
        )
        for (desc in bad) assertNull(desc.toString(), workToolLabel("Bash", desc))

        val nonDetail = listOf(
            JSONObject("""{"kind":"web","mode":"fetch","target":"https://example.invalid"}"""),
            JSONObject("""{"kind":"web","mode":"search","target":"private query"}"""),
            JSONObject("""{"kind":"todo"}"""),
            JSONObject("""{"kind":"task","description":"secret plan"}"""),
            JSONObject("""{"kind":"mcp","server":"s","tool":"t","detail":"secret"}"""),
            JSONObject("""{"kind":"dynamic","tool":"t","detail":"secret"}"""),
            JSONObject("""{"kind":"collab","tool":"wait","prompt":"secret"}"""),
            JSONObject("""{"kind":"wait","durationMs":1000}"""),
            JSONObject("""{"kind":"generic","toolName":"Bash","detail":"git status"}""")
        )
        for (desc in nonDetail) assertNull(desc.toString(), workToolLabel("Bash", desc))
        assertNull(workToolLabel("ls", JSONObject("""{"kind":"command","command":"ls src"}""")))
        val longSearch = JSONObject("""{"kind":"search","mode":"grep","pattern":"FirstKeyword|SecondKeyword|ThirdKeyword","path":"/repo/SomeFile.kt"}""")
        val capped = requireNotNull(workToolLabel("Grep", longSearch))
        assertTrue(capped.endsWith("…"))
        assertEquals(30, capped.codePointCount(0, capped.length))
        assertFalse('\n' in capped)
    }

    @Test fun taskPushMarksOverlengthAndProjectedInputsAsPartial() {
        val longCmd = JSONObject().put("command", "git status # " + "z".repeat(4200))
        val overlength = JSONObject().put("sessionId", "s").put("event", JSONObject()
            .put("type", "tool_use")
            .put("data", JSONObject().put("toolName", "Bash").put("toolUseId", "t1").put("input", longCmd)))
        val overCall = requireNotNull(TaskPush.parse("maker:event", overlength).single().previewTool)
        assertTrue(overCall.inputPartial)
        assertEquals(4096, overCall.input?.length)
        assertEquals("运行命令", overCall.label().action)

        val projected = JSONObject().put("sessionId", "s").put("event", JSONObject()
            .put("type", "tool_use")
            .put("agentMeta", JSONObject().put("remoteContentTruncated", true))
            .put("data", JSONObject().put("toolName", "Read").put("toolUseId", "t2")
                .put("input", JSONObject().put("file_path", "/repo/App.kt"))))
        val projCall = requireNotNull(TaskPush.parse("maker:event", projected).single().previewTool)
        assertTrue(projCall.inputPartial)
        assertEquals("读取文件", projCall.label().action)

        val nullInput = JSONObject().put("sessionId", "s").put("event", JSONObject()
            .put("type", "tool_use")
            .put("data", JSONObject().put("toolName", "Bash").put("toolUseId", "t3")
                .put("input", JSONObject.NULL)))
        val nullCall = requireNotNull(TaskPush.parse("maker:event", nullInput).single().previewTool)
        assertNull(nullCall.input)
        assertFalse(nullCall.inputPartial)
        assertEquals("运行命令", nullCall.label().action)

        val flags = listOf(
            JSONObject().put("__deviceLinkTruncated", true),
            JSONObject().put("mobilePayloadProjected", true),
            JSONObject().put("mobileToolInputProjection", JSONObject().put("projected", true))
        )
        for (extra in flags) {
            val data = JSONObject().put("toolName", "Bash").put("toolUseId", "t4")
                .put("input", JSONObject().put("command", "git status"))
            for (k in extra.keys()) data.put(k, extra.get(k))
            val ev = JSONObject().put("sessionId", "s").put("event", JSONObject()
                .put("type", "tool_use").put("data", data))
            val call = requireNotNull(TaskPush.parse("maker:event", ev).single().previewTool)
            assertTrue(extra.toString(), call.inputPartial)
            assertEquals("运行命令", call.label().action)
        }
    }
}
