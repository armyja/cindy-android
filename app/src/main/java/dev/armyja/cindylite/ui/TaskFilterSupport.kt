package dev.armyja.cindylite.ui

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.trCount
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal enum class TaskFilterDateMode {
    ANY, PRESET_1, PRESET_7, PRESET_30, PRESET_90, CUSTOM_DAYS, CUSTOM_RANGE
}

internal enum class TaskViewNameError {
    UNAVAILABLE, EMPTY, TOO_LONG, INVALID_CHAR, DUPLICATE, LIMIT_REACHED
}

internal enum class TaskFilterDateError {
    INVALID_DAYS, INCOMPLETE_RANGE, REVERSED_RANGE
}

internal enum class TaskViewSaveIncompatibility {
    TOO_MANY_PROJECTS, INVALID_PROJECT_PATH
}

internal data class TaskProjectOption(
    val path: String,
    val baseName: String,
    val displayLabel: String,
    val parentPath: String,
    val inCurrentList: Boolean
)

internal data class TaskViewControlsState(
    val showUnavailableNotice: Boolean,
    val limitReached: Boolean,
    val incompatibility: TaskViewSaveIncompatibility?,
    val canSave: Boolean,
    val canDelete: Boolean
)

internal fun TaskFilter.isActive(): Boolean = this != TaskFilter()

internal fun taskViewSaveIncompatibility(filter: TaskFilter): TaskViewSaveIncompatibility? = when {
    filter.projects.size > SavedTaskViewsCodec.MAX_PROJECTS_PER_VIEW ->
        TaskViewSaveIncompatibility.TOO_MANY_PROJECTS
    filter.projects.any {
        it.length > SavedTaskViewsCodec.MAX_PROJECT_CHARS || it.any(Char::isISOControl)
    } -> TaskViewSaveIncompatibility.INVALID_PROJECT_PATH
    else -> null
}

internal fun TaskViewSaveIncompatibility.message(): String = when (this) {
    TaskViewSaveIncompatibility.TOO_MANY_PROJECTS ->
        trCount(R.plurals.tf_view_too_many_projects, SavedTaskViewsCodec.MAX_PROJECTS_PER_VIEW)
    TaskViewSaveIncompatibility.INVALID_PROJECT_PATH ->
        tr(R.string.tf_view_invalid_project_path)
}

internal fun taskViewControlsState(
    views: List<TaskView>?,
    loadingViews: Boolean,
    filter: TaskFilter
): TaskViewControlsState {
    val limitReached = !loadingViews && views != null && views.size >= SavedTaskViewsCodec.MAX_VIEWS
    val incompatibility = taskViewSaveIncompatibility(filter)
    return TaskViewControlsState(
        showUnavailableNotice = !loadingViews && views == null,
        limitReached = limitReached,
        incompatibility = incompatibility,
        canSave = !loadingViews && views != null && !limitReached && incompatibility == null,
        canDelete = !loadingViews && views != null
    )
}

internal fun normalizeTaskFilter(filter: TaskFilter): TaskFilter {
    val allowedStatuses = filter.statuses.filterTo(linkedSetOf()) { it in filterableStatuses }
    val validDays = filter.days?.takeIf { it in 1..SavedTaskViewsCodec.MAX_FILTER_DAYS }
    val (days, start, end) = when {
        validDays != null -> Triple(validDays, null, null)
        filter.start != null && filter.end != null -> Triple(null, filter.start, filter.end)
        else -> Triple(null, null, null)
    }
    return TaskFilter(
        statuses = allowedStatuses,
        pinnedOnly = filter.pinnedOnly,
        projects = filter.projects.toSet(),
        days = days,
        start = start,
        end = end,
        sort = filter.sort
    )
}

internal fun initialDateMode(filter: TaskFilter): TaskFilterDateMode = when {
    filter.days == 1 -> TaskFilterDateMode.PRESET_1
    filter.days == 7 -> TaskFilterDateMode.PRESET_7
    filter.days == 30 -> TaskFilterDateMode.PRESET_30
    filter.days == 90 -> TaskFilterDateMode.PRESET_90
    filter.days != null -> TaskFilterDateMode.CUSTOM_DAYS
    filter.start != null || filter.end != null -> TaskFilterDateMode.CUSTOM_RANGE
    else -> TaskFilterDateMode.ANY
}

/** Rejects signs, non-digits, zero, overflow, and values above SavedTaskViewsCodec.MAX_FILTER_DAYS
 * without silently stripping or truncating pasted input. */
internal fun parsePositiveFilterDays(raw: String): Int? {
    val text = raw.trim()
    if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
    val parsed = text.toIntOrNull() ?: return null
    return parsed.takeIf { it in 1..SavedTaskViewsCodec.MAX_FILTER_DAYS }
}

internal fun validateTaskFilterDates(
    mode: TaskFilterDateMode,
    customDaysInput: String,
    start: LocalDate?,
    end: LocalDate?
): TaskFilterDateError? = when (mode) {
    TaskFilterDateMode.CUSTOM_DAYS ->
        if (parsePositiveFilterDays(customDaysInput) == null) TaskFilterDateError.INVALID_DAYS else null
    TaskFilterDateMode.CUSTOM_RANGE -> when {
        start == null || end == null -> TaskFilterDateError.INCOMPLETE_RANGE
        end.isBefore(start) -> TaskFilterDateError.REVERSED_RANGE
        else -> null
    }
    else -> null
}

internal fun TaskFilterDateError.message(): String = when (this) {
    TaskFilterDateError.INVALID_DAYS -> tr(R.string.tf_days_invalid, SavedTaskViewsCodec.MAX_FILTER_DAYS)
    TaskFilterDateError.INCOMPLETE_RANGE -> tr(R.string.tf_date_incomplete)
    TaskFilterDateError.REVERSED_RANGE -> tr(R.string.tf_date_order_invalid)
}

/** Material3 DatePicker stores calendar dates at UTC midnight. Converting through
 * UTC avoids ±1 day shifts in positive or negative local time zones. */
internal fun LocalDate.toPickerUtcMillis(): Long =
    atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

internal fun pickerUtcMillisToLocalDate(utcMillis: Long): LocalDate =
    Instant.ofEpochMilli(utcMillis).atZone(ZoneOffset.UTC).toLocalDate()

internal fun validateTaskViewName(raw: String, existing: List<TaskView>?): TaskViewNameError? {
    if (existing == null) return TaskViewNameError.UNAVAILABLE
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return TaskViewNameError.EMPTY
    if (trimmed.length > SavedTaskViewsCodec.MAX_NAME_CHARS) return TaskViewNameError.TOO_LONG
    if (trimmed.any(Char::isISOControl)) return TaskViewNameError.INVALID_CHAR
    if (existing.any { it.name.trim() == trimmed }) return TaskViewNameError.DUPLICATE
    if (existing.size >= SavedTaskViewsCodec.MAX_VIEWS) return TaskViewNameError.LIMIT_REACHED
    return null
}

internal fun TaskViewNameError.message(): String = when (this) {
    TaskViewNameError.UNAVAILABLE -> tr(R.string.tf_views_unavailable)
    TaskViewNameError.EMPTY -> tr(R.string.tf_view_name_empty)
    TaskViewNameError.TOO_LONG -> trCount(R.plurals.tf_view_name_too_long, SavedTaskViewsCodec.MAX_NAME_CHARS)
    TaskViewNameError.INVALID_CHAR -> tr(R.string.tf_view_name_invalid)
    TaskViewNameError.DUPLICATE -> tr(R.string.tf_view_name_duplicate)
    TaskViewNameError.LIMIT_REACHED -> trCount(R.plurals.tf_view_limit_hint, SavedTaskViewsCodec.MAX_VIEWS)
}

private fun projectPathSegments(path: String): List<String> =
    path.trimEnd('/', '\\')
        .split('/', '\\')
        .filter { it.isNotEmpty() }

internal fun projectBaseName(path: String): String {
    if (path.isEmpty()) return tr(R.string.wb_standalone)
    return path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
        .ifBlank { path }
}

private fun projectParentPath(path: String): String {
    if (path.isEmpty()) return ""
    val trimmed = path.trimEnd('/', '\\')
    val separator = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    if (separator < 0) return ""
    return if (separator == 0) trimmed.substring(0, 1) else trimmed.substring(0, separator)
}

/** Merge current projects with any paths saved in the active/draft filter so
 * missing options are never dropped. Disambiguate colliding basenames by adding
 * just enough trailing parent segments (or the full path when still tied). */
internal fun mergeTaskProjectOptions(
    available: List<String>,
    selected: Set<String>
): List<TaskProjectOption> {
    val currentSet = available.toSet()
    val allPaths = LinkedHashSet<String>()
    for (path in available) allPaths.add(path)
    for (path in selected) allPaths.add(path)

    val segmentsByPath = allPaths.associateWith(::projectPathSegments)
    val baseByPath = allPaths.associateWith(::projectBaseName)
    val byBase = allPaths.filter { it.isNotEmpty() }.groupBy { baseByPath.getValue(it) }

    val labelByPath = mutableMapOf<String, String>()
    for ((base, paths) in byBase) {
        if (paths.size == 1) {
            labelByPath[paths.single()] = base
            continue
        }
        val maxDepth = paths.maxOf { segmentsByPath.getValue(it).size }
        var remaining = paths
        var depth = 2
        while (remaining.isNotEmpty() && depth <= maxDepth) {
            val candidates = remaining.associateWith { path ->
                val segs = segmentsByPath.getValue(path)
                val sep = if (path.contains('\\') && !path.contains('/')) '\\' else '/'
                segs.takeLast(minOf(depth, segs.size)).joinToString(sep.toString())
            }
            val groups = remaining.groupBy { candidates.getValue(it) }
            val nextRemaining = mutableListOf<String>()
            for ((label, group) in groups) {
                if (group.size == 1) labelByPath[group.single()] = label
                else nextRemaining.addAll(group)
            }
            remaining = nextRemaining
            depth++
        }
        for (path in remaining) labelByPath[path] = path
    }

    return allPaths.map { path ->
        val base = baseByPath.getValue(path)
        TaskProjectOption(
            path = path,
            baseName = base,
            displayLabel = if (path.isEmpty()) base else labelByPath[path] ?: base,
            parentPath = projectParentPath(path),
            inCurrentList = path in currentSet
        )
    }.sortedWith(
        compareBy<TaskProjectOption>(
            { if (it.path.isEmpty()) 0 else 1 },
            { if (it.inCurrentList) 0 else 1 },
            { it.baseName.lowercase() },
            { it.path }
        )
    )
}

private val sameYearDateFormatter = DateTimeFormatter.ofPattern("MM-dd")
private val fullDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

internal fun formatFilterDate(date: LocalDate, includeYear: Boolean): String =
    date.format(if (includeYear) fullDateFormatter else sameYearDateFormatter)

internal fun formatFilterDateRange(start: LocalDate, end: LocalDate, today: LocalDate): String {
    val includeYear = start.year != end.year || start.year != today.year || end.year != today.year
    return "${formatFilterDate(start, includeYear)} – ${formatFilterDate(end, includeYear)}"
}

internal fun formatFilterDaysLabel(days: Int): String = when (days) {
    1 -> tr(R.string.wb_today)
    7 -> tr(R.string.wb_week)
    else -> trCount(R.plurals.tf_days_summary, days)
}

internal fun formatTaskFilterSummary(
    filter: TaskFilter,
    today: LocalDate = LocalDate.now()
): String = buildList {
    val orderedStatuses = filterableStatuses.filter { it in filter.statuses }
    if (orderedStatuses.isNotEmpty()) {
        add(orderedStatuses.joinToString(" / ") { it.label })
    }
    if (filter.pinnedOnly) add(tr(R.string.tf_pinned_only))
    val range = filter.dateRange(today)
    val days = filter.days
    when {
        days != null && range != null -> add(formatFilterDaysLabel(days))
        range != null -> add(formatFilterDateRange(range.start, range.endInclusive, today))
    }
    when (filter.projects.size) {
        0 -> Unit
        1 -> add(projectBaseName(filter.projects.single()))
        else -> add(trCount(R.plurals.tf_project_count, filter.projects.size))
    }
    if (filter.sort == BoardSort.UPDATED_ASC) add(tr(R.string.tf_sort_oldest))
}.joinToString(" · ")

internal fun taskFilterSummaryVisible(filter: TaskFilter, name: String?): Boolean =
    filter.isActive() || !name.isNullOrBlank()

/** Draft state transitions extracted for deterministic JVM tests. */
internal data class TaskFilterDraftState(
    val filter: TaskFilter,
    val selectedViewName: String?,
    val dateMode: TaskFilterDateMode,
    val customDaysInput: String
) {
    companion object {
        fun from(initial: TaskFilter, activeName: String?): TaskFilterDraftState {
            val allowedStatuses = initial.statuses.filterTo(linkedSetOf()) { it in filterableStatuses }
            val mode = initialDateMode(initial)
            val customDays = if (mode == TaskFilterDateMode.CUSTOM_DAYS) initial.days?.toString().orEmpty() else ""
            val normalized = initial.copy(
                statuses = allowedStatuses,
                days = when (mode) {
                    TaskFilterDateMode.ANY, TaskFilterDateMode.CUSTOM_RANGE -> null
                    else -> initial.days?.takeIf { it in 1..SavedTaskViewsCodec.MAX_FILTER_DAYS }
                },
                start = if (mode == TaskFilterDateMode.CUSTOM_RANGE) initial.start else null,
                end = if (mode == TaskFilterDateMode.CUSTOM_RANGE) initial.end else null
            )
            return TaskFilterDraftState(normalized, activeName, mode, customDays)
        }
    }

    fun edit(transform: (TaskFilter) -> TaskFilter): TaskFilterDraftState =
        copy(filter = transform(filter), selectedViewName = null)

    fun selectView(view: TaskView): TaskFilterDraftState = from(view.filter, view.name)

    fun clearViewSelection(): TaskFilterDraftState = copy(selectedViewName = null)

    fun afterDeleteView(name: String): TaskFilterDraftState =
        if (selectedViewName == name) copy(selectedViewName = null) else this

    fun reset(): TaskFilterDraftState =
        TaskFilterDraftState(TaskFilter(), null, TaskFilterDateMode.ANY, "")

    fun selectDateMode(mode: TaskFilterDateMode): TaskFilterDraftState {
        val nextCustomDays = if (mode == TaskFilterDateMode.CUSTOM_DAYS) {
            customDaysInput.ifEmpty { filter.days?.toString().orEmpty() }
        } else ""
        val nextFilter = when (mode) {
            TaskFilterDateMode.ANY -> filter.copy(days = null, start = null, end = null)
            TaskFilterDateMode.PRESET_1 -> filter.copy(days = 1, start = null, end = null)
            TaskFilterDateMode.PRESET_7 -> filter.copy(days = 7, start = null, end = null)
            TaskFilterDateMode.PRESET_30 -> filter.copy(days = 30, start = null, end = null)
            TaskFilterDateMode.PRESET_90 -> filter.copy(days = 90, start = null, end = null)
            TaskFilterDateMode.CUSTOM_DAYS -> filter.copy(
                days = parsePositiveFilterDays(nextCustomDays),
                start = null,
                end = null
            )
            TaskFilterDateMode.CUSTOM_RANGE -> filter.copy(days = null)
        }
        return copy(
            filter = nextFilter,
            selectedViewName = null,
            dateMode = mode,
            customDaysInput = nextCustomDays
        )
    }

    /** Preserves raw input so pasted over-limit or invalid characters trigger an explicit error
     * instead of silently becoming a different valid number. */
    fun updateCustomDays(raw: String): TaskFilterDraftState = copy(
        filter = filter.copy(days = parsePositiveFilterDays(raw), start = null, end = null),
        selectedViewName = null,
        dateMode = TaskFilterDateMode.CUSTOM_DAYS,
        customDaysInput = raw
    )

    fun resolveForApply(): Pair<TaskFilter, String?>? {
        if (validateTaskFilterDates(dateMode, customDaysInput, filter.start, filter.end) != null) return null
        val normalized = normalizeTaskFilter(
            when (dateMode) {
                TaskFilterDateMode.CUSTOM_DAYS -> filter.copy(
                    days = parsePositiveFilterDays(customDaysInput),
                    start = null,
                    end = null
                )
                TaskFilterDateMode.CUSTOM_RANGE -> filter.copy(days = null)
                TaskFilterDateMode.ANY -> filter.copy(days = null, start = null, end = null)
                else -> filter
            }
        )
        return normalized to selectedViewName
    }
}
