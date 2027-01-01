package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BoardRefreshTest : LocalizedTest() {
    private val pc = Computer("demo", "Desktop", "linux", online = true, enabled = true, busy = false)
    private val other = pc.copy(id = "other", name = "Second")
    private val task = Task("work", "Demo", null, "codex", "model", 1L, false, "")
    private val board = BoardSnapshot(pc, listOf(task), emptyList(), inboxUnavailable = true)

    @Test fun tabChangesReuseRecentBoardsButRecheckStaleUnreadResults() {
        val window = BoardRefreshWindow()
        assertFalse(window.expired(100_000))
        window.finished(100_000, false)
        window.finished(159_000, true)
        assertFalse(window.expired(159_999))
        assertTrue(window.expired(160_000))
        window.finished(160_000, false)
        assertFalse(window.expired(160_010))
    }

    @Test fun parallelTimeoutKeepsOnlyVisibleCachedAlertsAndRunsAndHonorsNewPrivateRooms() = runTest {
        val before = listOf(task, task.copy(id = "private"), task.copy(id = "gone"))
        val previous = board.copy(tasks = before,
            attention = before.map { Attention(it.id, "", "completed", "v:1") },
            unreadRuns = before.associate { it.id to UnreadRuns(listOf("run-${it.id}")) })
        val api = WorkspaceApi { channel, _ ->
            when (channel) {
                "maker:list-active", "maker:schedule:list-sidebar-index-runs" -> awaitCancellation()
                "maker:remote-resources:list" -> JSONObject("""{"collectionId":"teammates","items":[
                    {"ref":{"id":"bot","collectionId":"teammates","kind":"bot"},"display":{"title":"Buddy"},
                     "links":[{"rel":"conversation","target":{"kind":"session","sessionId":"private"}}]}
                ]}""")
                "maker:bot-delegations:list" -> JSONObject("""{"ok":true,"delegations":[]}""")
                else -> fail("unexpected request $channel")
            }
        }
        val after = api.enrichBoard(pc, before.take(2), emptyList(), previous) {}
        assertEquals(2_500L, testScheduler.currentTime)
        assertTrue(after.inboxUnavailable)
        assertEquals(listOf(task), after.tasks)
        assertEquals(listOf(previous.attention.first()), after.attention)
        assertEquals(mapOf(task.id to UnreadRuns(listOf("run-work"))), after.unreadRuns)
        assertEquals(1, after.pendingCount())
    }

    @Test fun optionalIndexFailureDoesNotOverwriteFreshActivityOrResurrectReadResults() = runBlocking {
        val previous = board.copy(attention = listOf(Attention(task.id, "", "completed", "v:1")),
            unreadRuns = mapOf(task.id to UnreadRuns(listOf("run"))))
        var indexAvailable = false
        val api = WorkspaceApi { channel, _ ->
            when (channel) {
                "maker:list-active" -> JSONArray()
                "maker:schedule:list-sidebar-index-runs" -> {
                    if (!indexAvailable) throw LinkError("CHANNEL_NOT_ALLOWED")
                    JSONObject().put("runs", JSONArray())
                }
                "maker:remote-resources:list" -> JSONObject("""{"collectionId":"teammates","items":[]}""")
                else -> fail("unexpected request $channel")
            }
        }
        val partial = api.enrichBoard(pc, board.tasks, emptyList(), previous) {}
        assertFalse(partial.inboxUnavailable)
        assertTrue(partial.attention.isEmpty())
        assertEquals(previous.unreadRuns, partial.unreadRuns)
        assertEquals(1, partial.pendingCount())
        indexAvailable = true
        val current = api.enrichBoard(pc, board.tasks, emptyList(), partial) {}
        assertTrue(current.unreadRuns.isEmpty())
        assertEquals(0, current.pendingCount())
    }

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
