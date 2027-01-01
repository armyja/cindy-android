package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.ToolCall
import org.junit.Assert.*
import org.junit.Test

class MessageSlicesTest {
    @Test fun prependAppendAndSameIdCorrectionsOnlyRebuildChangedRows() {
        val cache = MessageSlices<String>()
        val rows = List(1000) { Message("m$it", "assistant", "first $it", it.toLong()) }
        var calls = 0
        fun split(row: Message) = listOf(row.text).also { calls++ }
        val first = cache.update(rows, ::split)
        assertSame(first, cache.update(rows, ::split))
        val append = cache.update(rows + Message("tail", "user", "tail", 1001), ::split)
        assertSame(first[200], append[200])
        assertEquals(1001, calls)
        val next = cache.update(listOf(Message("before", "assistant", "before", -1)) +
            rows.mapIndexed { i, row -> if (i == 300) row.copy(text = "fixed") else row.copy() }, ::split)
        assertSame(first[200], next[201])
        assertEquals(listOf("fixed"), next[301])
        assertEquals(1003, calls)
        cache.update(emptyList(), ::split)
        assertNotSame(first[0], cache.update(listOf(rows[0]), ::split)[0])
    }

    @Test fun keepToolsOutOfBodyCacheAndRefreshMetadata() {
        val cache = MessageSlices<String>()
        val row = Message("m", "assistant", "same", 42, author = "old")
        fun split(item: Message) = listOf(item.author ?: "")
        cache.update(listOf(row), ::split)
        val tool = row.copy(tool = ToolCall("call", "use", "Read", "{}"))
        val result = cache.update(listOf(row.copy(author = "new"), tool), ::split)
        assertEquals(listOf("new"), result.first())
        assertTrue(result.last().isEmpty())
    }
}
