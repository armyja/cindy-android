package dev.armyja.cindylite

import androidx.compose.runtime.*
import dev.armyja.cindylite.im.*
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.RecentHistory
import dev.armyja.cindylite.tasks.PreviewImages
import dev.armyja.cindylite.tasks.TaskAttachment
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class ConversationTarget(val actor: CompanionActor? = null, val group: ChatGroup? = null) {
    init { require((actor == null) != (group == null)) }
    val name get() = actor?.name ?: requireNotNull(group).name
    val key get() = actor?.let { "buddy/" + it.id } ?: "group/" + requireNotNull(group).id
    val readOnly get() = group?.let { it.archived || it.topicMode } == true
}

/** Cloud rooms have a separate lifecycle. A group ID can never be sent to a desktop task RPC. */
class Conversations(private val scope: CoroutineScope, private val api: ChatApi,
                    private val preload: (List<String?>) -> Unit = {}) {
    var actors by mutableStateOf(emptyList<CompanionActor>())
        private set
    var groups by mutableStateOf(emptyList<ChatGroup>())
        private set
    var rosterLoading by mutableStateOf(false)
        private set
    var rosterError by mutableStateOf<String?>(null)
        private set
    var target by mutableStateOf<ConversationTarget?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var sending by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var sendError by mutableStateOf<String?>(null)
        private set
    var messages by mutableStateOf(emptyList<Message>())
        private set
    private val recent = RecentHistory()
    private val pictures = PreviewImages()
    private val downloads = Semaphore(2)
    private var rosterOwner: String? = null
    private val snippets = mutableStateMapOf<String, ChatSnippet>()
    private var previewReads: Job? = null
    private fun key(item: ConversationTarget) = key(item.key)
    private fun key(id: String) = RecentHistory.Key(rosterOwner.orEmpty(), "cloud", id)
    private fun evict(id: String) {
        recent.remove(key(id))
        pictures.remove(key(id))
    }

    fun preview(group: ChatGroup): String = if (api.belongsTo(rosterOwner)) {
        snippets[group.id]?.takeIf { it.actorId == null }?.text.orEmpty()
    } else ""

    fun preview(actor: CompanionActor): String = if (api.belongsTo(rosterOwner)) {
        snippets.values.asSequence().filter { it.actorId == actor.id }.maxByOrNull { it.createdAt }?.text.orEmpty()
    } else ""
    var image by mutableStateOf<TaskAttachment?>(null)
    var draft by mutableStateOf("")
    var ready by mutableStateOf(false)
        private set
    internal var cursor by mutableStateOf<String?>(null)
        private set
    internal var historyBusy by mutableStateOf(false)
        private set
    val hasOlder get() = cursor != null
    private val drafts = mutableMapOf<String, String>()
    private var roomId: String? = null
    private var boundary = 0L
    private var roster: Job? = null
    private var reader: Job? = null
    private var sender: Job? = null
    private var updates: Job? = null
    private var roomVisible = false
    private var quietRead = false
    private var idleChecks = 0
    private var newestSequence: String? = null
    private var sampleSize = 0
    private var rosterActive = true
    private var rosterInterrupted = false

    fun rosterForeground(active: Boolean, visible: Boolean) {
        rosterActive = active
        if (!active) {
            if (roster?.isActive == true || previewReads?.isActive == true) rosterInterrupted = true
            roster?.cancel()
            previewReads?.cancel()
            rosterLoading = false
        } else if (visible && rosterInterrupted) refreshRoster()
    }

    fun refreshRoster() {
        if (rosterOwner != null && !api.belongsTo(rosterOwner)) clear()
        if (!rosterActive) {
            rosterInterrupted = true
            return
        }
        if (roster?.isActive == true) return
        val owner = runCatching { api.owner() }.getOrNull() ?: return
        rosterInterrupted = false
        previewReads?.cancel()
        rosterOwner = owner
        rosterLoading = true
        rosterError = null
        roster = scope.launch {
            try {
                val unavailable = mutableListOf<String>()
                var directory: ChatDirectory? = null
                var knownActors: Set<String>? = null
                coroutineScope {
                    launch {
                        try {
                            val result = api.companions()
                            api.checkOwner(owner)
                            val remaining = result.mapTo(hashSetOf()) { it.id }
                            knownActors = remaining
                            actors.filterNot { it.id in remaining }.forEach { dropRoom("buddy/" + it.id) }
                            actors = result
                            preload(result.map { it.avatar })
                        } catch (e: Exception) {
                            ensureActive()
                            if (e is ChatError && e.status in setOf(401, 403)) {
                                actors.forEach { dropRoom("buddy/" + it.id) }
                                actors = emptyList()
                            }
                            unavailable.add(tr(R.string.lite_cloud_buddies))
                        }
                    }
                    launch {
                        try {
                            val result = api.directory()
                            api.checkOwner(owner)
                            directory = result
                            val visible = result.groups.filterNot { it.archived }
                            val remaining = visible.mapTo(hashSetOf()) { it.id }
                            groups.filterNot { it.id in remaining }.forEach { dropRoom("group/" + it.id) }
                            groups = visible
                        } catch (e: Exception) {
                            ensureActive()
                            if (e is ChatError && e.status in setOf(401, 403)) {
                                groups.forEach { dropRoom("group/" + it.id) }
                                groups = emptyList()
                            }
                            unavailable.add(tr(R.string.lite_groups))
                        }
                    }
                }
                ensureActive()
                if (!api.belongsTo(owner)) return@launch
                directory?.let { loadSnippets(it, knownActors.orEmpty()) }
                if (unavailable.isNotEmpty()) rosterError = tr(R.string.lite_roster_failure, unavailable.joinToString(tr(R.string.lite_separator)))
            } finally { if (isActive) rosterLoading = false }
        }
    }

    private fun dropRoom(id: String) {
        evict(id)
        if (id.startsWith("group/")) snippets.remove(id.substringAfter('/'))
        else {
            val actor = id.substringAfter('/')
            snippets.filterValues { it.actorId == actor }.keys.forEach { snippets.remove(it) }
        }
    }

    private fun loadSnippets(directory: ChatDirectory, actorIds: Set<String>) {
        previewReads?.cancel()
        val visible = directory.rooms.associateBy { it.id }
        for ((room, old) in snippets.toMap()) {
            if (room !in visible || visible[room]?.direct == false && old.actorId != null) {
                snippets.remove(room)
                evict(old.actorId?.let { "buddy/$it" } ?: "group/$room")
            }
        }
        val pending = directory.rooms.filter { room ->
            (!room.direct || actorIds.isNotEmpty()) && snippets[room.id]?.reusable(room) != true
        }
        // Two readers only. Reuse unchanged room heads and publish recent rooms first.
        previewReads = scope.launch {
            for (lane in 0..1) launch {
                for (index in lane until pending.size step 2) {
                    val room = pending[index]
                    val old = snippets[room.id]
                    if (roomId == room.id) continue
                    try {
                        val fresh = api.readSnippet(directory, room, actorIds)
                        api.checkOwner(directory.owner)
                        // A successful send or a room refresh wins over an older list request.
                        if (roomId == room.id || snippets[room.id] !== old) continue
                        if (old != null && (old.messageId != fresh.messageId || old.text != fresh.text ||
                                old.actorId != fresh.actorId || old.clearedAt < fresh.clearedAt)) {
                            evict(old.actorId?.let { "buddy/$it" } ?: "group/" + room.id)
                        }
                        snippets[room.id] = fresh
                    } catch (e: Exception) {
                        ensureActive()
                        if (!api.belongsTo(directory.owner)) break
                        if (e is ChatError && e.status in setOf(401, 403, 404, 410) && snippets[room.id] === old) {
                            snippets.remove(room.id)
                            evict(old?.actorId?.let { "buddy/$it" } ?: "group/" + room.id)
                        }
                        if (e is ChatError && e.status == 429) break
                    }
                }
            }
        }
    }

    fun open(item: ConversationTarget) {
        close()
        target = item
        recent.get(key(item))?.let {
            messages = it.rows
            cursor = it.cursor
        }
        draft = drafts[item.key].orEmpty()
        foreground(true)
    }

    fun foreground(active: Boolean) {
        if (target == null || active == roomVisible) return
        roomVisible = active
        updates?.cancel()
        if (!active) {
            // A send or an explicit page request may still finish. Stop all automatic reads.
            if (quietRead) {
                reader?.cancel()
                historyBusy = false
                loading = false
            }
        } else if (!sending) refresh(quiet = ready)
    }

    private fun scheduleUpdate() {
        updates?.cancel()
        if (!roomVisible || sending || !ready || error != null) return
        updates = scope.launch {
            delay(if (idleChecks >= 5) 12_000L else 6_000L)
            updates = null
            read(older = false, quiet = true, poll = true)
        }
    }

    fun refresh(older: Boolean = false, quiet: Boolean = false) = read(older, quiet, poll = false)

    private fun read(older: Boolean, quiet: Boolean, poll: Boolean) {
        val current = target ?: return
        if (!roomVisible || sending || reader?.isActive == true || older && cursor == null) return
        updates?.cancel()
        quietRead = quiet
        historyBusy = true
        if (!quiet) loading = true
        reader = scope.launch {
            try {
                val room = roomId ?: current.group?.id ?: api.resolveCompanion(requireNotNull(current.actor))
                ensureActive()
                roomId = room
                current.actor?.let { actor ->
                    val clear = api.clearBoundary(actor)
                    ensureActive()
                    if (clear > boundary) {
                        idleChecks = 0
                        boundary = clear
                        messages = messages.filter { it.createdAt > clear }
                        if ((snippets[room]?.createdAt ?: 0L) <= clear) {
                            snippets[room] = ChatSnippet(actor.id, null, clearedAt = clear)
                        }
                        recent.put(key(current), messages, cursor)
                        pictures.remove(key(current))
                    }
                }
                // A sample can only prove the tip unchanged. Never merge a partial page or
                // advance a history cursor from it. Periodically re-read older edits too.
                if (poll && idleChecks % 5 != 0) {
                    val sample = api.probeHistory(room)
                    ensureActive()
                    val tip = sample.messages.filter { boundary == 0L || it.createdAt > boundary }.map { it.message() }
                    if (sample.newestSequence == newestSequence && sample.sampleSize == sampleSize &&
                        tip == messages.takeLast(tip.size)) {
                        idleChecks++
                        return@launch
                    }
                }
                val page = api.history(room, if (older) cursor else null)
                ensureActive()
                val visible = page.messages.filter { boundary == 0L || it.createdAt > boundary }
                val rows = visible.map { it.message() }
                val oldCursor = cursor
                if (older || messages.isEmpty()) {
                    cursor = page.before.takeIf { visible.size == page.messages.size && (!older || it != cursor) }
                }
                // Preserve only pages older than the refreshed window. A removed message
                // must not linger in the part of the conversation we just re-read.
                val merged = when {
                    older -> (rows + messages).distinctBy { it.id }
                    rows.isEmpty() -> emptyList()
                    else -> {
                        val overlap = messages.indexOfFirst { it.id == rows.first().id }
                        val kept = if (overlap >= 0) messages.take(overlap) else emptyList()
                        if (overlap < 0) cursor = page.before.takeIf { visible.size == page.messages.size }
                        (kept + rows).distinctBy { it.id }
                    }
                }
                val unchanged = messages == merged && oldCursor == cursor
                if (!older) {
                    idleChecks = if (poll && unchanged && newestSequence == page.newestSequence) idleChecks + 1 else 0
                    newestSequence = page.newestSequence
                    sampleSize = page.sampleSize
                    if (!poll || !unchanged) snippets[room] = ChatSnippet(current.actor?.id, visible.lastOrNull(), clearedAt = boundary)
                }
                if (!poll || !unchanged) {
                    messages = merged
                    recent.put(key(current), messages, cursor)
                }
                ready = true
                error = null
            } catch (e: Exception) {
                ensureActive()
                if (e is ChatError && e.status in setOf(401, 403, 404, 410)) {
                    messages = emptyList()
                    ready = false
                    dropRoom(current.key)
                }
                error = (e as? ChatError)?.message ?: tr(R.string.lite_read_chat_failed)
            } finally {
                if (isActive) {
                    historyBusy = false
                    loading = false
                    scheduleUpdate()
                }
            }
        }
    }

    private fun ChatLine.message() = Message(id, if (mine) "user" else "assistant", text, createdAt,
        author = if (mine) null else author.ifBlank { target?.name ?: tr(R.string.lite_buddy) },
        imageIds = imageIds, mediaLabels = mediaLabels)

    internal suspend fun preview(mediaId: String, thumbnail: Boolean): TaskAttachment? {
        val current = target ?: return null
        fun visible() = target === current && messages.any { mediaId in it.imageIds }
        if (!visible()) return null
        val scopeKey = key(current)
        val cacheId = if (thumbnail) "thumb/$mediaId" else mediaId
        fun cached() = pictures[scopeKey, mediaId].firstOrNull()
            ?: if (thumbnail) pictures[scopeKey, cacheId].firstOrNull() else null
        cached()?.let { return it }
        val room = roomId ?: return null
        return downloads.withPermit {
            if (room != roomId || !visible()) return@withPermit null
            cached()?.let { return@withPermit it }
            val file = try { api.readImage(room, mediaId, thumbnail) }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (!thumbnail || room != roomId || !visible()) return@withPermit null
                throw when (e) {
                    is ChatError, is ImageReadIssue -> e
                    else -> ImageReadIssue(tr(R.string.lite_image_read_error))
                }
            }
            currentCoroutineContext().ensureActive()
            if (room != roomId || !visible()) return@withPermit null
            pictures.put(scopeKey, cacheId, listOf(file))
            file
        }
    }

    fun send() {
        val room = roomId ?: return
        val current = target ?: return
        val value = draft.trim()
        val picture = image
        if (sending || !ready || current.readOnly || value.isBlank() && picture == null) return
        if (value.codePointCount(0, value.length) > 8_000) {
            sendError = tr(R.string.lite_message_length)
            return
        }
        updates?.cancel()
        reader?.cancel()
        historyBusy = false
        loading = false
        sending = true
        sendError = null
        sender = scope.launch {
            var confirmed = false
            try {
                val receipt = if (picture == null) api.send(room, value) else api.sendImage(room, picture, value)
                ensureActive()
                if (picture != null) receipt.imageIds.singleOrNull()?.let { pictures.put(key(current), it, listOf(picture)) }
                messages = (messages + receipt.message()).distinctBy { it.id }
                snippets[room] = ChatSnippet(current.actor?.id, receipt, clearedAt = boundary)
                recent.put(key(current), messages, cursor)
                if (draft.trim() == value) draft = ""
                image = null
                drafts.remove(current.key)
                confirmed = true
            } catch (_: Exception) {
                ensureActive()
                sendError = tr(R.string.lite_send_unknown)
            } finally {
                if (isActive) {
                    sending = false
                    if (confirmed && roomVisible) refresh(quiet = true) else scheduleUpdate()
                }
            }
        }
    }

    fun dismissSendError() { sendError = null }

    fun close() {
        target?.let { if (draft.isNotBlank()) drafts[it.key] = draft else drafts.remove(it.key) }
        updates?.cancel()
        roomVisible = false
        quietRead = false
        idleChecks = 0
        newestSequence = null
        sampleSize = 0
        sender?.cancel()
        reader?.cancel()
        historyBusy = false
        ready = false
        sending = false
        loading = false
        roomId = null
        image = null
        target = null
        cursor = null
        error = null
        sendError = null
        draft = ""
        boundary = 0L
        messages = emptyList()
    }

    fun clear() {
        close()
        recent.clear()
        pictures.clear()
        drafts.clear()
        roster?.cancel()
        previewReads?.cancel()
        snippets.clear()
        rosterOwner = null
        rosterInterrupted = false
        rosterLoading = false
        rosterError = null
        actors = emptyList()
        groups = emptyList()
    }
}
