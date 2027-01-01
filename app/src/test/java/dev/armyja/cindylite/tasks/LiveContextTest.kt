package dev.armyja.cindylite.tasks

import org.junit.Assert.*
import org.junit.Test

class LiveContextTest {
    private val task = Task("s", "Demo", null, "", "", 0, true, "",
        contextTokens = 800, contextWindow = 1000)

    @Test fun realTimeCompactionWinsOverDelayedAndStaleRunningSnapshots() {
        val context = LiveContext()
        val before = context.revision
        val now = context.push(task, TaskChange("s", context = TaskContextPatch(contextTokens = 300)))
        assertEquals(80, task.contextPercent)
        assertEquals(30, now.contextPercent)
        assertEquals(now, context.merge(task, now, before))
        assertEquals(now, context.merge(task, now, context.revision))
        val changed = context.merge(task.copy(contextWindow = 2000), now, context.revision)
        assertEquals(15, changed.contextPercent)
        val terminal = task.copy(running = false, contextTokens = 350)
        assertEquals(35, context.merge(terminal, now, context.revision).contextPercent)
    }

    @Test fun clearsAreNotOverwrittenAndOtherSessionsCannotMoveTheReading() {
        val context = LiveContext()
        assertSame(task, context.push(task, TaskChange("another", context = TaskContextPatch(11))))
        assertEquals(0L, context.revision)
        val cleared = context.push(task, TaskChange("s", context = TaskContextPatch(hasWindow = true)))
        assertNull(context.merge(task.copy(running = false), cleared, 0).contextPercent)
        assertNull(context.merge(task, cleared, context.revision).contextPercent)
        assertEquals(80, LiveContext().merge(task, cleared, 0).contextPercent)
    }
}
