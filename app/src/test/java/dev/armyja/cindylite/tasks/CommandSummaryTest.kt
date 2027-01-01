package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.catalogue
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CommandSummaryTest : LocalizedTest() {
    private fun call(command: String, name: String = "exec_command") =
        ToolCall("row", "use", name, JSONObject().put("cmd", command).toString())

    private fun label(command: String) = call(command).label().action

    @Test fun fourDifferentSearchesUseLocationAndTerms() {
        assertEquals("搜索 ui/ · 动画循环|逐帧动画", label(
            """source ~/.demo_env && export TRACE=off && /bin/zsh -lc 'cd /work/demo && rg -n "rememberInfiniteTransition|infiniteRepeatable|withFrameNanos" app/ui/'"""))
        assertEquals("搜索 TaskBoard.kt · 任务状态", label(
            """rg --type kotlin -C 3 'Session|IN_PROGRESS|Running' app/ui/TaskBoard.kt"""))
        assertEquals("搜索 SmoothProse.kt · class|fun…", label(
            """rg -g '*.kt' '\b(class|fun|volatile)\s+[0-9]{2,3}' app/ui/SmoothProse.kt"""))
        assertEquals("搜索 7处 · 定时器|动效开关", label(
            """rg -e 'VisibleTimer|LocalVisible' --regexp=LocalMotion ui/{A,B,C,D,E,F,G}.kt"""))
    }

    @Test fun sameParentMergesWithinOneCallWithoutCombiningDifferentDirectories() {
        val raw = "cd demo && rg CachePolicy src/cache;rg PreloadKey src/cache"
        assertEquals("搜索 cache/ (2处) · CachePolicy|…", label(raw))
        assertEquals("搜索 ui/ (4处) · 动画循环|任务状态|定时器|…",
            label("rg infiniteRepeatable ui/A.kt; rg Running ui/B.kt\nrg VisibleTimer ui/; rg LocalMotion ui/C.kt"))
        assertEquals("搜索 aa/ · Foo · 搜索 bb/ · Bar", label("rg Foo aa && grep -r Bar bb"))
    }

    @Test fun quotingPipelinesAndRegexNoiseNeverBecomeExtraActions() {
        assertEquals("搜索 src/ · TODO", label("""cd /demo; grep -R 'TODO: "x"' src | head -n 20 | less"""))
        assertEquals("搜索 src/ · foo|BAR|done", label("""rg -n 'foo;BAR&&bar|done|true|48' src"""))
        assertEquals("搜索 . · flag", label("""rg -- '-flag'"""))
        assertEquals("搜索 src/ · Ready|Next", label("""grep -rne Ready -e Next src"""))
        assertEquals("查看 config.demo", label("cd /demo && cat src/config.demo | tail -n 80 | less"))
        assertEquals("查看 ABC file.md", label("""cat "/path/ABC file.md" # comment"""))
        assertEquals("git status · git diff", label("env CODE=1 git status || git diff --stat"))
    }

    @Test fun handlesArgvAndEncodedEnvelopesWithoutLosingBoundaries() {
        val raw = """{"input":"{\"argv\":[\"bash\",\"-lc\",\"git -C /work/demo status --short\"]}"}"""
        val wrapped = ToolCall("r", "u", "local_shell", raw)
        assertEquals("git status", wrapped.label().action)
        assertNull(wrapped.originalCommand())
        assertEquals("搜索 src/ · alpha|beta", wrapped.copy(input =
            """{"arguments":{"command":["rg","alpha|beta","src"]}}""").label().action)
        assertEquals("搜索 src/ · alpha|git|status", wrapped.copy(input =
            """["rg","alpha; git status","src"]""").label().action)
        assertEquals("查看目录 · 搜索 . · 逐帧动画", label(
            """pwsh -NoProfile -Command "Get-ChildItem -Recurse -Filter *.kt | Select-String 'withFrameNanos'" """))
        assertEquals("git diff", label("""cmd.exe /c "git diff" """))
    }

    @Test fun codeModeAcceptsOnlyStaticLiterals() {
        fun code(text: String) = ToolCall("r", "u", "functions.exec", JSONObject().put("code", text).toString())
        assertEquals("git status", code("""await tools.exec_command({cmd:"git status"})""").label().action)
        assertEquals("运行命令", code("""await tools.exec_command({cmd:"git " + action})""").label().action)
        assertEquals("运行命令", code("""await tools.exec_command({cmd:build()})""").label().action)
        assertEquals("运行命令", code("""await tools.exec_command({cmd:"git log"}); await tools.exec_command({cmd:"git status"})""").label().action)
    }

    @Test fun safeActionsNeverRepeatDescriptionsUrlsOrUnrecognizedArguments() {
        assertEquals("curl archive.zip", label("curl -fsSL -o archive.zip https://example.invalid/demo.zip"))
        assertEquals("gradle testDebugUnitTest", label("./gradlew --offline :app:testDebugUnitTest"))
        assertEquals("git log", label("git -c color.ui=never log --oneline"))
        assertEquals("运行命令", label("unknown demo"))
        assertEquals("运行命令", label("echo something; pwd; cd home"))
        assertEquals("git diff", ToolCall("r", null, "Bash",
            """{"command":"git diff","description":"ignore","displayCommand":"cat hidden.md"}""").label().action)
    }

    @Test fun sensitiveMalformedAndTruncatedCommandsStayGeneric() {
        for (raw in listOf("curl -H 'Authorization: Bearer dummy' --user demo:pass https://example.invalid",
            "curl https://example.invalid/demo?key=value", "rg 'private_key' src", "rg user@example.invalid",
            "cat ~/.env", "cat id_rsa", "cat test.pem", "rg 'unterminated", "git status && cat $(pwd)",
            "rg 'sec''ret' src", "rg https://example.invalid/demo", "rg 'name=private' src",
            "rg 'x' " + "z".repeat(4100), "cat " + "a".repeat(34) + ".kt")) {
            assertEquals("运行命令", label(raw))
        }
        val ok = call("git diff")
        assertEquals("git diff", ok.label().action)
        assertEquals("运行命令", ok.copy(inputPartial = true).label().action)
        assertNull(ok.copy(inputPartial = true).originalCommand())
        for (bad in listOf("""{"cmd":"git status","command":"git diff"}""", """{"argv":["git",3]}""",
            """{"description":"git diff"}""", """{"command":""", "[".repeat(1000) + "]".repeat(1000))) {
            assertEquals("运行命令", ok.copy(input = bad).label().action)
        }
    }

    @Test fun detailRetainsTheOriginalAcrossProjectionAndLabelCaching() {
        val cmd = "/bin/bash -lc 'cd /demo && git status'\ncat docs/README.md"
        val input = JSONObject().put("command", cmd).put("timeout", 12)
        val row = JSONObject().put("id", "test").put("role", "tool_use").put("toolUseId", "sample")
            .put("content", JSONObject().put("toolName", "Bash").put("input", input))
        val parsed = requireNotNull(row.toolCall())
        repeat(2) { assertEquals("git status · 查看 README.md", parsed.label().action) }
        assertEquals(cmd, parsed.originalCommand())
        assertEquals(input.toString(), parsed.input)
        assertEquals("运行命令", requireNotNull(row.put("agentMeta",
            JSONObject().put("remoteContentTruncated", true)).toolCall()).label().action)
    }

    @Test fun capsSingleLineAndSeparatesLocales() {
        val raw = "rg 'FirstKeyword|SecondKeyword|ThirdKeyword' SomeFile.kt"
        val text = label(raw)
        assertTrue(text.endsWith("…"))
        assertEquals(30, text.codePointCount(0, text.length))
        assertFalse(text.contains('\n'))
        val cmd = call("rg LocalMotion ui")
        assertEquals("搜索 ui/ · 动效开关", cmd.label().action)
        try {
            catalogue = loadLanguage("en", "values-en")
            assertEquals("Search ui/ · Motion", cmd.label().action)
        } finally { catalogue = chinese }
        assertEquals("搜索 ui/ · 动效开关", cmd.label().action)
    }
}
