package dev.armyja.cindylite.net

import dev.armyja.cindylite.tasks.TaskApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException

/** The foreground private chat shares a peer with board queries and sometimes a task-list
 * listener. Never compete with that listener for frames or carry text into the next visit. */
internal class SessionInbox {
    private class Visit(val id: String, val queue: Channel<Push> = Channel(256))
    private val visits = Mutex()
    @Volatile private var current: Visit? = null
    @Volatile private var closed = false

    fun route(push: Push): Boolean {
        val visit = current ?: return false
        if ((push.data as? JSONObject)?.opt("sessionId") != visit.id) return false
        val exclusive = when (push.channel) {
            "maker:event", "maker:event:batch", "maker:session-sync" -> true
            "local-db:sessions:activity", "maker:status-changed", "local-db:messages:created",
            "local-db:messages:deleted" -> false
            else -> return false
        }
        // Loss of a delta invalidates its suffix. Re-subscribe for a fresh text snapshot.
        if (visit.queue.trySend(push).isFailure) visit.queue.close(IOException("Session stream overrun"))
        return exclusive
    }

    fun close() {
        closed = true
        current?.queue?.close()
    }

    suspend fun follow(api: TaskApi, id: String, consume: suspend (ReceiveChannel<Push>) -> Unit) =
        visits.withLock {
            currentCoroutineContext().ensureActive()
            val visit = Visit(id)
            current = visit // The peer can send its first snapshot before acknowledging subscribe.
            try {
                if (closed) throw LinkError("NOT_CONNECTED")
                api.subscribe(id)
                consume(visit.queue)
            } finally {
                // A quick return to the same chat must not race an earlier unsubscribe.
                try {
                    if (!closed) withContext(NonCancellable) {
                        withTimeoutOrNull(1_500L) {
                            try { api.unsubscribe(id) } catch (_: IOException) { /* peer closed */ }
                        }
                    }
                } finally {
                    current = null
                    visit.queue.cancel()
                }
            }
        }
}
