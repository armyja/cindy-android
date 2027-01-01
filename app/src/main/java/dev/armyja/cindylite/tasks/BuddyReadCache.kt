package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.auth.SessionVault
import dev.armyja.cindylite.im.CompanionActor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

/** A displayed main-chat position, never a substitute for a server receipt. */
internal data class BuddyPosition(val sequence: BigInteger, val replyAt: Long)

/** Only scoped digests, sequence numbers and reply times enter the encrypted vault.
 * Access the in-memory map on the UI thread. Serialize reads, writes and logout on IO. */
internal class BuddyReadCache(
    private val scope: CoroutineScope, private val vault: SessionVault,
    private val disk: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
) {
    private val entries = linkedMapOf<String, BuddyPosition>()
    private val visibleInFlight = mutableMapOf<String, BuddyPosition>()
    private var generation = 0L

    private fun key(vararg fields: String): String? {
        if (fields.any { it.isBlank() || it.length > 512 }) return null
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in fields) {
            val bytes = field.toByteArray()
            digest.update((bytes.size.toString() + "/").toByteArray())
            digest.update(bytes)
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
    }

    suspend fun restore() {
        val epoch = generation
        val saved = withContext(disk) {
            val raw = try { vault.read() } catch (_: Exception) { null }
            raw?.takeIf { it.length <= 64 * 1024 }?.lineSequence()?.take(LIMIT)?.mapNotNull { line ->
                val row = line.split(' ', limit = 3)
                if (row.size != 3 || !DIGEST.matches(row[0]) || !SEQUENCE.matches(row[1])) return@mapNotNull null
                val time = row[2].toLongOrNull()?.takeIf { it in 0..MAX_TIME } ?: return@mapNotNull null
                row[0] to BuddyPosition(row[1].toBigInteger(), time)
            }?.toList().orEmpty()
        }
        if (epoch == generation) for ((id, point) in saved) entries.putIfAbsent(id, point)
    }

    fun clear() {
        generation++
        entries.clear()
        visibleInFlight.clear()
        persist(null)
    }

    private fun persist(copy: Map<String, BuddyPosition>?) {
        scope.launch(disk) {
            val value = copy?.entries?.joinToString("\n") { (id, p) -> "$id ${p.sequence} ${p.replyAt}" }
            try { vault.write(value) } catch (_: Exception) { /* No plaintext fallback. */ }
        }
    }

    // A process may stop after the visible tail was read but before the network
    // responds. Save that local display position without claiming a server ack.
    // Finishing a failed request removes its overlay, never a newer request's.
    fun beginDisplay(owner: String, actor: CompanionActor, room: String, clearedAt: Long,
                     sequence: BigInteger, replyAt: Long?): (() -> Unit)? {
        val id = directKey(owner, actor, room, clearedAt) ?: return null
        if (sequence.signum() <= 0 || sequence.toString().length > 30 || (replyAt ?: 0L) !in 0..MAX_TIME) return null
        if (sequence <= (visibleInFlight[id]?.sequence ?: BigInteger.ZERO) ||
            sequence <= (entries[id]?.sequence ?: BigInteger.ZERO)) return null
        val point = BuddyPosition(sequence, maxOf(replyAt ?: 0L, entries[id]?.replyAt ?: 0L))
        visibleInFlight[id] = point
        saveSnapshot()
        return {
            if (visibleInFlight[id] === point) {
                visibleInFlight.remove(id)
                if (entries[id] != point) saveSnapshot()
            }
        }
    }

    private fun saveSnapshot() {
        val copy = LinkedHashMap(entries)
        for ((id, point) in visibleInFlight) {
            if (point.sequence > (entries[id]?.sequence ?: BigInteger.ZERO)) {
                copy.remove(id)
                copy[id] = point
            }
        }
        while (copy.size > LIMIT) copy.remove(copy.keys.first())
        persist(copy.takeIf { it.isNotEmpty() })
    }

    private fun advance(id: String?, seq: BigInteger, time: Long) {
        if (id == null || seq.signum() < 0 || seq.toString().length > 30 || time !in 0..MAX_TIME) return
        val old = entries[id]
        if (old != null && old.sequence > seq) return
        val next = BuddyPosition(seq, maxOf(old?.replyAt ?: 0L, time))
        if (next == old) return
        entries.remove(id)
        entries[id] = next
        if (entries.size > LIMIT) entries.remove(entries.keys.first())
        if (visibleInFlight[id] != next) saveSnapshot()
    }

    private fun directKey(owner: String, actor: CompanionActor, room: String, clearedAt: Long) =
        key("direct", owner, actor.homeDeviceId, actor.externalId, actor.id, room, clearedAt.toString())

    fun direct(owner: String, actor: CompanionActor, room: String, clearedAt: Long): BuddyPosition? =
        entries[directKey(owner, actor, room, clearedAt)]

    fun saveDirect(owner: String, actor: CompanionActor, room: String, clearedAt: Long,
                   sequence: BigInteger, replyAt: Long?) {
        if (sequence.signum() > 0) advance(directKey(owner, actor, room, clearedAt), sequence, replyAt ?: 0L)
    }

    fun saveLocal(owner: String, device: String, buddy: Buddy, visibleReplyAt: Long) {
        val session = buddy.sessionId ?: return
        if (visibleReplyAt !in 1..MAX_TIME) return
        val at = maxOf(visibleReplyAt, buddy.unread.lastReplyAt)
        advance(key("local", owner, device, buddy.id, session), BigInteger.ZERO, at)
    }

    fun local(owner: String?, device: String?, rows: List<Buddy>): List<Buddy> {
        if (owner == null || device == null || entries.isEmpty()) return rows
        return rows.map { row ->
            val session = row.sessionId ?: return@map row
            val at = entries[key("local", owner, device, row.id, session)]?.replyAt ?: return@map row
            // Do not use localReadThrough here. Its fence would also clear a newer reply.
            row.copy(unread = row.unread.readThrough(at))
        }
    }

    companion object {
        const val LIMIT = 512
        private const val MAX_TIME = 8_640_000_000_000_000L
        private val DIGEST = Regex("[A-Za-z0-9_-]{43}")
        private val SEQUENCE = Regex("[0-9]{1,30}")
    }
}
