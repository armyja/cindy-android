package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.uiLanguageTag
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private const val MAX_REPLY_TIME = 8_640_000_000_000_000L
private val buddyIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

/** Keep the host's cursor, this phone's observed high-water mark and the newer desktop's
 * implicit first-snapshot baseline separate. Older desktops may only send reply times, in
 * which case the first snapshot establishes a baseline. */
data class BuddyUnread(
    val lastReplyAt: Long = 0,
    val lastReadAt: Long? = null,
    val unreadCount: Int? = null,
    val topicUnreadCount: Int? = null,
    /** Only replies actually seen on this phone extend this value. Never sent as host ack. */
    val localReadAt: Long = 0,
    private val baselineReadAt: Long? = null
) {
    private val baseReadAt: Long get() = baselineReadAt ?: when {
        (unreadCount ?: 0) > 0 -> lastReadAt ?: 0
        unreadCount != null && lastReadAt != null && lastReadAt > 0 -> lastReadAt
        else -> maxOf(lastReplyAt, lastReadAt ?: 0)
    }
    val readAt: Long get() = maxOf(baseReadAt, localReadAt)
    val mainCount: Int get() = when {
        lastReplyAt == 0L && readAt == 0L -> unreadCount ?: 0
        lastReplyAt <= readAt -> 0
        unreadCount != null && unreadCount > 0 -> unreadCount
        unreadCount == null || (lastReadAt ?: 0) == 0L -> 1
        else -> 0
    }
    val count: Int get() = (mainCount.toLong() + (topicUnreadCount ?: 0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** The caller scopes previous to the same owner, device, bot and conversation. */
    fun merge(previous: BuddyUnread?): BuddyUnread =
        if (previous == null) this else copy(
            lastReadAt = listOfNotNull(lastReadAt, previous.lastReadAt).maxOrNull(),
            localReadAt = maxOf(previous.localReadAt, localReadAt),
            baselineReadAt = maxOf(previous.baseReadAt, lastReadAt ?: 0)
        )

    /** Local reading fact for a rendered tail. Covers the display fence that caused the dot. */
    fun localReadThrough(visibleReplyAt: Long): BuddyUnread {
        if (visibleReplyAt !in 1..MAX_REPLY_TIME) return this
        val fence = lastReplyAt.takeIf { it in 1..MAX_REPLY_TIME }
        return readThrough(fence?.let { maxOf(visibleReplyAt, it) } ?: visibleReplyAt)
    }

    /** A host-confirmed cursor only. It never pretends this phone observed the reply. */
    fun hostAcknowledged(at: Long): BuddyUnread {
        val current = lastReadAt ?: return this
        if (current !in 0..MAX_REPLY_TIME || at !in 1..MAX_REPLY_TIME || at <= current) return this
        return copy(lastReadAt = at, baselineReadAt = maxOf(baseReadAt, at))
    }

    fun readThrough(at: Long): BuddyUnread =
        if (at in 1..MAX_REPLY_TIME && at > readAt) copy(localReadAt = at) else this
}

private fun JSONObject.buddyNumber(key: String, max: Long = MAX_REPLY_TIME): Long? {
    val value = opt(key) as? Number ?: return null
    return value.toLong().takeIf { it in 0..max && it.toDouble() == value.toDouble() }
}

internal fun JSONObject.buddyUnread() = BuddyUnread(
    lastReplyAt = buddyNumber("lastReplyAt") ?: 0,
    lastReadAt = buddyNumber("lastReadAt"),
    unreadCount = buddyNumber("unreadCount", Int.MAX_VALUE.toLong())?.toInt(),
    topicUnreadCount = buddyNumber("topicUnreadCount", Int.MAX_VALUE.toLong())?.toInt()
)

internal fun buddyClient(): JSONObject = JSONObject().put("protocolVersion", 1).put("locale", uiLanguageTag())
    .put("primitives", JSONArray(listOf("status", "session-link")))

/** Only pass rendered messages from the currently visible companion conversation. */
internal fun Buddy.lastVisibleReplyAt(messages: List<Message>): Long? {
    if (sessionId.isNullOrBlank()) return null
    return messages.asSequence().filter {
        it.role == "assistant" && it.tool == null && !it.id.startsWith("pending/") &&
            it.createdAt in 1..MAX_REPLY_TIME && (it.text.isNotBlank() || it.imageIds.isNotEmpty() || it.taskImages.isNotEmpty())
    }.maxOfOrNull { it.createdAt }
}

/** The caller scopes previous to the same owner, device, bot and conversation. */
internal fun List<Buddy>.withReadPositions(previous: List<Buddy>): List<Buddy> {
    val byId = previous.associateBy { it.id }
    return map { buddy ->
        val old = byId[buddy.id]?.takeIf { it.sessionId == buddy.sessionId }
        buddy.copy(unread = buddy.unread.merge(old?.unread),
            messageAt = buddy.messageAt ?: old?.takeIf { buddy.preview.isNotBlank() &&
                it.preview == buddy.preview && it.unread.lastReplyAt == buddy.unread.lastReplyAt }?.messageAt)
    }
}

internal fun Buddy.localReadThrough(visibleReplyAt: Long): Buddy {
    if (sessionId.isNullOrBlank()) return this
    val updated = unread.localReadThrough(visibleReplyAt)
    return if (updated == unread) this else copy(unread = updated)
}

internal fun Buddy.hostReadAcknowledged(at: Long): Buddy {
    if (sessionId.isNullOrBlank()) return this
    val updated = unread.hostAcknowledged(at)
    return if (updated == unread) this else copy(unread = updated)
}

internal fun List<Buddy>.localReadThrough(listed: Buddy, visibleReplyAt: Long): List<Buddy> {
    if (listed.sessionId.isNullOrBlank() || visibleReplyAt !in 1..MAX_REPLY_TIME) return this
    val covered = listed.localReadThrough(visibleReplyAt).unread.readAt
    return map { buddy ->
        if (buddy.id == listed.id && buddy.sessionId == listed.sessionId)
            buddy.copy(unread = buddy.unread.readThrough(covered))
        else buddy
    }
}

internal fun List<Buddy>.hostReadAcknowledged(botId: String, sessionId: String, at: Long): List<Buddy> =
    map { buddy ->
        if (buddy.id == botId && buddy.sessionId == sessionId) buddy.hostReadAcknowledged(at) else buddy
    }

/** The main conversation and its topics have independent read positions. Never advance
 * a topic by opening the main conversation, or send a phone-clock timestamp. */
internal suspend fun TaskRpc.markBuddyRead(buddy: Buddy, sessionId: String, at: Long): Long? {
    if (sessionId.isBlank() || buddy.sessionId != sessionId || !buddyIdPattern.matches(buddy.id) ||
        at !in 1..MAX_REPLY_TIME) return null
    val hostReadAt = buddy.unread.lastReadAt ?: return null
    if (at <= hostReadAt) return hostReadAt
    val ref = JSONObject().put("collectionId", "teammates").put("kind", "bot").put("id", buddy.id)
    val request = JSONObject().put("client", buddyClient()).put("collectionId", "teammates")
        .put("actionId", "read").put("resourceRef", ref).put("input", JSONObject().put("at", at))
    val response = invoke("maker:remote-resources:invoke", JSONArray().put(request)) as? JSONObject
        ?: throw IOException()
    return response.buddyNumber("lastReadAt") ?: throw IOException()
}
