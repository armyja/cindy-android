package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.ui.WorkPageCache
import dev.armyja.cindylite.ui.WorkPages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkContinuationTest : LocalizedTest() {
    private val initial = HistoryWork("s", "g", "a", "out-a", 10, 20, true, 1,
        "v1", null, null, emptyList(), null, messageCount = 2)
    private val appended = initial.copy(revision = "v2", lastId = "b", end = 30, count = 2, messageCount = 3)
    private val finished = appended.copy(revision = "v3", lastId = "out-b", end = 40,
        streaming = false, messageCount = 4)
    private fun use(id: String) = JSONObject().put("sessionId", "s").put("id", id).put("role", "tool_use")
        .put("toolUseId", "use-$id").put("content", JSONObject().put("toolName", "Read"))
    private fun output(id: String, body: String = id) = JSONObject().put("sessionId", "s")
        .put("role", "tool_result").put("toolUseId", "use-$id").put("id", "out-$id").put("content", body)
    private fun page(vararg rows: JSONObject, more: Boolean = false) = JSONObject().put("version", 1)
        .put("messages", JSONArray(rows.toList())).put("hasMore", more)
        .put("nextCursor", if (more) rows.last().getString("id") else JSONObject.NULL)

    private val cursors = mutableListOf<String>()
    private fun reader(block: suspend (String) -> JSONObject): WorkReader {
        val rpc = TaskRpc { channel, args ->
            assertEquals("local-db:messages:work-details", channel)
            assertEquals("s", args.getString(0))
            assertEquals("g", args.getJSONObject(1).getString("key"))
            val cursor = args.getJSONObject(2).optString("after", "")
            cursors += cursor
            block(cursor)
        }
        return WorkReader { work, window -> rpc.workPage(work, window) }
    }
    private val start = reader { page(use("a"), output("a")) }

    @Test fun appendedCallsResumeAfterHiddenResultAndLateResultsUpdateInPlace() = runTest {
        val cache = WorkPageCache()
        val open = WorkPages(initial, cache)
        open.load(start)
        val first = open.entries.single()
        open.update(appended)
        assertEquals(first.key, open.entries.single().key)
        assertEquals(first.tool, open.entries.single().tool)
        assertSame(open, open.entries.single().loadWork)
        assertTrue(open.hasRows && !open.exhausted)
        open.load(reader { page(use("b")) })
        assertSame(first, open.entries.first())
        assertEquals(1, open.marks?.pending)
        val keys = open.entries.map { it.key }
        open.update(finished)
        assertEquals(keys, open.entries.map { it.key })
        open.load(reader { page(output("b")) })
        assertEquals(keys, open.entries.map { it.key })
        assertEquals(listOf("a", "b"), open.entries.map { it.tool?.result?.text })
        assertEquals(0, open.marks?.pending)
        assertTrue(open.exhausted)
        WorkPages(finished, cache).load { _, _ -> error("finished group must reopen from cache") }
        assertEquals(listOf("", "out-a", "b"), cursors)
    }

    @Test fun metadataDoesNotReloadAndSeveralAnnouncementsCoalesceDuringOneRead() = runTest {
        val open = WorkPages(initial)
        open.load(start)
        open.update(initial.copy(end = 21, streaming = false))
        open.load { _, _ -> error("timing-only change") }
        open.update(appended)
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = launch { open.load(reader {
            reading.complete(Unit)
            release.await()
            page(use("b"))
        }) }
        reading.await()
        open.update(appended.copy(end = 36))
        open.update(finished)
        assertEquals("a", open.entries.single().tool?.result?.text)
        release.complete(Unit)
        job.join()
        assertTrue(open.hasRows && !open.exhausted)
        open.load(reader { page(output("b")) })
        assertEquals(listOf("", "out-a", "b"), cursors)
        assertEquals("b", open.entries.last().tool?.result?.text)
    }

    @Test fun reopenGrowingGroupResumesPartialPageInsteadOfSkippingUnseenCalls() = runTest {
        val cache = WorkPageCache()
        WorkPages(initial, cache).load(reader { page(use("a"), more = true) })
        val open = WorkPages(finished, cache)
        assertTrue(open.hasRows)
        open.load(reader { page(output("a"), use("b"), output("b")) })
        assertEquals(listOf("", "a"), cursors)
        assertEquals(listOf("a", "b"), open.entries.map { it.tool?.result?.text })
    }

    @Test fun provisionalResultIsReplacedFromTheLastStoredAnchor() = runTest {
        val live = "history-live:out"
        val open = WorkPages(initial.copy(lastId = live, firstStored = "a", lastStored = "a", liveIds = listOf(live)))
        open.load(reader { page(use("a"), output("a", "provisional").put("id", live)) })
        assertEquals("provisional", open.entries.single().tool?.result?.text)
        open.update(initial.copy(revision = "stored"))
        open.load(reader { page(output("a", "confirmed")) })
        assertEquals(listOf("", "a"), cursors)
        assertEquals("confirmed", open.entries.single().tool?.result?.text)
    }

    @Test fun rewriteKeepsOldRowsUntilReplacementPagesCoverTheVisibleWindow() = runTest {
        val open = WorkPages(finished)
        open.load(reader { page(use("a"), output("a"), use("b"), output("b")) })
        open.update(finished.copy(revision = "corrected"))
        open.load(reader { page(use("a"), output("a", "changed"), more = true) })
        assertEquals(listOf("a", "b"), open.entries.map { it.tool?.result?.text })
        assertFalse(open.exhausted)
        open.load(reader { page(use("b"), output("b")) })
        assertEquals(listOf("changed", "b"), open.entries.map { it.tool?.result?.text })
        assertTrue(open.exhausted)
    }

    @Test fun rejectedAnchorOrMissingRowsRepairOnceWithNoBlankList() = runTest {
        for (rejected in listOf(true, false)) {
            cursors.clear()
            val open = WorkPages(initial)
            open.load(start)
            open.update(finished)
            open.load(reader { cursor ->
                assertTrue(open.hasRows)
                when {
                    cursor.isEmpty() -> page(use("a"), output("a"), use("b"), output("b"))
                    rejected -> throw LinkError("NOT_FOUND")
                    else -> page(output("b"))
                }
            })
            assertEquals(listOf("", "out-a", ""), cursors)
            assertEquals(2, open.entries.size)
            assertEquals("b", open.entries.last().tool?.result?.text)
        }
    }

    @Test fun cancellationTimeoutAndRevocationNeverRetryFromTheBeginning() = runTest {
        for (problem in listOf(LinkError("TIMEOUT"), LinkError("ACCESS_REVOKED"), CancellationException())) {
            cursors.clear()
            val open = WorkPages(initial)
            open.load(start)
            open.update(appended)
            val thrown = runCatching { open.load(reader { throw problem }) }.exceptionOrNull()
            if (problem is CancellationException) assertTrue(thrown is CancellationException)
            else assertSame(problem, thrown)
            assertEquals(listOf("", "out-a"), cursors)
            assertTrue(open.hasRows && !open.exhausted)
            open.failure()
            open.retry()
            open.load(reader { page(use("b")) })
            assertEquals("out-a", cursors.last())
            assertEquals(2, open.entries.size)
        }
    }

    @Test fun contentRevisionReusesDetailsDespiteUnrelatedOutlineChanges() = runTest {
        val cache = WorkPageCache()
        val old = initial.copy(contentRevision = "same", revision = "with-outline-1")
        WorkPages(old, cache).load(start)
        val next = old.copy(revision = "with-outline-2")
        val open = WorkPages(next, cache)
        assertTrue(open.exhausted && open.hasRows)
        open.load { _, _ -> error("unrelated edit") }
        open.update(next.copy(contentRevision = "different"))
        assertTrue(open.hasRows && !open.exhausted)
        assertEquals(listOf(""), cursors)
    }

    @Test fun legacyPairsAcrossTheBoundaryRequireExactAdjacency() = runTest {
        for (gap in listOf(false, true)) {
            val first = initial.copy(lastId = if (gap) "hidden" else "a", messageCount = if (gap) 2 else 1)
            val open = WorkPages(first)
            val use = use("a").put("toolUseId", JSONObject.NULL)
            val hidden = JSONObject().put("sessionId", "s").put("role", "thinking").put("id", "hidden")
            open.load(reader { if (gap) page(use, hidden) else page(use) })
            open.update(initial.copy(revision = "result", messageCount = if (gap) 3 else 2))
            open.load(reader { page(output("a").put("toolUseId", JSONObject.NULL)) })
            assertEquals(if (gap) null else "a", open.entries.single().tool?.result?.text)
        }
    }

    @Test fun aSupersededReferenceWaitsForTheActualPatchAndDoesNotShowRetry() = runTest {
        val open = WorkPages(initial)
        open.load(start)
        open.update(appended)
        open.load { _, _ -> throw WorkSuperseded() }
        assertTrue(open.hasRows && !open.failed && !open.canRead)
        open.load { _, _ -> error("Do not poll before a new summary") }
        open.update(finished)
        open.load(reader { page(use("b"), output("b")) })
        assertEquals(listOf("", "out-a"), cursors)
        assertTrue(open.exhausted && !open.failed)
    }

    @Test fun onlyAnInFlightListMayCompleteAcrossAnAppend() {
        assertTrue(initial.acceptsRead(initial, list = false, completed = false))
        assertTrue(appended.acceptsRead(initial, list = true, completed = true))
        assertFalse(appended.acceptsRead(initial, list = false, completed = true))
        assertFalse(appended.copy(parent = "other").acceptsRead(initial, list = true, completed = true))
        assertFalse(appended.copy(session = "other").acceptsRead(initial, list = true, completed = true))
        assertThrows(WorkSuperseded::class.java) { appended.acceptsRead(initial, list = true, completed = false) }
        assertThrows(WorkSuperseded::class.java) { initial.acceptsRead(appended, list = true, completed = true) }
    }

    @Test fun unrelatedSessionsParentsAndReplacedRangesDoNotAdoptACursor() = runTest {
        val cache = WorkPageCache()
        val open = WorkPages(initial, cache)
        open.load(start)
        for (other in listOf(appended.copy(session = "other"), appended.copy(parent = "nested"),
            appended.copy(firstId = "other"), appended.copy(key = "other"))) {
            assertTrue(runCatching { open.update(other) }.exceptionOrNull() is IllegalArgumentException)
            assertFalse(WorkPages(other, cache).hasRows)
        }
        for (replacement in listOf(appended.copy(messageCount = 2), appended.copy(revision = ""),
            appended.copy(count = 0), appended.copy(revision = initial.revision))) {
            assertNull(open.progress!!.resume(replacement).after)
        }
    }
}
