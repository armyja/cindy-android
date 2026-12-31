package dev.armyja.cindylite

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.tasks.QueueSnapshot
import dev.armyja.cindylite.tasks.TaskQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One instance per open task and connection. A late reply cannot update a different task. */
internal class QueueState(
    private val scope: CoroutineScope, val sessionId: String, val api: TaskQueue,
    private val onChange: (QueueSnapshot) -> Unit
) {
    var snapshot by mutableStateOf<QueueSnapshot?>(null)
        private set
    private var closed = false
    private var read: Job? = null
    private var push: Job? = null
    var epoch = 0L
        private set

    fun close() {
        closed = true
        read?.cancel()
        push?.cancel()
        snapshot = null
    }

    fun apply(next: QueueSnapshot, at: Long = epoch) {
        if (closed || next.sessionId != sessionId) return
        val prev = snapshot
        val seq = next.sequence
        val old = prev?.sequence
        if (old != null && seq != null && next.host != null && next.host == prev.host) {
            if (seq < old) return
        } else if (at != epoch) return
        epoch++
        snapshot = next
        onChange(next)
    }

    fun pushed(payload: Any?) {
        if (closed) return
        push?.cancel()
        val at = ++epoch
        push = scope.launch {
            try {
                val next = withContext(Dispatchers.Default) { TaskQueue.parse(sessionId, payload) }
                apply(next, at)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                refresh()
            }
        }
    }

    fun refresh() {
        if (closed) return
        read?.cancel()
        val at = epoch
        read = scope.launch {
            try {
                apply(api.read(sessionId), at)
            } catch (_: Exception) {
                // Some older desktops lack projections. Never synthesize a pending item or
                // infer from a failed read that an earlier cancellation went through.
                currentCoroutineContext().ensureActive()
            }
        }
    }
}
