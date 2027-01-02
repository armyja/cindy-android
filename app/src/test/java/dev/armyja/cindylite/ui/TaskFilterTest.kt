package dev.armyja.cindylite.ui

import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.Task
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class TaskFilterTest {
    private val mac = Computer("host", "Mac", "darwin", true, true, false)
    private val pc = Computer("host/team", "PC", "win32", true, true, false)
    private val today = LocalDate.of(2027, 1, 2)

    private fun daysAgo(days: Long, hour: Int = 12): Long =
        today.minusDays(days).atTime(hour, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun task(
        id: String,
        dir: String? = "/work/a",
        updatedAt: Long = daysAgo(0),
        running: Boolean = false,
        pinnedAt: Long? = null,
        archived: Boolean = false,
        done: Boolean = false,
        needsInput: Boolean = false,
        orcaRole: String? = null,
        workerRunning: Boolean = false
    ) = Task(
        id = id, title = "Task $id", workingDir = dir, agent = "codex", model = "m",
        updatedAt = updatedAt, running = running, preview = "", needsInput = needsInput,
        pinnedAt = pinnedAt, inboxHandledAt = if (done) 20L else null,
        activityAt = if (done) 20L else null, archived = archived,
        orcaRole = orcaRole, workerRunning = workerRunning
    )

    @Test fun defaultOrderAllowsOverlapCountsDistinctAndIncludesWorkerRunning() {
        val actionPinRun = BoardEntry(
            mac, task("apr", running = true, pinnedAt = 20, needsInput = true), null
        )
        val workerPin = BoardEntry(
            mac, task("wp", pinnedAt = 10, orcaRole = "lead", workerRunning = true), null
        )
        val ordinaryRun = BoardEntry(mac, task("run", running = true), null)
        val recent = BoardEntry(mac, task("rec"), null)
        val done = BoardEntry(mac, task("done", done = true), null)
        val pinnedDone = BoardEntry(mac, task("pd", pinnedAt = 5, done = true), null)
        val archived = BoardEntry(mac, task("arch", archived = true, pinnedAt = 99, running = true), null)

        val result = filteredBoardSections(
            listOf(actionPinRun, workerPin, ordinaryRun, recent, done, pinnedDone, archived),
            today,
            TaskFilter()
        )
        assertEquals(6, result.count)
        assertEquals(
            listOf(Group.ACTION, Group.PINNED, Group.RUNNING, Group.RECENT, Group.DONE),
            result.groups.keys.toList()
        )
        assertEquals(listOf("apr"), result.groups.getValue(Group.ACTION).map { it.id })
        assertEquals(listOf("apr", "wp", "pd"), result.groups.getValue(Group.PINNED).map { it.id })
        assertEquals(listOf("apr", "wp", "run"), result.groups.getValue(Group.RUNNING).map { it.id })
        assertEquals(listOf("rec"), result.groups.getValue(Group.RECENT).map { it.id })
        assertEquals(listOf("done"), result.groups.getValue(Group.DONE).map { it.id })
        assertSame(result.groups.getValue(Group.PINNED)[0], result.groups.getValue(Group.RUNNING)[0])
    }

    @Test fun sameTaskIdOnDifferentComputersAndMixedArchivedDoNotShadowValidRows() {
        val macTask = BoardEntry(mac, task("same", running = true, pinnedAt = 1), null)
        val pcTask = BoardEntry(pc, task("same", running = false), Attention("same", "Waiting", "needs-interaction"))
        val dupMac = BoardEntry(mac, task("same", running = true, pinnedAt = 1), null)

        val sections = filteredBoardSections(listOf(macTask, pcTask, dupMac), today, TaskFilter())
        assertEquals(2, sections.count)
        assertEquals(listOf(pc), sections.groups.getValue(Group.ACTION).map { it.computer })
        assertEquals(listOf(mac), sections.groups.getValue(Group.PINNED).map { it.computer })
        assertEquals(listOf(mac), sections.groups.getValue(Group.RUNNING).map { it.computer })

        // An ineligible archived row or out-of-range duplicate must never shadow a matching row.
        val staleArchived = BoardEntry(mac, task("mix", archived = true, updatedAt = daysAgo(40)), null)
        val liveMix = BoardEntry(mac, task("mix", running = true, updatedAt = daysAgo(0)), null)
        val defaultMixed = filteredBoardSections(listOf(staleArchived, liveMix), today, TaskFilter())
        assertEquals(1, defaultMixed.count)
        assertEquals(listOf("mix"), defaultMixed.groups.getValue(Group.RUNNING).map { it.id })
        val archivedMixed = filteredBoardSections(
            listOf(liveMix, staleArchived), today, TaskFilter(statuses = setOf(Group.ARCHIVED))
        )
        assertEquals(1, archivedMixed.count)
        assertEquals(listOf("mix"), archivedMixed.groups.getValue(Group.ARCHIVED).map { it.id })
        val staleOld = BoardEntry(mac, task("rng", updatedAt = daysAgo(30)), null)
        val freshInRange = BoardEntry(mac, task("rng", updatedAt = daysAgo(0)), null)
        val ranged = filteredBoardSections(listOf(staleOld, freshInRange), today, TaskFilter(days = 7))
        assertEquals(1, ranged.count)
        assertEquals(listOf("rng"), ranged.groups.getValue(Group.RECENT).map { it.id })
        // Legacy boardSections shares the same non-shadowing dedupe core.
        val legacy = boardSections(listOf(staleArchived, liveMix), today)
        assertEquals(1, legacy.count)
        assertEquals(listOf("mix"), legacy.groups.getValue(Group.RUNNING).map { it.id })
    }

    @Test fun explicitStatusesUseOrWithinCategoryAndPlacePinnedTasksInMatchingStatusGroups() {
        val pinnedRunning = BoardEntry(mac, task("pr", running = true, pinnedAt = 10), null)
        val pinnedDone = BoardEntry(mac, task("pd", done = true, pinnedAt = 8), null)
        val actionRunning = BoardEntry(mac, task("ar", running = true, needsInput = true), null)
        val archived = BoardEntry(mac, task("arch", archived = true, pinnedAt = 50), null)
        val rows = listOf(pinnedRunning, pinnedDone, actionRunning, archived)

        val runningOnly = filteredBoardSections(rows, today, TaskFilter(statuses = setOf(Group.RUNNING)))
        assertEquals(setOf(Group.RUNNING), runningOnly.groups.keys)
        assertEquals(2, runningOnly.count)
        assertEquals(listOf("pr", "ar"), runningOnly.groups.getValue(Group.RUNNING).map { it.id })

        val doneAndArchived = filteredBoardSections(
            rows, today, TaskFilter(statuses = setOf(Group.DONE, Group.ARCHIVED))
        )
        assertEquals(listOf(Group.DONE, Group.ARCHIVED), doneAndArchived.groups.keys.toList())
        assertEquals(2, doneAndArchived.count)
        assertEquals(listOf("pd"), doneAndArchived.groups.getValue(Group.DONE).map { it.id })
        assertEquals(listOf("arch"), doneAndArchived.groups.getValue(Group.ARCHIVED).map { it.id })

        val actionAndRunning = filteredBoardSections(
            rows, today, TaskFilter(statuses = setOf(Group.ACTION, Group.RUNNING))
        )
        assertEquals(2, actionAndRunning.count)
        assertEquals(listOf("ar"), actionAndRunning.groups.getValue(Group.ACTION).map { it.id })
        assertEquals(listOf("pr", "ar"), actionAndRunning.groups.getValue(Group.RUNNING).map { it.id })

        val archivedPinned = filteredBoardSections(
            rows, today, TaskFilter(statuses = setOf(Group.ARCHIVED), pinnedOnly = true)
        )
        assertEquals(0, archivedPinned.count)
        assertTrue(archivedPinned.groups.isEmpty())
    }

    @Test fun projectsAndCategoriesCombineWithAndAndEmptyStringMatchesNoProject() {
        val projA = BoardEntry(mac, task("a", dir = "/work/a", running = true, pinnedAt = 1, updatedAt = daysAgo(0, 10)), null)
        val projB = BoardEntry(mac, task("b", dir = "/work/b", running = true, pinnedAt = 2, updatedAt = daysAgo(0, 11)), null)
        val noProj = BoardEntry(mac, task("none", dir = null, running = true, pinnedAt = 3, updatedAt = daysAgo(0, 12)), null)
        val unpinnedA = BoardEntry(mac, task("ua", dir = "/work/a", running = true), null)
        val rows = listOf(projA, projB, noProj, unpinnedA)

        val filter = TaskFilter(
            statuses = setOf(Group.RUNNING),
            pinnedOnly = true,
            projects = setOf("/work/a", "")
        )
        val result = filteredBoardSections(rows, today, filter)
        assertEquals(2, result.count)
        assertEquals(listOf("none", "a"), result.groups.getValue(Group.RUNNING).map { it.id })
    }

    @Test fun relativeAndCustomDateRangesUseLocalDayBoundariesAndRejectInvalidFilters() {
        val future = BoardEntry(mac, task("f", updatedAt = daysAgo(-1)), null)
        val d0 = BoardEntry(mac, task("d0", updatedAt = daysAgo(0)), null)
        val d6 = BoardEntry(mac, task("d6", updatedAt = daysAgo(6)), null)
        val d7 = BoardEntry(mac, task("d7", updatedAt = daysAgo(7)), null)
        val d29 = BoardEntry(mac, task("d29", updatedAt = daysAgo(29)), null)
        val d30 = BoardEntry(mac, task("d30", updatedAt = daysAgo(30)), null)
        val d89 = BoardEntry(mac, task("d89", updatedAt = daysAgo(89)), null)
        val d90 = BoardEntry(mac, task("d90", updatedAt = daysAgo(90)), null)
        val undated = BoardEntry(mac, task("u", updatedAt = 0), null)
        val rows = listOf(future, d0, d6, d7, d29, d30, d89, d90, undated)

        fun ids(f: TaskFilter) = filteredBoardSections(rows, today, f).groups.values.flatten().map { it.id }.toSet()
        assertEquals(setOf("d0"), ids(TaskFilter(days = 1)))
        assertEquals(setOf("d0", "d6"), ids(TaskFilter(days = 7)))
        assertEquals(setOf("d0", "d6", "d7", "d29"), ids(TaskFilter(days = 30)))
        assertEquals(setOf("d0", "d6", "d7", "d29", "d30", "d89"), ids(TaskFilter(days = 90)))
        assertEquals(setOf("d6", "d7"), ids(TaskFilter(start = today.minusDays(7), end = today.minusDays(6))))
        assertEquals(setOf("f"), ids(TaskFilter(start = today.plusDays(1), end = today.plusDays(1))))

        val invalid = listOf(
            TaskFilter(days = 0),
            TaskFilter(days = -3),
            TaskFilter(days = SavedTaskViewsCodec.MAX_FILTER_DAYS + 1),
            TaskFilter(days = 7, start = today),
            TaskFilter(days = 7, end = today),
            TaskFilter(start = today),
            TaskFilter(end = today),
            TaskFilter(start = today, end = today.minusDays(1)),
            TaskFilter(statuses = setOf(Group.PINNED)),
            TaskFilter(statuses = setOf(Group.RECENT)),
            TaskFilter(statuses = setOf(Group.ACTION, Group.PINNED))
        )
        for ((index, bad) in invalid.withIndex()) {
            val out = filteredBoardSections(rows, today, bad)
            assertEquals("invalid #$index", 0, out.count)
            assertTrue("invalid #$index", out.groups.isEmpty())
        }
        assertTrue(TaskFilter(projects = setOf("/secret/path")).toString().let {
            "/secret/path" !in it && it == "TaskFilter(redacted)"
        })
        assertTrue(TaskView("Private View", TaskFilter(projects = setOf("/secret/path"))).toString().let {
            "Private View" !in it && "/secret/path" !in it && it == "TaskView(redacted)"
        })
    }

    @Test fun defaultPreservesInputOrderAndFilteredUpdatedDescRanksNonPinnedGroupsByTime() {
        val newest = BoardEntry(mac, task("new", updatedAt = daysAgo(0, 15)), null)
        val tieA = BoardEntry(mac, task("tieA", updatedAt = daysAgo(2, 10)), null)
        val tieB = BoardEntry(mac, task("tieB", updatedAt = daysAgo(2, 10)), null)
        val oldest = BoardEntry(mac, task("old", updatedAt = daysAgo(5, 8)), null)
        val undated = BoardEntry(mac, task("u", updatedAt = 0), null)
        val rows = listOf(tieA, oldest, undated, newest, tieB)

        // Default filter preserves input order without re-sorting.
        val defaultOut = filteredBoardSections(rows, today, TaskFilter())
        assertEquals(listOf("tieA", "old", "u", "new", "tieB"),
            defaultOut.groups.getValue(Group.RECENT).map { it.id })

        // Explicit filter with UPDATED_DESC sorts non-PINNED groups by updatedAt desc, not pinnedAt.
        val oldPinnedRun = BoardEntry(mac, task("oldPinRun", running = true, pinnedAt = 999, updatedAt = daysAgo(3)), null)
        val newUnpinnedRun = BoardEntry(mac, task("newRun", running = true, updatedAt = daysAgo(0, 15)), null)
        val newerPinnedRun = BoardEntry(mac, task("newPinRun", running = true, pinnedAt = 1, updatedAt = daysAgo(0, 12)), null)
        val runFiltered = filteredBoardSections(
            listOf(oldPinnedRun, newUnpinnedRun, newerPinnedRun), today,
            TaskFilter(statuses = setOf(Group.RUNNING), sort = BoardSort.UPDATED_DESC)
        )
        assertEquals(listOf("newRun", "newPinRun", "oldPinRun"), runFiltered.groups.getValue(Group.RUNNING).map { it.id })

        // With pinnedOnly=true (default sections), PINNED keeps pinnedAt desc while RUNNING uses updatedAt desc.
        val pinFiltered = filteredBoardSections(
            listOf(oldPinnedRun, newerPinnedRun), today,
            TaskFilter(pinnedOnly = true, sort = BoardSort.UPDATED_DESC)
        )
        assertEquals(listOf("oldPinRun", "newPinRun"), pinFiltered.groups.getValue(Group.PINNED).map { it.id })
        assertEquals(listOf("newPinRun", "oldPinRun"), pinFiltered.groups.getValue(Group.RUNNING).map { it.id })

        val asc = filteredBoardSections(rows, today, TaskFilter(sort = BoardSort.UPDATED_ASC))
        assertEquals(listOf("old", "tieA", "tieB", "new", "u"), asc.groups.getValue(Group.RECENT).map { it.id })

        val desc = filteredBoardSections(rows, today, TaskFilter(projects = setOf("/work/a"), sort = BoardSort.UPDATED_DESC))
        assertEquals(listOf("new", "tieA", "tieB", "old", "u"), desc.groups.getValue(Group.RECENT).map { it.id })
    }
}
