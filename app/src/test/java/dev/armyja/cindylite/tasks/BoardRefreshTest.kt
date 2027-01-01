package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BoardRefreshTest : LocalizedTest() {
    private val pc = Computer("demo", "Desktop", "linux", online = true, enabled = true, busy = false)
    private val other = pc.copy(id = "other", name = "Second")
    private val task = Task("work", "Demo", null, "codex", "model", 1L, false, "")
    private val board = BoardSnapshot(pc, listOf(task), emptyList(), inboxUnavailable = true)

    @Test fun slowRosterAfterListDoesNotMarkComputerFailedOrRevealPrivateRooms() = runTest {
        val buddy = Buddy("bot", "Demo", "", "private")
        val api = WorkspaceApi { channel, _ ->
            when (channel) {
                "maker:list-active" -> JSONArray()
                "maker:remote-resources:list" -> awaitCancellation()
                else -> null
            }
        }
        var seenAt = -1L
        collectBoards(listOf(pc), {
            connected()
            delay(11_000)
            publish(board) { seenAt = testScheduler.currentTime }
            api.enrichBoard(pc, listOf(task, task.copy(id = "private")), listOf(buddy)) {
                fail("Do not clear the roster on timeout")
            }
        }) { loaded, failures ->
            assertEquals(listOf(task), loaded.single().tasks)
            assertFalse(loaded.single().inboxUnavailable)
            assertTrue(failures.isEmpty())
        }
        assertEquals(11_000L, seenAt)
        assertEquals(15_000L, testScheduler.currentTime)
    }

    @Test fun wholeAttemptDeadlineRetainsFreshPrimaryEvenWhenItIsEmpty() = runTest {
        var reads = 0
        val empty = board.copy(tasks = emptyList())
        collectBoards(listOf(pc), {
            reads++
            connected()
            publish(empty) {}
            awaitCancellation()
        }) { loaded, failed ->
            assertTrue(failed.isEmpty())
            assertEquals(empty, loaded.single())
        }
        assertEquals(1, reads)
    }

    @Test fun transientFailuresRetryOnlyOnceAfterHealthyDevices() = runTest {
        val calls = mutableListOf<String>()
        val updates = mutableListOf<List<BoardFailure>>()
        var last = emptyList<BoardSnapshot>()
        collectBoards(listOf(pc, other), {
            calls.add(it.id)
            if (calls.size == 1) throw LinkError("RELAY_UNAVAILABLE")
            board.copy(computer = it)
        }) { loaded, failures ->
            last = loaded
            updates.add(failures)
        }
        assertEquals(listOf("demo", "other", "demo"), calls)
        assertEquals(listOf(pc, other), last.map { it.computer })
        assertEquals(BoardFault.INTERRUPTED, updates.first().single().fault)
        assertTrue(updates.last().isEmpty())
    }

    @Test fun revokedAfterPublishingIsNeverAFallbackAndCannotBeRetried() = runTest {
        var calls = 0
        collectBoards(listOf(pc), {
            calls++
            connected()
            publish(board) {}
            throw LinkError("ACCESS_REVOKED")
        }) { loaded, failed ->
            assertTrue(loaded.isEmpty())
            assertEquals(BoardFault.ACCESS, failed.single().fault)
        }
        assertEquals(1, calls)
        try {
            collectBoards(listOf(pc), {
                publish(board) {}
                throw LoginRequired()
            }) { _, _ -> fail("must abort") }
            fail("login required")
        } catch (_: LoginRequired) { }
    }

    @Test fun distinguishTimeoutBeforeAndAfterHandshakeAndLabelOnlyActualCache() = runTest {
        var last = emptyList<BoardFailure>()
        collectBoards(listOf(pc, other), {
            if (it == other) connected()
            throw LinkError("TIMEOUT")
        }) { _, failures -> last = failures }
        assertEquals(listOf(BoardFault.CONNECT_TIMEOUT, BoardFault.LIST_TIMEOUT), last.map { it.fault })
        val summary = last.summary(listOf(board)).lines()
        assertTrue(summary.first().contains("显示上次同步的任务"))
        assertFalse(summary.last().contains("显示上次同步的任务"))
    }

    @Test fun terminalErrorsDoNotReconnectAndUnknownRemoteTextIsNeverShown() = runTest {
        for (code in listOf("VERSION_MISMATCH", "CHANNEL_NOT_ALLOWED", "DEVICE_OFFLINE",
                "REMOTE_DISABLED", "RATE_LIMITED", "PAYLOAD_TOO_LARGE", "UNKNOWN")) {
            var calls = 0
            collectBoards(listOf(pc), {
                calls++
                connected()
                throw LinkError(code, "synthetic-details")
            }) { _, failures ->
                assertFalse(failures.single().fault.retry)
                assertFalse(failures.summary(emptyList()).contains("synthetic-details"))
            }
            assertEquals(1, calls)
        }
    }
}
