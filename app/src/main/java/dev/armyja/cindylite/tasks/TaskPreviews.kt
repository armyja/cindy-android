package dev.armyja.cindylite.tasks

import androidx.compose.runtime.mutableStateMapOf
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

private val Task.previewRevision get() = activityAt ?: updatedAt
internal val Message.previewAt get() = maxOf(createdAt, tool?.result?.createdAt ?: 0, work?.end ?: 0)

private fun HistoryWork.preview(): String {
    if (lastToolName != null) {
        val label = ToolCall(lastId, null, lastToolName, null).label()
        if (label.kind != ToolKind.OTHER) return label.action
    }
    return tr(if (streaming) R.string.chat_working else R.string.chat_work_log)
}

internal fun Message.previewText(): String = when {
    tool != null -> tool.label().action
    work != null -> work.preview()
    role == "assistant" || role == "user" || role == "worker" || role == "lead" || role == "session" ->
        previewLine(text).ifBlank {
            when {
                attachments.isNotEmpty() -> tr(R.string.lite_attachment_named, attachments.first().name)
                taskImages.isNotEmpty() || imageIds.isNotEmpty() -> tr(R.string.lite_image)
                else -> ""
            }
        }
    else -> ""
}

/** The conversation is in wire order, but a late result is paired with its earlier call.
 * Don't materialize the work details or format every historic label to find the tail. */
internal fun List<Message>.latestPreview(cleared: Long): Message? {
    var latest: Message? = null
    for (i in indices.reversed()) {
        val row = this[i]
        if (row.id.startsWith("pending/") || cleared > 0 && row.previewAt <= cleared) continue
        if (latest != null) {
            if (row.tool?.result == null && row.work == null || row.previewAt <= latest.previewAt) continue
        }
        if (row.previewText().isNotBlank()) latest = row
    }
    return latest
}

/** A small memory-only index independent of the heavier conversation windows.
 * A list snapshot is authoritative only when its activity advances. Pushed changes
 * are scoped to one account, host and session; they never cause a disk write. */
internal class TaskPreviews(private val capacity: Int = 512) {
    private data class Tail(val row: String, val version: String?, val at: Long)
    private fun Message.tail() = Tail(id, work?.revision ?: tool?.result?.rowId, previewAt)
    private data class Preview(val revision: Long, val cleared: Long, val text: String, val tail: Tail?)
    private data class Pending(
        val text: String, val cleared: Long, val revision: Long, val epoch: Long, val base: Tail?,
        val stream: String? = null, val id: String? = null, val tool: Boolean = false
    )
    private val cache = LinkedHashMap<RecentHistory.Key, Preview>(32, .75f, true)
    private val active = mutableStateMapOf<RecentHistory.Key, Pending>()
    var epoch = 0L
        private set

    fun clear() {
        cache.clear()
        active.clear()
    }

    fun remove(key: RecentHistory.Key) {
        cache.remove(key)
        active.remove(key)
    }

    fun displayed(key: RecentHistory.Key, task: Task): String =
        active[key]?.takeIf { it.cleared == task.clearedAt }?.text ?: task.preview

    /** One update per incoming batch, even when the host sends dozens of text deltas. */
    fun push(key: RecentHistory.Key, task: Task, changes: List<TaskChange>, fullText: String? = null) {
        if (task.id != key.id || key.owner.isEmpty() || key.source.isEmpty()) return
        val old = active[key]?.takeIf { it.cleared == task.clearedAt }
        var text = old?.text.orEmpty()
        var stream = old?.stream
        var id = old?.id
        var tool = old?.tool == true
        var changed = false
        for (change in changes) {
            if (change.sessionId != key.id) continue
            val row = change.previewRow
            val call = change.previewTool ?: row?.tool
            val work = change.workPatch?.work
            if (task.clearedAt > 0 && (row != null && row.previewAt <= task.clearedAt ||
                    work != null && maxOf(work.start, work.end) <= task.clearedAt)) continue
            when {
                call != null -> {
                    val sameTool = tool && (call.useId == null || id == call.useId)
                    if (!sameTool || call.input != null) text = call.label().action
                    id = call.useId
                    stream = null
                    tool = true
                }
                work != null && work.session == key.id -> {
                    text = work.preview()
                    id = work.firstId
                    stream = null
                    tool = false
                }
                row != null -> {
                    val next = row.previewText()
                    if (next.isBlank()) continue
                    text = next
                    id = row.id
                    stream = null
                    tool = false
                }
                change.text != null -> {
                    val prefix = if (change.append && (change.messageId == null || id == change.messageId))
                        stream.orEmpty() else ""
                    stream = (prefix + change.text.take(1200)).take(1200)
                    id = change.messageId ?: id
                    tool = false
                }
                else -> continue
            }
            changed = true
        }
        if (!changed) return
        if (stream != null) {
            stream = fullText?.take(1200) ?: stream
            text = previewLine(stream)
        }
        if (text.isBlank()) return
        val next = Pending(text, task.clearedAt, task.previewRevision, ++epoch, cache[key]?.tail, stream, id, tool)
        if (old?.copy(epoch = epoch) != next) active[key] = next
        if (active.size > minOf(32, capacity)) active.minByOrNull { it.value.epoch }?.let { active.remove(it.key) }
    }

    private fun Pending.coveredBy(fresh: Message?, live: String, readEpoch: Long): Boolean {
        if (readEpoch < epoch || fresh == null) return false
        val same = id != null && (fresh.id == id || fresh.clientId == id || fresh.tool?.useId == id)
        if (!same && (fresh.tail() == base || base != null && fresh.previewAt < base.at)) return false
        if (stream == null) return true
        if (fresh.work != null || fresh.tool != null) return !same && base != null && fresh.previewAt > base.at
        return live.isBlank() || fresh.previewText() == text
    }

    fun resolve(
        key: RecentHistory.Key, task: Task, messages: List<Message>? = null, live: String = "",
        readEpoch: Long = epoch, selected: Boolean = false
    ): Task {
        val previous = cache[key]?.takeIf { it.cleared == task.clearedAt }
        val revision = task.previewRevision
        val fresh = messages?.latestPreview(task.clearedAt)
        val pending = active[key]
        if (pending != null) {
            val advanced = !selected && messages == null && readEpoch >= pending.epoch && revision > pending.revision
            if (task.clearedAt != pending.cleared || advanced || pending.coveredBy(fresh, live, readEpoch))
                active.remove(key)
        }
        val overlay = active[key]
        val host = task.preview
        val previousIsFresh = previous != null && revision <= maxOf(previous.tail?.at ?: 0, previous.revision)
        val local = when {
            overlay != null -> overlay.text
            task.running && live.isNotBlank() && fresh?.work == null && fresh?.tool == null -> previewLine(live)
            fresh != null -> fresh.previewText()
            previousIsFresh && previous?.tail != null -> previous.text
            else -> ""
        }
        val text = local.ifBlank {
            host.ifBlank { if (previousIsFresh) previous?.text.orEmpty() else "" }
        }
        if (text.isBlank()) cache.remove(key)
        else if (overlay == null) {
            val keep = previousIsFresh && previous?.tail != null && fresh == null
            if (!keep) cache[key] = Preview(revision, task.clearedAt, text, fresh?.tail())
            if (cache.size > capacity) cache.remove(cache.keys.first())
        }
        return if (text == host) task else task.copy(preview = text)
    }
}
