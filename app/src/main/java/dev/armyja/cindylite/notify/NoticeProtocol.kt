package dev.armyja.cindylite.notify

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

internal const val NOTICE_CHAT_WS = "wss://chat.cindy.app/v1/ws"
internal const val NOTICE_CHAT_INBOX = "https://chat.cindy.app/v1/push/inbox"
internal const val NOTICE_SSE_STREAM = "https://device-link.cindy.app/api/device-link/push-stream"
internal const val NOTICE_ZERO_UUID = "00000000-0000-0000-0000-000000000000"
internal const val NOTICE_INBOX_PAGE = 100
internal const val NOTICE_INBOX_MAX_PAGES = 10
internal const val NOTICE_BODY_LIMIT = 512 * 1024
internal const val NOTICE_SSE_LINE_LIMIT = 32 * 1024L
internal const val NOTICE_SSE_DATA_LIMIT = 256 * 1024
internal const val NOTICE_PREVIEW_TITLE = 120
internal const val NOTICE_PREVIEW_TEXT = 240
internal const val NOTICE_WS_MESSAGE_LIMIT = 512 * 1024
internal const val NOTICE_INBOX_COALESCE_MS = 1_000L

internal val NOTICE_UUID = Regex("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}")
internal val NOTICE_SSE_AFTER = Regex("[0-9]{1,16}-[0-9]{1,10}")
internal val NOTICE_CHAT_CURSOR = Regex("[0-9]{1,30}")

internal class NoticeBackoff(private val initialMs: Long, private val maxMs: Long) {
    private var next = initialMs.coerceAtLeast(1L)

    fun reset() {
        next = initialMs.coerceAtLeast(1L)
    }

    fun nextDelay(): Long {
        val value = next
        next = (next * 2).coerceAtMost(maxMs.coerceAtLeast(value))
        return value
    }
}

internal class NoticeSeen(private val limit: Int = 512) {
    private val keys = LinkedHashSet<String>()

    @Synchronized
    fun add(key: String): Boolean {
        if (key.length !in 1..256) return false
        if (!keys.add(key)) return false
        while (keys.size > limit) keys.remove(keys.first())
        return true
    }
}

internal fun noticeKey(kind: NoticeKind, id: String): String =
    "${kind.name.lowercase(Locale.ROOT)}/${id.lowercase(Locale.ROOT)}"

private val whitespace = Regex("\\s+")

/** Keep a short, single-line preview. Any direction/control markers hide the content instead. */
internal fun safeNoticePreview(value: Any?, limit: Int): String? {
    val raw = value as? String ?: return null
    if (raw.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) return null
    if (raw.any { it.category == CharCategory.FORMAT || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return null
    val text = raw.replace(whitespace, " ").trim()
    if (text.isEmpty()) return null
    if (text.codePointCount(0, text.length) <= limit) return text
    val end = text.offsetByCodePoints(0, limit)
    return text.substring(0, end).trimEnd()
}

internal fun noticeEventId(kind: NoticeKind, payload: JSONObject): String? = when (kind) {
    NoticeKind.CHAT -> (payload.opt("collapseId") as? String)?.takeIf(NOTICE_UUID::matches)
    else -> {
        val notification = payload.opt("notificationId")
        val candidate = when {
            notification == null || notification === JSONObject.NULL ->
                payload.opt("collapseId") as? String
            notification !is String -> null
            notification.isEmpty() -> payload.opt("collapseId") as? String
            else -> notification
        }
        candidate?.takeIf(NOTICE_UUID::matches)
    }
}

private fun isAgentNetPayload(payload: JSONObject): Boolean {
    val link = payload.opt("deepLink") as? String
    if (link?.startsWith("cindy://agent-net-notification") == true) return true
    return payload.has("agentNet") || payload.has("encryptedPayload")
}

/**
 * Validate one push payload. Unknown/hidden categories and AgentNet encrypted payloads are dropped;
 * only verified matched recipients can produce a DeliveryNotice.
 */
internal fun parseNoticePayload(payload: JSONObject, actor: String?, owner: String): DeliveryNotice? {
    if (isAgentNetPayload(payload)) return null
    val category = payload.opt("category") as? String ?: return null
    val (kind, recipient) = when (category) {
        "chat-message" -> NoticeKind.CHAT to actor
        "session-done" -> NoticeKind.DONE to owner
        "session-error" -> NoticeKind.ERROR to owner
        "session-needs-reply" -> NoticeKind.REPLY to owner
        else -> return null // includes task-badge, live-activity and unknown types
    }
    if (recipient.isNullOrBlank()) return null
    val recipientId = payload.opt("recipientId") as? String ?: return null
    if (recipientId != recipient) return null
    val id = noticeEventId(kind, payload) ?: return null
    val title = safeNoticePreview(payload.opt("title"), NOTICE_PREVIEW_TITLE)
    val text = safeNoticePreview(payload.opt("body"), NOTICE_PREVIEW_TEXT)
    return DeliveryNotice(noticeKey(kind, id), kind, title, text)
}

internal class NoticeInboxRow(val cursor: String, val id: String, val payload: JSONObject)

internal fun safeInboxCursor(value: Any?): String? {
    val text = value as? String ?: return null
    if (text.isBlank() || text.length > 128 || text.any(Char::isISOControl)) return null
    return text
}

internal fun parseInboxPage(body: String): List<NoticeInboxRow> {
    if (body.length > NOTICE_BODY_LIMIT) return emptyList()
    val array = try {
        JSONArray(body)
    } catch (_: Exception) {
        return emptyList()
    }
    if (array.length() > NOTICE_INBOX_PAGE) return emptyList()
    val rows = ArrayList<NoticeInboxRow>(array.length())
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: continue
        val cursor = safeInboxCursor(row.opt("cursor")) ?: continue
        val id = (row.opt("id") as? String)?.takeIf(NOTICE_UUID::matches) ?: continue
        val payload = row.optJSONObject("payload") ?: continue
        rows += NoticeInboxRow(cursor, id, payload)
    }
    return rows
}

internal data class NoticeSseEvent(val id: String?, val event: String, val data: String)

internal class NoticeSseDecoder(private val maxData: Int = NOTICE_SSE_DATA_LIMIT) {
    private var id: String? = null
    private var event = ""
    private val data = StringBuilder()
    private var overflow = false

    fun line(raw: String): NoticeSseEvent? {
        if (raw.isEmpty()) {
            if (overflow) {
                reset()
                return null
            }
            if (event.isEmpty() && data.isEmpty() && id == null) return null
            val result = NoticeSseEvent(id, event, data.toString().trimEnd('\n'))
            reset()
            return result
        }
        if (raw.startsWith(":")) return null
        val colon = raw.indexOf(':')
        val field = if (colon < 0) raw else raw.substring(0, colon)
        var value = if (colon < 0) "" else raw.substring(colon + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "id" -> if (value.length <= 256 && value.none(Char::isISOControl)) id = value
            "event" -> event = value.take(64)
            "data" -> {
                if (!overflow) {
                    if (data.length + value.length + 1 > maxData) {
                        overflow = true
                        data.setLength(0)
                    } else {
                        data.append(value).append('\n')
                    }
                }
            }
        }
        return null
    }

    private fun reset() {
        id = null
        event = ""
        data.setLength(0)
        overflow = false
    }
}

internal fun sseAfterCandidate(event: NoticeSseEvent): String? {
    event.id?.takeIf(NOTICE_SSE_AFTER::matches)?.let { return it }
    return if (event.event == "cursor") event.data.trim().takeIf(NOTICE_SSE_AFTER::matches) else null
}

internal class NoticeReadLimit(message: String) : IOException(message)
