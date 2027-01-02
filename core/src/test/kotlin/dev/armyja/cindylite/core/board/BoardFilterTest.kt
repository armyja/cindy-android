package dev.armyja.cindylite.core.board

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class BoardFilterTest {
    private val today = LocalDate.of(2027, 1, 2)

    private data class Item(
        override val key: String,
        override val path: String = "/work/a",
        override val archived: Boolean = false,
        override val pinnedAt: Long? = null,
        override val active: Boolean = false,
        override val group: Group = Group.RECENT,
        override val updatedAt: Long = 100L,
        override val updatedDay: LocalDate? = LocalDate.of(2027, 1, 2)
    ) : BoardItem

    @Test fun enumNamesOrdinalsAndRedactedToStringRemainStable() {
        assertEquals(
            listOf("ACTION", "PINNED", "RUNNING", "RECENT", "DONE", "ARCHIVED"),
            Group.entries.map { it.name }
        )
        assertEquals(listOf("TODAY", "YESTERDAY", "WEEK"), Period.entries.map { it.name })
        assertEquals(listOf("UPDATED_DESC", "UPDATED_ASC"), BoardSort.entries.map { it.name })
        assertEquals(3650, MAX_FILTER_DAYS)
        assertEquals(
            setOf(Group.ACTION, Group.RUNNING, Group.DONE, Group.ARCHIVED),
            filterableStatuses
        )
        val filter = TaskFilter(projects = setOf("/secret/path"), days = 7)
        assertFalse(filter.toString().contains("/secret/path"))
    }

    @Test fun defaultSectionsAllowOverlapExcludeArchivedAndCountDistinctKeys() {
        val actionPinRun = Item("mac/apr", pinnedAt = 20L, active = true, group = Group.ACTION)
        val pinRun = Item("mac/pr", pinnedAt = 10L, active = true, group = Group.RUNNING)
        val running = Item("mac/run", active = true, group = Group.RUNNING)
        val recent = Item("mac/rec", group = Group.RECENT)
        val done = Item("mac/done", group = Group.DONE)
        val pinnedDone = Item("mac/pd", pinnedAt = 5L, group = Group.DONE)
        val archived = Item("mac/arch", archived = true, pinnedAt = 99L, active = true, group = Group.ARCHIVED)

        val result = filteredBoardSections(
            listOf(actionPinRun, pinRun, running, recent, done, pinnedDone, archived),
            today,
            TaskFilter()
        )
        assertEquals(6, result.count)
        assertEquals(
            listOf(Group.ACTION, Group.PINNED, Group.RUNNING, Group.RECENT, Group.DONE),
            result.groups.keys.toList()
        )
        assertEquals(listOf("mac/apr"), result.groups.getValue(Group.ACTION).map { it.key })
        assertEquals(listOf("mac/apr", "mac/pr", "mac/pd"), result.groups.getValue(Group.PINNED).map { it.key })
        assertEquals(listOf("mac/apr", "mac/pr", "mac/run"), result.groups.getValue(Group.RUNNING).map { it.key })
        assertEquals(listOf("mac/rec"), result.groups.getValue(Group.RECENT).map { it.key })
        assertEquals(listOf("mac/done"), result.groups.getValue(Group.DONE).map { it.key })
        assertSame(result.groups.getValue(Group.PINNED)[0], result.groups.getValue(Group.RUNNING)[0])
    }

    @Test fun crossDeviceKeysAndMixedArchivedDuplicatesNeverShadowValidRows() {
        val macSame = Item("mac/same", active = true, pinnedAt = 1L, group = Group.RUNNING)
        val pcSame = Item("pc/same", group = Group.ACTION)
        val dupMac = Item("mac/same", active = true, pinnedAt = 1L, group = Group.RUNNING)

        val cross = filteredBoardSections(listOf(macSame, pcSame, dupMac), today, TaskFilter())
        assertEquals(2, cross.count)
        assertEquals(listOf("pc/same"), cross.groups.getValue(Group.ACTION).map { it.key })
        assertEquals(listOf("mac/same"), cross.groups.getValue(Group.RUNNING).map { it.key })

        val staleArchived = Item("mac/mix", archived = true, group = Group.ARCHIVED, updatedDay = today.minusDays(40))
        val liveMix = Item("mac/mix", active = true, group = Group.RUNNING, updatedDay = today)
        assertEquals(
            listOf("mac/mix"),
            filteredBoardSections(listOf(staleArchived, liveMix), today, TaskFilter()).groups.getValue(Group.RUNNING).map { it.key }
        )
        assertEquals(
            listOf("mac/mix"),
            filteredBoardSections(listOf(liveMix, staleArchived), today, TaskFilter(statuses = setOf(Group.ARCHIVED))).groups.getValue(Group.ARCHIVED).map { it.key }
        )
    }

    @Test fun explicitStatusesPinnedOnlyProjectsAndArchivedFollowOrWithinAndAcross() {
        val pinnedRunning = Item("k1", path = "/work/a", pinnedAt = 10L, active = true, group = Group.RUNNING)
        val pinnedDone = Item("k2", path = "", pinnedAt = 8L, group = Group.DONE)
        val actionRunning = Item("k3", path = "/work/b", active = true, group = Group.ACTION)
        val archived = Item("k4", path = "/work/a", archived = true, pinnedAt = 50L, group = Group.ARCHIVED)
        val rows = listOf(pinnedRunning, pinnedDone, actionRunning, archived)

        val runningOnly = filteredBoardSections(rows, today, TaskFilter(statuses = setOf(Group.RUNNING)))
        assertEquals(setOf(Group.RUNNING), runningOnly.groups.keys)
        assertEquals(2, runningOnly.count)
        assertEquals(listOf("k1", "k3"), runningOnly.groups.getValue(Group.RUNNING).map { it.key })

        val both = filteredBoardSections(rows, today, TaskFilter(statuses = setOf(Group.ACTION, Group.RUNNING)))
        assertEquals(2, both.count) // k3 matches both ACTION and RUNNING, counted once
        assertEquals(listOf("k3"), both.groups.getValue(Group.ACTION).map { it.key })
        assertEquals(listOf("k1", "k3"), both.groups.getValue(Group.RUNNING).map { it.key })

        val standalonePinned = filteredBoardSections(rows, today, TaskFilter(pinnedOnly = true, projects = setOf("")))
        assertEquals(1, standalonePinned.count)
        assertEquals(listOf("k2"), standalonePinned.groups.getValue(Group.PINNED).map { it.key })

        val pinnedArchived = filteredBoardSections(
            rows, today, TaskFilter(statuses = setOf(Group.ARCHIVED), pinnedOnly = true)
        )
        assertEquals(0, pinnedArchived.count)
    }

    @Test fun dateRulesValidateBoundsHandleMissingTimeAndClampMinimumDate() {
        assertEquals(today..today, periodDateRange(Period.TODAY, today))
        assertEquals(today.minusDays(1)..today.minusDays(1), periodDateRange(Period.YESTERDAY, today))
        assertEquals(today.minusDays(6)..today, periodDateRange(Period.WEEK, today))

        val dayItem = Item("today", updatedDay = today)
        val oldItem = Item("old", updatedDay = today.minusDays(7))
        val missingTime = Item("missing", updatedAt = 0L, updatedDay = null)

        val week = filteredBoardSections(listOf(dayItem, oldItem, missingTime), today, TaskFilter(days = 7))
        assertEquals(1, week.count)
        assertEquals(listOf("today"), week.groups.getValue(Group.RECENT).map { it.key })

        val custom = filteredBoardSections(
            listOf(dayItem, oldItem, missingTime),
            today,
            TaskFilter(start = today.minusDays(7), end = today)
        )
        assertEquals(2, custom.count)

        assertTrue(TaskFilter(days = 1).hasValidDateRange())
        assertTrue(TaskFilter(days = MAX_FILTER_DAYS).hasValidDateRange())
        assertFalse(TaskFilter(days = 0).hasValidDateRange())
        assertFalse(TaskFilter(days = MAX_FILTER_DAYS + 1).hasValidDateRange())
        assertFalse(TaskFilter(days = 7, start = today, end = today).hasValidDateRange())
        assertFalse(TaskFilter(start = today).hasValidDateRange())
        assertFalse(TaskFilter(start = today, end = today.minusDays(1)).hasValidDateRange())
        assertFalse(TaskFilter(statuses = setOf(Group.PINNED)).hasValidStatuses())
        assertNull(TaskFilter(days = 0).dateRange(today))
        assertEquals(LocalDate.MIN, TaskFilter(days = 3650).dateRange(LocalDate.MIN.plusDays(10))?.start)
        assertEquals(0, filteredBoardSections(listOf(dayItem), today, TaskFilter(days = 0)).count)
    }

    // Reference outputs from 72735fd. Letters identify source rows, including duplicate keys.
    @Test fun legacyAndFilteredEntryPointsKeepFirstEligibleIdentityAndLocalDay() {
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2024, 3, 10) // 23-hour day
        fun row(key: String, time: Long, pin: Long?, group: Group = Group.RECENT) =
            Item(key, "", group == Group.ARCHIVED, pin, group == Group.RUNNING, group, time,
                time.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() })
        val same = "task/3/x/y/z"
        val last = 1710140399999L
        val rows = mapOf(
            'a' to row(same, 1710057599999L, null).copy(path = "/old"),
            'b' to row(same, 1710057600000L, 20, Group.ACTION).copy(active = true),
            'c' to row("task/1/x/y/z", last, 10, Group.RUNNING),
            'd' to row("done", last, 20, Group.DONE),
            'e' to row("zero", 0, 40),
            'f' to row("negative", -2, 20),
            'g' to row("tie", last, 20),
            'h' to row("archive", last + 1, 99, Group.ARCHIVED),
            'i' to row("future", last + 1, null),
            'j' to row(same, last + 1, null, Group.ARCHIVED)
        )
        fun verify(order: String, filter: TaskFilter?, count: Int, expected: String) {
            val input = order.map(rows::getValue)
            val result = if (filter == null) boardSectionsFor(input, day, Group.PINNED)
                else filteredBoardSections(input, day, filter)
            assertEquals(count, result.count)
            assertEquals(expected, result.groups.entries.joinToString("|") { (section, items) ->
                section.name + "=" + items.joinToString("") { item ->
                    rows.entries.single { it.value === item }.key.toString()
                }
            })
        }
        val mixed = TaskFilter(statuses = setOf(Group.ARCHIVED, Group.RUNNING, Group.ACTION))
        verify("abcdefgh", TaskFilter(), 6, "PINNED=cdefg|RUNNING=c|RECENT=a")
        verify("abcdefgh", TaskFilter(projects = setOf("")), 6, "ACTION=b|PINNED=edgbfc|RUNNING=cb")
        verify("ebhdfcg", TaskFilter(sort = BoardSort.UPDATED_ASC), 6, "ACTION=b|PINNED=bdcgef|RUNNING=bc")
        verify("abcdefghi", TaskFilter(days = 1), 4, "ACTION=b|PINNED=dgbc|RUNNING=cb")
        verify("abcdefgh", mixed.copy(statuses = mixed.statuses + Group.DONE), 4,
            "ACTION=b|RUNNING=cb|DONE=d|ARCHIVED=h")
        verify("jbc", mixed, 2, "RUNNING=c|ARCHIVED=j")
        verify("bjc", mixed, 2, "ACTION=b|RUNNING=cb")
        verify("ebhdfcg", null, 6, "PINNED=ebdfcg")
        verify("ebhdfcg", TaskFilter(statuses = setOf(Group.PINNED)), 0, "")
    }

    @Test fun sortingRespectsMissingTimestampsPinnedOrderAndStability() {
        val t1 = Item("missing1", pinnedAt = 100L, updatedAt = 0L, group = Group.RECENT)
        val t2 = Item("old", pinnedAt = 50L, updatedAt = 10L, group = Group.RECENT)
        val t3 = Item("tieA", pinnedAt = 5L, updatedAt = 20L, group = Group.RECENT)
        val t4 = Item("tieB", pinnedAt = 200L, updatedAt = 20L, group = Group.RECENT)
        val t5 = Item("missing2", pinnedAt = 1L, updatedAt = 0L, group = Group.RECENT)

        val asc = filteredBoardSections(listOf(t1, t2, t3, t4, t5), today, TaskFilter(sort = BoardSort.UPDATED_ASC))
        assertEquals(
            listOf("old", "tieA", "tieB", "missing1", "missing2"),
            asc.groups.getValue(Group.PINNED).map { it.key }
        )

        val desc = filteredBoardSections(
            listOf(t1, t2, t3, t4, t5),
            today,
            TaskFilter(pinnedOnly = true, sort = BoardSort.UPDATED_DESC)
        )
        assertEquals(
            listOf("tieB", "missing1", "old", "tieA", "missing2"),
            desc.groups.getValue(Group.PINNED).map { it.key }
        )

        // Default filter preserves input order without re-sorting.
        val defaultRes = filteredBoardSections(listOf(t2, t1, t4, t3), today, TaskFilter())
        assertEquals(
            listOf("old", "missing1", "tieB", "tieA"),
            defaultRes.groups.getValue(Group.PINNED).map { it.key }
        )

        // Filtered UPDATED_DESC on non-pinned status group sorts by updatedAt, not pinnedAt.
        val runOldPin = Item("oldPin", pinnedAt = 999L, active = true, updatedAt = 10L, group = Group.RUNNING)
        val runNewNoPin = Item("newNoPin", pinnedAt = null, active = true, updatedAt = 50L, group = Group.RUNNING)
        val runDesc = filteredBoardSections(
            listOf(runOldPin, runNewNoPin),
            today,
            TaskFilter(statuses = setOf(Group.RUNNING), sort = BoardSort.UPDATED_DESC)
        )
        assertEquals(
            listOf("newNoPin", "oldPin"),
            runDesc.groups.getValue(Group.RUNNING).map { it.key }
        )
    }
}
