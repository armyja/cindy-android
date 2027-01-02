package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.WorkReader
import dev.armyja.cindylite.tasks.applyWorkPatch
import dev.armyja.cindylite.tasks.viewPage
import dev.armyja.cindylite.tasks.workPage
import dev.armyja.cindylite.tasks.workPatch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HistoryWorkTimingTest : LocalizedTest() {
    private val session = "session-28"

    private fun workSummaryJson(
        key: String,
        firstId: String,
        lastId: String,
        startedAtMs: Long,
        endedAtMs: Long?,
        isStreaming: Boolean,
        hasRunningTools: Boolean = false,
        toolCount: Int = 2,
        messageCount: Int = 3,
        revision: String,
        contentRevision: String = "content-$key"
    ): JSONObject = JSONObject()
        .put("sessionId", session)
        .put("key", key)
        .put("firstMessageId", firstId)
        .put("lastMessageId", lastId)
        .put("startedAtMs", startedAtMs)
        .put("endedAtMs", endedAtMs ?: JSONObject.NULL)
        .put("isStreaming", isStreaming)
        .put("hasRunningTools", hasRunningTools)
        .put("toolCount", toolCount)
        .put("messageCount", messageCount)
        .put("revision", revision)
        .put("contentRevision", contentRevision)
        .put("firstStoredMessageId", JSONObject.NULL)
        .put("lastStoredMessageId", JSONObject.NULL)
        .put("parentToolUseId", JSONObject.NULL)
        .put("liveMessageIds", JSONArray())

    private fun workItem(summary: JSONObject): JSONObject = JSONObject()
        .put("type", "work")
        .put("key", summary.getString("key"))
        .put("children", JSONObject.NULL)
        .put("summary", summary)

    private fun viewPageJson(vararg items: JSONObject): JSONObject = JSONObject()
        .put("version", 1)
        .put("hasMore", false)
        .put("nextCursor", JSONObject.NULL)
        .put("items", JSONArray(items.toList()))

    private fun patchJson(baseRevision: String, summary: JSONObject): JSONObject = JSONObject()
        .put("version", 1)
        .put("baseRevision", baseRevision)
        .put("item", workItem(summary))

    private fun useJson(id: String, useId: String, at: Long): JSONObject = JSONObject()
        .put("sessionId", session)
        .put("id", id)
        .put("role", "tool_use")
        .put("toolUseId", useId)
        .put("createdAt", at)
        .put("content", JSONObject().put("toolName", "Bash"))

    private fun resultJson(id: String, useId: String, at: Long, body: String = "done"): JSONObject = JSONObject()
        .put("sessionId", session)
        .put("id", id)
        .put("role", "tool_result")
        .put("toolUseId", useId)
        .put("createdAt", at)
        .put("content", body)

    private fun detailsPage(vararg rows: JSONObject): JSONObject = JSONObject()
        .put("version", 1)
        .put("hasMore", false)
        .put("nextCursor", JSONObject.NULL)
        .put("messages", JSONArray(rows.toList()))

    private fun projectHistory(messages: List<Message>): List<Part> =
        historyParts(messages, emptySet(), messages.map { buildList { addParts(it) } })

    private fun rpcReturning(body: JSONObject): TaskRpc = TaskRpc { channel, _ ->
        assertEquals("local-db:messages:work-details", channel)
        body
    }

    @Test fun adjacentBatchesOnlyTimeTheActiveStreamingBatch() = runTest {
        val batch1Summary = workSummaryJson(
            key = "work-1", firstId = "b1-u1", lastId = "b1-u2",
            startedAtMs = 1_000L, endedAtMs = 69_000L,
            isStreaming = false, hasRunningTools = true, revision = "b1-r1"
        )
        val batch2Summary = workSummaryJson(
            key = "work-2", firstId = "b2-u1", lastId = "b2-u1",
            startedAtMs = 70_000L, endedAtMs = 100_000L,
            isStreaming = true, hasRunningTools = false, toolCount = 1, messageCount = 1, revision = "b2-r1"
        )
        val page = TaskRpc { _, _ -> error("viewPage must not issue RPCs") }
            .viewPage(session, viewPageJson(workItem(batch1Summary), workItem(batch2Summary)), before = null)

        val parts = projectHistory(page.messages)
        val first = parts.single { it.key == "work/b1-u1" }
        val second = parts.single { it.key == "work/b2-u1" }

        assertFalse(requireNotNull(first.work).streaming)
        assertTrue(requireNotNull(first.work).hasRunningTools)
        assertTrue(requireNotNull(first.work).showRunningInDetails)
        assertTrue(requireNotNull(second.work).streaming)
        assertFalse(requireNotNull(second.work).hasRunningTools)

        val firstActive = workSummaryActive(running = true, work = first.work, atTail = first.atTail, noLiveStream = true)
        val secondActive = workSummaryActive(running = true, work = second.work, atTail = second.atTail, noLiveStream = true)
        assertFalse(firstActive)
        assertTrue(secondActive)

        assertEquals(WorkSummaryClock.FIXED, workSummaryClock(first.createdAt, first.workEnd, firstActive))
        assertEquals("已工作 · 1分08秒", workSummaryStaticLabel(first.createdAt, first.workEnd))
        assertEquals(WorkSummaryClock.LIVE, workSummaryClock(second.createdAt, second.workEnd, secondActive))

        // When live assistant text is streaming, the actively streaming work group keeps its clock.
        assertTrue(workSummaryActive(running = true, work = second.work, atTail = second.atTail, noLiveStream = false))
        // When the session is no longer running, neither batch runs a stopwatch.
        assertFalse(workSummaryActive(running = false, work = second.work, atTail = second.atTail, noLiveStream = true))
        assertEquals(WorkSummaryClock.FIXED, workSummaryClock(second.createdAt, second.workEnd, active = false))
        assertEquals("已工作 · 30秒", workSummaryStaticLabel(second.createdAt, second.workEnd))
    }

    @Test fun missingOrInvalidEndTimeNeverStartsStopwatch() = runTest {
        val noEnd = workSummaryJson(
            key = "work-no-end", firstId = "n1", lastId = "n2",
            startedAtMs = 5_000L, endedAtMs = null,
            isStreaming = false, hasRunningTools = true, revision = "r1"
        )
        val zeroEnd = workSummaryJson(
            key = "work-zero-end", firstId = "z1", lastId = "z2",
            startedAtMs = 5_000L, endedAtMs = 0L,
            isStreaming = false, hasRunningTools = true, revision = "r1"
        )
        val reversedEnd = workSummaryJson(
            key = "work-reversed-end", firstId = "v1", lastId = "v2",
            startedAtMs = 9_000L, endedAtMs = 4_000L,
            isStreaming = false, hasRunningTools = false, revision = "r1"
        )
        val noStart = workSummaryJson(
            key = "work-no-start", firstId = "s1", lastId = "s2",
            startedAtMs = 0L, endedAtMs = 10_000L,
            isStreaming = true, hasRunningTools = false, revision = "r1"
        )
        val page = TaskRpc { _, _ -> error("unexpected") }
            .viewPage(session, viewPageJson(workItem(noEnd), workItem(zeroEnd), workItem(reversedEnd), workItem(noStart)), before = null)
        val parts = projectHistory(page.messages)

        for (key in listOf("work/n1", "work/z1", "work/v1")) {
            val row = parts.single { it.key == key }
            val active = workSummaryActive(running = true, work = row.work, atTail = row.atTail, noLiveStream = true)
            assertFalse(active)
            assertEquals(WorkSummaryClock.NONE, workSummaryClock(row.createdAt, row.workEnd, active))
            assertEquals("工作记录", workSummaryStaticLabel(row.createdAt, row.workEnd))
        }
        val activeNoStart = parts.single { it.key == "work/s1" }
        assertTrue(workSummaryActive(running = true, work = activeNoStart.work, atTail = false, noLiveStream = true))
        assertEquals(WorkSummaryClock.LIVE_NO_START, workSummaryClock(activeNoStart.createdAt, activeNoStart.workEnd, active = true))
    }

    @Test fun unsettledBackgroundToolStaysActiveOnlyInDetailsAndClearsOnPatch() = runTest {
        val cache = WorkPageCache()
        val initialSummary = workSummaryJson(
            key = "work-bg", firstId = "u1", lastId = "u2",
            startedAtMs = 1_000L, endedAtMs = 69_000L,
            isStreaming = true, hasRunningTools = false, revision = "r1", contentRevision = "c1"
        )
        val initialMessages = TaskRpc { _, _ -> error("unexpected") }
            .viewPage(session, viewPageJson(workItem(initialSummary)), before = null).messages
        val initialWork = requireNotNull(initialMessages.single().work)

        val pages = WorkPages(initialWork, cache)
        val rpc = rpcReturning(detailsPage(
            useJson("u1", "call-1", 1_000L),
            resultJson("res-1", "call-1", 2_000L),
            useJson("u2", "call-2", 3_000L)
        ))
        pages.load(WorkReader { work, window -> rpc.workPage(work, window) })
        val settledRow = pages.entries[0]
        val bgRow = pages.entries[1]
        assertTrue(toolEntryActive(running = true, row = bgRow, noLiveStream = true))
        assertFalse(toolEntryActive(running = true, row = settledRow, noLiveStream = true))

        // Batch 1 finishes while its background tool is still unsettled:
        // header switches to fixed duration; details keep the unsettled tool active
        // even when a later segment is streaming live text (noLiveStream = false).
        val bgPatch = requireNotNull(
            patchJson(
                "r1",
                workSummaryJson(
                    key = "work-bg", firstId = "u1", lastId = "u2",
                    startedAtMs = 1_000L, endedAtMs = 69_000L,
                    isStreaming = false, hasRunningTools = true, revision = "r2", contentRevision = "c1"
                )
            ).workPatch(session)
        )
        val afterBgMessages = requireNotNull(initialMessages.applyWorkPatch(bgPatch))
        val afterBgWork = requireNotNull(afterBgMessages.single().work)
        val afterBgActive = workSummaryActive(running = true, work = afterBgWork, atTail = false, noLiveStream = false)
        assertFalse(afterBgActive)
        assertEquals(WorkSummaryClock.FIXED, workSummaryClock(afterBgWork.start, afterBgWork.end, afterBgActive))
        assertEquals("已工作 · 1分08秒", workSummaryStaticLabel(afterBgWork.start, afterBgWork.end))

        pages.update(afterBgWork)
        assertSame(settledRow, pages.entries[0])
        assertSame(bgRow, pages.entries[1])
        assertTrue(toolEntryActive(running = true, row = pages.entries[1], noLiveStream = false))
        assertFalse(toolEntryActive(running = false, row = pages.entries[1], noLiveStream = true))
        assertTrue(pages.exhausted)

        // Patch clears hasRunningTools without changing contentRevision:
        // no refetch needed, unsettled tool immediately stops showing as running,
        // and settled tool keeps its cached instance.
        val settledPatch = requireNotNull(
            patchJson(
                "r2",
                workSummaryJson(
                    key = "work-bg", firstId = "u1", lastId = "u2",
                    startedAtMs = 1_000L, endedAtMs = 69_000L,
                    isStreaming = false, hasRunningTools = false, revision = "r3", contentRevision = "c1"
                )
            ).workPatch(session)
        )
        val finalMessages = requireNotNull(afterBgMessages.applyWorkPatch(settledPatch))
        val finalWork = requireNotNull(finalMessages.single().work)
        pages.update(finalWork)
        assertSame(settledRow, pages.entries[0])
        assertFalse(pages.entries[1].atTail)
        assertFalse(toolEntryActive(running = true, row = pages.entries[1], noLiveStream = true))
        assertTrue(pages.exhausted)
        pages.load { _, _ -> error("running-flag clear must not refetch unchanged details") }

        // Reopening from cache under the cleared summary reconciles atTail immediately.
        val reopened = WorkPages(finalWork, cache)
        assertTrue(reopened.exhausted && reopened.hasRows)
        assertFalse(reopened.entries[1].atTail)
        assertFalse(toolEntryActive(running = true, row = reopened.entries[1], noLiveStream = true))

        // Cold-loading an already completed batch with hasRunningTools=true
        // keeps the header fixed while marking unsettled tools active in details.
        val coldWork = afterBgWork.copy(revision = "r2-cold", contentRevision = "c2-cold")
        val coldPages = WorkPages(coldWork, WorkPageCache())
        coldPages.load(WorkReader { work, window -> rpc.workPage(work, window) })
        assertFalse(workSummaryActive(running = true, work = coldWork, atTail = false, noLiveStream = false))
        assertEquals(WorkSummaryClock.FIXED, workSummaryClock(coldWork.start, coldWork.end, active = false))
        assertFalse(toolEntryActive(running = true, row = coldPages.entries[0], noLiveStream = false))
        assertTrue(toolEntryActive(running = true, row = coldPages.entries[1], noLiveStream = false))
    }

    @Test fun finishPatchOnSecondBatchSwitchesHeaderToFixedDuration() = runTest {
        val batch1 = workSummaryJson(
            key = "work-1", firstId = "a1", lastId = "a2",
            startedAtMs = 1_000L, endedAtMs = 69_000L,
            isStreaming = false, hasRunningTools = true, revision = "b1-r1"
        )
        val batch2 = workSummaryJson(
            key = "work-2", firstId = "b1", lastId = "b2",
            startedAtMs = 2_000L, endedAtMs = 140_000L,
            isStreaming = true, hasRunningTools = false, revision = "b2-r1"
        )
        val initial = TaskRpc { _, _ -> error("unexpected") }
            .viewPage(session, viewPageJson(workItem(batch1), workItem(batch2)), before = null).messages

        val finishBatch2 = requireNotNull(
            patchJson(
                "b2-r1",
                workSummaryJson(
                    key = "work-2", firstId = "b1", lastId = "b2",
                    startedAtMs = 2_000L, endedAtMs = 140_000L,
                    isStreaming = false, hasRunningTools = false, revision = "b2-r2"
                )
            ).workPatch(session)
        )
        val clearBatch1 = requireNotNull(
            patchJson(
                "b1-r1",
                workSummaryJson(
                    key = "work-1", firstId = "a1", lastId = "a2",
                    startedAtMs = 1_000L, endedAtMs = 69_000L,
                    isStreaming = false, hasRunningTools = false, revision = "b1-r2"
                )
            ).workPatch(session)
        )
        val finished = requireNotNull(requireNotNull(initial.applyWorkPatch(finishBatch2)).applyWorkPatch(clearBatch1))
        val parts = projectHistory(finished)
        val first = parts.single { it.key == "work/a1" }
        val second = parts.single { it.key == "work/b1" }

        assertFalse(workSummaryActive(running = true, work = first.work, atTail = first.atTail, noLiveStream = true))
        assertFalse(workSummaryActive(running = true, work = second.work, atTail = second.atTail, noLiveStream = true))
        assertEquals("已工作 · 1分08秒", workSummaryStaticLabel(first.createdAt, first.workEnd))
        assertEquals("已工作 · 2分18秒", workSummaryStaticLabel(second.createdAt, second.workEnd))
    }

    @Test fun legacyRawToolFallbackPreservesTailAndLiveStreamRules() {
        val call1 = dev.armyja.cindylite.tasks.ToolCall("t1", "u1", "Read", "{}")
        val call2 = dev.armyja.cindylite.tasks.ToolCall("t2", "u2", "Bash", "{}")
        val result1 = dev.armyja.cindylite.tasks.ToolResult("r1", "ok", createdAt = 10_000L)
        val messages = listOf(
            Message("t1", "system", "", 1_000L, tool = call1.copy(result = result1)),
            Message("a1", "assistant", "between", 12_000L),
            Message("t2", "system", "", 20_000L, tool = call2)
        )
        val parts = projectHistory(messages)
        val openParts = historyParts(messages, setOf("tools/t2"), messages.map { buildList { addParts(it) } })
        val firstHeader = parts.single { it.key == "tools/t1" }
        val secondHeader = parts.single { it.key == "tools/t2" }
        val secondTool = openParts.single { it.key == "t2/0" }

        assertFalse(workSummaryActive(running = true, work = null, atTail = firstHeader.atTail, noLiveStream = true))
        assertTrue(workSummaryActive(running = true, work = null, atTail = secondHeader.atTail, noLiveStream = true))
        assertFalse(workSummaryActive(running = true, work = null, atTail = secondHeader.atTail, noLiveStream = false))
        assertEquals("已工作 · 9秒", workSummaryStaticLabel(firstHeader.createdAt, firstHeader.workEnd))

        assertTrue(toolEntryActive(running = true, row = secondTool, noLiveStream = true))
        assertFalse(toolEntryActive(running = true, row = secondTool, noLiveStream = false))
        assertFalse(toolEntryActive(running = false, row = secondTool, noLiveStream = true))
    }

    @Test fun staleOutOfOrderWorkPatchIsRejected() = runTest {
        val summary = workSummaryJson(
            key = "work-1", firstId = "a1", lastId = "a2",
            startedAtMs = 1_000L, endedAtMs = 69_000L,
            isStreaming = false, hasRunningTools = true, revision = "r2"
        )
        val current = TaskRpc { _, _ -> error("unexpected") }
            .viewPage(session, viewPageJson(workItem(summary)), before = null).messages
        val stalePatch = requireNotNull(
            patchJson(
                "r1",
                workSummaryJson(
                    key = "work-1", firstId = "a1", lastId = "a2",
                    startedAtMs = 1_000L, endedAtMs = 80_000L,
                    isStreaming = true, hasRunningTools = false, revision = "r3"
                )
            ).workPatch(session)
        )
        assertNull(current.applyWorkPatch(stalePatch))
    }
}
