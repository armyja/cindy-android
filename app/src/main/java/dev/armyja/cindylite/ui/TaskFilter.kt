package dev.armyja.cindylite.ui

import java.time.LocalDate
import java.util.LinkedHashMap

internal enum class BoardSort { UPDATED_DESC, UPDATED_ASC }

internal data class TaskFilter(
    val statuses: Set<Group> = emptySet(),
    val pinnedOnly: Boolean = false,
    val projects: Set<String> = emptySet(),
    val days: Int? = null,
    val start: LocalDate? = null,
    val end: LocalDate? = null,
    val sort: BoardSort = BoardSort.UPDATED_DESC
) {
    override fun toString(): String = "TaskFilter(redacted)"
}

internal data class TaskView(val name: String, val filter: TaskFilter) {
    override fun toString(): String = "TaskView(redacted)"
}

internal val filterableStatuses: Set<Group> = setOf(
    Group.ACTION, Group.RUNNING, Group.DONE, Group.ARCHIVED
)

internal fun TaskFilter.hasValidDateRange(): Boolean = when {
    days == null && start == null && end == null -> true
    days != null && start == null && end == null -> days in 1..SavedTaskViewsCodec.MAX_FILTER_DAYS
    days == null && start != null && end != null -> !start.isAfter(end)
    else -> false
}

internal fun TaskFilter.hasValidStatuses(): Boolean =
    statuses.all { it in filterableStatuses }

private fun safeMinusDays(date: LocalDate, amount: Long): LocalDate {
    val maxSubtract = date.toEpochDay() - LocalDate.MIN.toEpochDay()
    return if (amount >= maxSubtract) LocalDate.MIN else date.minusDays(amount)
}

internal fun periodDateRange(period: Period, today: LocalDate): ClosedRange<LocalDate> = when (period) {
    Period.TODAY -> today..today
    Period.YESTERDAY -> {
        val yesterday = today.minusDays(1)
        yesterday..yesterday
    }
    Period.WEEK -> today.minusDays(6)..today
}

internal fun TaskFilter.dateRange(today: LocalDate): ClosedRange<LocalDate>? = when {
    days == null && start == null && end == null -> null
    days != null && start == null && end == null && days in 1..SavedTaskViewsCodec.MAX_FILTER_DAYS ->
        safeMinusDays(today, (days - 1).toLong())..today
    days == null && start != null && end != null && !start.isAfter(end) -> start..end
    else -> null
}

internal fun BoardEntry.matchesStatus(status: Group): Boolean = when (status) {
    Group.ARCHIVED -> task.archived
    Group.PINNED -> !task.archived && task.pinnedAt != null
    Group.RUNNING -> active
    Group.ACTION, Group.DONE, Group.RECENT -> !task.archived && group == status
}

internal fun BoardEntry.matchesDateRange(range: ClosedRange<LocalDate>): Boolean {
    val day = time?.toLocalDate() ?: return false
    return day in range
}

internal fun BoardEntry.matchesPeriod(period: Period, today: LocalDate): Boolean =
    matchesDateRange(periodDateRange(period, today))

private inline fun addDefaultSections(entry: BoardEntry, add: (Group, BoardEntry) -> Unit) {
    if (entry.task.archived) {
        add(Group.ARCHIVED, entry)
        return
    }
    if (entry.group == Group.ACTION) add(Group.ACTION, entry)
    if (entry.task.pinnedAt != null) add(Group.PINNED, entry)
    if (entry.active) add(Group.RUNNING, entry)
    else if (entry.group != Group.ACTION && entry.task.pinnedAt == null) add(entry.group, entry)
}

private val pinnedDefaultOrder = compareByDescending<BoardEntry> {
    if (it.task.archived) null else it.task.pinnedAt
}.thenByDescending { it.task.updatedAt }

private val newestFirstOrder = compareByDescending<BoardEntry> { it.task.updatedAt }

private val oldestFirstOrder = compareBy<BoardEntry> {
    it.task.updatedAt.takeIf { ts -> ts > 0 } ?: Long.MAX_VALUE
}

private fun comparatorFor(section: Group, sort: BoardSort): Comparator<BoardEntry> = when (sort) {
    BoardSort.UPDATED_ASC -> oldestFirstOrder
    BoardSort.UPDATED_DESC -> if (section == Group.PINNED) pinnedDefaultOrder else newestFirstOrder
}

private fun buildBoardSections(
    rows: List<BoardEntry>,
    range: ClosedRange<LocalDate>?,
    explicit: Set<Group>?,
    projects: Set<String>?,
    pinnedOnly: Boolean,
    sort: BoardSort?
): BoardSections {
    val groups = mutableMapOf<Group, MutableList<BoardEntry>>()
    val seen = HashSet<String>(rows.size.coerceAtLeast(16))
    var count = 0
    fun add(section: Group, entry: BoardEntry) {
        groups.getOrPut(section) { mutableListOf() }.add(entry)
    }
    for (entry in rows) {
        if (projects != null && entry.path !in projects) continue
        if (pinnedOnly && (entry.task.archived || entry.task.pinnedAt == null)) continue
        if (range != null && !entry.matchesDateRange(range)) continue
        if (explicit == null) {
            if (entry.task.archived) continue
            if (!seen.add(entry.key)) continue
            count++
            addDefaultSections(entry, ::add)
        } else if (entry.task.archived) {
            if (Group.ARCHIVED !in explicit) continue
            if (!seen.add(entry.key)) continue
            count++
            add(Group.ARCHIVED, entry)
        } else {
            var matched = false
            for (status in explicit) {
                if (status != Group.ARCHIVED && entry.matchesStatus(status)) {
                    if (!matched && !seen.add(entry.key)) break
                    add(status, entry)
                    matched = true
                }
            }
            if (matched) count++
        }
    }
    if (groups.isEmpty()) return BoardSections(0, emptyMap())
    val ordered = LinkedHashMap<Group, List<BoardEntry>>(groups.size)
    for (section in Group.entries) {
        val entries = groups[section] ?: continue
        if (entries.isEmpty()) continue
        ordered[section] = if (sort != null) entries.sortedWith(comparatorFor(section, sort)) else entries
    }
    return BoardSections(count, ordered)
}

internal fun boardSectionsFor(
    rows: List<BoardEntry>,
    today: LocalDate,
    status: Group? = null,
    project: String? = null,
    period: Period? = null
): BoardSections = buildBoardSections(
    rows = rows,
    range = period?.let { periodDateRange(it, today) },
    explicit = status?.let { setOf(it) },
    projects = project?.let { setOf(it) },
    pinnedOnly = false,
    sort = null
)

internal fun filteredBoardSections(
    rows: List<BoardEntry>,
    today: LocalDate,
    filter: TaskFilter
): BoardSections {
    if (!filter.hasValidDateRange() || !filter.hasValidStatuses()) {
        return BoardSections(0, emptyMap())
    }
    val sort = if (filter == TaskFilter()) null else filter.sort
    return buildBoardSections(
        rows = rows,
        range = filter.dateRange(today),
        explicit = filter.statuses.takeIf { it.isNotEmpty() },
        projects = filter.projects.takeIf { it.isNotEmpty() },
        pinnedOnly = filter.pinnedOnly,
        sort = sort
    )
}
