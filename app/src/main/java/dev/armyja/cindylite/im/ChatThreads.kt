package dev.armyja.cindylite.im

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

enum class ChatThreadScope(val wire: String) { MINE("mine"), ALL("all") }

internal fun validThreadQuery(text: String): Boolean =
    text.length <= 200 && !text.any(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(text)

data class ChatMember(val id: String, val name: String, val kind: String, val mine: Boolean, val role: String,
                      val avatar: String? = null)
data class ChatThread(val root: ChatLine, val latestReply: ChatLine?, val replyCount: Int, val updatedAt: Long)
data class ChatThreadPage(val threads: List<ChatThread>, val before: String?)
data class ChatQuote(val messageId: String, val author: String, val excerpt: String)

internal suspend fun ChatApi.joinedMembers(owner: String, roomId: String, self: String): List<ChatMember> =
    withContext(Dispatchers.Default) {
        val rows = request(owner, "/conversations/$roomId/members") as? JSONArray ?: invalidResponse()
        val joined = linkedMapOf<String, ChatMember>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: invalidResponse()
            row.checkRoom(roomId)
            if (row.opt("state") != "joined") continue
            val kind = row.opt("kind") as? String ?: continue
            if (kind != "human" && kind != "bot" && kind != "integration") continue
            val id = row.chatId("id")
            val name = (row.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val member = ChatMember(id, name, kind, id == self, row.opt("role") as? String ?: "member",
                row.memberPicture())
            if (joined.put(id, member) != null) invalidResponse()
        }
        checkOwner(owner)
        joined.values.toList()
    }

internal suspend fun ChatApi.originalMessage(owner: String, roomId: String, id: String): JSONObject {
    val row = request(owner, "/conversations/$roomId/messages/$id") as? JSONObject ?: invalidResponse()
    row.checkRoom(roomId)
    if (row.chatId("id") != id) invalidResponse()
    return row
}

/** The index cursor belongs to the last reply, not to the creation order of roots. */
internal suspend fun ChatApi.readThreads(owner: String, roomId: String, self: String, before: String?,
                                         supportsDelete: Boolean, scope: ChatThreadScope, query: String): ChatThreadPage =
    withContext(Dispatchers.Default) {
        // The server searches the whole thread and its participants. Filtering the returned
        // root or newest reply again would hide hits in older replies.
        val path = buildString {
            append("/conversations/$roomId/threads?limit=20&scope=").append(scope.wire)
            if (before != null) append("&before=").append(before)
            if (query.isNotEmpty()) append("&q=").append(URLEncoder.encode(query, "UTF-8"))
        }
        val page = request(owner, path) as? JSONObject ?: invalidResponse()
        page.checkRoom(roomId)
        val rows = page.optJSONArray("threads") ?: invalidResponse()
        if (rows.length() > 20) invalidResponse()
        val next = if (page.opt("hasMore") == true) {
            val cursor = (page.opt("nextBefore") as? String)?.takeIf(chatCursor::matches) ?: invalidResponse()
            if (before != null && cursor.toBigInteger() >= before.toBigInteger()) invalidResponse()
            cursor
        } else null
        val result = linkedMapOf<String, ChatThread>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: invalidResponse()
            row.checkRoom(roomId)
            // Do not surface private notices, deleted roots or replies from a different topic.
            val root = row.optJSONObject("root")?.chatLine(self, roomId, supportsDelete = supportsDelete) ?: continue
            if (!chatUuid.matches(root.id)) invalidResponse()
            val latest = row.optJSONObject("latestReply")?.chatLine(self, roomId, root.id, supportsDelete)
            val count = row.optInt("replyCount", root.replyCount).coerceAtLeast(0)
            val updated = row.chatTime("lastReplyAt") ?: latest?.createdAt ?: root.createdAt
            result[root.id] = ChatThread(root.copy(replyCount = count), latest, count, updated)
        }
        checkOwner(owner)
        ChatThreadPage(result.values.toList(), next)
    }
