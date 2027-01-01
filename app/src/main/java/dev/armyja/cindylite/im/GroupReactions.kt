package dev.armyja.cindylite.im

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID

data class ChatReaction(val emoji: String, val count: Int, val me: Boolean)

internal val groupEmoji = listOf(
    "👍", "❤️", "😂", "🎉", "👀", "🙏", "✅", "🤔", "🔥", "👏", "🚀", "💯",
    "😀", "😄", "😊", "😍", "🥰", "😎", "🤣", "😅", "🥹", "😭", "😮", "😱",
    "😢", "😡", "🤯", "😴", "🤦", "🤷", "👌", "🤝", "💪", "🙌", "👋", "✨"
)

internal fun JSONObject.chatReactions(): List<ChatReaction> {
    val rows = optJSONArray("reactions") ?: return emptyList()
    val found = linkedMapOf<String, ChatReaction>()
    for (index in 0 until minOf(rows.length(), 128)) {
        val row = rows.optJSONObject(index) ?: continue
        val emoji = row.opt("emoji") as? String ?: continue
        val count = (row.opt("count") as? Number)?.toDouble() ?: continue
        if (emoji !in groupEmoji || count <= 0 || count != count.toInt().toDouble()) continue
        found.putIfAbsent(emoji, ChatReaction(emoji, count.toInt(), row.opt("me") == true))
    }
    return found.values.toList()
}

internal fun List<ChatReaction>.withReaction(emoji: String, present: Boolean): List<ChatReaction> {
    val previous = firstOrNull { it.emoji == emoji }
    if ((previous?.me == true) == present) return this
    if (previous == null) return this + ChatReaction(emoji, 1, true)
    val count = if (present) (previous.count.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        else previous.count - 1
    return if (count <= 0) minus(previous) else map {
        if (it.emoji == emoji) ChatReaction(emoji, count, present) else it
    }
}

private fun ChatLine.reactionPath(emoji: String): String {
    val group = roomId ?: invalidRequest()
    if (!chatUuid.matches(group) || !chatUuid.matches(id) || emoji !in groupEmoji) invalidRequest()
    return "/conversations/$group/messages/$id/reactions"
}

internal suspend fun ChatApi.react(owner: String, row: ChatLine, emoji: String, present: Boolean) {
    val result = request(owner, row.reactionPath(emoji), JSONObject()
        .put("operationId", UUID.randomUUID().toString()).put("emoji", emoji).put("present", present))
    if (result is JSONObject && (result.opt("success") == false || result.opt("ok") == false ||
            !result.isNull("error"))) invalidResponse()
}

internal data class Reactor(val id: String, val member: ChatMember?)

internal suspend fun ChatApi.reactors(
    owner: String, row: ChatLine, emoji: String, known: List<ChatMember>
): List<Reactor> {
    val path = row.reactionPath(emoji)
    val query = URLEncoder.encode(emoji, "UTF-8")
    val rows = request(owner, "$path?emoji=$query&limit=100") as? JSONArray ?: invalidResponse()
    val ids = linkedSetOf<String>()
    for (i in 0 until minOf(rows.length(), 100)) {
        val item = rows.optJSONObject(i) ?: continue
        item.checkRoom(requireNotNull(row.roomId))
        val id = item.opt("actor_id") as? String ?: continue
        if (chatUuid.matches(id)) ids.add(id)
    }
    checkOwner(owner)
    val members = if (ids.isEmpty() || ids.all { id -> known.any { it.id == id } }) known
        else joinedMembers(owner, requireNotNull(row.roomId), me())
    checkOwner(owner)
    val byId = members.associateBy { it.id }
    return ids.map { Reactor(it, byId[it]) }
}

/** Pending changes overlay the latest poll, leaving message identity, text and read cursors intact. */
internal class GroupReactions(
    private val scope: CoroutineScope,
    private val api: ChatApi,
    private val live: (String) -> ChatLine?,
    private val commit: (String, String, Boolean) -> Unit
) {
    private data class Key(val message: String, val emoji: String)
    private val desired = mutableStateMapOf<Key, Boolean>()
    private val sending = mutableMapOf<Key, Job>()
    private val settling = mutableMapOf<Key, Job>()
    var failed by mutableStateOf<String?>(null)
        private set
    var quick by mutableStateOf(groupEmoji.take(6))
        private set

    fun shown(row: ChatLine): List<ChatReaction> {
        var result = row.reactions
        for ((key, present) in desired) if (key.message == row.id)
            result = result.withReaction(key.emoji, present)
        return result
    }

    fun toggle(row: ChatLine, emoji: String) {
        if (emoji !in groupEmoji || live(row.id) != row) return
        val key = Key(row.id, emoji)
        if (key !in desired && desired.size >= 32) return
        val owner = runCatching { api.owner() }.getOrNull() ?: return
        failed = null
        settling.remove(key)?.cancel()
        desired[key] = shown(row).none { it.emoji == emoji && it.me }
        if (key in sending) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (isActive) {
                    val present = desired[key] ?: break
                    val current = live(row.id) ?: break
                    if (current.roomId != row.roomId || !api.belongsTo(owner)) break
                    api.react(owner, current, emoji, present)
                    ensureActive()
                    if (live(row.id)?.roomId != row.roomId || !api.belongsTo(owner)) break
                    commit(row.id, emoji, present)
                    if (present) quick = (listOf(emoji) + quick).distinct().take(6)
                    if (desired[key] == present) {
                        // Do not let a replica lagging just behind a successful POST undo the tap.
                        settling[key] = scope.launch {
                            delay(15_000)
                            desired.remove(key)
                            settling.remove(key)
                        }
                        break
                    }
                }
            } catch (_: Exception) {
                ensureActive()
                if (live(row.id)?.roomId == row.roomId && api.belongsTo(owner)) failed = row.id
            } finally {
                if (sending[key] === coroutineContext.job) {
                    sending.remove(key)
                    if (key !in settling) desired.remove(key)
                }
            }
        }
        sending[key] = job
        job.start()
    }

    fun reset(account: Boolean = false) {
        val jobs = sending.values + settling.values
        sending.clear()
        settling.clear()
        desired.clear()
        failed = null
        if (account) quick = groupEmoji.take(6)
        jobs.forEach { it.cancel() }
    }
}
