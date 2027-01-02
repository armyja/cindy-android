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

internal data class GroupFace(val name: String, val avatar: String?)

/** Use only members of the verified snapshot. A missing picture needs no extra roster request. */
internal fun JSONObject.groupFaces(self: String, actors: Map<String, CompanionActor> = emptyMap()): List<GroupFace> {
    val room = optJSONObject("room") ?: return emptyList()
    if (room.opt("kind") != "group") return emptyList()
    room.groupPicture()?.let { return listOf(GroupFace(room.optString("name"), it)) }
    val members = optJSONArray("members") ?: return emptyList()
    val faces = ArrayList<GroupFace>(2)
    val seen = mutableSetOf(self)
    for (kind in listOf("bot", "human")) {
        for (i in 0 until members.length()) {
            val member = members.optJSONObject(i) ?: continue
            if (member.opt("kind") != kind || member.opt("state") != "joined" || member.optBoolean("assistant")) continue
            if (!member.isNull("conversationId") && member.opt("conversationId") != room.opt("id")) continue
            val id = member.opt("id") as? String ?: continue
            if (!chatUuid.matches(id) || !seen.add(id)) continue
            val avatar = member.memberPicture() ?: chatPicture(actors[id]?.avatar)
            val name = sequenceOf("nickname", "displayName", "name").mapNotNull { member.opt(it) as? String }
                .firstOrNull { it.isNotBlank() }.orEmpty().take(96)
            if (name.isNotBlank() || avatar != null) faces.add(GroupFace(name, avatar))
            if (faces.size == 2) return faces
        }
    }
    return faces
}

/** Only retain fields shown in the roster, never a full room snapshot or media credentials. */
internal class ChatSnippet(
    val actorId: String?,
    line: ChatLine?,
    val head: RoomHead? = null,
    val clearedAt: Long = 0L,
    val reads: ChatReads? = null,
    val partnerReadAt: Long? = null,
    val faces: List<GroupFace> = emptyList(),
    val memberPictures: Map<String, String> = emptyMap()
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
    directory: ChatDirectory, room: RoomHead, actorIds: Set<String>, actors: Map<String, CompanionActor> = emptyMap()
): ChatSnippet = withContext(Dispatchers.Default) {
    val owner = directory.owner
    val self = directory.self
    if (!chatUuid.matches(room.id)) invalidResponse()
    val data = request(owner, "/conversations/" + room.id + "/snapshot") as? JSONObject ?: invalidResponse()
    val actorId = if (room.direct) {
        data.directPeer(room.id, self, actorIds) ?: return@withContext ChatSnippet(null, null, room)
    } else {
        data.checkGroup(room.id, self)
        null
    }
    // Snapshot order is not part of the API contract. seq is an opaque decimal, not a Long.
    val lines = data.snapshotLines(room.id, self, actorId)
    val last = lines.asSequence().filter { it.threadRootId == null }.maxByOrNull { it.seq.toBigInteger() }
    if (actorId == null) {
        val preview = last ?: if (data.getJSONArray("messages").length() > 0)
            latestMainMessage(owner, room.id, self) else null
        val visible = if (preview != null && last == null) lines + preview else lines
        return@withContext ChatSnippet(null, preview, room, reads = ChatReads.from(data, room.id, null, visible),
            faces = data.groupFaces(self, actors), memberPictures = data.snapshotPictures(room.id))
    }
    if (last == null) return@withContext ChatSnippet(actorId, null, room,
        reads = ChatReads.from(data, room.id, actorId, emptyList()))
    val preferences = request(owner, "/preferences?key=$CLEAR_KEY", actorId = actorId) as? JSONArray
        ?: invalidResponse()
    val boundary = parseCompanionClearBoundary(preferences)
    val visible = lines.filter { it.createdAt > boundary }
    val reads = ChatReads.from(data, room.id, actorId, visible)
    // A snapshot can prove a previous read even when the newest line was sent by me.
    // Map only the covered peer reply to the desktop timestamp, never the room head.
    val seen = reads?.let { position ->
        visible.asSequence().filter { !it.mine && it.authorId == actorId && position.covers(it) }
            .maxByOrNull { it.seq.toBigInteger() }?.createdAt
    }
    ChatSnippet(actorId, last.takeIf { it.createdAt > boundary }, room, boundary, reads, seen)
}

internal class VisitSnapshot(
    val reads: ChatReads?, val pictures: Map<String, String>, val faces: List<GroupFace>
)

// A room can be opened before either preview reader reaches it. Reuse the same
// verified snapshot for display-only faces without another directory request.
internal suspend fun ChatApi.visitReads(
    owner: String, room: String, actorId: String?, boundary: Long, actors: Map<String, CompanionActor>
): VisitSnapshot? = withContext(Dispatchers.Default) {
    checkOwner(owner)
    if (!chatUuid.matches(room) || actorId != null && !chatUuid.matches(actorId)) invalidRequest()
    val self = me()
    val data = request(owner, "/conversations/$room/snapshot") as? JSONObject ?: invalidResponse()
    if (actorId != null) {
        if (data.directPeer(room, self, setOf(actorId)) != actorId) return@withContext null
    } else data.checkGroup(room, self)
    val lines = data.snapshotLines(room, self, actorId).filter { it.createdAt > boundary }
    VisitSnapshot(ChatReads.from(data, room, actorId, lines),
        if (actorId == null) data.snapshotPictures(room) else emptyMap(),
        if (actorId == null) data.groupFaces(self, actors) else emptyList())
}

private fun JSONObject.snapshotLines(room: String, self: String, actorId: String?): List<ChatLine> {
    val rows = optJSONArray("messages") ?: invalidResponse()
    if (rows.length() > 4096) invalidResponse()
    return (0 until rows.length()).mapNotNull { index ->
        val row = rows.optJSONObject(index) ?: invalidResponse()
        val root = if (actorId != null || row.isNull("threadRootId")) null else row.chatId("threadRootId")
        val line = row.chatLine(self, room, root) ?: return@mapNotNull null
        if (actorId != null && line.authorId != actorId && line.authorId != self) invalidResponse()
        line
    }
}

private fun JSONObject.checkGroup(roomId: String, self: String) {
    val room = optJSONObject("room") ?: invalidResponse()
    if (room.opt("id") != roomId || room.opt("kind") != "group" || room.optBoolean("archived") ||
        !room.isNull("dissolved_at") || (!room.isNull("state") && room.opt("state") != "joined")) invalidResponse()
    val members = optJSONArray("members") ?: invalidResponse()
    val me = (0 until members.length()).mapNotNull { members.optJSONObject(it) }
        .singleOrNull { it.opt("id") == self } ?: invalidResponse()
    if (me.opt("kind") != "human" || me.opt("state") != "joined") invalidResponse()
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
