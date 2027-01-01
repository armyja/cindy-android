package dev.armyja.cindylite.notify

import dev.armyja.cindylite.auth.CindyAuth
import okhttp3.OkHttpClient
import java.util.Locale

/** Failures that must be visible to the settings switch instead of leaving a false "on" state. */
internal enum class NoticeProblem {
    PERMISSION_DENIED,
    NOTIFICATIONS_DISABLED,
    START_FAILED,
    AUTH_LOST,
    STREAM_STOPPED
}

internal data class NoticeStatus(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val preview: Boolean = false,
    val problem: NoticeProblem? = null
)

internal data class NoticeSession(
    val http: OkHttpClient,
    val auth: CindyAuth,
    val owner: String
)

internal data class NoticeConfig(
    val http: OkHttpClient,
    val auth: CindyAuth,
    val owner: String,
    val preview: Boolean
)

internal data class NoticeDisplay(val title: String, val text: String?)

private const val MAX_NOTICE_KEY = 160
internal const val NOTICE_ALERT_INTERVAL_MS = 1_500L
private const val NOTICE_ID_BASE = 7200

/** Only safe kind/event identifiers may enter the tag/id path; never arbitrary body text. */
internal fun noticeKeyAllowed(key: String): Boolean {
    if (key.length !in 1..MAX_NOTICE_KEY) return false
    return key.all { ch ->
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch in "._:-/"
    }
}

/** Keep one latest notification per kind instead of stacking unbounded alerts. */
internal fun noticeNotificationTag(kind: NoticeKind): String =
    "notice_" + kind.name.lowercase(Locale.ROOT)

internal fun noticeNotificationId(kind: NoticeKind): Int = NOTICE_ID_BASE + kind.ordinal

internal fun noticeShouldAlert(lastAlertAt: Long?, now: Long, intervalMs: Long = NOTICE_ALERT_INTERVAL_MS): Boolean =
    lastAlertAt == null || now < lastAlertAt || now - lastAlertAt >= intervalMs

/** Remove controls/bidi formatting, collapse line breaks, and bound preview lengths. */
internal fun safeNoticeText(value: String?, limit: Int): String? {
    if (value == null || limit <= 0) return null
    val out = StringBuilder()
    var pendingSpace = false
    for (ch in value) {
        val format = ch.isISOControl() || ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' ||
            ch == '\u200E' || ch == '\u200F' || ch.category == CharCategory.FORMAT
        if (format || ch.isWhitespace()) {
            if (out.isNotEmpty()) pendingSpace = true
            continue
        }
        if (pendingSpace) {
            out.append(' ')
            pendingSpace = false
        }
        out.append(ch)
    }
    val cleaned = out.toString().trim()
    if (cleaned.isEmpty()) return null
    if (cleaned.length <= limit) return cleaned
    var end = (limit - 1).coerceAtLeast(1)
    if (end < cleaned.length && cleaned[end - 1].isHighSurrogate()) end--
    return cleaned.substring(0, end).trimEnd() + "…"
}

/** Preview content is read only when enabled; otherwise only a generic kind title is shown. */
internal fun noticeDisplay(notice: DeliveryNotice, preview: Boolean, fallbackTitle: String): NoticeDisplay {
    if (!preview) return NoticeDisplay(fallbackTitle, null)
    val title = safeNoticeText(notice.title, 120) ?: fallbackTitle
    val text = safeNoticeText(notice.text, 240)
    return NoticeDisplay(title, text)
}

/** Bounded, synchronized dedupe used by the service because both stream sources emit concurrently. */
internal class NoticeKeyCache(private val limit: Int = 512) {
    private val keys = LinkedHashSet<String>()

    @Synchronized
    fun accept(key: String): Boolean {
        if (key in keys) return false
        keys.add(key)
        while (keys.size > limit) {
            val oldest = keys.iterator()
            oldest.next()
            oldest.remove()
        }
        return true
    }

    @Synchronized
    fun clear() {
        keys.clear()
    }

    @Synchronized
    fun size(): Int = keys.size
}
