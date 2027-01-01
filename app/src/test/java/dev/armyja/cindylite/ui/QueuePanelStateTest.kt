package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.QueueStatus
import dev.armyja.cindylite.tasks.QueuedInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueuePanelStateTest {
    private fun worker(
        status: QueueStatus = QueueStatus.PENDING,
        held: Boolean = false
    ) = QueuedInput(
        sessionId = "s", clientId = "worker-1", text = "核对测试",
        status = status, hasAttachments = false,
        canSteer = true, canCancel = true, canEdit = false,
        orcaAuthor = "开发 Worker", orcaSenderSessionId = "worker-session-1",
        canToggleHold = true, held = held, canMoveFirst = true
    )

    @Test fun globalPauseIsNotPerItemHoldAndNeverShowsResumeOrAllowsSteer() {
        // Queue-wide pause with a normal pending entry: no single-item resume action.
        val global = queueLineState(worker(), paused = true, running = true, busy = false)
        assertFalse(queueItemHeld(worker()))
        assertFalse(global.itemHeld)
        assertFalse(global.showsResume)
        assertEquals(QueueStatus.PAUSED, global.status)
        assertTrue(global.held)
        assertFalse(global.steerEnabled)
        assertTrue(global.toggleEnabled)

        // A parser-produced PAUSED status is also not a single-item hold.
        val pausedStatus = queueLineState(
            worker(status = QueueStatus.PAUSED), paused = true, running = true, busy = false)
        assertFalse(pausedStatus.itemHeld)
        assertFalse(pausedStatus.showsResume)
        assertFalse(pausedStatus.steerEnabled)
        assertEquals(QueueStatus.PAUSED, pausedStatus.status)

        // Only item.held or QueueStatus.HELD shows Resume (continue this message).
        val held = queueLineState(
            worker(status = QueueStatus.HELD, held = true), paused = false, running = true, busy = false)
        assertTrue(held.itemHeld)
        assertTrue(held.showsResume)
        assertEquals(QueueStatus.HELD, held.status)
        assertFalse(held.steerEnabled)
        assertTrue(held.toggleEnabled)

        val heldPending = queueLineState(
            worker(status = QueueStatus.PENDING, held = true), paused = false, running = true, busy = false)
        assertTrue(heldPending.itemHeld)
        assertTrue(heldPending.showsResume)
        assertEquals(QueueStatus.HELD, heldPending.status)
        assertFalse(heldPending.steerEnabled)

        // A held item keeps its single-item Resume even while the whole queue is paused.
        val both = queueLineState(
            worker(status = QueueStatus.HELD, held = true), paused = true, running = true, busy = false)
        assertTrue(both.itemHeld)
        assertTrue(both.showsResume)
        assertFalse(both.steerEnabled)
    }
}
