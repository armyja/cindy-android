package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolMarksTest {
    private fun row(id: Int, failed: Boolean?) = Message("row-$id", "system", "", id.toLong(),
        tool = ToolCall("row-$id", null, "Read", null,
            result = failed?.let { ToolResult("result-$id", null, failed = it) }))

    @Test fun marksMatchOnlyTheSelectedRunInCallOrder() {
        val rows = listOf(row(0, true), row(1, false), row(2, true), row(3, null), row(4, false))
        val marks = ToolMarks(rows, 1, 4)
        assertEquals("tools/row-1", marks.closedKey)
        assertEquals(3, marks.size)
        assertEquals(1, marks.failures)
        assertEquals(1, marks.pending)
        assertEquals(listOf(ToolOutcome.SUCCESS, ToolOutcome.FAILURE, ToolOutcome.PENDING),
            List(marks.size) { marks.outcome(it, marks.size) })
    }

    @Test fun narrowDisplaysPreserveRareFailuresAtAnyPosition() {
        for (failure in listOf(0, 1, 511, 655, 1023)) {
            val rows = List(1024) { index -> row(index, if (index == failure) true else if (index % 9 == 0) null else false) }
            val marks = ToolMarks(rows, 0, rows.size)
            for (width in listOf(1, 2, 3, 7, 33, 200, 511, 1024)) {
                val display = List(width) { marks.outcome(it, width) }
                assertEquals(1, display.count { it == ToolOutcome.FAILURE })
                val failedColumn = display.indexOf(ToolOutcome.FAILURE)
                assertTrue(failure in (failedColumn * 1024 / width) until ((failedColumn + 1) * 1024 / width))
            }
        }
    }
}
