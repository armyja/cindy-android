package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Captured only after the latest page was synchronized. Never infer a receipt from task.updatedAt. */
internal data class TaskReadState(val id: String, val alert: Attention?, val runs: UnreadRuns?) {
    suspend fun send(
        rpc: TaskRpc, sameAccountAndDevice: (() -> Boolean)? = null, current: () -> Boolean
    ): TaskReadState {
        // Send at most once per operation. A partial failure leaves every unconfirmed item unread.
        suspend fun confirmed(send: suspend () -> Boolean) = try {
            send()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
        val cleared = alert?.takeIf {
            confirmed { rpc.markTaskRead(id, it.kind, it.completionToken, sameAccountAndDevice, current) }
        }
        val marked = mutableListOf<String>()
        for (run in runs?.ids.orEmpty()) {
            if (!current() || !confirmed { rpc.markScheduleRunRead(run, sameAccountAndDevice, current) }) break
            marked.add(run)
        }
        // The user may have left while a subsequent run was awaiting confirmation.
        val visible = current()
        if (sameAccountAndDevice?.invoke() == false || (!visible && sameAccountAndDevice == null)) {
            return TaskReadState(id, null, null)
        }
        val accepted = cleared?.takeIf { visible || (it.kind == "completed" && it.completionToken != null) }
        return TaskReadState(id, accepted, marked.takeIf { it.isNotEmpty() }?.let { UnreadRuns(it) })
    }

    fun applyTo(board: BoardSnapshot): BoardSnapshot {
        val alerts = if (alert != null) {
            board.attention.filterNot {
                it.taskId == alert.taskId && it.kind == alert.kind &&
                    it.completionToken == alert.completionToken
            }
        } else board.attention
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

internal sealed interface BoardAttentionOp {
    val taskId: String

    data class LivePhase(
        override val taskId: String,
        val phase: String,
        val attention: Boolean?,
        val completionToken: String?,
        val text: String? = null
    ) : BoardAttentionOp

    data class ReadReceipt(val receipt: TaskReadState) : BoardAttentionOp {
        override val taskId: String get() = receipt.id
    }
}

internal fun JSONObject.liveAttentionOp(): BoardAttentionOp.LivePhase? {
    val id = string("sessionId") ?: return null
    val phase = string("phase") ?: return null
    if (phase != "running" && phase != "needs-interaction" && phase != "completed" && phase != "error") {
        return null
    }
    val flag = opt("attention") as? Boolean
    val summary = string("activityCurrentActionSummary")?.take(120)
    return BoardAttentionOp.LivePhase(id, phase, flag, taskCompletionToken(), summary)
}

internal fun JSONObject.interactionScopeValid(sessionId: String, deviceId: String?): Boolean {
    if (string("sessionId") != sessionId || !interactionScope(sessionId, deviceId)) return false
    val request = optJSONObject("request")
    if (request != null && !request.interactionScope(sessionId, deviceId)) return false
    if (request?.optJSONObject("metadata")?.interactionScope(sessionId, deviceId) == false) return false
    return true
}

internal fun BoardSnapshot.applyAttentionOp(op: BoardAttentionOp): BoardSnapshot = when (op) {
    is BoardAttentionOp.ReadReceipt -> op.receipt.applyTo(this)
    is BoardAttentionOp.LivePhase -> applyLivePhase(op.taskId, op.phase, op.attention, op.completionToken, op.text)
}

private fun BoardSnapshot.applyLivePhase(
    id: String,
    phase: String,
    attentionFlag: Boolean?,
    token: String?,
    summary: String?
): BoardSnapshot {
    if (tasks.none { it.id == id && !it.archived }) return this
    val previous = attention.firstOrNull { it.taskId == id }
    val next = when (phase) {
        "running" -> null
        "needs-interaction" -> Attention(
            id,
            summary ?: previous?.takeIf { it.kind == "needs-interaction" }?.text
                ?: tr(R.string.task_alert_interaction),
            phase
        )
        "completed", "error" -> when (attentionFlag) {
            true -> if (phase == "completed") Attention(id, summary ?: tr(R.string.task_alert_result), phase, token)
                else Attention(id, summary ?: tr(R.string.task_alert_error), phase)
            false -> {
                if (previous?.completionToken != null && token != null && token != previous.completionToken) return this
                null
            }
            null -> return this
        }
        else -> return this
    }
    if (previous == next) return this
    return copy(attention = attention.filterNot { it.taskId == id } + listOfNotNull(next))
}

/** The desktop also pushes attention changes when a different client opens the task. */
internal fun BoardSnapshot.withLiveAttention(event: JSONObject): BoardSnapshot =
    event.liveAttentionOp()?.let { applyAttentionOp(it) } ?: this

/**
 * Per-device ordered log of live attention pushes and confirmed read receipts.
 * A board read snapshots [revision] before its RPC; only updates recorded after that
 * read began are replayed over the response so stale snapshots cannot undo live
 * interactions or re-light tasks the user already read.
 */
internal class BoardAttentionOverlay(private val limit: Int = 256) {
    private data class Entry(val deviceId: String, val revision: Long, val op: BoardAttentionOp)
    private data class TaskKey(val deviceId: String, val taskId: String)

    private var globalSeq = 0L
    private val revisions = mutableMapOf<String, Long>()
    private val entries = LinkedHashMap<Long, Entry>()
    private val liveByTask = mutableMapOf<TaskKey, MutableList<Long>>()

    fun revision(deviceId: String): Long = revisions[deviceId] ?: 0L

    fun record(deviceId: String, op: BoardAttentionOp): Long {
        val next = revision(deviceId) + 1L
        revisions[deviceId] = next
        val effective = when (op) {
            is BoardAttentionOp.ReadReceipt -> {
                if (op.receipt.alert != null) liveByTask.remove(TaskKey(deviceId, op.taskId))
                op
            }
            is BoardAttentionOp.LivePhase -> compactLivePhase(deviceId, op) ?: return next
        }
        val seq = ++globalSeq
        entries[seq] = Entry(deviceId, next, effective)
        if (effective is BoardAttentionOp.LivePhase) {
            liveByTask.getOrPut(TaskKey(deviceId, effective.taskId)) { mutableListOf() }.add(seq)
        }
        while (entries.size > limit) {
            val oldest = entries.entries.first()
            val seqToDrop = oldest.key
            val removed = entries.remove(seqToDrop) ?: break
            val oldestOp = removed.op
            if (oldestOp is BoardAttentionOp.LivePhase) {
                removeLiveSeq(TaskKey(removed.deviceId, oldestOp.taskId), seqToDrop)
            }
        }
        return next
    }

    private fun compactLivePhase(deviceId: String, op: BoardAttentionOp.LivePhase): BoardAttentionOp.LivePhase? {
        // Omitted attention on terminal phases is a strict no-op in applyLivePhase.
        if ((op.phase == "completed" || op.phase == "error") && op.attention == null) return null
        val key = TaskKey(deviceId, op.taskId)
        val bucket = liveByTask[key] ?: return op
        // A request with no text inherits the summary at replay time. A snapshot may
        // have started after an earlier request or a clear, so preserve that boundary.
        if (op.phase == "needs-interaction" && op.text == null) {
            val last = bucket.lastOrNull()
            if (last != null && entries[last]?.op == op) {
                entries.remove(last)
                bucket.removeAt(bucket.lastIndex)
            }
            return op
        }
        val unconditional = op.phase == "running" ||
            op.phase == "needs-interaction" ||
            op.attention == true ||
            op.completionToken == null
        if (unconditional) {
            for (seq in bucket) entries.remove(seq)
            bucket.clear()
            return op
        }
        // op is a conditional completion/error clear (attention == false, token != null).
        // Never remove a prior unconditional op (e.g. running / needs-interaction) or a
        // completed(true) alert with a different token; only collapse exact duplicates
        // among trailing commutative conditional clears.
        var i = bucket.lastIndex
        while (i >= 0) {
            val seq = bucket[i]
            val prior = entries[seq]?.op as? BoardAttentionOp.LivePhase ?: break
            if (prior == op) {
                entries.remove(seq)
                bucket.removeAt(i)
            } else if (!(prior.attention == false && prior.completionToken != null)) {
                break
            }
            i--
        }
        return op
    }

    private fun removeLiveSeq(key: TaskKey, seq: Long) {
        val bucket = liveByTask[key] ?: return
        bucket.remove(seq)
        if (bucket.isEmpty()) liveByTask.remove(key)
    }

    fun overlay(deviceId: String, board: BoardSnapshot, readRevision: Long): BoardSnapshot {
        var current = board
        for (entry in entries.values) {
            if (entry.deviceId == deviceId && entry.revision > readRevision) {
                current = current.applyAttentionOp(entry.op)
            }
        }
        return current
    }

    /**
     * Drop patches covered by a read that began at [readRevision].
     * Keep alert patches if the activity read was incomplete, and keep read-receipt
     * run IDs if the schedule-run index read failed.
     */
    fun pruneThrough(
        deviceId: String,
        readRevision: Long,
        pruneAlerts: Boolean = true,
        pruneRuns: Boolean = true
    ) {
        if (!pruneAlerts && !pruneRuns) return
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            val entry = item.value
            if (entry.deviceId != deviceId || entry.revision > readRevision) continue
            when (val op = entry.op) {
                is BoardAttentionOp.LivePhase -> if (pruneAlerts) {
                    iterator.remove()
                    removeLiveSeq(TaskKey(deviceId, op.taskId), item.key)
                }
                is BoardAttentionOp.ReadReceipt -> {
                    val alert = if (pruneAlerts) null else op.receipt.alert
                    val runs = if (pruneRuns) null else op.receipt.runs
                    if (alert == null && runs == null) iterator.remove()
                    else item.setValue(entry.copy(op = BoardAttentionOp.ReadReceipt(op.receipt.copy(alert = alert, runs = runs))))
                }
            }
        }
    }

    fun retainDevices(deviceIds: Set<String>) {
        revisions.keys.retainAll(deviceIds)
        entries.entries.removeAll { it.value.deviceId !in deviceIds }
        liveByTask.keys.retainAll { it.deviceId in deviceIds }
    }

    fun clearDevice(deviceId: String) {
        revisions.remove(deviceId)
        entries.entries.removeAll { it.value.deviceId == deviceId }
        liveByTask.keys.removeAll { it.deviceId == deviceId }
    }

    fun clear() {
        revisions.clear()
        entries.clear()
        liveByTask.clear()
    }
}
