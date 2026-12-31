package dev.armyja.cindylite

import dev.armyja.cindylite.tasks.QueueSnapshot
import dev.armyja.cindylite.tasks.TaskQueue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class QueueStateTest {
    @Test fun projectionsFromAnotherTaskOrOlderRevisionCannotResurrectAQueue() = runTest {
        val service = TaskQueue { _, _ -> error("Unexpected request") }
        val changes = mutableListOf<QueueSnapshot>()
        val state = QueueState(this, "test", service) { changes.add(it) }
        val latest = QueueSnapshot("test", emptyList(), false, host = "example", sequence = 5)
        state.apply(latest)
        state.apply(latest.copy(sequence = 3, paused = true))
        state.apply(latest.copy(sessionId = "different", sequence = 9))
        assertEquals(latest, state.snapshot)
        state.close()
        state.apply(latest.copy(sequence = 12))
        assertNull(state.snapshot)
        assertEquals(listOf(latest), changes)
    }

    @Test fun unversionedReceiptsCannotReplaceNewerLiveEvents() = runTest {
        val state = QueueState(this, "test", TaskQueue { _, _ -> error("Unexpected request") }) {}
        val before = state.epoch
        val queue = QueueSnapshot("test", emptyList(), true)
        state.apply(queue)
        state.apply(queue.copy(paused = false), before)
        assertEquals(queue, state.snapshot)
    }
}
