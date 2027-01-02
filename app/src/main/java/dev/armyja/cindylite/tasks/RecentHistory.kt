package dev.armyja.cindylite.tasks

/** A remote worker has a session on the Lead and another one on its execution computer. */
internal data class WorkerBinding(
    val member: String, val session: String, val host: String, val executionSession: String
)

internal fun RecentHistory.Key.forWorker(member: WorkerMember): RecentHistory.Key? {
    if (worker != null || member.id.isBlank() || member.sessionId.isBlank()) return null
    val target = member.target
    val binding = when (target) {
        is WorkerTarget.Unavailable -> return null
        is WorkerTarget.Local -> {
            if (target.sessionId != member.sessionId) return null
            WorkerBinding(member.id, member.sessionId, source, target.sessionId)
        }
        is WorkerTarget.Remote -> {
            if (target.deviceId.isBlank() || target.deviceId == source || target.remoteSessionId.isBlank()) return null
            WorkerBinding(member.id, member.sessionId, target.deviceId, target.remoteSessionId)
        }
    }
    return copy(worker = binding)
}

/** In-memory only. Task and Worker windows share a single LRU budget. */
internal class RecentHistory(private val budget: Int = 1_200_000) {
    data class Key(val owner: String, val source: String, val id: String, val worker: WorkerBinding? = null)
    data class Window(val rows: List<Message>, val cursor: String?, val clearedAt: Long = 0)
    private val pages = LinkedHashMap<Key, Window>(16, 0.75f, true)
    fun get(key: Key, clearedAt: Long? = null) = pages[key]?.takeIf { clearedAt == null || it.clearedAt == clearedAt }

    fun put(key: Key, messages: List<Message>, cursor: String?, clearedAt: Long = 0,
            latest: TaskApi.HistoryPage? = null, paging: Boolean = false) {
        if (paging && messages.size > 350) return
        val rows = messages.filterNot { it.id.startsWith("pending/") }
        if (rows.size > 350 || rows.sumOf { it.retainedChars() } > budget / 2) {
            // Preserve a real database cursor. Never synthesize one from a message id.
            if (paging) return
            if (latest != null) put(key, latest.messages, latest.before, clearedAt)
            else pages.remove(key)
            return
        }
        pages.remove(key)
        if (rows.isEmpty()) return
        pages[key] = Window(rows, cursor, clearedAt)
        while (pages.size > 12 || pages.values.sumOf { w -> w.rows.sumOf { it.retainedChars() } } > budget) {
            pages.remove(pages.keys.first())
        }
    }

    fun remove(key: Key) {
        pages.keys.removeAll { it == key || (key.worker == null && it.copy(worker = null) == key) }
    }
    fun clear() = pages.clear()
}

internal fun Message.retainedChars() = text.length + tool?.input.orEmpty().length + tool?.result?.text.orEmpty().length +
    tool?.toolSummary.orEmpty().length + (work?.retainedChars ?: 0) +
    taskImages.sumOf { it.length } + imageIds.sumOf { it.length } +
    deliveredFiles.sumOf { it.url.length + it.name.length + it.title.orEmpty().length } +
    attachments.sumOf { it.name.length + it.mime.length + it.digest.orEmpty().length + it.ref.orEmpty().length }

/** One small set for the fetched page. Existing windows already have unique IDs.
 * Keep the more recent copy of an overlap, including any local correction. */
internal fun prependHistory(older: List<Message>, existing: List<Message>): List<Message> {
    if (older.isEmpty()) return existing
    val preceding = LinkedHashMap<String, Message>(older.size)
    for (row in older) preceding.putIfAbsent(row.id, row)
    for (row in existing) {
        preceding.remove(row.id)
        if (preceding.isEmpty()) return existing
    }
    return buildList(preceding.size + existing.size) {
        addAll(preceding.values)
        addAll(existing)
    }
}

/** Do not drop pages the reader fetched when a quiet update replaces the newest page.
 * An empty response, a gap or a new clear boundary takes precedence over local history. */
internal fun WorkerPreview.mergeWorkerPage(
    page: TaskApi.HistoryPage, before: String?, clearedAt: Long
): RecentHistory.Window {
    val existing = if (clearedAt == 0L) messages else messages.filter { it.createdAt > clearedAt }
    val fresh = if (clearedAt == 0L) page.messages else page.messages.filter { it.createdAt > clearedAt }
    if (before != null) {
        val combined = prependHistory(fresh, existing)
        val next = page.before?.takeIf { it != before }
        return RecentHistory.Window(combined, next, clearedAt)
    }
    val overlap = existing.indexOfFirst { it.id == fresh.firstOrNull()?.id }
    if (overlap <= 0 || page.before == null) return RecentHistory.Window(fresh, page.before, clearedAt)
    return RecentHistory.Window((existing.take(overlap) + fresh).distinctBy { it.id }, cursor, clearedAt)
}

internal fun WorkerPreview.persistedPrefix(id: String?): String? {
    if (id.isNullOrBlank()) return null
    return messages.lastOrNull { it.role == "assistant" && (it.id == id || it.clientId == id) }?.text
}

/** A partial snapshot and its later live delta are one bubble. Preserve the stored
 * row for paging, but let the live copy own its slot until history catches up. */
internal fun WorkerPreview.visibleWorkerHistory(): List<Message> {
    if (issue != null && messages.isEmpty() && live.isBlank() && !loading && !suspended) return failurePreview
    val id = liveId?.takeIf { it.isNotBlank() && live.isNotEmpty() } ?: return messages
    return messages.filterNot { row ->
        row.role == "assistant" && (row.id == id || row.clientId == id) && row.tool == null &&
            row.taskImages.isEmpty() && row.deliveredFiles.isEmpty() && row.imageIds.isEmpty()
    }
}

/** A subscribed Worker may start streaming before its first history request finishes. */
internal fun WorkerPreview.unconfirmedText(rows: List<Message>): String {
    if (live.isEmpty()) return ""
    val confirmed = rows.any { row ->
        row.role == "assistant" && if (liveId != null) {
            (row.id == liveId || row.clientId == liveId) && row.text.length >= live.length
        } else row.text == live || row.text.endsWith(live)
    }
    return if (confirmed) "" else live
}
