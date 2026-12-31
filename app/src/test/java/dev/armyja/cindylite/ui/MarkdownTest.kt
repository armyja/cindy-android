package dev.armyja.cindylite.ui

import androidx.compose.ui.text.style.TextAlign
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.RecentHistory
import org.junit.Assert.*
import org.junit.Test

class MarkdownTest {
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
