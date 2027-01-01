package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private const val SEARCH_LIMIT = 24

/** Search excerpts belong to the open search, never to the task's latest-message cache. */
internal class TaskContentHit(val task: Task, val snippet: String, val clientId: String?)

/** Search the index of the caller's authenticated computer, including tasks beyond its first list page. */
internal suspend fun TaskRpc.searchTaskContent(
    query: String,
    deviceId: String,
    accountId: String,
    archived: Boolean = false
): List<TaskContentHit> {
    val keyword = query.trim()
    if (keyword.length !in 1..512 || !deviceId.searchId() || !accountId.searchId() ||
        deviceId.startsWith("share:") || deviceId.startsWith("[")) return emptyList()
    val status = if (archived) "archived" else "active"
    val request = JSONObject().put("query", keyword).put("limit", SEARCH_LIMIT)
        .put("semanticMode", "keyword").put("sortBy", "relevance")
        .put("filters", JSONObject().put("status", status))
    currentCoroutineContext().ensureActive()
    val response = invoke("local-db:conversations:search", JSONArray().put(request)) as? JSONObject
    currentCoroutineContext().ensureActive()
    // Search summaries usually omit ownership. The selected link is authoritative; never
    // follow a device supplied by the index or accept a conflicting owner on any result.
    fun JSONObject.inScope(): Boolean =
        deviceFields.all { isNull(it) || opt(it) == deviceId } &&
            accountFields.all { isNull(it) || opt(it) == accountId }
    if (response == null || response.opt("ok") == false || !response.inScope() ||
        response.string("query")?.trim() != keyword) throw IOException()
    val results = response.optJSONArray("results") ?: throw IOException()
    val seen = mutableSetOf<String>()
    return buildList {
        for (index in 0 until minOf(results.length(), SEARCH_LIMIT)) {
            val result = results.optJSONObject(index)?.takeIf { it.inScope() } ?: continue
            val row = result.optJSONObject("session")?.takeIf { it.inScope() } ?: continue
            val id = row.string("id")?.takeIf { it.searchId() } ?: continue
            if (id in seen || !row.isSearchTask(status)) continue

            val content = result.optJSONObject("contentHit")
                ?: result.optJSONArray("contentHits")?.optJSONObject(0)
            if (content != null && (!content.inScope() ||
                    !content.isNull("sessionId") && content.opt("sessionId") != id)) continue
            // The preview starts at the beginning of a message. The snippet is the
            // host-projected window around the keyword, which may be many screens later.
            val excerpt = content?.string("snippet")?.take(1200)?.replace("<mark>", "")?.replace("</mark>", "")
            val snippet = previewLine(excerpt.orEmpty()).ifBlank { previewLine(content?.string("preview").orEmpty()) }
            val clientId = content?.string("messageClientId")?.trim()?.takeIf { it.searchId() }
            if (snippet.isEmpty() && clientId == null && result.string("matchKind") !in titleMatches) continue
            seen += id
            add(TaskContentHit(row.task(), snippet, clientId))
        }
    }
}

private val deviceFields = listOf("canonicalDeviceId", "deviceLinkDeviceId", "deviceId")
private val accountFields = listOf("accountId", "memberId", "userId", "ownerId")
private val titleMatches = setOf("title", "both")

private fun String.searchId(): Boolean = length in 1..512 && isNotBlank() && none { it.isISOControl() }

// Mobile search normalizes an ordinary, unlabelled session to an explicit null.
// Missing or ambiguous companion metadata is not proof that a bot room is a task.
private fun JSONObject.hasSearchSource(): Boolean = string("source") != null ||
    has("source") && isNull("source") && isNull("companion") && isNull("botId")

internal fun JSONObject.isSearchTask(status: String) = string("status") == status && hasSearchSource() &&
    isTaskSource(status) && !optBoolean("sideChatClosePending") && isNull("sharedTaskId") && !optBoolean("isSharedTask")
