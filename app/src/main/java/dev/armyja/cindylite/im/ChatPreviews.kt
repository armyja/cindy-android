package dev.armyja.cindylite.im

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.previewLine
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class ChatDirectory(
    val owner: String, val self: String, val groups: List<ChatGroup>, val rooms: List<RoomHead>
)

internal data class RoomHead(
    val id: String, val direct: Boolean, val updatedAt: Long, val head: String?, val revision: Long?
)

/** Only retain the text shown in the roster, never a full room snapshot or media credentials. */
internal class ChatSnippet(
    val actorId: String?,
    line: ChatLine?,
    val head: RoomHead? = null,
    val clearedAt: Long = 0L
) {
    val messageId = line?.id
    val createdAt = line?.createdAt ?: 0L
    val text = line?.let {
        previewLine(it.text).ifBlank { if (it.imageIds.isNotEmpty()) tr(R.string.lite_attachment) else "" }
    }.orEmpty()
    private val fetchedAt = System.nanoTime()

    fun reusable(room: RoomHead): Boolean {
        if (head != room) return false
        // A companion can be cleared through preferences without moving the room head.
        val maxAge = if (room.direct || room.head == null) 30_000_000_000L else 120_000_000_000L
        return System.nanoTime() - fetchedAt in 0L until maxAge
    }
}

/** Discover existing direct rooms by verified membership. Roster reads must never create a room. */
internal suspend fun ChatApi.readSnippet(
    directory: ChatDirectory, room: RoomHead, actorIds: Set<String>
): ChatSnippet = withContext(Dispatchers.Default) {
    val owner = directory.owner
    val self = directory.self
    if (!chatUuid.matches(room.id)) invalidResponse()
    if (!room.direct) {
        val line = latestMainMessage(owner, room.id, self)
        return@withContext ChatSnippet(null, line, room)
    }
    val data = request(owner, "/conversations/" + room.id + "/snapshot") as? JSONObject ?: invalidResponse()
    val actorId = data.directPeer(room.id, self, actorIds)
        ?: return@withContext ChatSnippet(null, null, room)
    // Snapshot order is not part of the API contract. seq is an opaque decimal, not a Long.
    val rows = data.optJSONArray("messages") ?: invalidResponse()
    val last = (0 until rows.length()).asSequence().mapNotNull { i ->
        val row = rows.optJSONObject(i) ?: invalidResponse()
        row.chatLine(self, room.id)
    }.maxByOrNull { it.seq.toBigInteger() }
    if (last == null) return@withContext ChatSnippet(actorId, null, room)
    if (last.authorId != actorId && last.authorId != self) invalidResponse()
    val preferences = request(owner, "/preferences?key=$CLEAR_KEY", actorId = actorId) as? JSONArray
        ?: invalidResponse()
    val boundary = parseCompanionClearBoundary(preferences)
    return@withContext ChatSnippet(actorId, last.takeIf { it.createdAt > boundary }, room, boundary)
}

private fun JSONObject.directPeer(roomId: String, self: String, actors: Set<String>): String? {
    val room = optJSONObject("room") ?: invalidResponse()
    if (room.opt("id") != roomId || room.opt("kind") != "direct") invalidResponse()
    if (room.optBoolean("archived") || !room.isNull("dissolved_at") ||
        (!room.isNull("state") && room.opt("state") != "joined")) return null
    val members = optJSONArray("members") ?: invalidResponse()
    val joined = (0 until members.length()).map { members.optJSONObject(it) ?: invalidResponse() }
        .filter { it.opt("state") == "joined" }
    if (joined.size != 2 || joined.none { it.opt("kind") == "human" && it.opt("id") == self }) return null
    val peer = joined.singleOrNull { it.opt("kind") == "bot" } ?: return null
    if (!peer.isNull("ownerActorId") && peer.opt("ownerActorId") != self) return null
    return peer.chatId("id").takeIf { it != self && it in actors }
}

// Keep list requests small even if recent thread replies or tombstones hide the main message.
private suspend fun ChatApi.latestMainMessage(owner: String, room: String, self: String): ChatLine? {
    var before: String? = null
    repeat(2) {
        val path = "/conversations/$room/messages?limit=8" + (before?.let { "&before=$it" } ?: "")
        val rows = request(owner, path) as? JSONArray ?: invalidResponse()
        if (rows.length() > 8) invalidResponse()
        rows.chatPage(self, before, room).messages.lastOrNull()?.let { return it }
        if (rows.length() < 8) return null
        before = rows.getJSONObject(rows.length() - 1).getString("seq")
    }
    return null
}
