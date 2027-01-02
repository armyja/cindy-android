package dev.armyja.cindylite.core.board

import java.time.LocalDate
import java.util.LinkedHashMap

public const val MAX_FILTER_DAYS: Int = 3650

public enum class Group {
    ACTION, PINNED, RUNNING, RECENT, DONE, ARCHIVED
}

public enum class Period {
    TODAY, YESTERDAY, WEEK
}

public enum class BoardSort {
    UPDATED_DESC, UPDATED_ASC
}

public data class TaskFilter(
    val statuses: Set<Group> = emptySet(),
    val pinnedOnly: Boolean = false,
    val projects: Set<String> = emptySet(),
    val days: Int? = null,
    val start: LocalDate? = null,
    val end: LocalDate? = null,
    val sort: BoardSort = BoardSort.UPDATED_DESC
) {
    public fun hasValidDateRange(): Boolean = when {
        days != null -> start == null && end == null && days in 1..MAX_FILTER_DAYS
        start != null && end != null -> !start.isAfter(end)
        else -> start == null && end == null
    }

    public fun hasValidStatuses(): Boolean =
        statuses.all { it in filterableStatuses }

    public fun dateRange(today: LocalDate): ClosedRange<LocalDate>? {
        if (!hasValidDateRange()) return null
        return when {
            days != null -> safeMinusDays(today, days - 1L)..today
            start != null && end != null -> start..end
            else -> null
        }
    }

    override fun toString(): String = "TaskFilter(redacted)"
}

/** Minimal pure row contract implemented directly by UI rows without per-row wrappers. */
public interface BoardItem {
    public val key: String
    public val path: String
    public val archived: Boolean
    public val pinnedAt: Long?
    public val active: Boolean
    public val group: Group
    public val updatedAt: Long
    public val updatedDay: LocalDate?
}

public data class BoardSectionResult<out T : BoardItem>(
    val count: Int,
    val groups: Map<Group, List<T>>
)

public val filterableStatuses: Set<Group> = setOf(
    Group.ACTION, Group.RUNNING, Group.DONE, Group.ARCHIVED
)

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

public fun BoardItem.matchesStatus(status: Group): Boolean = when (status) {
    Group.ARCHIVED -> archived
    Group.PINNED -> !archived && pinnedAt != null
    Group.RUNNING -> active
    Group.ACTION, Group.DONE, Group.RECENT -> !archived && group == status
}

private fun BoardItem.matchesDateRange(range: ClosedRange<LocalDate>): Boolean {
    val day = updatedDay ?: return false
    return day in range
}

public fun BoardItem.matchesPeriod(period: Period, today: LocalDate): Boolean =
    matchesDateRange(periodDateRange(period, today))

private inline fun <T : BoardItem> addDefaultSections(entry: T, add: (Group, T) -> Unit) {
    if (entry.archived) {
        add(Group.ARCHIVED, entry)
        return
    }
    if (entry.group == Group.ACTION) add(Group.ACTION, entry)
    if (entry.pinnedAt != null) add(Group.PINNED, entry)
    if (entry.active) add(Group.RUNNING, entry)
    else if (entry.group != Group.ACTION && entry.pinnedAt == null) add(entry.group, entry)
}

private val pinnedDefaultOrder = compareByDescending<BoardItem> {
    if (it.archived) null else it.pinnedAt
}.thenByDescending { it.updatedAt }

private val newestFirstOrder = compareByDescending<BoardItem> { it.updatedAt }

private val oldestFirstOrder = compareBy<BoardItem> {
    it.updatedAt.takeIf { ts -> ts > 0 } ?: Long.MAX_VALUE
}

private fun comparatorFor(section: Group, sort: BoardSort): Comparator<BoardItem> = when (sort) {
    BoardSort.UPDATED_ASC -> oldestFirstOrder
    BoardSort.UPDATED_DESC -> if (section == Group.PINNED) pinnedDefaultOrder else newestFirstOrder
}

/**
 * Single authoritative board filtering, deduplication, grouping, and sorting algorithm.
 * Rows are scanned directly via [BoardItem] without creating wrapper objects.
 * Duplicate keys are deduplicated only after eligibility checks so ineligible rows never shadow valid ones.
 */
private fun <T : BoardItem> buildBoardSections(
    rows: List<T>,
    range: ClosedRange<LocalDate>?,
    explicit: Set<Group>?,
    projects: Set<String>?,
    pinnedOnly: Boolean,
    sort: BoardSort?
): BoardSectionResult<T> {
    val groups = mutableMapOf<Group, MutableList<T>>()
    val seen = HashSet<String>(rows.size.coerceAtLeast(16))
    var count = 0
    fun add(section: Group, entry: T) {
        groups.getOrPut(section) { mutableListOf() }.add(entry)
    }
    for (entry in rows) {
        if (projects != null && entry.path !in projects) continue
        if (pinnedOnly && (entry.archived || entry.pinnedAt == null)) continue
        if (range != null && !entry.matchesDateRange(range)) continue
        if (explicit == null) {
            if (entry.archived) continue
            if (!seen.add(entry.key)) continue
            count++
            addDefaultSections(entry, ::add)
        } else if (entry.archived) {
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
    if (groups.isEmpty()) return BoardSectionResult(0, emptyMap())
    val ordered = LinkedHashMap<Group, List<T>>(groups.size)
    for (section in Group.entries) {
        val entries = groups[section] ?: continue
        if (entries.isEmpty()) continue
        ordered[section] = if (sort != null) entries.sortedWith(comparatorFor(section, sort)) else entries
    }
    return BoardSectionResult(count, ordered)
}

public fun <T : BoardItem> boardSectionsFor(
    rows: List<T>,
    today: LocalDate,
    status: Group? = null,
    project: String? = null,
    period: Period? = null
): BoardSectionResult<T> = buildBoardSections(
    rows = rows,
    range = period?.let { periodDateRange(it, today) },
    explicit = status?.let { setOf(it) },
    projects = project?.let { setOf(it) },
    pinnedOnly = false,
    sort = null
)

public fun <T : BoardItem> filteredBoardSections(
    rows: List<T>,
    today: LocalDate,
    filter: TaskFilter
): BoardSectionResult<T> {
    if (!filter.hasValidDateRange() || !filter.hasValidStatuses()) {
        return BoardSectionResult(0, emptyMap())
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
