package dev.armyja.cindylite.im

import dev.armyja.cindylite.net.SessionInbox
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
    private var messageId: String? = null
    private var baseline: String? = null
    private var settling = false
    private var checks = 0
    var running = false
        private set
    val text get() = buffer.toString()
    val nextCheckMillis: Long? get() = if (settling) when (checks) {
        0 -> 350L
        1 -> 1_200L
        2 -> 3_500L
        else -> null
    } else null

    fun reset() {
        clock = SegmentClock(0)
        clearTail()
    }

    private fun clearTail() {
        running = false
        messageId = null
        buffer.clear()
        baseline = null
        settling = false
        checks = 0
    }

    /** Returns true for an event that warrants a history read, never per token. */
    fun accept(batch: List<TaskChange>, newest: String?): Boolean {
        var sync = false
        for (change in batch) {
            if (!clock.accept(change.hostTurn, 0)) continue
            val value = change.text
            val nextId = change.messageId
            val newMessage = nextId != null && messageId != null && nextId != messageId
            if (change.running == true && settling || newMessage) clearTail()
            if (change.running == true || value != null) {
                if (!running && !settling) baseline = newest
                change.running?.let { running = it }
            }
            if (value != null) {
                if (!change.append) buffer.clear()
                buffer.append(value.takeLast(MAX_LIVE_CHARS))
                if (buffer.length > MAX_LIVE_CHARS) buffer.delete(0, buffer.length - MAX_LIVE_CHARS)
                if (nextId != null) messageId = nextId
            }
            if (change.running == false || value != null && change.refresh && change.running != true) {
                running = false
                if (!settling) checks = 0
                settling = true
                sync = true
            } else if (change.refresh && !running && !settling) {
                sync = true
            }
        }
        return sync
    }

    fun disconnected() {
        running = false
        if (buffer.isNotEmpty()) settling = true
    }

    fun reconcile(rows: Collection<ChatLine>, actorId: String, historyRead: Boolean = true) {
        if (!settling && !running && buffer.isEmpty()) return
        val floor = baseline?.toBigIntegerOrNull()
        val arrived = rows.lastOrNull {
            !it.mine && it.authorId == actorId && (floor == null || it.seq.toBigInteger() > floor)
        }
        // A cloud POST and a desktop final can arrive in either order. Do not replace
        // the tail with an old replica, or mistake the user's next prompt for the answer.
        val latest = rows.lastOrNull()
        val alreadyDelivered = settling && latest != null && !latest.mine && latest.authorId == actorId &&
            buffer.isNotEmpty() && latest.text.trim() == text.trim()
        if (alreadyDelivered || arrived != null && (settling ||
                buffer.isNotEmpty() && arrived.text.trim().startsWith(text.trim()))) {
            clearTail()
        } else if (settling && historyRead && ++checks >= 4) {
            clearTail()
        }
    }

    private companion object {
        const val MAX_LIVE_CHARS = 100_000
    }
}
