package dev.armyja.cindylite.im

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

data class ChatGroup(
    val id: String,
    val name: String,
    val updatedAt: Long,
    val archived: Boolean,
    val description: String,
    val topicMode: Boolean
)

data class ChatLine(
    val id: String,
    val seq: String,
    val authorId: String,
    val author: String,
    val kind: String,
    val text: String,
    val createdAt: Long,
    val mine: Boolean,
    // The media endpoint confirms the MIME type. Captions alone are not authoritative.
    val imageIds: List<String> = emptyList(),
    val mediaLabels: Map<String, String> = emptyMap()
)

/** Messages are oldest first. The opaque decimal cursor may exceed Long.MAX_VALUE. */
data class ChatPage(
    val messages: List<ChatLine>,
    val before: String?,
    // Include hidden rows in the sequence check, but only compare visible messages.
    internal val newestSequence: String? = null,
    internal val sampleSize: Int = 0
)

internal const val CHAT_PROBE_SIZE = 8

internal val chatUuid = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
internal val chatCursor = Regex("[0-9]{1,30}")

private fun JSONObject.field(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
internal fun JSONObject.chatId(key: String) = field(key)?.takeIf(chatUuid::matches) ?: invalidResponse()
private fun JSONObject.sequence() = field("seq")?.takeIf(chatCursor::matches) ?: invalidResponse()

private fun JSONObject.time(key: String): Long? {
    val value = field(key) ?: return null
    return runCatching {
        if (value.length == 10) LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        else Instant.parse(value).toEpochMilli()
    }.getOrNull()
}

internal fun JSONObject.group(id: String) = ChatGroup(
    id, field("name")?.trim() ?: tr(R.string.lite_untitled_group),
    time("updated_at") ?: time("created_at") ?: 0L,
    optBoolean("archived") || field("dissolved_at") != null,
    field("description") ?: field("topic").orEmpty(), opt("chat_mode") == "topic"
)

internal fun JSONArray.chatPage(self: String, before: String?, roomId: String): ChatPage {
    if (length() > 100) invalidResponse()
    val messages = LinkedHashMap<String, ChatLine>()
    var cursor: String? = null
    var previous = before?.toBigInteger()
    var newest: String? = null
    var sampled = 0
    for (index in 0 until length()) {
        val row = optJSONObject(index) ?: invalidResponse()
        cursor = row.sequence()
        if (index == 0) newest = cursor
        val number = cursor.toBigInteger()
        if (previous != null && number >= previous) invalidResponse()
        previous = number
        row.chatLine(self, roomId)?.let { messages.putIfAbsent(it.id, it) }
        if (index < CHAT_PROBE_SIZE) sampled = messages.size
    }
    // Advance over tombstones and thread replies as well as visible messages.
    return ChatPage(messages.values.toList().asReversed(), cursor.takeIf { length() == 100 }, newest, sampled)
}

internal fun JSONObject.checkRoom(roomId: String) {
    for (key in listOf("conversationId", "conversation_id", "roomId")) {
        if (has(key) && opt(key) != roomId) invalidResponse()
    }
}

// The standard clients put a filename in caption, with actual message text
// in a separate block. Some senders use this field for a description instead.
private val filenameSuffix = Regex("""\.[a-zA-Z][a-zA-Z0-9]{0,11}$""")

internal fun JSONObject.chatLine(self: String, roomId: String): ChatLine? {
    if (optBoolean("deleted") || !isNull("threadRootId") || opt("origin") == "system") return null
    checkRoom(roomId)
    val authorId = field("authorId") ?: invalidResponse()
    val author = optJSONObject("author") ?: invalidResponse()
    val kind = author.field("kind") ?: invalidResponse()
    val blocks = optJSONArray("content") ?: invalidResponse()
    val parts = ArrayList<String>()
    val media = linkedMapOf<String, String>()
    val descriptions = linkedSetOf<String>()
    field("title")?.let { parts.add(it) }
    for (index in 0 until blocks.length()) {
        val block = blocks.optJSONObject(index) ?: invalidResponse()
        val text = when (block.opt("type")) {
            "text" -> block.field("text")
            "media" -> {
                block.checkRoom(roomId)
                val id = block.field("mediaId")?.takeIf(chatUuid::matches)
                val caption = block.field("caption")?.trim()
                val label = caption ?: tr(R.string.lite_file)
                if (id == null) tr(R.string.lite_attachment_named, label) else {
                    media.putIfAbsent(id, label)
                    if (caption != null && !filenameSuffix.containsMatchIn(caption)) descriptions.add(caption)
                    null
                }
            }
            "card" -> when (block.opt("namespace")) {
                "cindy.work-record", "cindy.quote", "cindy.local-history" -> null
                "cindy.group-assistant" -> {
                    val notice = block.optJSONObject("data")
                    if (notice == null || notice.opt("requesterId") != self ||
                        notice.opt("reason") == "unbound") return null
                    block.field("fallback") ?: tr(R.string.lite_group_assistant_unavailable)
                }
                else -> block.field("fallback") ?: tr(R.string.lite_view_card)
            }
            else -> block.field("fallback")
        }
        if (text != null) parts.add(text)
    }
    descriptions.filterTo(parts) { caption -> parts.none { it.trim() == caption } }
    if (parts.isEmpty() && media.isEmpty()) return null
    return ChatLine(
        field("id") ?: invalidResponse(), sequence(), authorId,
        author.field("name") ?: if (kind == "bot") tr(R.string.lite_buddy) else tr(R.string.lite_member),
        kind, parts.joinToString("\n"), time("createdAt") ?: invalidResponse(), authorId == self,
        media.keys.toList(), media
    )
}
