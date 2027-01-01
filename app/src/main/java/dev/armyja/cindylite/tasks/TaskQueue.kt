package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

enum class QueueStatus(@androidx.annotation.StringRes val label: Int) {
    SENDING(R.string.lite_sending),
    AUTOMATIC(R.string.lite_automatic),
    DESKTOP_ONLY(R.string.lite_desktop_only),
    REFERENCE(R.string.lite_has_refs),
    EDITING(R.string.lite_editing),
    BLOCKED(R.string.lite_awaiting_desktop),
    ACCOUNT(R.string.lite_awaiting_account),
    HELD(R.string.lite_held),
    PAUSED(R.string.lite_paused),
    STEER_UNSUPPORTED(R.string.lite_no_steer),
    PENDING(R.string.lite_queued)
}

data class QueuedInput(
    val sessionId: String,
    val clientId: String,
    val text: String,
    val status: QueueStatus,
    val hasAttachments: Boolean,
    val canSteer: Boolean,
    val canCancel: Boolean,
    internal val stamp: String? = null,
    val canEdit: Boolean = false,
    val orcaAuthor: String? = null,
    val orcaSenderSessionId: String? = null,
    val canToggleHold: Boolean = false,
    val held: Boolean = false,
    val canMoveFirst: Boolean = false,
    val queueHeadId: String? = null,
    val queuePredecessorId: String? = null,
    internal val buddyReferences: List<BuddyReference> = emptyList()
) {
    override fun toString() = "QueuedInput(redacted)"
}

data class QueueSnapshot(
    val sessionId: String,
    val entries: List<QueuedInput>,
    val paused: Boolean,
    val accepted: Boolean? = null,
    val host: String? = null,
    val sequence: Long? = null,
    val running: Boolean? = null,
    val withdrawn: Set<String> = emptySet()
)

data class QueueWithdrawal(val snapshot: QueueSnapshot, val text: String,
                           internal val buddyReferences: List<BuddyReference> = emptyList()) {
    override fun toString() = "QueueWithdrawal(redacted)"
}

/** A queue belongs to one desktop connection. Reads never enqueue, replay or resume input. */
class TaskQueue(private val rpc: TaskRpc) {
    private val writing = Mutex()

    companion object {
        /** Enqueue receipts and maker:input:projection pushes have the same wire shape. */
        fun parse(sessionId: String, data: Any?): QueueSnapshot = decode(sessionId, data).snapshot
    }

    suspend fun read(sessionId: String): QueueSnapshot = withContext(Dispatchers.Default) {
        projection(sessionId).snapshot
    }

    private suspend fun projection(sessionId: String): Projection {
        if (sessionId.isBlank()) invalidQueue()
        return decode(sessionId, rpc.invoke("maker:input:get-projection", JSONArray().put(sessionId)))
    }

    private suspend fun <T> write(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        if (!writing.tryLock()) throw IOException(tr(R.string.lite_queue_busy))
        try { block() } finally { writing.unlock() }
    }

    suspend fun steer(sessionId: String, item: QueuedInput): Unit = write {
        if (item.sessionId != sessionId || !item.canSteer) changed()
        val before = projection(sessionId)
        if (!before.current(item).canSteer) changed()
        // Use the current desktop row, including its original client ID and attachment references.
        val row = JSONObject(before.rows.getValue(item.clientId).toString()).apply {
            remove("trustedSessionReferenceContexts")
            remove("sessionReferencesRequireTrustedSnapshot")
        }
        val options = before.options().put("removeFromQueue", true).put("touchUserSend", true)
        val args = JSONArray().put(sessionId).put(row).put(options)
        if (rpc.invoke("maker:input:steer", args) != true) {
            throw IOException(tr(R.string.lite_steer_unknown))
        }
    }

    suspend fun cancel(sessionId: String, item: QueuedInput): QueueWithdrawal = write {
        if (item.sessionId != sessionId || !item.canCancel) changed()
        val before = projection(sessionId)
        val current = before.current(item)
        if (!current.canCancel) changed()
        val args = JSONArray().put(sessionId).put(item.clientId)
        val options = before.options()
        if (options.length() > 0) args.put(options)
        val reply = rpc.invoke("maker:input:remove", args)
        val after = before.confirm(reply)
        // A dispatch can win the race. Disappearance from pendingQueue alone proves nothing.
        if (item.clientId !in after.withdrawn || item.clientId in after.rows ||
            item.clientId in after.inFlight || after.data.opt("inputDeliveryCancelled") == false) {
            throw IOException(tr(R.string.lite_cancel_unknown))
        }
        QueueWithdrawal(after.snapshot, if (current.orcaAuthor != null) "" else current.text, current.buddyReferences)
    }

    suspend fun toggleHold(sessionId: String, item: QueuedInput): QueueSnapshot = write {
        if (item.sessionId != sessionId || !item.canToggleHold) changed()
        val before = projection(sessionId)
        val current = before.current(item)
        if (!current.canToggleHold) changed()
        val release = current.held
        val args = if (release) {
            JSONArray().put(sessionId).put(JSONObject.NULL)
                .put(JSONObject().put("releaseClientId", current.clientId))
        } else {
            JSONArray().put(sessionId).put(current.clientId)
        }
        val after = before.confirm(rpc.invoke("maker:input:set-hold", args))
        val target = after.snapshot.entries.singleOrNull { it.clientId == current.clientId } ?: changed()
        if (target.held != !release || !target.canToggleHold ||
            target.text != current.text || target.hasAttachments != current.hasAttachments) changed()
        val otherBefore = before.snapshot.entries.filter { it.clientId != current.clientId }
            .associate { it.clientId to it.held }
        val otherAfter = after.snapshot.entries.filter { it.clientId != current.clientId }
            .associate { it.clientId to it.held }
        if (otherBefore != otherAfter) changed()
        after.snapshot
    }

    suspend fun moveFirst(sessionId: String, item: QueuedInput): QueueSnapshot = write {
        if (item.sessionId != sessionId || !item.canMoveFirst) changed()
        val before = projection(sessionId)
        val current = before.current(item)
        if (!current.canMoveFirst) changed()
        if (item.queueHeadId == null || item.queuePredecessorId == null) changed()
        val beforeVisible = before.snapshot.entries.map { it.clientId }
        val first = beforeVisible.firstOrNull() ?: changed()
        if (first == current.clientId || first != item.queueHeadId) changed()
        val currentIndex = beforeVisible.indexOf(current.clientId)
        if (currentIndex <= 0) changed()
        if (beforeVisible[currentIndex - 1] != item.queuePredecessorId) changed()
        if (current.queueHeadId != item.queueHeadId || current.queuePredecessorId != item.queuePredecessorId) changed()
        val rawIndex = before.rawIds.indexOf(first).takeIf { it >= 0 } ?: changed()
        val args = JSONArray().put(sessionId).put(current.clientId).put(rawIndex)
            .put(JSONObject().put("beforeClientId", first))
        val after = before.confirm(rpc.invoke("maker:input:move", args))
        val expected = listOf(current.clientId) + beforeVisible.filterNot { it == current.clientId }
        if (after.snapshot.entries.map { it.clientId } != expected) changed()
        val moved = after.snapshot.entries.firstOrNull() ?: changed()
        if (moved.clientId != current.clientId || moved.text != current.text ||
            moved.hasAttachments != current.hasAttachments) changed()
        after.snapshot
    }

    /** Hold only this queue entry while the dialog is open. The host lock prevents
     * dispatch, but another controller could still edit the row, so compare it again. */
    suspend fun edit(
        sessionId: String, item: QueuedInput, replacement: suspend () -> String?
    ): String? = write {
        if (item.sessionId != sessionId || !item.canEdit) changed()
        val before = projection(sessionId)
        if (!before.current(item).canEdit) changed()
        val id = item.clientId
        val holder = UUID.randomUUID().toString()
        suspend fun lock(acquire: Boolean): Any? {
            val options = before.options().put("editLockId", holder)
            return rpc.invoke("maker:input:set-edit-lock", JSONArray().put(sessionId).put(id).put(acquire).put(options))
        }
        fun Projection.checkHeld() {
            current(item)
            if (blocked || id !in data.ids("queueEditLocks") || id in inFlight ||
                rows[id]?.optBoolean("pendingBatchDispatch") == true) changed()
        }
        try {
            val locked = before.confirm(lock(true))
            if (locked.data.string("editLockId") != holder) changed()
            locked.checkHeld()
            val text = replacement()?.trim() ?: return@write null
            if (text.isEmpty()) throw IOException(tr(R.string.lite_queue_empty))
            if (text == item.text) return@write null
            val fresh = projection(sessionId)
            fresh.checkHeld()
            val args = JSONArray().put(sessionId).put(id).put(text).put(JSONArray()).put(JSONArray())
                .put(fresh.options())
            val updated = fresh.confirm(rpc.invoke("maker:input:update-text", args))
            val saved = updated.snapshot.entries.singleOrNull { it.clientId == id }
            if (saved?.text != text || saved.hasAttachments != item.hasAttachments ||
                updated.rows[id]?.optJSONArray("files")?.toString() != fresh.rows[id]?.optJSONArray("files")?.toString()) {
                throw IOException(tr(R.string.lite_edit_unknown))
            }
            text
        } finally {
            // Release our own holder even if the dialog disappeared, the reply was lost,
            // or a second controller changed the content. Never retry the text mutation.
            withContext(NonCancellable) {
                withTimeoutOrNull(5_000) { lock(false) }
                    ?: throw IOException(tr(R.string.lite_unlock_unknown))
            }
        }
    }

    suspend fun resume(sessionId: String): Unit = write {
        val before = projection(sessionId)
        if (!before.snapshot.paused || before.snapshot.entries.isEmpty() || before.blocked) changed()
        val options = before.options().put("resumeExecution", true)
        val after = before.confirm(rpc.invoke("maker:input:resume", JSONArray().put(sessionId).put(options)))
        if (after.snapshot.paused || after.data.opt("queuePaused") != false) {
            throw IOException(tr(R.string.lite_resume_unknown))
        }
    }
}

private fun invalidQueue(): Nothing = throw IOException(tr(R.string.lite_queue_invalid))
private fun changed(): Nothing = throw IOException(tr(R.string.lite_queue_changed))

// Keep full wire data only for the duration of one operation, never in the visible queue.
private class Projection(
    val snapshot: QueueSnapshot,
    val data: JSONObject,
    val rows: Map<String, JSONObject>,
    val withdrawn: Set<String>,
    val inFlight: Set<String>,
    val blocked: Boolean,
    val rawIds: List<String>
) {
    fun current(item: QueuedInput): QueuedInput = snapshot.entries.singleOrNull {
        it.clientId == item.clientId && it.stamp == item.stamp &&
            it.text == item.text && it.hasAttachments == item.hasAttachments
    } ?: changed()

    fun options() = JSONObject().apply {
        if (data.has("clearBoundaryMs")) put("expectedClearBoundaryMs", data.get("clearBoundaryMs"))
    }

    fun confirm(reply: Any?): Projection {
        val next = decode(snapshot.sessionId, reply)
        val old = snapshot.sequence
        val seq = next.snapshot.sequence
        if (next.snapshot.accepted == false ||
            (snapshot.host != null && next.snapshot.host != snapshot.host) ||
            (old != null && (seq == null || seq <= old)) ||
            (data.has("clearBoundaryMs") && data.opt("clearBoundaryMs") != next.data.opt("clearBoundaryMs"))) {
            changed()
        }
        return next
    }
}

private fun JSONObject.ids(key: String): Set<String> {
    val array = optJSONArray(key) ?: return emptySet()
    return (0 until array.length()).mapNotNullTo(mutableSetOf()) { array.opt(it) as? String }
}

private fun JSONObject.hasItems(key: String) = (optJSONArray(key)?.length() ?: 0) > 0

private fun decode(sessionId: String, data: Any?): Projection {
    if (sessionId.isBlank() || data !is JSONObject || data.string("sessionId") != sessionId) invalidQueue()
    val queue = data.optJSONArray("pendingQueue") ?: invalidQueue()
    val version = data.optJSONObject("queueSnapshot")
    val host = version?.string("host")
    val sequence = (version?.opt("sequence") as? Number)?.toLong()?.takeIf { host != null && it > 0 }
    val running = data.opt("turnInProgress") as? Boolean
    val locks = data.ids("queueInteractionLocks")
    val paused = data.optBoolean("queuePaused") || "execution-pause" in locks
    val blocked = data.optBoolean("queueAbortPending") || locks.any { it != "execution-pause" }
    val editing = data.ids("queueEditLocks")
    val steering = data.ids("steeringQueueClientIds") + version?.ids("pendingSteerClientIds").orEmpty()
    val dispatched = setOfNotNull(version?.string("dispatchClientId"),
        data.optJSONObject("dispatchedInput")?.string("clientId"))
    val withdrawn = data.ids("withdrawnQueueClientIds")
    val rows = linkedMapOf<String, JSONObject>()
    val rawIds = mutableListOf<String>()
    val visible = mutableListOf<QueuedInput>()
    for (row in queue.objects()) {
        val id = row.string("clientId") ?: continue
        rawIds += id
        if (rows.put(id, row) != null) invalidQueue()
        if (id in dispatched || id in withdrawn ||
            id.startsWith("question-reply:answered:") || id.startsWith("remote-exec-bg:")) continue
        val chat = row.optJSONObject("chatMessage")
        if (chat?.string("role")?.let { it != "user" } == true ||
            chat?.string("clientId")?.let { it != id } == true ||
            row.string("sessionId")?.let { it != sessionId } == true ||
            chat?.string("sessionId")?.let { it != sessionId } == true) continue
        val persistedValue = row.opt("persistedContent")
        val persisted = persistedValue as? String
        val envelope = if (persisted?.startsWith('{') == true) runCatching { JSONObject(persisted) }.getOrNull()
            else row.optJSONObject("persistedContent")
        val originObject = row.optJSONObject("origin")
        val origin = originObject?.string("kind")
        val orca = originObject?.let { if (origin == "orca") orcaQueueSource(it, persistedValue, chat?.opt("content")) else null }
        val isOrca = orca != null
        // The engine-facing text may contain additional instructions. Never preview or restore it.
        val visibleText = orca?.body ?: (chat?.opt("content") as? String ?: envelope?.opt("text") as? String)
        val attached = row.hasItems("files") || chat?.hasItems("files") == true || chat?.hasItems("images") == true ||
            envelope?.hasItems("files") == true || envelope?.hasItems("images") == true
        val automatic = origin in listOf("scheduler", "session") ||
            row.optJSONObject("sourcePlugin")?.string("pluginId") != null ||
            row.string("text")?.startsWith("[UI_ACTION_TRIGGER]") == true || id.startsWith("question-reply:")
        val agentRefs = row.optJSONArray("agentReferences")
        val savedRefs = envelope?.optJSONArray("agentReferences")
        val buddies = if (visibleText != null && !automatic && !isOrca) {
            restoreBuddies(visibleText, agentRefs ?: savedRefs)
        } else null
        val hasReferences = row.hasItems("agentReferences") || envelope?.hasItems("agentReferences") == true
        val consistent = buddies != null && agentRefs != null && envelope?.opt("text") == visibleText &&
            buddies == restoreBuddies(visibleText.orEmpty(), savedRefs)
        val reference = row.hasItems("sessionRefs") || hasReferences && !consistent || envelope?.optJSONObject("replyQuote") != null
        val sending = id in steering || row.optBoolean("pendingBatchDispatch")
        val held = row.optBoolean("held")
        val waiting = row.optBoolean("waitingForRemoteAccount")
        val hasContent = visibleText != null && (visibleText.isNotBlank() || attached)
        val canCancel = !sending && !automatic && !blocked && id !in editing && !reference && hasContent
        // Text-only edits preserve file descriptors but would discard special command
        // metadata or an expanded plugin prompt. Leave those to the owning client.
        val canEdit = !isOrca && canCancel && chat?.string("role") == "user" && chat.opt("content") is String &&
            row.opt("text") == visibleText && (envelope?.opt("text") == visibleText || persisted == visibleText) &&
            listOfNotNull(row, chat, envelope).none { part ->
                part.optBoolean("quotesEncoded") || part.hasItems("pastedTextRanges") ||
                    part.hasItems("agentReferences") || part.hasItems("slashCommandRanges") ||
                    part.hasItems("manualMergeSections") || part.hasItems("sessionRefs") || !part.isNull("replyQuote")
            }
        val steerDataOk = row.opt("text") is String &&
            (if (isOrca) persistedValue != null else persisted != null)
        val steerChatOk = chat?.string("role") == "user" &&
            (if (isOrca) chat.opt("content") != null else chat.opt("content") is String)
        val canSteer = canCancel && !held && !paused && !waiting && running != false &&
            !data.optBoolean("steerUnsupported") && steering.isEmpty() &&
            steerDataOk && steerChatOk &&
            row.optJSONObject("createOpts") != null && row.opt("model") is String && row.opt("workingDir") is String
        val canToggleHold = data.opt("queueHoldPerMessage") == true && !sending && !blocked && id !in editing
        val canMoveFirst = !sending && !blocked && id !in editing && visible.isNotEmpty()
        val status = when {
            sending -> QueueStatus.SENDING
            automatic -> QueueStatus.AUTOMATIC
            !hasContent -> QueueStatus.DESKTOP_ONLY
            reference -> QueueStatus.REFERENCE
            id in editing -> QueueStatus.EDITING
            blocked -> QueueStatus.BLOCKED
            waiting -> QueueStatus.ACCOUNT
            held -> QueueStatus.HELD
            paused -> QueueStatus.PAUSED
            data.optBoolean("steerUnsupported") -> QueueStatus.STEER_UNSUPPORTED
            else -> QueueStatus.PENDING
        }
        // A client ID survives edits. Reject a stale confirmation even when only attachments changed.
        val stamp = MessageDigest.getInstance("SHA-256").digest(
            JSONArray().put(host).put(data.opt("clearBoundaryMs")).put(row).toString().toByteArray()
        )
        visible += QueuedInput(sessionId, id, if (automatic) "" else buddies?.first ?: visibleText.orEmpty(), status, attached,
            canSteer, canCancel, Base64.getEncoder().encodeToString(stamp), canEdit,
            orcaAuthor = orca?.author, orcaSenderSessionId = orca?.senderSessionId,
            canToggleHold = canToggleHold, held = held, canMoveFirst = canMoveFirst,
            queueHeadId = if (canMoveFirst) visible.firstOrNull()?.clientId else null,
            queuePredecessorId = if (canMoveFirst) visible.lastOrNull()?.clientId else null,
            buddyReferences = buddies?.second.orEmpty())
    }
    val snapshot = QueueSnapshot(sessionId, visible, paused, data.opt("accepted") as? Boolean,
        host, sequence, running, withdrawn)
    return Projection(snapshot, data, rows, withdrawn, dispatched + steering, blocked, rawIds)
}
