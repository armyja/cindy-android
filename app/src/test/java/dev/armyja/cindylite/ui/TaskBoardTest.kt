package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.pendingCount
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class TaskBoardTest : LocalizedTest() {
    private val mac = Computer("host", "Studio Mac", "darwin", true, true, false)
    private val pc = Computer("host/team", "Office PC", "win32", true, true, false)
    private val today = LocalDate.of(2027, 1, 2)
    private fun daysAgo(days: Long) = today.minusDays(days).atTime(12, 0)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val task = Task("a", "整理报告", "/work/Android", "codex", "Example-5",
        daysAgo(0), false, "核对周报附件")
    private val waiting = Attention(task.id, "等待确认", "needs-interaction")

    private fun BoardEntry.accepts(
        query: String = "", project: String? = null, status: Group? = null, period: Period? = null
    ) = matches(query, project, status, period, today)

    @Test fun attentionOwnsTheFirstSectionEvenWhenTheTaskIsPinnedRunningOrMarkedDone() {
        val tasks = listOf(
            task.copy(running = true, pinnedAt = 1),
            task.copy(id = "pin", pinnedAt = 99),
            task.copy(id = "error", inboxHandledAt = 20, activityAt = 10),
            task.copy(id = "input", needsInput = true, running = true)
        )
        val board = BoardSnapshot(mac, tasks, listOf(waiting, Attention("error", "执行出错", "error")))
        val entries = boardEntries(listOf(board))
        val bySection = entries.groupBy { it.section }
        assertEquals(listOf(Group.ACTION, Group.PINNED), Group.entries.filter { it in bySection })
        assertEquals(setOf("a", "input", "error"), bySection.getValue(Group.ACTION).map { it.id }.toSet())
        assertEquals(board.pendingCount(), bySection.getValue(Group.ACTION).size)
        assertEquals("pin", bySection.getValue(Group.PINNED).single().id)
        val pinnedAlert = entries.single { it.id == "a" }
        assertTrue(pinnedAlert.accepts(status = Group.PINNED))
        assertTrue(pinnedAlert.accepts(status = Group.ACTION))
        assertFalse(pinnedAlert.accepts(status = Group.RUNNING))
        assertEquals(tasks.size, entries.size)
    }

    @Test fun deduplicatesPerDeviceWithoutJoiningAlertsAcrossDevicesOrInventingTasks() {
        val first = BoardSnapshot(mac, listOf(task, task, task.copy(id = "team/b")),
            listOf(waiting, waiting, Attention("b", "仅另一台有此任务", "error")))
        val second = BoardSnapshot(pc, listOf(task, task.copy(id = "b")),
            listOf(Attention("orphan", "没有任务", "needs-interaction")))
        val entries = boardEntries(listOf(first, second))
        assertEquals(4, entries.size)
        // host/team + b and host + team/b would collide if separated only by a slash.
        assertEquals(4, entries.map { it.key }.distinct().size)
        assertEquals(2, entries.count { it.id == task.id })
        assertEquals(mac, entries.single { it.group == Group.ACTION }.computer)
        assertTrue(entries.filter { it.computer == pc }.all { it.alert == null })
        assertTrue(boardEntries(listOf(first.copy(tasks = emptyList()))).isEmpty())
    }

    @Test fun pinnedTasksKeepTheirUnderlyingStatusForFiltersAndOrderByPinTime() {
        val board = BoardSnapshot(mac, listOf(
            task.copy(id = "done", pinnedAt = 5, inboxHandledAt = 20, activityAt = 20),
            task.copy(id = "active", pinnedAt = 10, running = true, updatedAt = daysAgo(6)),
            task.copy(id = "old", updatedAt = daysAgo(4), inboxHandledAt = 20, activityAt = 21),
            task.copy(id = "finished", completed = true)
        ), listOf(Attention("finished", "执行完成", "completed")))
        val entries = boardEntries(listOf(board))
        assertEquals(listOf("active", "done"), entries.filter { it.section == Group.PINNED }.map { it.id })
        fun ids(group: Group) = entries.filter { it.accepts(status = group) }.map { it.id }
        assertEquals(listOf("active", "done"), ids(Group.PINNED))
        assertEquals(listOf("active"), ids(Group.RUNNING))
        assertEquals(listOf("done"), ids(Group.DONE))
        assertEquals(listOf("finished", "old"), ids(Group.RECENT))
        assertTrue(ids(Group.ACTION).isEmpty())
    }

    @Test fun searchMatchesVisibleTaskMetadataAndCombinesWithExactProjectAndStatus() {
        val row = BoardEntry(mac, task, waiting)
        for (query in listOf("STUDIO", "报告", "android", "附件", "CODEX", "example-5")) {
            assertTrue(query, row.accepts(query, "/work/Android", Group.ACTION, Period.TODAY))
        }
        assertFalse(row.accepts("不匹配"))
        assertFalse(row.accepts("报告", project = "/else/Android"))
        assertFalse(row.accepts("报告", status = Group.DONE))
        assertFalse(row.accepts("报告", period = Period.YESTERDAY))
        assertFalse(row.accepts(project = ""))
        val dialogue = BoardEntry(mac, task.copy(workingDir = null), null)
        assertTrue(dialogue.accepts(project = ""))
        assertFalse(dialogue.accepts(project = "/work/Android"))
    }

    @Test fun dateFiltersUseLocalCalendarBoundariesAndRejectUnknownTimes() {
        val sample = listOf(-1L, 0L, 1L, 6L, 7L)
        fun matching(period: Period) = sample.filter { days ->
            BoardEntry(mac, task.copy(updatedAt = daysAgo(days)), null).accepts(period = period)
        }
        assertEquals(listOf(0L), matching(Period.TODAY))
        assertEquals(listOf(1L), matching(Period.YESTERDAY))
        assertEquals(listOf(0L, 1L, 6L), matching(Period.WEEK))
        val undated = BoardEntry(mac, task.copy(updatedAt = 0), null)
        assertTrue(undated.accepts())
        assertTrue(Period.entries.none { undated.accepts(period = it) })
    }
}
