package dev.armyja.cindylite.tasks

/** One instance per visit/connection. Token and window updates are independent,
 * and a context compaction may legitimately move the reading backwards. */
internal class LiveContext {
    var revision = 0L
        private set
    private var tokensAt = 0L
    private var windowAt = 0L

    fun push(task: Task, change: TaskChange): Task {
        val patch = change.context?.takeIf { change.sessionId == task.id } ?: return task
        revision++
        if (patch.hasTokens) tokensAt = revision
        if (patch.hasWindow) windowAt = revision
        return task.withContextPatch(change)
    }

    fun merge(snapshot: Task, latest: Task, requestedAt: Long): Task {
        if (latest.id != snapshot.id || revision == 0L) return snapshot
        val keepTokens = tokensAt > requestedAt || tokensAt > 0 && snapshot.running
        val keepWindow = windowAt > requestedAt || windowAt > 0 && snapshot.running
        if (!snapshot.running) {
            if (!keepTokens) tokensAt = 0
            if (!keepWindow) windowAt = 0
        }
        if (!keepTokens && !keepWindow) return snapshot
        return snapshot.copy(contextTokens = if (keepTokens) latest.contextTokens else snapshot.contextTokens,
            contextWindow = if (keepWindow) latest.contextWindow else snapshot.contextWindow)
    }
}
