package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ToolResult
import org.junit.Assert.*
import org.junit.Test

class HistoryPagingTest : LocalizedTest() {
    @Test fun prefetchIsViewportBasedAndIgnoresTheNewestEnd() {
        fun wants(left: Int, count: Int, scrolling: Boolean = false, latest: Boolean = false) =
            needsOlderPage(100, 99 - left, count, count * 100, 2100, scrolling, !latest, true)
        assertTrue(wants(23, 22))
        assertFalse(wants(30, 22))
        assertTrue(wants(30, 22, scrolling = true))
        assertFalse(wants(46, 22, scrolling = true))
        assertFalse(wants(1, 22, latest = true))
        assertTrue(needsOlderPage(3, 2, 3, 300, 1800, false, false, false))
        assertFalse(needsOlderPage(20, 2, 3, 1600, 1440, false, true, true))
        assertFalse(needsOlderPage(20, -1, 0, 0, 0, false, false, false))
    }

    private fun tool(id: String, at: Long) = Message(id, "system", "", at,
        tool = ToolCall(id, "use-$id", "Read", "{}", result = ToolResult("r-$id", "ok", createdAt = at + 1)))

    private fun checkProjection(rows: List<Message>, open: Set<String>, result: List<Part>, columns: Int = 32) {
        val all = historyParts(rows, open, rows.map { buildList { addParts(it) } }, replyColumns = columns)
        assertEquals(all.map { it.copy(marks = null) }, result.map { it.copy(marks = null) })
        assertEquals(all.map { it.marks?.size }, result.map { it.marks?.size })
        assertEquals(all.map { it.marks?.closedKey }, result.map { it.marks?.closedKey })
    }

    @Test fun prependingAcrossToolsKeepsTheNewerTurnAndRegroupsTheBoundary() {
        val projection = TimelineHistory(compact = false)
        val rows = listOf(tool("b", 6), Message("question", "user", "hello", 8),
            tool("c", 9), Message("answer", "assistant", "done", 11))
        val open = setOf("tools/b")
        val first = projection.project(rows, open, columns = 32)
        val page = listOf(Message("start", "user", "older", 1),
            Message("text", "assistant", "line\n".repeat(35), 2), tool("a", 4)) + rows
        val next = projection.project(page, open, columns = 32)
        checkProjection(page, open, next)
        assertSame(first.first { it.key == "tools/c" }, next.first { it.key == "tools/c" })
        assertEquals(2, next.single { it.key == "tools/b" }.marks?.size)
        assertFalse(next.single { it.key == "tools/b" }.atTail)
        assertNotNull(next.first { it.key == "text/0" }.fold)
        val prefixed = listOf(tool("intro", 0)) + page
        checkProjection(prefixed, open, projection.project(prefixed, open, columns = 32))
        checkProjection(prefixed, emptySet(), projection.project(prefixed, emptySet(), columns = 32))
        val changed = listOf(tool("old", -1)) + prefixed.dropLast(1) + rows.last().copy(text = "updated")
        checkProjection(changed, emptySet(), projection.project(changed, emptySet(), columns = 32))
    }

    @Test fun imageDeduplicationAndWidthChangesStayCorrectAcrossPages() {
        val projection = TimelineHistory(compact = false)
        val a = "https://example.org/image.png"
        val suffix = listOf(Message("reply", "assistant", "see", 6, taskImages = listOf(a)),
            Message("q", "user", "hello", 7), tool("end", 8))
        projection.project(suffix, emptySet(), columns = 32)
        val more = listOf(tool("before", 4).copy(taskImages = listOf(a))) + suffix
        val next = projection.project(more, emptySet(), columns = 32)
        checkProjection(more, emptySet(), next)
        assertEquals(1, next.count { it.taskPictures.isNotEmpty() })
        val another = listOf(Message("question", "user", "older", 1)) + more
        checkProjection(another, emptySet(), projection.project(another, emptySet(), columns = 95), 95)
    }

    @Test fun tenPagesWithToolRunsMatchFullProjectionWithoutRebuildingTheTail() {
        val projection = TimelineHistory(compact = false)
        val rows = List(200) { i ->
            when (i % 7) {
                0 -> Message("q-$i", "user", "question $i", i.toLong())
                6 -> Message("a-$i", "assistant", "reply $i", i.toLong())
                else -> tool("command-$i", i.toLong())
            }
        }
        var tail: Part? = null
        repeat(10) { page ->
            val input = rows.takeLast(20 * (page + 1))
            val parts = projection.project(input, emptySet(), columns = 32)
            checkProjection(input, emptySet(), parts)
            if (tail != null) assertSame(tail, parts.first())
            tail = parts.first()
        }
    }
}
