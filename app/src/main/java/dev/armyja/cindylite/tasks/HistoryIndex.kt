package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.historyViewUnavailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class IndexCursor(val time: Long, val row: Long)
internal class IndexTurn(val clientId: String, val title: String, val answer: String?, val time: Long?)
internal class HistoryIndex(
    val turns: List<IndexTurn>, val before: IndexCursor?, val cleared: Long?, val local: Boolean = false
)

/** Navigation is requested only by the menu. The database time/rowid tuple is
 * unrelated to the view cursor. Entries contain client ids in chronological order. */
internal suspend fun TaskRpc.historyIndex(
    session: String, clearedAt: Long, previous: HistoryIndex?, loaded: List<Message>
): HistoryIndex = withContext(Dispatchers.Default) {
    val cursor = previous?.before
    val options = JSONObject().put("limit", 40)
    if (cursor != null) options.put("before", JSONObject().put("createdAt", cursor.time).put("rowid", cursor.row))
    val boundary = previous?.cleared ?: clearedAt.takeIf { it > 0 }
    if (boundary != null) options.put("clearedAtMs", boundary)
    val result = try {
        invoke("local-db:messages:nav-index", JSONArray().put(session).put(options))
    } catch (error: LinkError) {
        if (previous != null || !error.historyViewUnavailable()) throw error
        val local = loaded.asReversed().asSequence()
            .filter { it.clientId.isNotBlank() && !it.id.startsWith("pending/") && it.tool == null &&
                it.role in setOf("user", "lead", "worker", "session") && it.text.isNotBlank() }
            .distinctBy { it.clientId }.map { IndexTurn(it.clientId, previewLine(it.text).take(200), null, it.createdAt) }.toList()
        return@withContext HistoryIndex(local, null, boundary, local = true)
    }
    val page = result as? JSONObject
    val data = page?.optJSONArray("entries") ?: result as? JSONArray ?: badHistory()
    val cleared = if (page == null) boundary else if (page.isNull("clearedAtMs")) null
        else page.contextNumber("clearedAtMs") ?: badHistory()
    if ((previous != null || boundary != null) && boundary != cleared) badHistory()
    val next = if (page == null || page.opt("hasMore") == false) null else {
        if (page.opt("hasMore") != true) badHistory()
        val marker = page.optJSONObject("nextCursor") ?: badHistory()
        val time = marker.contextNumber("createdAt") ?: badHistory()
        val row = marker.contextNumber("rowid")?.takeIf { it > 0 } ?: badHistory()
        if (cursor != null && (time > cursor.time || time == cursor.time && row >= cursor.row)) badHistory()
        IndexCursor(time, row)
    }
    val turns = ArrayList(previous?.turns.orEmpty())
    val seen = turns.mapTo(hashSetOf()) { it.clientId }
    for (i in data.length() - 1 downTo 0) {
        val entry = data.optJSONObject(i) ?: badHistory()
        val id = entry.string("id")?.takeIf { it.length <= 512 && it.none(Char::isISOControl) } ?: badHistory()
        if (!entry.isNull("sessionId") && entry.string("sessionId") != session) badHistory()
        val title = entry.opt("preview") as? String ?: badHistory()
        if (seen.add(id)) turns += IndexTurn(id, previewLine(title),
            entry.string("answerExcerpt")?.let(::previewLine)?.take(200), entry.optJSONObject("sender")?.millis("createdAt"))
    }
    HistoryIndex(turns, next, cleared)
}
