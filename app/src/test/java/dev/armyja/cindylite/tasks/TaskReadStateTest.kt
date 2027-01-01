package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskReadStateTest : LocalizedTest() {
    private val task = Task("job", "Task", null, "pi", "", 1L, false, "")
    private val completed = Attention("job", "message", "completed", "v1")
    private val board = BoardSnapshot(Computer("one", "one", "linux", true, true, false),
        listOf(task), listOf(completed), unreadRuns = mapOf("job" to UnreadRuns(listOf("a", "b"))))

    @Test fun seenResultNeverApprovesAnythingOrClearsNewerResults() = runTest {
        val original = checkNotNull(board.readTarget(task))
        val calls = mutableListOf<String>()
        val receipt = original.send({ channel, _ -> calls.add(channel); null }) { true }
        assertEquals(3, calls.size)
        assertEquals(0, receipt.applyTo(board).pendingCount())
        val later = board.copy(attention = listOf(completed.copy(completionToken = "v2")),
            unreadRuns = mapOf("job" to UnreadRuns(listOf("a", "b", "c"))))
        val remaining = receipt.applyTo(later)
        assertEquals("v2", remaining.attention.single().completionToken)
        assertEquals(listOf("c"), remaining.unreadRuns.getValue("job").ids)
        val approval = board.copy(attention = listOf(completed.copy(kind = "needs-interaction")))
        assertNull(approval.readTarget(task))
        assertEquals(1, receipt.applyTo(approval).pendingCount())
        assertNull(board.readTarget(task.copy(needsInput = true)))
        assertNull(board.readTarget(task.copy(running = true)))
        assertNull(board.readTarget(task.copy(archived = true)))
    }

    @Test fun scheduleErrorDoesNotHideUnconfirmedReadOrRetry() = runTest {
        val target = checkNotNull(board.readTarget(task))
        var calls = 0
        val receipt = target.send({ _, args ->
            calls++
            if (args.getString(0) != "a") throw IOException()
            null
        }) { true }
        val remaining = receipt.applyTo(board)
        assertEquals(3, calls)
        assertEquals(listOf(completed), remaining.attention)
        assertEquals(listOf("b"), remaining.unreadRuns.getValue("job").ids)
    }

    @Test fun liveCompletionRespectsVersionAndDesktopAcknowledgement() {
        fun event(token: String, unread: Boolean) = JSONObject().put("sessionId", task.id)
            .put("phase", "completed").put("completionToken", token).put("attention", unread)
        val new = board.withLiveAttention(event("v2", true))
        assertEquals("v2", new.attention.single().completionToken)
        assertSame(new, new.withLiveAttention(event("v1", false)))
        assertTrue(new.withLiveAttention(event("v2", false)).attention.isEmpty())
        assertSame(new, new.withLiveAttention(event("v2", false).put("sessionId", "other")))
    }
}
