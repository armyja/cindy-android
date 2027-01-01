package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private const val CONTEXT_RADIUS = 4

/** A read-only snapshot, separate from the live timeline and its pagination cursor. */
internal class SearchContext(val rows: List<ContextMessage>, val focus: Int)

internal class ContextMessage(val message: Message, val partial: Boolean)

internal suspend fun TaskRpc.searchContext(taskId: String, clientId: String): SearchContext {
    for (id in listOf(taskId, clientId)) {
        if (id.isBlank() || id.length > 512 || id.any { it.isISOControl() }) throw IOException()
    }
    suspend fun read(radius: Int): SearchContext {
        currentCoroutineContext().ensureActive()
        // Ask for structured rows so the normal message parser can discard non-display blocks.
        // The host's contentCharLimit option would flatten arbitrary payloads to strings.
        val args = JSONArray().put(taskId).put(clientId).put(JSONObject().put("radius", radius))
        val page = invoke("local-db:messages:around-client-id", args) as? JSONArray ?: throw IOException()
        return withContext(Dispatchers.Default) { page.contextWindow(taskId, clientId, radius) }
    }
    return try {
        read(CONTEXT_RADIUS)
    } catch (e: LinkError) {
        if (e.code != "PAYLOAD_TOO_LARGE") throw e
        read(0)
    }
}

// Unlike messages:list, around-client-id returns oldest first, including timestamp ties.
private fun JSONArray.contextWindow(taskId: String, clientId: String, radius: Int): SearchContext {
    if (length() !in 1..(2 * radius + 1)) throw IOException()
    val seen = mutableSetOf<String>()
    val messages = mutableListOf<ContextMessage>()
    var focus = -1
    for (index in 0 until length()) {
        val row = optJSONObject(index) ?: throw IOException()
        val id = row.string("id") ?: throw IOException()
        if (row.string("sessionId") != taskId || !seen.add(id)) throw IOException()
        val matched = row.string("clientId") == clientId
        if (matched) {
            if (focus >= 0 || index > radius || length() - index - 1 > radius) throw IOException()
            focus = messages.size
        }
        val message = row.contextMessage(matched)
        if (matched && message == null) throw IOException()
        if (message != null) messages += message
    }
    if (focus < 0) throw IOException()
    return SearchContext(messages, focus)
}

private fun JSONObject.contextMessage(matched: Boolean): ContextMessage? {
    if (!isNull("rewindAt") || !isNull("deletedAt") || !isNull("hiddenAt") || optBoolean("deleted")) return null
    when (string("role")) {
        "user", "assistant", "error", "ask_user" -> Unit
        else -> return null
    }
    val message = message() ?: return null
    val body = if (message.role == "user" && message.text.startsWith("[客户端说明]"))
        message.text.substringAfter("\n\n", "") else message.text
    if (body.isBlank()) return null
    val limit = if (matched) 32_768 else 4_096
    val partial = body.length > limit || optJSONObject("agentMeta")?.optBoolean("remoteContentTruncated") == true
    val text = if (body.length <= limit) body else body.take(if (body[limit].isLowSurrogate()) limit - 1 else limit)
    return ContextMessage(message.copy(text = text, canFork = false, canEdit = false), partial)
}
