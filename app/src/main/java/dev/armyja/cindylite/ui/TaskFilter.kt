package dev.armyja.cindylite.ui

import java.time.LocalDate

internal typealias BoardSort = dev.armyja.cindylite.core.board.BoardSort
internal typealias TaskFilter = dev.armyja.cindylite.core.board.TaskFilter
internal typealias BoardSections = dev.armyja.cindylite.core.board.BoardSectionResult<BoardEntry>

internal data class TaskView(val name: String, val filter: TaskFilter) {
    override fun toString(): String = "TaskView(redacted)"
}

internal val filterableStatuses: Set<Group> = dev.armyja.cindylite.core.board.filterableStatuses

internal fun filteredBoardSections(
    rows: List<BoardEntry>,
    today: LocalDate,
    filter: TaskFilter
): BoardSections = dev.armyja.cindylite.core.board.filteredBoardSections(rows, today, filter)
