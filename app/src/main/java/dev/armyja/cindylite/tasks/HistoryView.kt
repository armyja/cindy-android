package dev.armyja.cindylite.tasks

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Retain only the desktop's reference and display fields, never the wire tree. */
data class HistoryWork(
    val session: String, val key: String, val firstId: String, val lastId: String,
    val start: Long, val end: Long, val streaming: Boolean, val count: Int, val revision: String,
    val firstStored: String?, val lastStored: String?, val liveIds: List<String>, val parent: String?,
    val images: List<String> = emptyList(), val messageCount: Int? = null,
    val contentRevision: String? = null, val lastToolName: String? = null,
    val lastToolKey: String? = null, val lastToolLabel: String? = null,
    val hasRunningTools: Boolean = false,
    internal val hasThinkingTail: Boolean = false
) {
    // A completed batch may still own background processes. Only isStreaming
    // drives the heading clock. Unsettled tools can still be active in details.
    internal val showRunningInDetails get() = streaming || hasRunningTools
    internal val retainedChars get() = key.length + firstId.length + lastId.length + revision.length + contentRevision.orEmpty().length +
        firstStored.orEmpty().length + lastStored.orEmpty().length + parent.orEmpty().length +
        lastToolName.orEmpty().length + lastToolKey.orEmpty().length + lastToolLabel.orEmpty().length +
        liveIds.sumOf { it.length }

    internal fun reference(): JSONObject = JSONObject().put("key", key)
        .put("firstMessageId", firstId).put("lastMessageId", lastId)
        .put("firstStoredMessageId", firstStored).put("lastStoredMessageId", lastStored)
        .put("parentToolUseId", parent).apply {
            if (liveIds.isNotEmpty()) put("liveMessageIds", JSONArray(liveIds))
        }

    override fun toString() = "HistoryWork(redacted)"
}

private fun JSONObject.identifier(name: String): String =
    string(name)?.takeIf { it.length <= 1024 && it.none(Char::isISOControl) } ?: badHistory()

private fun JSONObject.optionalId(name: String) = if (isNull(name)) null else identifier(name)

private fun JSONObject.summary(session: String): HistoryWork {
    if (!isNull("sessionId") && string("sessionId") != session) badHistory()
    val live = optJSONArray("liveMessageIds")
    if ((!isNull("liveMessageIds") && live == null) || (live?.length() ?: 0) > 2000) badHistory()
    val liveIds = if (live == null) emptyList() else List(live.length()) { i ->
        (live.opt(i) as? String)?.takeIf { it.isNotBlank() && it.length <= 1024 } ?: badHistory()
    }
    // Only the explicit generated-image references belong outside the work log.
    // Command screenshots and arbitrary URLs remain inside the tool detail.
    val images = optJSONArray("images")?.objects()
        ?.filter { it.opt("kind") == "image" && it.isNull("source") }
        ?.mapNotNull { it.string("url")?.takeIf(::isManagedImageUrl) }
        ?.distinct()?.take(4)?.toList().orEmpty()
    // Walk backwards past trailing thinking rows only; stop at the first non-thinking
    // row so an invalid tool or unknown row never falls back to an older summary.
    // hasThinkingTail is true ONLY when the summary lines are pure thinking rows.
    val lines = optJSONArray("lines")
    var sawThinking = false
    var pureThinking = false
    var last: JSONObject? = null
    if (lines != null && lines.length() > 0) {
        var index = lines.length() - 1
        while (index >= 0) {
            val item = lines.optJSONObject(index) ?: break
            val kind = item.string("kind")
            if (kind == "thinking") {
                sawThinking = true
                index--
                continue
            }
            if (kind == "tool") last = item
            break
        }
        pureThinking = sawThinking && index < 0
    }
    val tailTool = last
    val toolName = tailTool?.string("toolName")
        ?.takeIf { it.length <= MAX_SUMMARY_NAME_CHARS && it.none(Char::isISOControl) }
    val toolKey = if (tailTool == null || toolName == null) null else tailTool.string("key")
        ?.takeIf { it.length <= 256 && it.none(Char::isISOControl) }
    val label = if (tailTool == null || toolName == null) null
        else workLineLabel(toolName, tailTool.opt("descriptor"), tailTool.opt("toolSummary"))
    return HistoryWork(session, identifier("key"), identifier("firstMessageId"), identifier("lastMessageId"),
        contextNumber("startedAtMs") ?: 0L, contextNumber("endedAtMs") ?: 0L,
        opt("isStreaming") == true,
        contextNumber("toolCount")?.takeIf { it <= 100_000 }?.toInt() ?: 0,
        string("revision").orEmpty(),
        optionalId("firstStoredMessageId"), optionalId("lastStoredMessageId"), liveIds, optionalId("parentToolUseId"), images,
        contextNumber("messageCount")?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt(),
        optionalId("contentRevision"), toolName, toolKey, label,
        hasRunningTools = opt("hasRunningTools") == true,
        hasThinkingTail = pureThinking)
}

class WorkPatch internal constructor(val base: String, val work: HistoryWork)

internal fun JSONObject.workPatch(session: String): WorkPatch? {
    if (contextNumber("version") != 1L) return null
    val item = optJSONObject("item") ?: return null
    if (item.string("type") != "work" || !item.isNull("children")) return null
    val summary = item.optJSONObject("summary") ?: return null
    val work = try { summary.summary(session) } catch (_: java.io.IOException) { return null }
    if (item.string("key") != work.key || work.revision.isBlank()) return null
    return WorkPatch(string("baseRevision") ?: return null, work)
}

/** An out-of-order patch can never replace a newer range or cross a session.
 * Null requests a coalesced authoritative read instead. */
internal fun List<Message>.applyWorkPatch(patch: WorkPatch): List<Message>? {
    val work = patch.work
    val index = indexOfLast { it.work?.key == work.key }
    if (index < 0) return null
    val message = this[index]
    val current = message.work ?: return null
    if (current.session != work.session || current.firstId != work.firstId || current.parent != work.parent) return null
    if (current.revision == work.revision) return this
    if (current.revision != patch.base) return null
    return toMutableList().apply { set(index, message.copy(createdAt = work.start, work = work, taskImages = work.images)) }
}

private fun JSONObject.next(previous: String?): String? {
    if (contextNumber("version") != 1L) badHistory()
    return when (opt("hasMore")) {
        true -> identifier("nextCursor").also { if (it == previous) badHistory() }
        false -> null
        else -> badHistory()
    }
}

private inline fun JSONObject.forObjects(name: String, consume: (JSONObject) -> Unit) {
    val array = optJSONArray(name) ?: badHistory()
    for (i in 0 until array.length()) consume(array.optJSONObject(i) ?: badHistory())
}

private fun JSONObject.validateRow(session: String) {
    if (string("sessionId") != session || string("role") == null) badHistory()
    identifier("id")
}

/** View rows are oldest first. Tool use/result often occupy different 'messages'
 * items. Join them once before interleaving the summaries at their original offsets. */
internal suspend fun TaskRpc.viewPage(
    session: String, page: JSONObject, before: String?
): TaskApi.HistoryPage {
    val next = page.next(before)
    val raw = ArrayList<JSONObject>()
    val groups = ArrayList<Pair<Int, HistoryWork>>()
    val ids = hashSetOf<String>()
    fun group(summary: JSONObject) {
        val work = summary.summary(session)
        if (!ids.add(work.firstId)) badHistory()
        groups.add(raw.size to work)
    }
    fun walk(container: JSONObject, field: String, depth: Int) {
        if (depth > 12) badHistory()
        container.forObjects(field) { item ->
            when (item.string("type")) {
                "messages" -> {
                    item.forObjects("messages") { row ->
                        row.validateRow(session)
                        if (!ids.add(row.identifier("id"))) badHistory()
                        raw.add(row)
                    }
                    if (!item.isNull("deferred")) group(item.optJSONObject("deferred") ?: badHistory())
                }
                "work" -> {
                    // A compound fold can include standalone results for a call outside it.
                    // Visit leaves only, never fetch both the parent and its children.
                    if ((item.optJSONArray("children")?.length() ?: 0) > 0) walk(item, "children", depth + 1)
                    else group(item.optJSONObject("summary") ?: badHistory())
                }
                else -> badHistory()
            }
        }
    }
    walk(page, "items", 0)
    val visible = restoreDeliveries(session, raw, visibleMessages(raw), before != null)
    if (groups.isEmpty()) return TaskApi.HistoryPage(visible, next)
    val byRow = visible.associateBy { it.id }
    val rows = buildList {
        var group = 0
        for (index in 0..raw.size) {
            while (group < groups.size && groups[group].first == index) {
                val work = groups[group++].second
                add(Message(work.firstId, "work", "", work.start, work = work, taskImages = work.images))
            }
            if (index < raw.size) byRow[raw[index].string("id")]?.let { add(it) }
        }
    }
    return TaskApi.HistoryPage(rows, next)
}

/** The last raw record can be an invisible result. Keep its real database ID even
 * when hasMore=false, plus one checkpoint before replaceable live rows. */
internal class WorkWindow(
    val rows: List<Message> = emptyList(),
    val after: String? = null,
    val cursors: Set<String> = emptySet(),
    val lastRaw: String? = after,
    val received: Int = 0,
    val beforeLive: WorkWindow? = null,
    val incremental: Boolean = false
)

internal fun interface WorkReader {
    suspend fun page(work: HistoryWork, window: WorkWindow): WorkWindow
    suspend fun details(work: HistoryWork, call: ToolCall): ToolCall = call
}

internal suspend fun TaskRpc.workPage(work: HistoryWork, window: WorkWindow): WorkWindow =
    withContext(Dispatchers.Default) {
        currentCoroutineContext().ensureActive()
        val args = JSONArray().put(work.session).put(work.reference()).put(JSONObject().put("after", window.after))
        val page = invoke("local-db:messages:work-details", args) as? JSONObject ?: badHistory()
        val next = page.next(window.after)
        if (next != null && next in window.cursors) badHistory()
        val raw = ArrayList<JSONObject>()
        page.forObjects("messages") { row ->
            row.validateRow(work.session)
            // The desktop scopes deferred subagent ranges. Remove that one marker
            // only on exact match so unrelated nested activity stays hidden.
            val meta = row.optJSONObject("agentMeta")
            if (work.parent != null && meta?.string("parentUuid") == work.parent) {
                meta.remove("parentUuid")
            }
            raw.add(row)
        }
        if (next != null && (raw.isEmpty() || next != raw.last().string("id"))) badHistory()
        val last = raw.lastOrNull()?.string("id")
        val received = window.received + raw.size
        if (window.incremental && next == null && work.parent == null && work.liveIds.isEmpty() &&
            (last != work.lastId || work.messageCount != null && received != work.messageCount)) {
            throw WorkRangeChanged()
        }
        // A live result can complete a stored call. Start the next revision before
        // that result so its final stored version can replace the provisional value.
        val liveStart = if (work.liveIds.isEmpty() || window.beforeLive != null) -1 else {
            val live = work.liveIds.toHashSet()
            raw.indexOfFirst { it.string("id") in live }
        }
        val beforeLive = if (liveStart == -1) window.beforeLive else {
            val stored = raw.take(liveStart)
            WorkWindow(joinWorkRows(window, stored), lastRaw = stored.lastOrNull()?.string("id") ?: window.lastRaw,
                received = window.received + stored.size)
        }
        val rows = if (liveStart < 0) joinWorkRows(window, raw)
            else joinWorkRows(requireNotNull(beforeLive), raw.drop(liveStart))
        WorkWindow(rows, next, if (next == null) emptySet() else window.cursors + next,
            last ?: window.lastRaw, received, beforeLive, window.incremental)
    }

private fun joinWorkRows(window: WorkWindow, raw: List<JSONObject>): List<Message> {
    val existing = window.rows
    if (raw.isEmpty()) return existing
    val fresh = visibleMessages(raw).filter { it.tool != null || it.role == "assistant" || it.role == "error" }
    if (existing.isEmpty()) return fresh
    val seen = existing.mapTo(hashSetOf()) { it.id }
    val owners = mutableMapOf<String, Int>()
    for ((index, row) in existing.withIndex()) {
        val id = row.tool?.useId ?: continue
        owners[id] = if (id in owners) -1 else index
    }
    val merged = existing.toMutableList()
    // Same adjacency rule as visibleMessages, including across a page boundary.
    // A hidden row in between must break a legacy pair with no toolUseId.
    val previous = existing.last()
    val priorCall = previous.tool
    val head = raw.first()
    if (previous.id == window.lastRaw && priorCall != null && priorCall.useId == null && priorCall.result == null &&
        head.string("toolUseId") == null && head.optJSONObject("content")?.string("toolUseId") == null) {
        head.toolResult()?.let { merged[existing.lastIndex] = previous.copy(tool = priorCall.copy(result = it)) }
    }
    for (item in raw) {
        if (item.optJSONObject("agentMeta")?.string("parentUuid") != null) continue
        val id = item.string("toolUseId") ?: item.optJSONObject("content")?.string("toolUseId") ?: continue
        if (item.string("role") == "tool_use") owners.remove(id)
        if (item.string("role") != "tool_result") continue
        val index = owners.remove(id)?.takeIf { it >= 0 } ?: continue
        val row = existing[index]
        val call = row.tool ?: continue
        if (call.result == null) merged[index] = row.copy(tool = call.copy(result = item.toolResult()))
    }
    merged.addAll(fresh.filter { seen.add(it.id) })
    return merged
}
