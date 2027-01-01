package dev.armyja.cindylite.ui

import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Task
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BoardSearchSessionTest {
    private val devices = List(5) { Computer("pc-$it", "Computer", "linux", true, true, false) }
    private fun hit(pc: Computer) = BoardSearchHit(pc, Task("task", "Title", null, "", "", 0, false, ""), "hi", null)

    @Test fun typingCancelsThePreviousQueryBeforeOpeningAnyLinks() = runTest {
        val session = BoardSearchSession { currentTime }
        val reads = mutableListOf<String>()
        val states = mutableListOf<BoardSearchState>()
        var job: Job? = null
        for (word in listOf("a", "ab", "abc", "abcd")) {
            job?.cancelAndJoin()
            job = launch {
                session.search(word, devices.take(1), { states += it }) { reads += word; listOf(hit(it)) }
            }
            advanceTimeBy(100)
        }
        assertTrue(reads.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf("abcd"), reads)
        assertFalse(states.single().pending)
    }

    @Test fun slowAndFailedHostsDoNotHoldBackResultsAndOnlyTwoQueriesRunAtOnce() = runTest {
        var count = 0
        var peak = 0
        val states = mutableListOf<BoardSearchState>()
        val job = launch {
            BoardSearchSession { currentTime }.search("hit", devices, { states += it }) { pc ->
                count++
                peak = maxOf(count, peak)
                try {
                    when (pc) {
                        devices[0] -> awaitCancellation()
                        devices[2] -> throw IOException()
                        else -> delay(40)
                    }
                    listOf(hit(pc))
                } finally { count-- }
            }
        }
        advanceTimeBy(400)
        assertEquals(devices[1], states.first().hits.single().computer)
        assertTrue(states.first().pending)
        job.join()
        assertEquals(2, peak)
        assertEquals(0, count)
        assertEquals(3, states.last().hits.size)
        assertFalse(states.last().pending)
        assertTrue(states.last().incomplete)
    }

    @Test fun cancellingAnActiveReadClosesTheLinkAndDropsLateResults() = runTest {
        var closed = false
        val session = BoardSearchSession { currentTime }
        val job = launch {
            session.search("abc", devices.take(1), { fail("late result") }) { pc ->
                try { awaitCancellation() } catch (_: CancellationException) { listOf(hit(pc)) }
                finally { closed = true }
            }
        }
        advanceTimeBy(500)
        job.cancelAndJoin()
        assertTrue(closed)
        var attempts = 0
        session.search("abc", devices.take(1), {}) { attempts++; emptyList() }
        assertEquals(1, attempts)
    }

    @Test fun returningFromChatCanOnlyRestoreResultsForTheSameScopeAndFilter() {
        val store = SearchStore()
        val scope = SearchScope("owner", true, null, devices)
        val session = BoardSearchSession { 0L }
        store.retain(scope, false, session)
        assertSame(session, store.find(scope, false))
        assertNull(store.find(scope.copy(owner = "other"), false))
        assertNull(store.find(scope.copy(encrypted = false), false))
        assertNull(store.find(scope.copy(desktops = devices.drop(1)), false))
        assertNull(store.find(scope, true))
        store.clear()
        assertNull(store.find(scope, false))
    }

    @Test fun successfulResultsAreShortLivedAndFailuresAreNotCached() = runTest {
        val session = BoardSearchSession { currentTime }
        var attempts = 0
        suspend fun run(term: String) = session.search(term, devices.take(1), {}) {
            attempts++
            if (attempts == 1) throw IOException()
            emptyList()
        }
        run("")
        run("x".repeat(513))
        run("word")
        run("word")
        run("word")
        assertEquals(2, attempts)
        advanceTimeBy(20_000)
        run("word")
        assertEquals(3, attempts)
        repeat(6) { run("word$it") }
        run("word")
        assertEquals(10, attempts)
    }
}
