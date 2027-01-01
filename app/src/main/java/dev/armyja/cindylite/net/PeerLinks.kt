package dev.armyja.cindylite.net

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Concurrent reads share one opening. A short query may leave its verified AgentNet port
 * answering native probes only while another user owns the very same relay. The last
 * borrower releases the whole group. No command or subscription is ever replayed.
 */
internal class PeerLinks<T : AutoCloseable>(
    private val uplink: (T) -> Any? = { null },
    private val park: (T) -> Boolean = { false },
    private val resume: (T) -> Unit = {},
    private val retire: suspend (T) -> Unit = { it.close() },
    private val usable: (T) -> Boolean
) {
    data class Key(val owner: String, val phone: String, val peer: String, val encrypted: Boolean)
    private class Slot<T> {
        val opening = Mutex()
        var users = 0
        @Volatile var value: T? = null
        var parked = false
    }
    private val slots = mutableMapOf<Key, Slot<T>>()

    suspend fun <R> use(key: Key, open: suspend () -> T, block: suspend (T) -> R): R {
        currentCoroutineContext().ensureActive()
        val slot = synchronized(slots) { slots.getOrPut(key) { Slot() }.also { it.users++ } }
        var succeeded = false
        try {
            val value = slot.opening.withLock {
                currentCoroutineContext().ensureActive()
                val previous = slot.value
                if (previous != null && usable(previous)) {
                    if (slot.parked) resume(previous)
                    slot.parked = false
                    previous
                } else {
                    slot.value = null
                    slot.parked = false
                    previous?.close()
                    open().also { slot.value = it }
                }
            }
            currentCoroutineContext().ensureActive()
            return block(value).also { succeeded = true }
        } finally {
            release(key, slot, succeeded)
        }
    }

    private suspend fun release(key: Key, slot: Slot<T>, succeeded: Boolean) {
        val closing = synchronized(slots) {
            if (--slot.users != 0) return
            val group = slots.filterKeys {
                it.owner == key.owner && it.phone == key.phone && it.encrypted == key.encrypted
            }
            val live = if (key.encrypted) group.values.mapNotNull { other ->
                if (other.users > 0) other.value?.takeIf(usable)?.let(uplink) else null
            }.toSet() else emptySet()
            var retained = 0
            group.mapNotNull { (id, entry) ->
                if (entry.users != 0) return@mapNotNull null
                val peer = entry.value
                if (peer != null && retained < MAX_PARKED && usable(peer) && uplink(peer) in live &&
                    (entry.parked || (entry === slot && succeeded && park(peer)))) {
                    entry.parked = true
                    retained++
                    return@mapNotNull null
                }
                // No users means the opening mutex is free. Keep the per-peer barrier
                // until detach completes, so a concurrent borrower can't race a late close.
                if (!entry.opening.tryLock()) return@mapNotNull null
                entry.value = null
                entry.parked = false
                Triple(id, entry, peer)
            }
        }
        if (closing.isEmpty()) return
        withContext(NonCancellable) {
            var failure: Throwable? = null
            for ((id, entry, peer) in closing) {
                try {
                    if (peer != null) retire(peer)
                } catch (error: Throwable) {
                    // A single broken peer must never strand the other opening barriers.
                    if (failure == null) failure = error else failure.addSuppressed(error)
                } finally {
                    synchronized(slots) {
                        if (entry.users == 0) slots.remove(id, entry)
                        entry.opening.unlock()
                    }
                }
            }
            failure?.let { throw it }
        }
    }

    private companion object {
        const val MAX_PARKED = 4
    }
}
