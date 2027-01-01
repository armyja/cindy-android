package dev.armyja.cindylite.im

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tasks.SessionOrigin
import dev.armyja.cindylite.tasks.pictureSize
import dev.armyja.cindylite.tasks.sessionOrigin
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
    val topicMode: Boolean,
    val canPostTopic: Boolean = true,
    val avatar: String? = null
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
    val mediaLabels: Map<String, String> = emptyMap(),
    val threadRootId: String? = null,
    val replyCount: Int = 0,
    val title: String? = null,
    val locked: Boolean = false,
    val revision: Long = 1,
    val editable: Boolean = false,
    val editText: String = "",
    val quote: ChatQuote? = null,
    internal val roomId: String? = null,
    val canDelete: Boolean = false,
    internal val imported: Boolean = false,
    internal val mentionsSelf: Boolean = false,
    internal val pictureSizes: Map<String, PictureSize> = emptyMap(),
    val reactions: List<ChatReaction> = emptyList(),
    internal val authorAvatar: String? = null,
    internal val mentionIds: Set<String>? = null,
    internal val mentionAudience: String? = null,
    internal val sessionOrigin: SessionOrigin? = null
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

internal fun JSONObject.chatTime(key: String): Long? {
    val value = field(key) ?: return null
    return runCatching {
        if (value.length == 10) LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        else Instant.parse(value).toEpochMilli()
    }.getOrNull()
}

internal fun JSONObject.group(id: String) = ChatGroup(
    id, field("name")?.trim() ?: tr(R.string.lite_untitled_group),
    chatTime("updated_at") ?: chatTime("created_at") ?: 0L,
    optBoolean("archived") || field("dissolved_at") != null,
    field("description") ?: field("topic").orEmpty(), opt("chat_mode") == "topic",
    !optBoolean("archived") && isNull("dissolved_at") && (opt("chat_mode") != "topic" ||
        opt("topic_post_permission") != "managers" || field("role") in setOf("owner", "admin")),
    if (opt("kind") == "group") groupPicture() else null
)

internal fun JSONObject.groupPicture(): String? =
    dev.armyja.cindylite.auth.publicAvatarUrl(field("avatar"))?.toString()

/** Same public image hosts as the roster. A single emoji can also be an avatar. */
internal fun JSONObject.memberPicture(): String? {
    val avatar = field("avatar")?.trim()
    return groupPicture() ?: dev.armyja.cindylite.auth.publicAvatarUrl(field("avatarUrl"))?.toString()
        ?: avatar?.takeIf { it.length <= 8 && it.isNotEmpty() && it.codePointCount(0, it.length) == 1 }
}

internal fun JSONArray.chatPage(self: String, before: String?, roomId: String, threadRootId: String? = null,
                               supportsDelete: Boolean = false): ChatPage {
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
        row.chatLine(self, roomId, threadRootId, supportsDelete)?.let { messages.putIfAbsent(it.id, it) }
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

internal fun JSONObject.chatLine(self: String, roomId: String, threadRootId: String? = null,
                                 supportsDelete: Boolean = false): ChatLine? {
    if (optBoolean("deleted") || opt("origin") == "system") return null
    if (if (threadRootId == null) !isNull("threadRootId") else opt("threadRootId") != threadRootId) return null
    checkRoom(roomId)
    val authorId = field("authorId") ?: invalidResponse()
    val author = optJSONObject("author") ?: invalidResponse()
    if (!author.isNull("id") && author.opt("id") != authorId) invalidResponse()
    val kind = author.field("kind") ?: invalidResponse()
    val blocks = optJSONArray("content") ?: invalidResponse()
    val parts = ArrayList<String>()
    val media = linkedMapOf<String, String>()
    var sizes: MutableMap<String, PictureSize>? = null
    val descriptions = linkedSetOf<String>()
    val title = field("title")?.takeIf { threadRootId == null }
    title?.let { parts.add(it) }
    val revision = if (isNull("revision")) 1L else chatRevision() ?: 0L
    val sourceOrigin = optJSONObject("agentMeta")?.sessionOrigin()
    val own = authorId == self && kind == "human" && revision > 0 && isNull("maskAttribution") &&
        isNull("actingFor") && sourceOrigin == null
    var editable = own && blocks.length() in 1..32
    val words = ArrayList<String>()
    var quote: ChatQuote? = null
    for (index in 0 until blocks.length()) {
        val block = blocks.optJSONObject(index) ?: invalidResponse()
        val text = when (block.opt("type")) {
            "text" -> {
                val value = block.opt("text") as? String
                if (value == null) editable = false else words.add(value)
                value?.takeIf { it.isNotBlank() }
            }
            "media" -> {
                block.checkRoom(roomId)
                val id = block.field("mediaId")?.takeIf(chatUuid::matches)
                val caption = block.field("caption")?.trim()
                val label = caption ?: tr(R.string.lite_file)
                if (id == null) {
                    editable = false
                    tr(R.string.lite_attachment_named, label)
                } else {
                    media.putIfAbsent(id, label)
                    block.pictureSize()?.let {
                        if (sizes == null) sizes = mutableMapOf()
                        sizes?.putIfAbsent(id, it)
                    }
                    if (caption != null && !filenameSuffix.containsMatchIn(caption)) descriptions.add(caption)
                    null
                }
            }
            "card" -> when (block.opt("namespace")) {
                "cindy.quote" -> {
                    block.checkRoom(roomId)
                    if (quote != null) editable = false
                    quote = block.readQuote(roomId)
                    if (quote == null) editable = false
                    null
                }
                "cindy.work-record", "cindy.local-history" -> {
                    editable = false
                    null
                }
                "cindy.group-assistant" -> {
                    editable = false
                    val notice = block.optJSONObject("data")
                    if (notice == null || notice.opt("requesterId") != self ||
                        notice.opt("reason") == "unbound") return null
                    block.field("fallback") ?: tr(R.string.lite_group_assistant_unavailable)
                }
                else -> {
                    editable = false
                    block.field("fallback") ?: tr(R.string.lite_view_card)
                }
            }
            else -> {
                editable = false
                block.field("fallback")
            }
        }
        if (text != null) parts.add(text)
    }
    descriptions.filterTo(parts) { caption -> parts.none { it.trim() == caption } }
    if (parts.isEmpty() && media.isEmpty()) return null
    val id = field("id") ?: invalidResponse()
    val canDelete = supportsDelete && own && chatUuid.matches(id) && (!has("canDelete") || opt("canDelete") == true) &&
        (!has("deleted") || opt("deleted") == false) && isNull("deletedAt") && opt("conversationKind") != "direct"
    val mentionIds = if (!has("mentions")) null else buildSet<String> {
        val ids = optJSONArray("mentions") ?: return@buildSet
        for (index in 0 until ids.length()) {
            val entry = ids.opt(index) as? String ?: continue
            if (entry.isNotBlank() && entry.length <= 128) add(entry)
        }
    }
    return ChatLine(
        id, sequence(), authorId,
        author.field("name") ?: if (kind == "bot") tr(R.string.lite_buddy) else tr(R.string.lite_member),
        kind, parts.joinToString("\n"), chatTime("createdAt") ?: invalidResponse(), authorId == self,
        media.keys.toList(), media, threadRootId, optInt("replyCount", 0).coerceAtLeast(0), title,
        opt("locked") == true, revision, editable, if (editable) words.joinToString("\n") else "", quote, roomId, canDelete,
        opt("origin") == "import", self in mentionIds.orEmpty(), sizes.orEmpty(), chatReactions(),
        author.memberPicture(), mentionIds, field("mentionAudience"), sessionOrigin = sourceOrigin
    )
}
