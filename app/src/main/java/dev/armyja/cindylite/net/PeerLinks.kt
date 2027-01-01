package dev.armyja.cindylite.net

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A session, a board read and a secondary panel may need the same peer concurrently.
 * Serialize only acquisition. DeviceLink already matches simultaneous RPCs by request id.
 * The last borrower closes the tunnel even after cancellation. No command is retried. */
internal class PeerLinks<T : AutoCloseable>(private val usable: (T) -> Boolean) {
    data class Key(val owner: String, val phone: String, val peer: String, val encrypted: Boolean)
    private class Slot<T> {
        val opening = Mutex()
        var users = 0
        var value: T? = null
    }
    private val slots = mutableMapOf<Key, Slot<T>>()

    suspend fun <R> use(key: Key, open: suspend () -> T, block: suspend (T) -> R): R {
        currentCoroutineContext().ensureActive()
        val slot = synchronized(slots) { slots.getOrPut(key) { Slot() }.also { it.users++ } }
        try {
            val value = slot.opening.withLock {
                currentCoroutineContext().ensureActive()
                val previous = slot.value
                if (previous != null && usable(previous)) previous else {
                    slot.value = null
                    previous?.close()
                    open().also { slot.value = it }
                }
            }
            currentCoroutineContext().ensureActive()
            return block(value)
        } finally {
            synchronized(slots) {
                if (--slot.users == 0) {
                    slots.remove(key)
                    slot.value?.close()
                }
            }
        }
    }
}
