package dev.armyja.cindylite.im

import org.json.JSONObject
import java.math.BigInteger
import java.util.UUID

private const val MAIN = "main"
private fun String?.key() = this?.lowercase() ?: MAIN
private val zero = BigInteger.ZERO
private data class Position(
    val seq: BigInteger = zero, val muted: Boolean = false, val following: Boolean = false
)

/** Only positions and message identifiers survive the snapshot. Never mix a thread with main. */
internal class ChatReads private constructor(
    val room: String,
    val actorId: String?,
    private val positions: Map<String, Position>,
    private val incoming: Map<String, BigInteger>,
    private val readMentions: Set<String>
) {
    /** Local display can suppress already-seen main messages without pretending
     * the server confirmed them. Independent threads keep their own positions. */
    fun hasUnread(mainDisplayedSeq: BigInteger? = null): Boolean {
        if (positions[MAIN]?.muted == true) return false
        val confirmed = positions[MAIN]?.seq ?: zero
        val displayed = mainDisplayedSeq ?: zero
        val floor = if (displayed > confirmed) displayed else confirmed
        if ((incoming[MAIN] ?: zero) > floor) return true
        return incoming.any { (key, seq) ->
            key != MAIN && seq > (positions[key]?.seq ?: zero)
        }
    }

    val unread get() = hasUnread()

    private fun incoming(line: ChatLine): Boolean {
        if (line.roomId != room || line.mine || line.imported ||
            actorId != null && (line.authorId != actorId || line.threadRootId != null)) return false
        val position = positions[line.threadRootId.key()]
        if (position?.muted == true) return false
        return line.threadRootId == null || position?.following == true ||
            line.mentionsSelf && line.id !in readMentions
    }

    /** Refresh a single timeline without erasing any unread thread elsewhere in the room. */
    fun timeline(root: String?, lines: Collection<ChatLine>): ChatReads {
        val key = root.key()
        val last = lines.lastOrNull { it.threadRootId == root && incoming(it) }?.seq?.toBigInteger()
        if (last == incoming[key]) return this
        return ChatReads(room, actorId, positions,
            if (last == null) incoming - key else incoming + (key to last), readMentions)
    }

    fun canAdvance(line: ChatLine): Boolean {
        if (line.roomId != room || !chatCursor.matches(line.seq)) return false
        if (actorId == null) {
            if (line.imported) return false
        } else if (line.threadRootId != null || !line.mine && line.authorId != actorId) return false
        val key = line.threadRootId.key()
        val before = positions[key]?.seq ?: zero
        if (line.seq.toBigInteger() <= before) return false
        // Direct chats can advance through a displayed own/imported latest message;
        // the read cursor is the visible sequence, not an inferred incoming reply.
        if (actorId != null) return true
        return (incoming[key] ?: zero) > before
    }

    /** Server-confirmed position already covers this visible line, so no new write is needed. */
    fun covers(line: ChatLine): Boolean {
        if (line.roomId != room || !chatCursor.matches(line.seq)) return false
        if (actorId == null) {
            if (line.imported) return false
        } else if (line.threadRootId != null || !line.mine && line.authorId != actorId) return false
        val key = line.threadRootId.key()
        return line.seq.toBigInteger() <= (positions[key]?.seq ?: zero)
    }

    /** A late list snapshot must not undo a receipt this device already confirmed.
     * A newer clear boundary resets old unread incoming instead of restoring it. */
    fun preserving(previous: ChatReads?, preserveIncoming: Boolean = true): ChatReads {
        if (previous == null || previous.room != room || previous.actorId != actorId) return this
        val mergedPositions = positions.toMutableMap()
        for ((key, old) in previous.positions) {
            val current = mergedPositions[key]
            mergedPositions[key] = when {
                current == null -> old
                old.seq > current.seq -> current.copy(seq = old.seq)
                else -> current
            }
        }
        val mergedIncoming = if (!preserveIncoming) incoming else {
            val merged = incoming.toMutableMap()
            for ((key, old) in previous.incoming) {
                val current = merged[key]
                if (current == null || old > current) merged[key] = old
            }
            merged
        }
        return ChatReads(room, actorId, mergedPositions, mergedIncoming, readMentions + previous.readMentions)
    }

    fun confirmed(root: String?, seq: BigInteger): ChatReads {
        val key = root.key()
        val old = positions[key] ?: Position()
        if (seq <= old.seq) return this
        return ChatReads(room, actorId, positions + (key to old.copy(seq = seq)), incoming, readMentions)
    }

    companion object {
        /** Missing reads means an older server. Do not assume all its history is unread. */
        fun from(snapshot: JSONObject, room: String, actorId: String?, messages: List<ChatLine>): ChatReads? {
            val reads = snapshot.optJSONArray("reads") ?: return null
            if (reads.length() > 4096) return null
            val positions = hashMapOf<String, Position>()
            for (i in 0 until reads.length()) {
                val entry = reads.optJSONObject(i) ?: return null
                val key = (entry.opt("thread_key") as? String)?.lowercase() ?: return null
                val seq = entry.opt("read_seq") as? String ?: return null
                if (key != MAIN && !chatUuid.matches(key) || !chatCursor.matches(seq) || key in positions ||
                    entry.has("muted") && entry.opt("muted") !is Boolean ||
                    entry.has("following") && entry.opt("following") !is Boolean) return null
                positions[key] = Position(seq.toBigInteger(), entry.opt("muted") == true, entry.opt("following") == true)
            }
            val readMentions = hashSetOf<String>()
            snapshot.optJSONArray("mentionReadIds")?.let { ids ->
                if (ids.length() > 4096) return null
                for (i in 0 until ids.length()) (ids.opt(i) as? String)?.let { readMentions.add(it) }
            }
            val incoming = hashMapOf<String, BigInteger>()
            val result = ChatReads(room, actorId, positions, incoming, readMentions)
            for (line in messages) {
                if (!result.incoming(line)) continue
                val key = line.threadRootId.key()
                val seq = line.seq.toBigInteger()
                if (seq > (incoming[key] ?: zero)) incoming[key] = seq
            }
            return result
        }
    }
}

/** Advance the human actor's cursor only. Never send following, notification or mention settings. */
internal suspend fun ChatApi.markChatRead(
    owner: String, room: String, root: String?, sequence: String
): BigInteger {
    checkOwner(owner)
    if (!chatUuid.matches(room) || root != null && !chatUuid.matches(root) ||
        !chatCursor.matches(sequence) || sequence.toBigInteger() <= zero) invalidRequest()
    val operation = UUID.randomUUID().toString()
    val body = JSONObject().put("operationId", operation).put("readSeq", sequence)
    if (root != null) body.put("threadRootId", root)
    val receipt = request(owner, "/conversations/$room/read", body) as? JSONObject ?: invalidResponse()
    receipt.checkRoom(room)
    if (receipt.has("threadRootId") && (if (root == null) !receipt.isNull("threadRootId")
            else receipt.opt("threadRootId") != root) ||
        receipt.has("operationId") && receipt.opt("operationId") != operation ||
        receipt.has("ok") && receipt.opt("ok") != true || !receipt.isNull("error")) invalidResponse()
    val raw = receipt.opt("readSeq")
    if (raw == null || raw === JSONObject.NULL) {
        // Older-success responses may omit readSeq after the binding checks above.
        // Only the sequence this device actually displayed/requested is confirmed.
        return sequence.toBigInteger()
    }
    val saved = (raw as? String)?.takeIf(chatCursor::matches) ?: invalidResponse()
    // Some servers return the combined cursor from another device. Never infer that we saw more.
    return minOf(saved.toBigInteger(), sequence.toBigInteger())
}
