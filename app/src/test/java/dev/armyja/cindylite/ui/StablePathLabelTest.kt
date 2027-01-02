package dev.armyja.cindylite.ui

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.PathSpans
import org.junit.Assert.*
import org.junit.Test

class StablePathLabelTest {
    private fun render(
        line: String, paths: PathSpans? = null, roomLink: ((String) -> LinkAnnotation.Clickable)? = null
    ) = buildAnnotatedString {
        appendMarkdownLine(line, SpanStyle(), paths) { match ->
            appendPathLink(paths, match.groups[3]!!.value, match.groups[4]!!.value, roomLink)
        }
    }

    @Test fun firstFrameAndPendingChecksKeepTheSameLabelsAndSelectionOffsets() {
        val line = "📎 **[start_server.sh](file:///Users/demo/start_server.sh)**，" +
            "[DEPLOYMENT.md](file:///Users/demo/DEPLOYMENT.md) 和 [源码](src/App.ts \"实现\")"
        val plain = render(line)
        assertEquals("📎 start_server.sh，DEPLOYMENT.md 和 源码", plain.text)
        assertFalse(plain.hasLinkAnnotations(0, plain.length))
        for (workdir in listOf(null, "/project")) {
            val paths = PathSpans(workdir)
            val pending = render(line, paths) { error("Task used a room link") }
            assertEquals(plain, pending)
            val expected = listOf("/Users/demo/start_server.sh", "/Users/demo/DEPLOYMENT.md")
            assertEquals(if (workdir == null) expected else expected + "/project/src/App.ts", paths.spans.map { it.path })
            assertEquals(listOf("start_server.sh", "DEPLOYMENT.md", "源码").take(paths.spans.size),
                paths.spans.map { pending.text.substring(it.start, it.end) })
        }
    }

    @Test fun windowsLinksStripOnlyTrailingTitlesAndShareThePrivateRoomDestination() {
        val targets = listOf(
            "/D:/项目 文件/run.ps1:12:3 \"实现\"",
            "/d:\\项目 文件\\run.ps1#L12 '标题'",
            "<D:\\项目 文件\\run.ps1> (title)",
            "<file://localhost/D:/项目%20文件/run.ps1> \"Title (test)\"",
            "file://D:/项目%20文件/run.ps1 (title)",
            "file:////D:/项目 文件/run.ps1"
        )
        val expected = "D:\\项目 文件\\run.ps1"
        for (target in targets) {
            val line = "[脚本]($target)"
            val paths = PathSpans("C:\\work")
            assertEquals(target, "脚本", render(line, paths).text)
            assertEquals(target, expected, paths.spans.single().path)
            val room = render(line) { path ->
                assertEquals(target, expected, path)
                LinkAnnotation.Clickable("folder") { error("Rendering must not open the file") }
            }
            assertEquals("脚本", room.text)
            assertEquals(1, room.getLinkAnnotations(0, room.length).size)
        }
        assertEquals("D:\\", folderDestination("/D:/"))
        assertEquals("/a/Release (2)/b.md", folderDestination("</a/Release (2)/b.md> 'build'"))
        assertEquals("/a/Release (2).md", folderDestination("/a/Release (2).md"))
        val unix = PathSpans("/work")
        assertEquals("脚本", render("[脚本](/D:/demo/a.ps1)", unix).text)
        assertTrue(unix.spans.isEmpty())
    }

    @Test fun unsafeDestinationsCannotActivateTheirLabelsOrNestedPaths() {
        val targets = listOf("file://server/share/a.ps1", "file://user@localhost/D:/x.cmd",
            "<file://localhost.evil/D:/run.ps1> 'demo'", "/D:/a%2fb.ps1 (title)", "/D:/%252e%252e/a.ps1",
            "/D:/CON.ps1", "/D:/Windows/x.cmd", "</D:/.ssh/key> \"run\"", "//server/x.ps1",
            "javascript:alert(1)", "content://localhost/D:/x.cmd", "intent://x/README.md", "v1.2")
        for (target in targets) {
            val paths = PathSpans("C:\\work")
            val line = "[readme.md]($target)"
            assertEquals(target, "readme.md", render(line, paths).text)
            assertTrue(target, paths.spans.isEmpty())
            assertEquals(target, "readme.md", render(line) { error(target) }.text)
        }
        assertNull(folderDestination("src/Main.kt 'relative'"))
        assertNull(folderDestination("xdt-file://open?path=%2Fdocs%2Fa.md"))
        val code = "[literal](/D:/demo/run.ps1)"
        val paths = PathSpans("C:\\work")
        assertEquals(code, render("`$code`", paths).text)
        assertTrue(paths.spans.isEmpty())
    }

    @Test fun bothCandidateLimitsAndOversizedDestinationsLeaveLabelsIntact() {
        val dense = (1..60).joinToString(" ") { "[条目$it](/demo/$it.md)" }
        val paths = PathSpans("/work")
        assertEquals((1..60).joinToString(" ") { "条目$it" }, render(dense, paths).text)
        assertEquals(16, paths.spans.size)
        val rejected = PathSpans("/work")
        val bad = "[拒绝](file://server/private.md) ".repeat(48)
        assertEquals("拒绝 ".repeat(48) + "尾", render(bad + "[尾](/demo/last.md)", rejected).text)
        assertTrue(rejected.spans.isEmpty())
        val oversized = "[超限](file:///demo/" + "a ".repeat(10_000) + "file.ps1)"
        assertEquals("超限", render(oversized) { error("Oversized link") }.text)
        assertTrue(inlineTokens.findAll(oversized.dropLast(1)).none())
    }

    @Test fun webTaskBuddyAndInlineCodeKeepTheirOwnTokenAndOffsetRules() {
        val line = "[站点](https://example.org/wiki/A_(B)) [Mia](cindy://bot/bot_2) " +
            "cindy://session/task [本地](/D:/Demo/run.ps1) `README.md`"
        val paths = PathSpans("D:\\Demo")
        val result = buildAnnotatedString {
            appendMarkdownLine(line, SpanStyle(), paths) { token ->
                when {
                    token.webLink() != null -> append(requireNotNull(token.webLink()).label)
                    token.groups[8] != null -> append("任务")
                    else -> appendPathLink(paths, token.groupValues[3], token.groupValues[4])
                }
            }
        }
        assertEquals("站点 @Mia 任务 本地 README.md", result.text)
        assertEquals(listOf("D:\\Demo\\run.ps1", "D:\\Demo\\README.md"), paths.spans.map { it.path })
        assertEquals(listOf("本地", "README.md"), paths.spans.map { result.text.substring(it.start, it.end) })
    }

    @Test fun completedLinksStayWholeAcrossStreamAndPersistedMessageBoundaries() {
        val prefix = "甲".repeat(759)
        val link = "[部署说明](<file:///demo/" + "dir/".repeat(435) + "a b.md> \"说明\")"
        val text = prefix + link + "。"
        val stream = StreamChunks()
        stream.update(text.take(769))
        val pending = stream.update(text.take(1550)).asReversed()
        assertEquals(prefix + "部署说明", pending.joinToString("") { render(it.text) { error("Unclosed target") }.text })
        val live = stream.update(text).asReversed()
        val user = buildList { splitMessage(Message("m", "user", text, 0), text, 1536) }
        for (parts in listOf(live, user)) {
            assertEquals(text, parts.joinToString("") { it.text })
            assertEquals(prefix + "部署说明。", parts.joinToString("") { render(it.text).text })
            assertTrue(parts.any { link in it.text })
        }
    }
}
