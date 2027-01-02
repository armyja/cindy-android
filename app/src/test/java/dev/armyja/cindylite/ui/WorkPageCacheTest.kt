package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class WorkPageCacheTest {
    private val work = HistoryWork("session", "group", "call", "result", 1L, 2L, false, 1, "v1",
        null, null, emptyList(), null)
    private val row = Message("call", "tool_use", "", 1L,
        tool = ToolCall("call", "use", "Read", "example", result = ToolResult("result", "sample")))
    private val ready = WorkReader { _, _ -> WorkWindow(listOf(row)) }

    @Test fun reopeningHasRowsAndOutcomesImmediatelyAndDoesNotCallTheDevice() = runTest {
        val cache = WorkPageCache()
        val first = WorkPages(work, cache)
        first.load(ready)
        val again = WorkPages(work.copy(), cache)
        assertTrue(again.exhausted && again.hasRows)
        assertEquals("sample", again.entries.single().tool?.result?.text)
        assertSame(first.marks, again.marks)
        assertNull(again.entries.single().loadWork)
        again.load { _, _ -> error("Unexpected repeated fetch") }
        assertFalse(WorkPages(work, WorkPageCache()).hasRows)
    }

    @Test fun partialPrefixBindsANewContinuationAndNeverCachesAnError() = runTest {
        val cache = WorkPageCache()
        val first = WorkPages(work, cache)
        first.load { _, _ -> WorkWindow(listOf(row), "next", setOf("next")) }
        first.failure()
        val again = WorkPages(work, cache)
        assertTrue(again.hasRows && !again.failed && !again.exhausted)
        assertSame(again, again.entries.last().loadWork)
        assertNotSame(first.entries.last().loadWork, again.entries.last().loadWork)
        again.load { _, prefix ->
            assertEquals("next", prefix.after)
            assertEquals(listOf(row), prefix.rows)
            WorkWindow(prefix.rows)
        }
        assertTrue(WorkPages(work, cache).exhausted)
        val changed = work.copy(revision = "v2")
        val problem = WorkPages(changed, cache)
        assertTrue(runCatching { problem.load { _, _ -> throw IOException() } }.isFailure)
        assertNull(cache[changed])
    }

    @Test fun changingRevisionRangeOrParentNeverReusesThePreviousPreview() = runTest {
        val cache = WorkPageCache()
        WorkPages(work, cache).load(ready)
        val revision = work.copy(revision = "v2")
        for (other in listOf(revision, work.copy(parent = "child"), work.copy(lastId = "new"),
            work.copy(session = "other"), work.copy(liveIds = listOf("stream")))) {
            assertNull(cache[other])
        }
        WorkPages(revision, cache).load(ready)
        assertNull(cache[work])
        val unknown = work.copy(revision = "")
        WorkPages(unknown, cache).load(ready)
        assertNull(cache[unknown])
    }

    @Test fun evictionIsByRecencyAndOversizedWindowsDoNotDisplaceSmallOnes() = runTest {
        val cache = WorkPageCache(maxGroups = 2, maxChars = 512)
        val second = work.copy(key = "b")
        val third = work.copy(key = "c")
        for (item in listOf(work, second)) WorkPages(item, cache).load(ready)
        assertTrue(WorkPages(work, cache).hasRows)
        WorkPages(third, cache).load(ready)
        assertNull(cache[second])
        assertNotNull(cache[work])
        WorkPages(second, cache).load { _, _ ->
            WorkWindow(listOf(row.copy(tool = row.tool!!.copy(input = "x".repeat(600)))))
        }
        assertNull(cache[second])
        assertNotNull(cache[third])
    }

    @Test fun completedEmptyWindowDoesNotDisplayALoadingSlotAgain() = runTest {
        val cache = WorkPageCache()
        WorkPages(work, cache).load { _, _ -> WorkWindow() }
        val empty = WorkPages(work, cache)
        assertTrue(empty.exhausted)
        assertFalse(empty.hasRows)
        assertSame(empty, empty.entries.single().loadWork)
    }
}
