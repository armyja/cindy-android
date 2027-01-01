package dev.armyja.cindylite.ui

import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.Task
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ArchivedTaskBoardTest {
    private val desktop = Computer("pc", "Desktop", "darwin", true, true, false)
    private val today = LocalDate.of(2027, 1, 2)
    private val now = today.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val archived = Task("old", "Project notes", "/work", "codex", "Example", now,
        running = true, preview = "Review", pinnedAt = 12, needsInput = true, archived = true)

    @Test fun archiveRequiresExplicitSelectionAndIgnoresOldPinsAndAlerts() {
        val active = archived.copy(id = "live", archived = false)
        val board = BoardSnapshot(desktop, listOf(archived, active), listOf(Attention("old", "Error", "error")))
        val ordinary = boardEntries(listOf(board)).single()
        assertEquals("live", ordinary.id)
        assertFalse(ordinary.matches("", null, Group.ARCHIVED, null, today))

        val row = boardEntries(listOf(board), archived = true).single()
        assertEquals("old", row.id)
        assertNull(row.alert)
        assertEquals(Group.ARCHIVED, row.section)
        val archivedOnly = boardSections(listOf(row), today, status = Group.ARCHIVED)
        assertEquals(1, archivedOnly.count)
        assertEquals(mapOf(Group.ARCHIVED to listOf(row)), archivedOnly.groups)
        assertTrue(boardSections(listOf(row), today).groups.isEmpty())
        assertFalse(row.matches("", null, null, null, today))
        assertEquals(listOf(Group.ARCHIVED),
            Group.entries.filter { row.matches("", null, it, null, today) })
        assertTrue(row.matches("notes", "/work", Group.ARCHIVED, Period.TODAY, today))
        assertFalse(row.matches("", "/other", Group.ARCHIVED, Period.TODAY, today))
        assertFalse(row.matches("", null, Group.ARCHIVED, Period.YESTERDAY, today))
    }

    @Test fun archiveSortsByTimeAndKeepsMatchingIdsOnDifferentComputers() {
        val recent = archived.copy(pinnedAt = null, updatedAt = now + 5)
        val other = desktop.copy(id = "other", name = "Laptop")
        val boards = listOf(BoardSnapshot(desktop, listOf(archived, archived), emptyList()),
            BoardSnapshot(other, listOf(recent), emptyList()))
        assertTrue(boardEntries(boards).isEmpty())
        val rows = boardEntries(boards, archived = true)
        assertEquals(listOf("other", "pc"), rows.map { it.computer.id })
        assertEquals(2, rows.map { it.key }.distinct().size)
        assertEquals(other, rows.single { it.matches("laptop", null, Group.ARCHIVED, null, today) }.computer)
        assertTrue(boardEntries(emptyList(), archived = true).isEmpty())
    }
}
