package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.catalogue
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.TimeZone

class TaskFilterSheetTest : LocalizedTest() {
    @Test fun pickerUtcRoundTripIsTimezoneInvariantAcrossDstAndYearBounds() {
        val original = TimeZone.getDefault()
        val dates = listOf(
            LocalDate.of(2024, 2, 29),
            LocalDate.of(2026, 3, 8),
            LocalDate.of(2026, 11, 1),
            LocalDate.of(2026, 12, 31),
            LocalDate.of(2027, 1, 1)
        )
        try {
            for (zoneId in listOf("UTC", "Asia/Shanghai", "America/Los_Angeles", "Pacific/Kiritimati", "America/New_York")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
                for (date in dates) {
                    val utcMillis = date.toPickerUtcMillis()
                    assertEquals("zone=$zoneId date=$date", date, pickerUtcMillisToLocalDate(utcMillis))
                }
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test fun normalizeAndDateRangeShareSingleCodecBounds() {
        val today = LocalDate.of(2027, 1, 2)
        val normalized = normalizeTaskFilter(
            TaskFilter(
                statuses = setOf(Group.PINNED, Group.ACTION, Group.RECENT, Group.ARCHIVED),
                pinnedOnly = true,
                projects = setOf("", "/a/b"),
                days = 7,
                start = LocalDate.of(2027, 1, 1),
                end = LocalDate.of(2027, 1, 2),
                sort = BoardSort.UPDATED_ASC
            )
        )
        assertEquals(setOf(Group.ACTION, Group.ARCHIVED), normalized.statuses)
        assertEquals(7, normalized.days)
        assertNull(normalized.start)
        assertNull(normalized.end)
        assertEquals(LocalDate.of(2026, 12, 27)..today, normalized.dateRange(today))
        assertEquals(today..today, TaskFilter(days = 1).dateRange(today))
        assertEquals(LocalDate.of(2026, 12, 4)..today, TaskFilter(days = 30).dateRange(today))
        assertEquals(LocalDate.of(2026, 10, 5)..today, TaskFilter(days = 90).dateRange(today))

        assertEquals(3650, SavedTaskViewsCodec.MAX_FILTER_DAYS)
        assertNull(normalizeTaskFilter(TaskFilter(days = SavedTaskViewsCodec.MAX_FILTER_DAYS + 1)).days)
        assertNull(normalizeTaskFilter(TaskFilter(days = 0)).days)
        assertNull(normalizeTaskFilter(TaskFilter(start = LocalDate.of(2027, 1, 1))).start)
    }

    @Test fun invalidOrOverLimitPastedDaysNeverTruncateIntoAnotherValidValue() {
        var state = TaskFilterDraftState.from(TaskFilter(), null)
        for (bad in listOf("0", "-5", "+7", "12a34", "123456", "3651", "99999")) {
            state = state.updateCustomDays(bad)
            assertEquals("raw preserved for $bad", bad, state.customDaysInput)
            assertNull("invalid $bad must not set days", state.filter.days)
            assertEquals(
                TaskFilterDateError.INVALID_DAYS,
                validateTaskFilterDates(state.dateMode, state.customDaysInput, state.filter.start, state.filter.end)
            )
            assertNull("invalid $bad must block apply", state.resolveForApply())
        }

        // Valid input around the boundary succeeds.
        state = state.updateCustomDays(" 3650 ")
        assertEquals(3650, state.filter.days)
        assertEquals(TaskFilter(days = 3650) to null, state.resolveForApply())

        // Opening an initial out-of-range filter surfaces the error instead of silently dropping it.
        val over = TaskFilterDraftState.from(TaskFilter(days = 5000), "Bad")
        assertEquals(TaskFilterDateMode.CUSTOM_DAYS, over.dateMode)
        assertEquals("5000", over.customDaysInput)
        assertEquals(
            TaskFilterDateError.INVALID_DAYS,
            validateTaskFilterDates(over.dateMode, over.customDaysInput, over.filter.start, over.filter.end)
        )
        assertNull(over.resolveForApply())
    }

    @Test fun storageIncompatibleProjectsExplainErrorButStillAllowTemporaryApply() {
        val tooMany = (0..SavedTaskViewsCodec.MAX_PROJECTS_PER_VIEW).map { "/work/p$it" }.toSet()
        val tooManyFilter = TaskFilter(projects = tooMany)
        assertEquals(
            TaskViewSaveIncompatibility.TOO_MANY_PROJECTS,
            taskViewSaveIncompatibility(tooManyFilter)
        )
        val tooManyControls = taskViewControlsState(emptyList(), loadingViews = false, tooManyFilter)
        assertFalse(tooManyControls.canSave)
        assertFalse(tooManyControls.showUnavailableNotice)
        assertEquals(tooManyFilter to null, TaskFilterDraftState.from(tooManyFilter, null).resolveForApply())

        val badPathFilter = TaskFilter(projects = setOf("/work/bad\npath"))
        assertEquals(
            TaskViewSaveIncompatibility.INVALID_PROJECT_PATH,
            taskViewSaveIncompatibility(badPathFilter)
        )
        assertFalse(taskViewControlsState(emptyList(), loadingViews = false, badPathFilter).canSave)
        assertEquals(badPathFilter to null, TaskFilterDraftState.from(badPathFilter, null).resolveForApply())

        val tooLongPathFilter = TaskFilter(projects = setOf("/" + "a".repeat(SavedTaskViewsCodec.MAX_PROJECT_CHARS)))
        assertEquals(
            TaskViewSaveIncompatibility.INVALID_PROJECT_PATH,
            taskViewSaveIncompatibility(tooLongPathFilter)
        )
    }

    @Test fun loadingViewsSuppressesUnavailableWarningAndDisablesMutations() {
        val loading = taskViewControlsState(views = null, loadingViews = true, filter = TaskFilter())
        assertFalse(loading.showUnavailableNotice)
        assertFalse(loading.canSave)
        assertFalse(loading.canDelete)
        assertFalse(loading.limitReached)

        val unavailable = taskViewControlsState(views = null, loadingViews = false, filter = TaskFilter())
        assertTrue(unavailable.showUnavailableNotice)
        assertFalse(unavailable.canSave)
        assertFalse(unavailable.canDelete)

        val ready = taskViewControlsState(views = emptyList(), loadingViews = false, filter = TaskFilter())
        assertFalse(ready.showUnavailableNotice)
        assertTrue(ready.canSave)
        assertTrue(ready.canDelete)
    }

    @Test fun projectsPreserveFullPathsDisambiguateNamesAndKeepMissingOptions() {
        val options = mergeTaskProjectOptions(
            available = listOf("", "/work/a/app", "/work/b/app", "/solo/docs"),
            selected = setOf("/gone/c/app", "/work/a/app")
        )
        val byPath = options.associateBy { it.path }

        assertEquals(5, options.size)
        assertEquals("", options.first().path)
        assertEquals("独立对话", byPath.getValue("").displayLabel)
        assertTrue(byPath.getValue("").inCurrentList)
        assertEquals("a/app", byPath.getValue("/work/a/app").displayLabel)
        assertEquals("b/app", byPath.getValue("/work/b/app").displayLabel)
        assertEquals("c/app", byPath.getValue("/gone/c/app").displayLabel)
        assertFalse(byPath.getValue("/gone/c/app").inCurrentList)
        assertEquals("docs", byPath.getValue("/solo/docs").displayLabel)

        val win = mergeTaskProjectOptions(
            available = listOf("""C:\alpha\repo""", """C:\beta\repo"""),
            selected = emptySet()
        ).associateBy { it.path }
        assertEquals("""alpha\repo""", win.getValue("""C:\alpha\repo""").displayLabel)
        assertEquals("""beta\repo""", win.getValue("""C:\beta\repo""").displayLabel)
    }

    @Test fun viewNameValidationUsesCodecLimitsAndPreventsOverwrite() {
        val existing = List(SavedTaskViewsCodec.MAX_VIEWS - 1) {
            TaskView("View $it", TaskFilter(pinnedOnly = true))
        } + TaskView("  Existing  ", TaskFilter())

        assertEquals(TaskViewNameError.UNAVAILABLE, validateTaskViewName("Ok", null))
        assertEquals(TaskViewNameError.EMPTY, validateTaskViewName("   ", emptyList()))
        assertEquals(
            TaskViewNameError.TOO_LONG,
            validateTaskViewName("a".repeat(SavedTaskViewsCodec.MAX_NAME_CHARS + 1), emptyList())
        )
        assertNull(validateTaskViewName("a".repeat(SavedTaskViewsCodec.MAX_NAME_CHARS), emptyList()))
        assertEquals(TaskViewNameError.INVALID_CHAR, validateTaskViewName("a\nb", emptyList()))
        assertEquals(TaskViewNameError.DUPLICATE, validateTaskViewName("Existing", existing))
        assertEquals(TaskViewNameError.LIMIT_REACHED, validateTaskViewName("Brand New", existing))
        assertNull(validateTaskViewName("Brand New", existing.dropLast(1)))
    }

    @Test fun draftStateTracksTemporaryVsSavedViewEditingResetAndDeletion() {
        val view = TaskView("Active", TaskFilter(statuses = setOf(Group.RUNNING), days = 14))
        var state = TaskFilterDraftState.from(view.filter, view.name)
        assertEquals("Active", state.selectedViewName)
        assertEquals(TaskFilterDateMode.CUSTOM_DAYS, state.dateMode)
        assertEquals("14", state.customDaysInput)
        assertEquals(view.filter to "Active", state.resolveForApply())

        state = state.edit { it.copy(pinnedOnly = true) }
        assertNull(state.selectedViewName)
        assertEquals(view.filter.copy(pinnedOnly = true) to null, state.resolveForApply())

        state = state.selectView(view)
        assertEquals("Active", state.selectedViewName)

        state = state.afterDeleteView("Active")
        assertNull(state.selectedViewName)
        assertEquals(view.filter, state.filter)

        state = state.updateCustomDays("0")
        assertNull(state.resolveForApply())

        state = state.reset()
        assertEquals(TaskFilter() to null, state.resolveForApply())
        assertEquals(TaskFilterDateMode.ANY, state.dateMode)
        assertEquals("", state.customDaysInput)
    }

    @Test fun summaryShowsOnlyActiveConditionsInChineseAndEnglish() {
        val today = LocalDate.of(2027, 1, 2)
        assertFalse(taskFilterSummaryVisible(TaskFilter(), null))
        assertTrue(taskFilterSummaryVisible(TaskFilter(), "Saved"))
        assertTrue(taskFilterSummaryVisible(TaskFilter(pinnedOnly = true), null))

        val filter = TaskFilter(
            statuses = setOf(Group.RUNNING, Group.ACTION),
            pinnedOnly = true,
            projects = setOf("/work/a/app", "/work/b/app"),
            days = 30,
            sort = BoardSort.UPDATED_ASC
        )
        assertEquals(
            "待处理 / 运行中 · 仅置顶 · 近 30 天 · 2 个项目 · 最早更新优先",
            formatTaskFilterSummary(filter, today)
        )

        val custom = TaskFilter(
            projects = setOf(""),
            start = LocalDate.of(2026, 12, 20),
            end = LocalDate.of(2027, 1, 2)
        )
        assertEquals("2026-12-20 – 2027-01-02 · 独立对话", formatTaskFilterSummary(custom, today))

        val prev = catalogue
        try {
            catalogue = loadLanguage("en", "values-en")
            assertEquals(
                "Needs attention / Running · Pinned only · Last 30 days · 2 projects · Oldest updated",
                formatTaskFilterSummary(filter, today)
            )
            assertEquals("Today", formatFilterDaysLabel(1))
            assertEquals("Last 7 days", formatFilterDaysLabel(7))
            assertEquals("Last 14 days", formatFilterDaysLabel(14))
        } finally {
            catalogue = prev
        }
    }

    @Test fun customDateValidationAndFormattingHandleBoundaryCases() {
        val start = LocalDate.of(2026, 12, 20)
        val end = LocalDate.of(2027, 1, 2)
        assertEquals(
            TaskFilterDateError.INCOMPLETE_RANGE,
            validateTaskFilterDates(TaskFilterDateMode.CUSTOM_RANGE, "", start, null)
        )
        assertEquals(
            TaskFilterDateError.REVERSED_RANGE,
            validateTaskFilterDates(TaskFilterDateMode.CUSTOM_RANGE, "", end, start)
        )
        assertNull(validateTaskFilterDates(TaskFilterDateMode.CUSTOM_RANGE, "", start, end))
        assertEquals("01-01 – 01-15", formatFilterDateRange(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 15), LocalDate.of(2027, 1, 15)))
        assertEquals("2026-12-20 – 2027-01-15", formatFilterDateRange(start, LocalDate.of(2027, 1, 15), LocalDate.of(2027, 1, 15)))
    }

    @Test fun taskFilterResourcesMatchBetweenChineseAndEnglish() {
        val zh = resources("values")
        val en = resources("values-en")
        val zhTf = zh.keys.filter { it.startsWith("tf_") }.toSet()
        val enTf = en.keys.filter { it.startsWith("tf_") }.toSet()
        assertTrue(zhTf.isNotEmpty())
        assertEquals(zhTf, enTf.filter { !it.endsWith("@one") }.toSet())
    }
}
