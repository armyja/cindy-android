package dev.armyja.cindylite.im

import org.json.JSONArray
import org.json.JSONObject

private const val MaxRevision = 9_007_199_254_740_991L
private val spaces = Regex("""\s+""")
private val attachmentRef = Regex("""(?i)\[([^\[\]\n]{0,255})]\(\s*<?cindy-attachment://[a-z0-9._:-]{1,128}>?\s*\)""")
private fun String.points() = codePointCount(0, length)
private fun String.clipped(limit: Int) =
    if (points() <= limit) this else substring(0, offsetByCodePoints(0, limit - 1)) + "…"

internal fun JSONObject.chatRevision(): Long? {
    val raw = opt("revision") as? Number ?: return null
    return raw.toLong().takeIf { it in 1..MaxRevision && raw.toDouble() == it.toDouble() }
}

internal fun JSONObject.readQuote(roomId: String): ChatQuote? {
    if (opt("schemaRevision") != 1) return null
    val data = optJSONObject("data") ?: return null
    data.checkRoom(roomId)
    val id = (data.opt("messageId") as? String)?.takeIf(chatUuid::matches) ?: return null
    val author = (data.opt("authorName") as? String)?.trim() ?: return null
    val excerpt = data.opt("excerpt") as? String ?: return null
    val attachment = data.opt("attachmentName") as? String
    val count = data.opt("attachmentCount") as? Number ?: return null
    if (author.isBlank() || author.points() > 200 || excerpt.points() > 280 ||
        data.opt("authorKind") !in setOf("bot", "user") || count.toInt() !in 0..100 ||
        count.toDouble() != count.toInt().toDouble() || (count.toInt() == 0) != (attachment == null) ||
        attachment != null && attachment.points() > 255) return null
    return ChatQuote(id, author, excerpt.ifBlank { attachment.orEmpty() })
}

private fun ChatLine.quoteCard(name: String): JSONObject {
    val authorName = name.trim().clipped(200)
    val excerpt = text.replace(attachmentRef, "$1").replace(spaces, " ").trim().clipped(280)
    val count = imageIds.size
    if (count > 100) throw ChatError(0, "QUOTE_UNAVAILABLE")
    val attachment = imageIds.firstOrNull()?.let { mediaLabels[it]?.trim()?.clipped(255) ?: "…" }
    val paperclip = attachment?.let { "📎 $it" + if (count > 1) " +" + (count - 1) else "" }
    val summary = listOfNotNull(excerpt.takeIf { it.isNotBlank() }, paperclip).joinToString(" ").ifBlank { "…" }
    val sequence = seq.toLongOrNull()?.takeIf { it in 1..MaxRevision }?.toString()
    val data = JSONObject().put("messageId", id).put("authorName", authorName)
        .put("authorKind", if (kind == "human") "user" else "bot").put("excerpt", excerpt)
        .put("attachmentCount", count).put("attachmentName", attachment ?: JSONObject.NULL)
        .put("seq", sequence ?: JSONObject.NULL)
    return JSONObject().put("type", "card").put("namespace", "cindy.quote").put("schemaRevision", 1)
        .put("fallback", "> $authorName: $summary").put("data", data)
}

/** Resolve the original while the user still has access, before uploading or sending anything. */
internal class OutgoingChat(
    private val owner: String, private val room: String, operationId: String, private val text: String,
    mentions: List<String>, private val reply: String?, private val root: String?, title: String?
) {
    private val recipients = mentions.toMutableSet()
    private val content = JSONArray()
    private val body = JSONObject().put("operationId", operationId)
    private lateinit var author: String

    init {
        if (!chatUuid.matches(room) || recipients.any { !chatUuid.matches(it) } ||
            reply != null && !chatUuid.matches(reply) || root != null && !chatUuid.matches(root))
            throw ChatError(0, "INVALID_CHAT_REQUEST")
        if (text.points() > 8000) throw ChatError(0, "TOO_LONG")
        if (root != null) body.put("threadRootId", root)
        if (title != null) {
            val normalized = title.replace(spaces, " ").trim()
            if (root != null || normalized.points() !in 1..80) throw ChatError(0, "INVALID_TITLE")
            body.put("title", normalized)
        }
    }

    suspend fun prepare(api: ChatApi, self: String, independentReplies: Boolean) {
        author = self
        if (reply != null) {
            val original = api.originalMessage(owner, room, reply)
            val scope = if (reply == root) null else root
            val source = original.chatLine(self, room, scope) ?: throw ChatError(0, "QUOTE_UNAVAILABLE")
            val blocks = original.getJSONArray("content")
            if ((0 until blocks.length()).any {
                    blocks.getJSONObject(it).opt("namespace") in setOf("cindy.thread-share", "cindy.group-assistant")
                }) throw ChatError(0, "QUOTE_UNAVAILABLE")
            val member = api.joinedMembers(owner, room, self).firstOrNull { it.id == source.authorId }
            content.put(source.quoteCard(member?.name ?: source.author))
            if (recipients.isEmpty() && member?.kind == "bot") recipients.add(member.id)
            // Main chat uses only the structured quote. A topic also carries a parent reply ID.
            if (root != null) body.put("replyToId", reply)
        }
        if (text.isNotBlank()) content.put(JSONObject().put("type", "text").put("text", text))
        if (independentReplies && (reply != null || root != null || recipients.isNotEmpty() || body.has("title")))
            body.put("independentReplies", true)
        body.put("mentions", JSONArray(recipients)).put("content", content)
    }

    suspend fun deliver(api: ChatApi, mediaId: String? = null, name: String? = null): ChatLine {
        if (mediaId != null) content.put(JSONObject().put("type", "media").put("mediaId", mediaId).put("caption", name))
        val receipt = api.request(owner, "/conversations/$room/messages", body) as? JSONObject
        val line = receipt?.chatLine(author, room, root)
        if (line == null || !line.mine || mediaId != null && mediaId !in line.imageIds ||
            reply != null && line.quote?.messageId != reply ||
            body.has("title") && line.title != body.opt("title")) throw ChatError(0, "MESSAGE_UNCONFIRMED")
        return line
    }
}

/** Only replace the user's text. Retain the host's quote and sealed media, never rerun a bot. */
internal suspend fun ChatApi.editOwnMessage(
    owner: String, roomId: String, self: String, line: ChatLine, text: String, operationId: String
): ChatLine {
    val value = text.trim()
    if (value.length > 8000) throw ChatError(0, "TOO_LONG")
    if (line.authorId != self || value.isEmpty() && line.imageIds.isEmpty()) throw ChatError(0, "MESSAGE_NOT_EDITABLE")
    val original = originalMessage(owner, roomId, line.id)
    val fresh = original.chatLine(self, roomId, line.threadRootId)
    if (fresh == null || !fresh.editable || fresh.seq != line.seq) throw ChatError(0, "MESSAGE_NOT_EDITABLE")
    if (fresh.revision != line.revision || fresh.editText != line.editText || fresh.imageIds != line.imageIds ||
        fresh.quote != line.quote) throw ChatError(409, "REVISION_CONFLICT")
    if (value == fresh.editText.trim()) return fresh
    val blocks = original.getJSONArray("content")
    val content = JSONArray()
    for (index in 0 until blocks.length()) {
        val block = blocks.getJSONObject(index)
        if (block.opt("type") == "card") content.put(block)
    }
    if (value.isNotEmpty()) content.put(JSONObject().put("type", "text").put("text", value))
    for (index in 0 until blocks.length()) {
        val block = blocks.getJSONObject(index)
        if (block.opt("type") == "media") content.put(block)
    }
    if (content.length() !in 1..32 || content.toString().toByteArray().size > 65536) throw ChatError(0, "TOO_LONG")
    val body = JSONObject().put("operationId", operationId).put("expectedRevision", line.revision).put("content", content)
    val receipt = request(owner, "/conversations/$roomId/messages/" + line.id, body, edit = true) as? JSONObject
        ?: throw ChatError(0, "MESSAGE_UNCONFIRMED")
    receipt.checkRoom(roomId)
    val revision = receipt.chatRevision()
    if (receipt.opt("id") != line.id || revision == null || revision <= line.revision ||
        receipt.has("authorId") && receipt.opt("authorId") != self || receipt.optBoolean("deleted") ||
        receipt.has("threadRootId") && !receipt.isNull("threadRootId") && receipt.opt("threadRootId") != line.threadRootId)
        throw ChatError(0, "MESSAGE_UNCONFIRMED")
    return original.put("revision", revision).put("content", content).chatLine(self, roomId, line.threadRootId)
        ?: throw ChatError(0, "MESSAGE_UNCONFIRMED")
}
