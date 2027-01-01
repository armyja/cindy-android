package dev.armyja.cindylite.im

import dev.armyja.cindylite.net.SessionInbox
import dev.armyja.cindylite.tasks.HostTurn
import dev.armyja.cindylite.tasks.SegmentClock
import dev.armyja.cindylite.tasks.TaskApi
import dev.armyja.cindylite.tasks.TaskChange
import dev.armyja.cindylite.tasks.TaskPush
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.WorkspaceApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Subscribe only to the verified desktop conversation. Room IDs and cloud actor IDs
 * are not desktop session IDs. The desktop supplies the current text upon subscribe. */
internal suspend fun streamCompanion(
    actor: CompanionActor,
    host: String,
    rpc: TaskRpc,
    inbox: SessionInbox,
    current: () -> Boolean,
    receive: (List<TaskChange>) -> Unit
) {
    if (actor.homeDeviceId != host || actor.externalId.isBlank() || !current()) return
    val session = WorkspaceApi(rpc).companionSession(actor.externalId) ?: return
    currentCoroutineContext().ensureActive()
    if (!current()) return
    inbox.follow(TaskApi(rpc, host), session) { queue ->
        for (first in queue) {
            val changes = TaskPush.parse(first.channel, first.data).toMutableList()
            if (changes.any { it.text != null }) {
                delay(48)
                for (index in 0 until 128) {
                    val push = queue.tryReceive().getOrNull() ?: break
                    changes += TaskPush.parse(push.channel, push.data)
                }
            }
            currentCoroutineContext().ensureActive()
            if (!current()) break
            val batch = changes.filter { it.sessionId == session && !it.workerChanged }
            if (batch.isNotEmpty()) receive(batch)
        }
    }
}

/** A transient tail only. Cloud rows own message IDs, read cursors, attachments and history. */
internal class CompanionStream {
    private val buffer = StringBuilder()
    private var clock = SegmentClock(0)
    private var turn: HostTurn? = null
    private var replaceNext = false
    private var messageId: String? = null
    private var baseline: String? = null
    private var sawPartial = false
    // The cloud can win the race with the last few deltas. Retain the prefix off screen
    // until the final frame so those deltas cannot reappear as a second reply.
    private var coveredBy: String? = null
    private var settling = false
    private var checks = 0
    var running = false
        private set
    val text get() = if (coveredBy == null) buffer.toString() else ""
    val nextCheckMillis: Long? get() = if (settling) when (checks) {
        0 -> 350L
        1 -> 1_200L
        2 -> 3_500L
        else -> null
    } else null

    fun reset() {
        clock = SegmentClock(0)
        turn = null
        clearTail()
    }

    private fun clearTail() {
        running = false
        messageId = null
        buffer.clear()
        baseline = null
        sawPartial = false
        coveredBy = null
        replaceNext = false
        settling = false
        checks = 0
    }

    /** Returns true for an event that warrants a history read, never per token. */
    fun accept(batch: List<TaskChange>, newest: String?): Boolean {
        var sync = false
        for (change in batch) {
            if (!clock.accept(change.hostTurn, 0)) continue
            change.hostTurn?.let {
                if (turn != null && turn != it) replaceNext = true
                turn = it
            }
            // Activity can resume between two tool calls or after a final text frame.
            // A status alone must never remove the only visible copy of a reply.
            val value = change.text?.takeIf { it.isNotEmpty() }
            if (value != null) {
                val nextId = change.messageId
                val newMessage = nextId != null && messageId != null && nextId != messageId
                // A running full-text snapshot may be older than the last delta. Still
                // accept corrections, authoritative finals and the next message/turn.
                if (!replaceNext && !newMessage && !change.append && change.running == true &&
                    value.length < buffer.length && buffer.startsWith(value)) continue
                if (replaceNext || newMessage || settling && change.append && nextId == null) clearTail()
                if (buffer.isEmpty()) baseline = newest
                if (!change.append) buffer.clear()
                buffer.append(value.takeLast(MAX_LIVE_CHARS))
                if (buffer.length > MAX_LIVE_CHARS) buffer.delete(0, buffer.length - MAX_LIVE_CHARS)
                if (coveredBy?.startsWith(buffer.trim()) == false) coveredBy = null
                if (nextId != null) messageId = nextId
                if (change.running == true) {
                    sawPartial = true
                    settling = false
                }
            }
            change.running?.let { running = it }
            val finalText = value != null && change.refresh && change.running != true
            if (change.running == false || finalText) {
                running = false
                if (!settling || finalText) {
                    checks = 0
                    sync = true
                }
                settling = true
            } else if (change.refresh && !running && !settling) {
                sync = true
            }
        }
        if (coveredBy != null) running = false
        return sync
    }

    fun disconnected() {
        running = false
        replaceNext = true
        if (buffer.isNotEmpty()) settling = true
    }

    fun reconcile(rows: Collection<ChatLine>, actorId: String, historyRead: Boolean = true) {
        if (!settling && !running && buffer.isEmpty()) return
        // Only the fast read budget expires. A slow cloud publish, an attachment or
        // an unrelated reply is not proof that the text is in the displayed history.
        if (settling && historyRead && checks < 3) checks++
        if (buffer.isBlank()) return
        if (coveredBy == null) {
            val floor = baseline?.toBigIntegerOrNull()
            val prefix = buffer.trim()
            // A replayed final can be the first frame after a subscription. A real
            // stream may repeat an older answer and needs a *new* cloud sequence.
            val replay = if (!sawPartial && settling) rows.lastOrNull() else null
            val match = rows.lastOrNull {
                !it.mine && it.authorId == actorId && when {
                    floor == null || it.seq.toBigInteger() > floor -> it.text.trim().startsWith(prefix)
                    it === replay && it.seq == baseline -> it.text.trim().contentEquals(prefix)
                    else -> false
                }
            } ?: return
            coveredBy = match.text.trim().take(MAX_LIVE_CHARS)
            running = false
        }
        if (settling) clearTail()
    }

    private companion object {
        const val MAX_LIVE_CHARS = 100_000
    }
}
