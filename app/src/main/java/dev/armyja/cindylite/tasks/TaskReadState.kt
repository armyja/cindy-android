package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Captured only after the latest page was synchronized. Never infer a receipt from task.updatedAt. */
internal data class TaskReadState(val id: String, val alert: Attention?, val runs: UnreadRuns?) {
    suspend fun send(rpc: TaskRpc, current: () -> Boolean): TaskReadState {
        // Send at most once per operation. A partial failure leaves every unconfirmed item unread.
        suspend fun confirmed(send: suspend () -> Boolean) = try {
            send()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
        val cleared = alert?.takeIf { confirmed { rpc.markTaskRead(id, it.kind, it.completionToken, current) } }
        val marked = mutableListOf<String>()
        for (run in runs?.ids.orEmpty()) {
            if (!current() || !confirmed { rpc.markScheduleRunRead(run, current) }) break
            marked.add(run)
        }
        return TaskReadState(id, cleared, marked.takeIf { it.isNotEmpty() }?.let { UnreadRuns(it) })
    }

    fun applyTo(board: BoardSnapshot): BoardSnapshot {
        val alerts = if (alert != null) board.attention.filterNot { it == alert } else board.attention
        val pending = board.unreadRuns[id]
        if (runs == null || pending == null) return board.copy(attention = alerts)
        val remaining = pending.ids - runs.ids.toSet()
        return board.copy(attention = alerts, unreadRuns = if (remaining.isEmpty()) board.unreadRuns - id
            else board.unreadRuns + (id to pending.copy(ids = remaining)))
    }
}

internal fun BoardSnapshot.readTarget(task: Task): TaskReadState? {
    if (task.archived || task.running || task.needsInput) return null
    val alert = attention.firstOrNull { it.taskId == task.id }
    val runs = unreadRuns[task.id]
    if (alert?.kind == "needs-interaction") return null
    val terminal = alert?.takeIf { it.kind == "completed" || it.kind == "error" }
    if (terminal == null && runs?.ids.isNullOrEmpty()) return null
    return TaskReadState(task.id, terminal, runs)
}

/** The desktop also pushes attention changes when a different client opens the task. */
internal fun BoardSnapshot.withLiveAttention(event: JSONObject): BoardSnapshot {
    val id = event.string("sessionId") ?: return this
    if (tasks.none { it.id == id }) return this
    val phase = event.string("phase") ?: return this
    val previous = attention.firstOrNull { it.taskId == id }
    val token = event.taskCompletionToken()
    val next = when (phase) {
        "running" -> null
        "needs-interaction" -> Attention(id, tr(R.string.task_alert_interaction), phase)
        "completed", "error" -> when (event.opt("attention")) {
            true -> if (phase == "completed") Attention(id, tr(R.string.task_alert_result), phase, token)
                else Attention(id, tr(R.string.task_alert_error), phase)
            false -> {
                if (previous?.completionToken != null && token != null && token != previous.completionToken) return this
                null
            }
            else -> return this
        }
        else -> return this
    }
    if (previous == next) return this
    return copy(attention = attention.filterNot { it.taskId == id } + listOfNotNull(next))
}
