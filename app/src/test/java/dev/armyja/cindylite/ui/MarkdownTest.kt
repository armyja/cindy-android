package dev.armyja.cindylite.ui

import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.RecentHistory
import org.junit.Assert.*
import org.junit.Test

class MarkdownTest {
    @Test fun plainHistoryCanDisplayBuddyNamesWithoutAWebActionAndCodeStaysLiteral() {
        fun display(text: String) = buildAnnotatedString {
            appendMarkdownLine(text, SpanStyle()) { error("unexpected link action") }
        }.text
        val link = "[Mia \\[QA\\]](cindy://bot/bot_2)"
        assertEquals("请 @Mia [QA] 看一下", display("请 $link 看一下"))
        assertEquals(link, display("`$link`"))
        assertEquals("普通 @Mia", display("普通 @Mia"))
        assertEquals("[abc](cindy://bot/)", display("[abc](cindy://bot/)"))
    }

    @Test fun folderLinksKeepSpacesAndBracketsAndIgnoreCode() {
        val source = "打开 [备份](</demo/Release Files/预览 (2)/>) 和 [工作区](~/project/)"
        val links = inlineTokens.findAll(source).toList()
        assertEquals(listOf("备份", "工作区"), links.map { it.groupValues[3] })
        val paths = links.map { requireNotNull(folderDestination(it.groupValues[4])).trimEnd('/') }
        assertEquals(listOf("/demo/Release Files/预览 (2)", "~/project"), paths)
        assertTrue(inlineTokens.findAll("`[目录](/demo/)`").none { it.groups[4] != null })
        assertTrue(inlineTokens.findAll("[未完成](</demo/Release Files/").none())
        assertEquals("/demo/Release Files", folderDestination("/demo/Release%20Files"))
        assertNull(folderDestination("<//otherhost/share/>"))
        assertNull(folderDestination("</demo/../other>"))
    }

    @Test fun directoryLinksDoNotStealWebOrTaskLinks() {
        val source = """[Web](https://example.org/dir) [Task](cindy://session/id) [Local](C:\Demo)"""
        val urls = inlineTokens.findAll(source).map { it.groupValues[4] }.toList()
        assertEquals(listOf("https://example.org/dir", "cindy://session/id", "C:\\Demo"), urls)
        assertNull(folderDestination(urls.first()))
        assertNull(folderDestination(urls[1]))
        assertEquals(urls.last(), folderDestination(urls.last()))
    }

    @Test fun tableSupportsEscapedPipesAndAlignment() {
        val parts = markdownBlocks("## 小结\n|A|B|C|\n|:--|:-:|--:|\n|a\\|b|`x|y`|三|\n结束", false)
        assertEquals(3, parts.size)
        val table = parts[1] as Block.Grid
        assertEquals(listOf("a|b", "`x|y`", "三"), table.rows.single())
        assertEquals(listOf(TextAlign.Start, TextAlign.Center, TextAlign.End), table.align)
    }

    @Test fun streamDoesNotSplitTablesOrParseFencedSource() {
        val table = "A | B\n--- | ---\n" + "one | two\n".repeat(300)
        assertEquals(300, (markdownBlocks(table, false).single() as Block.Grid).rows.size)
        assertTrue(tableBoundary(table, 0, 768) >= table.length - 1)
        assertEquals(4, tableBoundary("head\n" + table, 0, 1536))
        assertTrue(markdownBlocks("```txt\n$table```", false).single() is Block.Code)
        assertTrue(markdownBlocks(table, true).single() is Block.Code)
    }

    @Test fun incompleteStreamRemainsReadable() {
        assertTrue(markdownBlocks("A | B\n--- | :", false).single() is Block.Prose)
        assertEquals(1, (markdownBlocks("A|B\n---|---\nsmall|", false).single() as Block.Grid).rows.size)
    }

    @Test fun recentHistoryIsIsolatedAndDoesNotReplayUnconfirmedSends() {
        val cache = RecentHistory()
        val key = RecentHistory.Key("one", "computer", "task")
        val row = Message("id", "assistant", "text", 1L)
        cache.put(key, listOf(row, row.copy(id = "pending/1")), null)
        assertEquals(listOf(row), cache.get(key)?.rows)
        assertNull(cache.get(key.copy(source = "another")))
        assertNull(cache.get(key.copy(owner = "other")))
        cache.clear()
        assertNull(cache.get(key))
    }
}
