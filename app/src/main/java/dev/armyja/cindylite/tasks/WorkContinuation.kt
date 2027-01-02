package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal class WorkRangeChanged : IOException()
internal class WorkSuperseded : IOException()

internal fun HistoryWork.sameGroup(other: HistoryWork) =
    session == other.session && key == other.key && firstId == other.firstId && parent == other.parent

/** Changes to timing and running state alone don't change the detail reference. */
internal fun HistoryWork.sameDetails(other: HistoryWork): Boolean = this == other ||
    revision.isNotBlank() && (contentRevision ?: revision) == (other.contentRevision ?: other.revision) &&
        sameGroup(other) && lastId == other.lastId &&
        firstStored == other.firstStored && lastStored == other.lastStored && liveIds == other.liveIds &&
        count == other.count && messageCount == other.messageCount

internal fun HistoryWork.extendsRange(old: HistoryWork): Boolean {
    if (!sameGroup(old) || revision.isBlank() || old.revision.isBlank() || revision == old.revision ||
        count < old.count || lastId == old.lastId) return false
    if (old.liveIds.isNotEmpty()) return true // Only the stored prefix may survive.
    return messageCount == null || old.messageCount == null || messageCount > old.messageCount
}

/** Always require the current reference to start an RPC. Only a read-only list
 * response may finish against a newer, compatible range, never the detail sheet. */
internal fun HistoryWork.acceptsRead(request: HistoryWork, list: Boolean, completed: Boolean): Boolean {
    if (this == request) return true
    if (!list || !sameGroup(request)) return false
    if (completed && (sameDetails(request) || request.liveIds.isEmpty() && extendsRange(request))) return true
    throw WorkSuperseded()
}

internal class WorkProgress(val work: HistoryWork, val window: WorkWindow) {
    fun resume(next: HistoryWork): WorkWindow {
        if (next.sameDetails(work)) return window
        if (!next.sameGroup(work)) return WorkWindow()
        val base = window.beforeLive ?: window
        val anchor = base.lastRaw ?: return WorkWindow()
        if (window.beforeLive != null) {
            if (anchor != work.lastStored || anchor == next.lastId ||
                next.messageCount != null && next.messageCount <= base.received) return WorkWindow()
        } else if (!next.extendsRange(work) || window.after == null && anchor != work.lastId) {
            return WorkWindow()
        }
        // Never advance from a synthetic live ID or from the last *displayed* tool.
        if (anchor.startsWith("history-live:") || anchor in work.liveIds) return WorkWindow()
        return WorkWindow(base.rows, anchor, base.cursors + anchor, anchor, base.received, incremental = true)
    }
}

/** Exactly one page per lazy request. If the host has compacted/replaced an
 * incremental cursor, repair once from the beginning. Never reinterpret transport,
 * authorization or cancellation failures as a request to re-download history. */
internal suspend fun WorkReader.readNext(work: HistoryWork, prior: WorkProgress?): WorkProgress {
    val start = prior?.resume(work) ?: WorkWindow()
    val result = try {
        page(work, start)
    } catch (error: IOException) {
        if (!start.incremental || !(error is WorkRangeChanged ||
                error is LinkError && (error.code == "NOT_FOUND" || error.code == "INVALID_PARAMS"))) throw error
        currentCoroutineContext().ensureActive()
        page(work, WorkWindow())
    }
    return WorkProgress(work, result)
}
