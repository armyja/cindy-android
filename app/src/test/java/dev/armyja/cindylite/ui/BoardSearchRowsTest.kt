package dev.armyja.cindylite.ui

import androidx.compose.ui.graphics.Color
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.Buddy
import dev.armyja.cindylite.tasks.Task
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class BoardSearchRowsTest : LocalizedTest() {
    private val mac = Computer("device", "Mac", "darwin", true, true, false)
    private val pc = Computer("device/team", "PC", "win32", true, true, false)
    private val today = LocalDate.of(2027, 1, 2)
    private val task = Task("a", "Plan", "/workspace", "codex", "example",
        today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(), false, "Latest")
    private fun hit(computer: Computer = mac, result: Task = task, snippet: String = "Earlier message") =
        BoardSearchHit(computer, result, snippet, "message-1")

    @Test fun localResultsAppearWithoutWaitingAndKeepTheirFlagsWhenMoreMatchesArrive() {
        val waiting = Attention("a", "Review", "needs-interaction")
        val local = BoardEntry(mac, task.copy(pinnedAt = 10), waiting)
        val titleMatch = BoardEntry(mac, task.copy(id = "b", title = "Message draft"), null)
        val previewMatch = BoardEntry(pc, task.copy(id = "c", preview = "Recorded MESSAGE"), null)
        val entries = listOf(local, titleMatch, previewMatch)
        val devices = listOf(mac, pc)
        val initial = boardSearchRows(entries, "message", emptyList(), devices, BoardSource.LIVE)
        assertEquals(listOf("b", "c"), initial.map { it.id })
        val more = boardSearchRows(entries, "message",
            listOf(hit(result = task.copy(title = "Stale", running = true)), hit(), hit(result = titleMatch.task, snippet = "")),
            devices, BoardSource.LIVE)
        assertEquals(listOf("b", "c", "a"), more.map { it.id })
        val result = more.last()
        assertSame(local.task, result.task)
        assertSame(local.task, result.hit?.task)
        assertEquals("Latest", result.preview)
        assertEquals("Earlier message", result.hit?.snippet)
        assertEquals("message-1", result.hit?.clientId)
        assertEquals(Group.ACTION, result.section)
        assertTrue(result.matches("", "/workspace", Group.PINNED, Period.TODAY, today))
        assertFalse(result.matches("", "/wrong", Group.ACTION, null, today))
        assertFalse(result.matches("", null, Group.RUNNING, null, today))
        assertFalse(result.matches("", null, null, Period.YESTERDAY, today))
        assertSame(entries, boardSearchRows(entries, "  ", listOf(hit()), devices, BoardSource.LIVE))
    }

    @Test fun extrasStaySeparateForDifferentComputersAndNeverCrossScopeOrIncludeBuddyRooms() {
        val offline = mac.copy(id = "off", online = false)
        val phone = pc.copy(id = "phone", platform = "android")
        val hits = listOf(
            hit(mac, task.copy(id = "team/b")), hit(pc, task.copy(id = "b")), hit(), hit(pc),
            hit(mac, task.copy(id = "buddy")), hit(offline), hit(phone), hit(mac, task.copy(archived = true))
        )
        val people = mapOf(mac.copy(name = "Old name") to listOf(Buddy("bot", "Buddy", "", "buddy")))
        val results = boardSearchRows(emptyList(), "message", hits, listOf(mac, pc, offline, phone), BoardSource.LIVE, people)
        assertEquals(4, results.size)
        assertEquals(4, results.map { it.key }.toSet().size)
        assertTrue(results.none { it.listed || it.task.archived || it.id == "buddy" })
        assertEquals(listOf("b", "a"), boardSearchRows(emptyList(), "message", hits, listOf(pc), BoardSource.LIVE).map { it.id })
        val archived = boardSearchRows(emptyList(), "message", hits, listOf(mac), BoardSource.ARCHIVED).single()
        assertTrue(archived.matches("", null, Group.ARCHIVED, null, today))
        assertFalse(archived.matches("", null, null, null, today))
    }

    @Test fun mixedArchiveSearchKeepsTheLiveCopyButNeverStealsItsStaleExcerpt() {
        assertEquals(BoardSource.LIVE, TaskFilter().source)
        assertEquals(BoardSource.ARCHIVED, TaskFilter(statuses = setOf(Group.ARCHIVED)).source)
        val filter = TaskFilter(statuses = setOf(Group.ARCHIVED, Group.RUNNING))
        assertEquals(BoardSource.BOTH, filter.source)
        val live = BoardEntry(mac, task.copy(running = true, pinnedAt = 1), null)
        val stale = BoardEntry(mac, task.copy(archived = true), null)
        val other = BoardEntry(pc, task.copy(archived = true), null)
        val entries = combineBoardRows(listOf(live), listOf(stale, other))
        assertEquals(listOf(live, other), entries)
        val archivedHits = listOf(hit(mac, stale.task), hit(pc, other.task))
        val devices = listOf(mac, pc)
        assertEquals(listOf(pc), boardSearchRows(entries, "message", archivedHits, devices,
            filter.source).map { it.computer })
        val activeHit = hit(mac, live.task, "live message")
        for (hits in listOf(archivedHits + activeHit, listOf(activeHit) + archivedHits)) {
            val results = boardSearchRows(entries, "message", hits, devices, filter.source)
            val sections = filteredBoardSections(results, today, filter)
            assertEquals(2, sections.count)
            assertEquals("live message", sections.groups.getValue(Group.RUNNING).single().hit?.snippet)
            assertEquals(pc, sections.groups.getValue(Group.ARCHIVED).single().computer)
        }
    }

    @Test fun aBodyExcerptKeepsWholeCharactersAndHighlightsOnlyLiteralOccurrences() {
        val first = "😀".repeat(16)
        val text = boardExcerpt(first + "Needle\n next  NEEDLE", "needle")
        assertEquals("…" + "😀".repeat(12) + "Needle next NEEDLE", text)
        val highlighted = boardHighlight(text, "nEEdle", Color.Blue)
        assertEquals(listOf("Needle", "NEEDLE"), highlighted.spanStyles.map { text.substring(it.start, it.end) })
        assertEquals(1, boardHighlight("match [a-z] exactly", "[a-z]", Color.Blue).spanStyles.size)
        assertTrue(boardHighlight("abc", " ", Color.Blue).spanStyles.isEmpty())
        assertEquals("No highlight", boardExcerpt("No highlight", "missing"))
    }
}
