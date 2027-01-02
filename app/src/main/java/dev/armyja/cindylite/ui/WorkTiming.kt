package dev.armyja.cindylite.ui

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.HistoryWork
import dev.armyja.cindylite.tr

internal enum class WorkSummaryClock { LIVE, LIVE_NO_START, FIXED, NONE }

// Only an actively streaming work group drives the header clock; completed
// groups with unsettled background tools stay fixed or neutral in the header.
internal fun workSummaryActive(
    running: Boolean,
    work: HistoryWork?,
    atTail: Boolean,
    noLiveStream: Boolean
): Boolean = running && (work?.streaming ?: (atTail && noLiveStream))

internal fun workSummaryClock(start: Long, end: Long?, active: Boolean): WorkSummaryClock = when {
    active && start > 0L -> WorkSummaryClock.LIVE
    active -> WorkSummaryClock.LIVE_NO_START
    start > 0L && end != null && end >= start -> WorkSummaryClock.FIXED
    else -> WorkSummaryClock.NONE
}

internal fun workSummaryStaticLabel(start: Long, end: Long?): String =
    if (start > 0L && end != null && end >= start) tr(R.string.chat_worked_time, formatDuration(end - start))
    else tr(R.string.chat_work_log)

// HistoryWork detail rows track background activity independently via atTail
// (derived from HistoryWork.showRunningInDetails), so live assistant text in a
// later segment must not suppress an unsettled background tool indicator.
// Legacy raw tool runs keep the original tail + noLiveStream fallback.
internal fun toolEntryActive(
    running: Boolean,
    row: Part,
    noLiveStream: Boolean
): Boolean {
    val call = row.tool ?: return false
    if (!running || call.result != null) return false
    return if (row.workGroup != null) row.atTail else row.atTail && noLiveStream
}
