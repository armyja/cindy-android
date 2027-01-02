package dev.armyja.cindylite.tasks

import androidx.compose.runtime.mutableStateMapOf
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

private val Task.previewRevision get() = activityAt ?: updatedAt
internal val Message.previewAt get() = maxOf(createdAt, tool?.result?.createdAt ?: 0, work?.end ?: 0)

private fun HistoryWork.preview(): String {
    lastToolLabel?.takeIf { it.isNotBlank() }?.let { return it }
    if (lastToolName != null) {
        val label = genericToolLabel(lastToolName)
        if (label.kind != ToolKind.OTHER) return label.action
        namedGenericToolLabel(lastToolName)?.let { return it }
    }
    return tr(if (streaming) R.string.chat_working else R.string.chat_work_log)
}

private fun String?.previewId() = this?.takeIf { it.length in 1..256 && it.isNotBlank() && it.none(Char::isISOControl) }

/** Only a bounded identity and the vetted label survive a frame. A tool result has
 * its own storage row, so only its toolUseId can identify the original invocation. */
private data class ToolRef(
    val name: String,
    val key: String?,
    val rowId: String?,
    val useId: String?,
    val detail: String?,
    val workKey: String? = null
) {
    fun matches(next: ToolRef): Boolean {
        if (name.isBlank()) return false
        if (workKey != null && next.workKey != null && workKey != next.workKey) return false
        if (key != null && next.key != null && key != next.key) return false
        if (useId != null && next.useId != null && useId != next.useId) return false
        if (next.name.isBlank()) return useId != null && useId == next.useId
        if (name != next.name) return false
        return (key != null && (key == next.key || key == next.rowId || key == next.useId)) ||
            (next.key != null && (next.key == rowId || next.key == useId)) ||
            (useId != null && useId == next.useId) || (rowId != null && rowId == next.rowId)
    }

    fun keeping(previous: ToolRef?): ToolRef {
        if (previous == null || !previous.matches(this)) return this
        return ToolRef(previous.name, key ?: previous.key, previous.rowId ?: rowId,
            useId ?: previous.useId, detail ?: previous.detail, workKey ?: previous.workKey)
    }
}

private fun isSpecificToolLabel(name: String, candidate: String?): Boolean {
    if (candidate.isNullOrBlank() || name.isBlank()) return false
    if (candidate == genericToolLabel(name).action) return false
    return candidate != namedGenericToolLabel(name)
}

private fun ToolCall.toolRef(clientId: String?, action: String): ToolRef {
    val hasSource = input != null || cleanToolSummary(toolSummary) != null
    return ToolRef(
        name.takeIf { it.length <= 128 }.orEmpty(), clientId.previewId(), rowId.previewId(), useId.previewId(),
        action.takeIf { hasSource && isSpecificToolLabel(name, it) }
    )
}

private fun HistoryWork.toolRef(): ToolRef? {
    val name = lastToolName ?: return null
    val key = lastToolKey.previewId()
    return ToolRef(name, key, if (key == null) lastId.previewId() else null, null,
        lastToolLabel?.takeIf { isSpecificToolLabel(name, it) },
        workKey = this.key.previewId())
}

private fun HistoryWork.covers(ref: ToolRef): Boolean {
    if (ref.workKey != null) return ref.workKey == key
    val ids = listOfNotNull(ref.rowId, ref.useId)
    if (ids.isEmpty()) return false
    return ids.any { it == firstId || it == lastId || it == firstStored || it == lastStored || it in liveIds }
}

private fun HistoryWork.keepOnThinkingTail(previous: ToolRef?, allowUnbound: Boolean): ToolRef? {
    if (!hasThinkingTail || lastToolName != null || previous == null) return null
    val currentKey = key.previewId() ?: return null
    if (previous.workKey != null) return if (previous.workKey == currentKey) previous else null
    if (!allowUnbound || !covers(previous)) return null
    return previous.copy(workKey = currentKey)
}

private fun ToolRef.displayAction(): String =
    detail ?: namedGenericToolLabel(name) ?: genericToolLabel(name).action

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
        // Tool and work rows always have a fallback. Parse their input only once,
        // after the last eligible invocation has actually been selected.
        if (row.tool != null || row.work != null || row.previewText().isNotBlank()) latest = row
    }
    return latest
}

/** A small memory-only index independent of the heavier conversation windows.
 * A list snapshot is authoritative only when its activity advances. Pushed changes
 * are scoped to one account, host and session; they never cause a disk write. */
internal class TaskPreviews(private val capacity: Int = 512) {
    private data class Tail(val row: String, val version: String?, val at: Long)
    private fun Message.tail() = Tail(id, work?.revision ?: tool?.result?.rowId, previewAt)
    private data class Preview(
        val revision: Long, val cleared: Long, val text: String, val tail: Tail?,
        val tool: ToolRef?, val transientToolPreview: Boolean
    )
    private data class Pending(
        val text: String, val cleared: Long, val revision: Long, val epoch: Long, val base: Tail?,
        val stream: String? = null, val id: String? = null,
        val toolInfo: ToolRef? = null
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
        var toolInfo = if (old == null) cache[key]?.takeIf { it.cleared == task.clearedAt }?.tool else old.toolInfo
        var toolFromActive = old?.toolInfo != null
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
                    val action = call.label().action
                    val next = call.toolRef(row?.clientId, action).keeping(toolInfo)
                    text = next.detail ?: if (call.name.isBlank()) genericToolLabel(next.name).action else action
                    toolInfo = next
                    toolFromActive = true
                    id = next.useId ?: next.rowId ?: next.key
                    stream = null
                }
                work != null && work.session == key.id -> {
                    val kept = work.keepOnThinkingTail(toolInfo, allowUnbound = toolFromActive)
                    if (kept != null) {
                        toolInfo = kept
                        text = kept.displayAction()
                    } else {
                        toolInfo = work.toolRef()?.keeping(toolInfo)
                        text = toolInfo?.detail ?: work.preview()
                    }
                    toolFromActive = toolInfo != null
                    id = work.firstId
                    stream = null
                }
                row != null -> {
                    val next = row.previewText()
                    if (next.isBlank()) continue
                    text = next
                    id = row.id
                    stream = null
                    toolInfo = null
                    toolFromActive = false
                }
                change.text != null -> {
                    val prefix = if (change.append && (change.messageId == null || id == change.messageId))
                        stream.orEmpty() else ""
                    stream = (prefix + change.text.take(1200)).take(1200)
                    id = change.messageId ?: id
                    toolInfo = null
                    toolFromActive = false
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
        val next = Pending(text, task.clearedAt, task.previewRevision, ++epoch, cache[key]?.tail, stream, id, toolInfo)
        if (old?.copy(epoch = epoch) != next) active[key] = next
        if (active.size > minOf(32, capacity)) active.minByOrNull { it.value.epoch }?.let { active.remove(it.key) }
    }

    private fun Pending.coveredBy(fresh: Message?, freshTool: ToolRef?, live: String, readEpoch: Long): Boolean {
        if (readEpoch < epoch || fresh == null) return false
        val same = (id != null && (fresh.id == id || fresh.clientId == id || fresh.tool?.useId == id)) ||
            (toolInfo != null && freshTool != null && toolInfo.matches(freshTool))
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
        val freshText = fresh?.previewText().orEmpty()
        val freshTool = fresh?.tool?.toolRef(fresh.clientId, freshText) ?: fresh?.work?.toolRef()
        val pending = active[key]
        var remembered = previous?.tool
        if (pending != null) {
            val advanced = !selected && messages == null && readEpoch >= pending.epoch && revision > pending.revision
            val covered = pending.coveredBy(fresh, freshTool, live, readEpoch)
            if (task.clearedAt != pending.cleared || advanced || covered) {
                if (covered && task.clearedAt == pending.cleared) remembered = pending.toolInfo
                active.remove(key)
            }
        }
        val overlay = active[key]
        val host = task.preview
        val previousIsFresh = previous != null && revision <= maxOf(previous.tail?.at ?: 0, previous.revision)
        val showLive = task.running && live.isNotBlank() && fresh?.work == null && fresh?.tool == null
        val localTool = when {
            overlay != null -> overlay.toolInfo
            showLive -> null
            fresh != null -> fresh.work?.keepOnThinkingTail(remembered, allowUnbound = false) ?: freshTool?.keeping(remembered)
            previousIsFresh -> previous?.tool
            else -> null
        }
        val local = when {
            overlay != null -> overlay.text
            showLive -> previewLine(live)
            fresh != null -> localTool?.detail
                ?: localTool?.takeIf { fresh.work?.hasThinkingTail == true && fresh.work.lastToolName == null }?.displayAction()
                ?: freshText
            previousIsFresh && previous?.tail != null -> previous.text
            else -> ""
        }
        val text = local.ifBlank {
            host.ifBlank { if (previousIsFresh) previous?.text.orEmpty() else "" }
        }
        val cachedTool = when {
            local.isNotBlank() -> localTool
            host.isNotBlank() -> null
            previousIsFresh -> previous?.tool
            else -> null
        }
        // A resolved task can come back as the host after cache eviction. Preserve
        // provenance even if the label matches and no call identity remains.
        val transient = cachedTool != null || (task.transientToolPreview && text == host) ||
            (previousIsFresh && previous?.transientToolPreview == true && text == previous.text)
        if (text.isBlank()) cache.remove(key)
        else if (overlay == null) {
            val keep = previousIsFresh && previous?.tail != null && fresh == null
            if (!keep) cache[key] = Preview(revision, task.clearedAt, text, fresh?.tail(), cachedTool, transient)
            if (cache.size > capacity) cache.remove(cache.keys.first())
        }
        return if (text == host && task.transientToolPreview == transient) task
            else task.copy(preview = text, transientToolPreview = transient)
    }
}
