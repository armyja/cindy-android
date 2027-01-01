package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BoardSnapshotTest {
    private val a = Computer("a", "Mac", "darwin", online = true, enabled = true, busy = false)
    private val b = Computer("b", "PC", "win32", online = true, enabled = true, busy = true)
    private val c = Computer("c", "Linux", "linux", online = true, enabled = true, busy = false)
    private val task = Task("same-id", "测试", null, "codex", "model", 1L, false, "")
    private val waiting = Attention(task.id, "请确认", "needs-interaction")

    private fun board(pc: Computer) = BoardSnapshot(pc, listOf(task), emptyList())

    @Test fun cachedScopesShareSnapshotsWithoutCrossingComputerBoundaries() {
        val original = listOf(board(a), board(b))
        val single = board(b).copy(tasks = listOf(task.copy(title = "仅更新第二台")))
        val merged = mergeBoards(listOf(a, b, c), original, listOf(single))
        assertSame(original[0], merged[0])
        assertSame(single, merged[1])
        assertEquals("测试", merged[0].tasks.single().title)
        assertEquals("仅更新第二台", merged[1].tasks.single().title)
        val empty = single.copy(tasks = emptyList())
        assertEquals(listOf(original[0], empty), mergeBoards(listOf(a, b), merged, listOf(empty)))
    }

    @Test fun restoredSnapshotsRequireCurrentAuthorizationAndFreshComputerInfo() {
        val archive = listOf(a, b, c).map { board(it.copy(online = false, enabled = false)) }
        val renamed = a.copy(name = "新名称")
        assertEquals(listOf(board(renamed)), mergeBoards(listOf(renamed, b.copy(enabled = false),
            c.copy(online = false)), archive))
        assertTrue(mergeBoards(listOf(b.copy(platform = "android")), archive).isEmpty())
        assertTrue(mergeBoards(emptyList(), archive).isEmpty())
    }

    @Test fun oneSerialReadPerEligibleComputerWithSeparateTaskNamespaces() = runTest {
        val changes = mutableListOf<List<BoardSnapshot>>()
        val reads = mutableListOf<String>()
        val targets = listOf(a.copy(online = false), a, a.copy(name = "duplicate"),
            c.copy(enabled = false), c.copy(id = " "), b) +
            listOf(" Android ", "iOS", "HarmonyOS", "harmony", "iPadOS").map { a.copy(id = it, platform = it) }
        collectBoards(targets, { pc ->
            assertEquals(reads.size, changes.size)
            reads.add(pc.id)
            delay(50)
            if (pc == a) BoardSnapshot(a, listOf(task), listOf(waiting)) else board(pc)
        }) { snapshots, failed ->
            assertTrue(failed.isEmpty())
            changes.add(snapshots)
        }
        assertEquals(listOf("a", "b"), reads)
        assertEquals(listOf(1, 2), changes.map { it.size })
        assertEquals(listOf(a, b), changes.last().map { it.computer })
        assertEquals(listOf(task.id, task.id), changes.last().map { it.tasks.single().id })
        assertEquals(listOf(1, 0), changes.last().map { it.pendingCount() })
    }

    @Test fun pendingCountRequiresARealTaskAndDeduplicatesWithinEachComputer() {
        val input = task.copy(needsInput = true)
        val snapshot = BoardSnapshot(a, listOf(input, input, task.copy(id = "done"), task.copy(id = "info")),
            listOf(waiting, waiting.copy(kind = "error"), Attention("missing", "出错", "error"),
                Attention("done", "完成", "completed"), Attention("info", "提示", "notice")))
        assertEquals(2, snapshot.pendingCount())
        assertEquals(4, listOf(snapshot, snapshot.copy(computer = b)).sumOf { it.pendingCount() })
        assertEquals(0, snapshot.copy(tasks = emptyList()).pendingCount())
        assertEquals(1, snapshot.copy(inboxUnavailable = true, attention = emptyList()).pendingCount())
        assertEquals(2, snapshot.copy(tasks = listOf(input, task.copy(id = "missing"))).pendingCount())
    }

    @Test fun partialResultSurvivesReadFailureAndMismatchedDevice() = runTest {
        val results = mutableListOf<List<BoardSnapshot>>()
        val failures = mutableListOf<List<Computer>>()
        collectBoards(listOf(a, b, c), { pc ->
            when (pc) {
                a -> board(a.copy(name = "old")).copy(inboxUnavailable = true)
                b -> throw IOException("unavailable")
                else -> board(b)
            }
        }) { snapshots, failed ->
            results.add(snapshots)
            failures.add(failed.map { it.computer })
        }
        assertEquals(listOf(emptyList(), listOf(b), listOf(b, c)), failures)
        assertEquals(listOf(a, a, a), results.map { it.single().computer })
        assertTrue(results.last().single().inboxUnavailable)
    }

    @Test fun eachReadHasItsOwnDeadlineAndLaterComputersStillLoad() = runTest {
        val reads = mutableListOf<Computer>()
        var latest: List<BoardSnapshot> = emptyList()
        var failed: List<Computer> = emptyList()
        collectBoards(listOf(a, b, c), { pc ->
            reads.add(pc)
            when (pc) {
                a -> awaitCancellation()
                b -> withTimeout(100L) { delay(200L) }
                else -> delay(11_999L)
            }
            board(pc)
        }) { boards, errors -> latest = boards; failed = errors.map { it.computer } }
        assertEquals(listOf(a, b, c, a, b), reads)
        assertEquals(listOf(a, b), failed)
        assertEquals(c, latest.single().computer)
        assertEquals(62_699L, testScheduler.currentTime)
    }

    @Test fun cancelledReadCannotPublishLateResultsOrAdvance() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reads = mutableListOf<Computer>()
        val job = launch {
            collectBoards(listOf(a, b), { pc ->
                reads.add(pc)
                entered.complete(Unit)
                try { awaitCancellation() } catch (_: CancellationException) { board(pc) }
            }) { _, _ -> fail("published after cancellation") }
        }
        entered.await()
        job.cancelAndJoin()
        assertEquals(listOf(a), reads)
    }

    @Test fun externalTimeoutCancelsTheWholeCollection() = runTest {
        val reads = mutableListOf<Computer>()
        val result = withTimeoutOrNull(200L) {
            collectBoards(listOf(a, b), { pc ->
                reads.add(pc)
                awaitCancellation()
            }) { _, _ -> fail("published after external timeout") }
        }
        assertNull(result)
        assertEquals(listOf(a), reads)
    }

    @Test fun loginAndCancellationExceptionsPropagateImmediately() = runTest {
        for (failure in listOf(LoginRequired(), CancellationException("stop"))) {
            var reads = 0
            val actual = try {
                collectBoards(listOf(a, b), { reads++; throw failure }) { _, _ -> fail("unexpected update") }
                null
            } catch (error: Exception) {
                error
            }
            assertEquals(failure.javaClass, actual?.javaClass)
            assertEquals(1, reads)
        }
    }

    @Test fun emptyRosterClearsOldResults() = runTest {
        var calls = 0
        collectBoards(listOf(a.copy(online = false)), { error("offline") }) { boards, failed ->
            calls++
            assertTrue(boards.isEmpty() && failed.isEmpty())
        }
        assertEquals(1, calls)
    }
}
