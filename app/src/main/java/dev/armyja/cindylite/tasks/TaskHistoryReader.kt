package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.historyViewUnavailable
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private const val OLDER_BATCH_REQUESTS = 4
private const val MIN_VISIBLE_ROWS = 6

internal fun badHistory(): Nothing = throw IOException(tr(R.string.task_conversation_unreadable))

/** Both desktop channels accept a database boundary. Never derive it from a clientId,
 * a rendered item key or a tool count. HTTP chat uses a separate reader. */
internal class TaskHistoryReader(private val rpc: TaskRpc) {
    suspend fun read(session: String, before: String?): TaskApi.HistoryPage = withContext(Dispatchers.Default) {
        if (rpc.offersHistoryView()) {
            val opts = JSONObject().put("before", before).put("lazyDetails", true).put("workLines", true)
            val page = try {
                rpc.invoke("local-db:messages:view", JSONArray().put(session).put(opts)) as? JSONObject
                    ?: badHistory()
            } catch (error: LinkError) {
                // Unsupported can also mean the host hit the scan budget on this particular page.
                if (!error.historyViewUnavailable() && error.code != "PAYLOAD_TOO_LARGE") throw error
                null
            }
            if (page != null) return@withContext rpc.viewPage(session, page, before)
        }
        legacy(session, before)
    }

    private suspend fun legacy(session: String, before: String?): TaskApi.HistoryPage {
        val older = before != null
        // Keep the reconnect overlap on first load. Read smaller pages while scrolling.
        var limit = if (older) 20 else 48
        var cursor = before
        val seen = hashSetOf<String>()
        before?.let(seen::add)
        val newestFirst = ArrayList<JSONObject>()
        val decoded = hashMapOf<String, Message?>()
        var displayed = 0
        var inTools = false
        var attempts = 0
        while (attempts++ < (if (older) OLDER_BATCH_REQUESTS else 10) && seen.size < 5) {
            currentCoroutineContext().ensureActive()
            val opts = JSONObject().put("limit", limit).put("before", cursor)
            val rows = try {
                rpc.invoke("local-db:messages:list", JSONArray().put(session).put(opts)) as? JSONArray
                    ?: badHistory()
            } catch (error: LinkError) {
                if (limit <= 1 || error.code != "PAYLOAD_TOO_LARGE") throw error
                limit = if (older && limit <= 5) 1 else limit / 2
                continue
            }
            if (rows.length() > limit) badHistory()
            val page = rows.objects().filter {
                it.string("sessionId") == session && it.string("id") != null
            }.toList()
            val more = rows.length() >= limit ||
                page.firstOrNull()?.optJSONObject("agentMeta")?.optBoolean("remoteRowsTrimmed") == true
            val next = page.lastOrNull()?.string("id")?.takeIf { more }
            // Overlap is common. Only the *next cursor* proves lack of progress.
            if (next != null && !seen.add(next)) {
                cursor = null
                break
            }
            cursor = next
            for (row in page) {
                val id = row.string("id") ?: continue
                if (id in decoded) continue
                newestFirst.add(row)
                val message = row.message()
                decoded[id] = message
                if (message == null) continue
                if (message.tool == null || !inTools) displayed++
                inTools = message.tool != null
            }
            if (next == null || displayed >= (if (older) MIN_VISIBLE_ROWS else 1)) break
        }
        // Match results across page boundaries without decoding tool inputs twice.
        val visible = visibleMessages(newestFirst.asReversed()) { decoded[it.string("id")] }
        return TaskApi.HistoryPage(rpc.restoreDeliveries(session, newestFirst, visible, older), cursor)
    }
}

/** A bad peer can alternate opaque cursors across *different* batches. Keep a
 * short trail per open timeline. Fail before merging and leave the user a retry. */
internal class HistoryCursorTrail {
    private val seen = ArrayDeque<String>()
    private var expected: String? = null

    fun advance(before: String, next: String?) {
        if (before != expected) seen.clear()
        if (next != null && (next == before || next in seen)) badHistory()
        seen.addLast(before)
        if (seen.size > 16) seen.removeFirst()
        expected = next
    }

    fun clear() {
        seen.clear()
        expected = null
    }
}
