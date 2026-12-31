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
    // This instance is cleared synchronously before every account change.
    private fun key(item: ConversationTarget) = RecentHistory.Key("current", "cloud", item.key)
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

    fun refreshRoster() {
        if (roster?.isActive == true) return
        rosterLoading = true
        rosterError = null
        roster = scope.launch {
            try {
                val unavailable = mutableListOf<String>()
                coroutineScope {
                    launch {
                        try {
                            val result = api.companions()
                            ensureActive()
                            actors = result
                            preload(result.map { it.avatar })
                        } catch (_: Exception) { ensureActive(); unavailable.add(tr(R.string.lite_cloud_buddies)) }
                    }
                    launch {
                        try {
                            val result = api.groups()
                            ensureActive()
                            groups = result.filterNot { it.archived }.distinctBy { it.id }.sortedByDescending { it.updatedAt }
                        } catch (_: Exception) { ensureActive(); unavailable.add(tr(R.string.lite_groups)) }
                    }
                }
                if (unavailable.isNotEmpty()) rosterError = tr(R.string.lite_roster_failure, unavailable.joinToString(tr(R.string.lite_separator)))
            } finally { if (isActive) rosterLoading = false }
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
        refresh()
        foreground(true)
    }

    fun foreground(active: Boolean) {
        updates?.cancel()
        if (!active || target == null) return
        updates = scope.launch {
            while (isActive) {
                delay(6_000L)
                if (!sending && ready && error == null) refresh(quiet = true)
            }
        }
    }

    fun refresh(older: Boolean = false, quiet: Boolean = false) {
        val current = target ?: return
        if (reader?.isActive == true || older && cursor == null) return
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
                        boundary = clear
                        messages = messages.filter { it.createdAt > clear }
                    }
                }
                val page = api.history(room, if (older) cursor else null)
                ensureActive()
                val visible = page.messages.filter { boundary == 0L || it.createdAt > boundary }
                val rows = visible.map { it.message() }
                if (older || messages.isEmpty()) {
                    cursor = page.before.takeIf { visible.size == page.messages.size && (!older || it != cursor) }
                }
                // Preserve only pages older than the refreshed window. A removed message
                // must not linger in the part of the conversation we just re-read.
                messages = when {
                    older -> (rows + messages).distinctBy { it.id }
                    rows.isEmpty() -> emptyList()
                    else -> {
                        val overlap = messages.indexOfFirst { it.id == rows.first().id }
                        val kept = if (overlap >= 0) messages.take(overlap) else emptyList()
                        if (overlap < 0) cursor = page.before.takeIf { visible.size == page.messages.size }
                        (kept + rows).distinctBy { it.id }
                    }
                }
                recent.put(key(current), messages, cursor)
                ready = true
                error = null
            } catch (e: Exception) {
                ensureActive()
                if (e is ChatError && e.status in setOf(401, 403, 404, 410)) {
                    messages = emptyList()
                    ready = false
                    recent.clear()
                    pictures.clear()
                }
                error = (e as? ChatError)?.message ?: tr(R.string.lite_read_chat_failed)
            } finally {
                if (isActive) {
                    historyBusy = false
                    loading = false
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
        reader?.cancel()
        historyBusy = false
        loading = false
        sending = true
        sendError = null
        sender = scope.launch {
            try {
                val receipt = if (picture == null) api.send(room, value) else api.sendImage(room, picture, value)
                ensureActive()
                if (picture != null) receipt.imageIds.singleOrNull()?.let { pictures.put(key(current), it, listOf(picture)) }
                messages = (messages + receipt.message()).distinctBy { it.id }
                if (draft.trim() == value) draft = ""
                image = null
                drafts.remove(current.key)
                refresh(quiet = true)
            } catch (_: Exception) {
                ensureActive()
                sendError = tr(R.string.lite_send_unknown)
            } finally { if (isActive) sending = false }
        }
    }

    fun dismissSendError() { sendError = null }

    fun close() {
        target?.let { if (draft.isNotBlank()) drafts[it.key] = draft else drafts.remove(it.key) }
        updates?.cancel()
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
        rosterLoading = false
        rosterError = null
        actors = emptyList()
        groups = emptyList()
    }
}
