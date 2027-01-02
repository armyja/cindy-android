package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.ui.TimelineHistory
import dev.armyja.cindylite.ui.WorkPages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class HistoryViewTest : LocalizedTest() {
    private fun modern(read: suspend (String, JSONArray) -> Any?) = object : TaskRpc {
        override fun offersHistoryView() = true
        override suspend fun invoke(channel: String, args: JSONArray) = read(channel, args)
    }
    private fun row(id: String, role: String = "user", content: Any = id) = JSONObject()
        .put("id", id).put("role", role).put("clientId", "client-" + id).put("sessionId", "s")
        .put("content", content).put("createdAt", 10L)

    private fun use(id: String) = row(id, "tool_use", JSONObject().put("toolName", "Read")
        .put("input", JSONObject().put("path", "file"))).put("toolUseId", "use-" + id)
    private fun output(id: String) = row("result-" + id, "tool_result", "output " + id)
        .put("toolUseId", "use-" + id)
    private fun messages(vararg rows: JSONObject) = JSONObject().put("type", "messages")
        .put("messages", JSONArray(rows.toList()))
    private fun group() = JSONObject("""{"type":"work","key":"group","summary":{
        "key":"group","firstMessageId":"first","lastMessageId":"last","toolCount":560,"messageCount":1120,
        "startedAtMs":10,"endedAtMs":9320,"isStreaming":false,"revision":"base"}}""")
    private fun page(vararg items: JSONObject, more: String? = null) = JSONObject().put("version", 1)
        .put("items", JSONArray(items.toList())).put("hasMore", more != null)
        .put("nextCursor", more ?: JSONObject.NULL)
    private fun details(vararg rows: JSONObject, after: String? = null) = page(more = after)
        .put("messages", JSONArray(rows.toList()))

    @Test fun readsLogicalRowsInOrderAndKeepsTheServerCursorWithoutFetchingDetails() = runBlocking {
        val calls = mutableListOf<String>()
        val rpc = modern { channel, args ->
            calls += channel
            assertEquals("s", args.getString(0))
            val opts = args.getJSONObject(1)
            assertTrue(opts.getBoolean("lazyDetails") && opts.getBoolean("workLines"))
            assertFalse(opts.has("limit"))
            if (!opts.has("before")) {
                page(messages(row("question")), group(), messages(row("answer", "assistant")), more = "server-row")
            } else {
                assertEquals("server-row", opts.getString("before"))
                page(messages(row("prior")))
            }
        }
        val api = TaskApi(rpc)
        val first = api.history("s")
        assertEquals(listOf("question", "first", "answer"), first.messages.map { it.id })
        assertEquals(560, first.messages[1].work?.count)
        assertEquals(1120, first.messages[1].work?.messageCount)
        val parts = TimelineHistory(false).project(first.messages, emptySet())
        assertEquals(listOf("answer/0", "work/first", "question/0"), parts.map { it.key })
        assertEquals(9320L, parts[1].workEnd)
        val last = api.history("s", first.before)
        assertFalse(last.hasOlder)
        assertEquals("prior", last.messages.single().id)
        assertEquals(List(2) { "local-db:messages:view" }, calls)
    }

    @Test fun foldedImagesUseManagedOutputOnlyAndDoNotDuplicateTheAnswer() = runBlocking {
        val image = "cindy-media://blobs/" + "e".repeat(64) + ".png"
        val cmd = image.replace("ee", "ff")
        val item = group()
        item.getJSONObject("summary").put("images", JSONArray("""[{"kind":"image","url":"$image"},
            {"kind":"image","url":"$cmd","source":"command"},{"kind":"image","url":"https://example.invalid"}]"""))
        val rows = TaskApi(modern { _, _ -> page(item) }).history("s").messages
        assertEquals(listOf(image), rows.single().taskImages)
        val timeline = TimelineHistory(false)
        assertEquals(listOf(image), timeline.project(rows, emptySet()).single { it.role == "pictures" }.taskPictures)
        val answer = Message("answer", "assistant", "", 12, taskImages = listOf(image))
        assertEquals("answer", timeline.project(rows + answer, emptySet()).single { it.role == "pictures" }.pictureOwner)
    }

    @Test fun mixedFoldsPairSeparateResultsAndPreserveSubagentReferences() = runBlocking {
        val folded = group().put("children", JSONArray().put(messages(output("external"))).put(group()))
        val deferred = group().getJSONObject("summary").put("parentToolUseId", "parent")
            .put("firstMessageId", "stored").put("lastMessageId", "history-live:end")
            .put("firstStoredMessageId", "stored").put("lastStoredMessageId", "stored")
            .put("liveMessageIds", JSONArray().put("history-live:end")).put("key", "child")
        val rpc = modern { _, _ -> page(messages(use("external")), folded, messages(use("sub")).put("deferred", deferred)) }
        val rows = TaskApi(rpc).history("s").messages
        assertEquals("output external", rows.first().tool?.result?.text)
        assertEquals(listOf("external", "first", "sub", "stored"), rows.map { it.id })
        val ref = rows.last().work!!.reference()
        assertEquals("parent", ref.getString("parentToolUseId"))
        assertEquals("stored", ref.getString("lastStoredMessageId"))
        assertEquals("history-live:end", ref.getJSONArray("liveMessageIds").getString(0))
        assertFalse(ref.has("revision") || ref.has("toolCount"))
    }

    @Test fun detailPaginationMatchesCrossPageParallelCallsAndRetriesOnlyTheFailedCursor() = runBlocking {
        val calls = mutableListOf<String>()
        val rpc = modern { channel, args ->
            if (channel == "local-db:messages:view") page(group()) else {
                assertEquals("local-db:messages:work-details", channel)
                assertEquals("s", args.getString(0))
                val ref = args.getJSONObject(1)
                assertEquals("first", ref.getString("firstMessageId"))
                assertEquals("last", ref.getString("lastMessageId"))
                val opts = args.getJSONObject(2)
                calls += opts.optString("after", "")
                when (calls.size) {
                    1 -> details(use("first"), use("second"), after = "second")
                    2 -> throw LinkError("TIMEOUT")
                    else -> details(output("second"), output("first"), row("last", "thinking", "hidden"))
                }
            }
        }
        val work = TaskApi(rpc).history("s").messages.single().work!!
        val pages = WorkPages(work)
        val reader = WorkReader { ref, window -> rpc.workPage(ref, window) }
        assertTrue(calls.isEmpty())
        pages.load(reader)
        assertEquals(3, pages.entries.size)
        assertEquals("second", pages.cursor)
        assertTrue(runCatching { pages.load(reader) }.exceptionOrNull() is LinkError)
        assertEquals("second", pages.cursor)
        pages.load(reader)
        assertEquals(listOf("", "second", "second"), calls)
        assertEquals(listOf("output first", "output second"), pages.entries.map { it.tool?.result?.text })
        assertTrue(pages.exhausted)
    }

    @Test fun rejectsForeignRowsMalformedOrCyclicPagesAndUnexpectedVersion() = runBlocking {
        val work = TaskApi(modern { _, _ -> page(group()) }).history("s").messages.single().work!!
        val badRow = row("bad").put("sessionId", "other")
        for (bad in listOf(page(messages(badRow)), page(group()).put("version", 2),
            page(group()).put("hasMore", true), page(more = "cursor"), page(group(), group()),
            page(JSONObject().put("type", "unknown")))) {
            val result = runCatching { TaskApi(modern { _, _ -> bad }).history("s", "cursor") }
            assertTrue(result.exceptionOrNull() is IOException)
        }
        val window = WorkWindow(after = "middle", cursors = setOf("start", "middle"))
        for (bad in listOf(details(badRow), details(use("middle"), after = "middle"),
            details(use("start"), after = "start"), details(use("a"), after = "b"))) {
            val result = runCatching { modern { _, _ -> bad }.workPage(work, window) }
            assertTrue(result.exceptionOrNull() is IOException)
        }
    }

    @Test fun supportsExplicitFallbackButDoesNotDowngradeAuthTransientOrCancelledReads() = runBlocking {
        for (reason in listOf("CHANNEL_NOT_ALLOWED", "UNSUPPORTED_CAPABILITY", "PAYLOAD_TOO_LARGE")) {
            val calls = mutableListOf<String>()
            val api = TaskApi(modern { channel, args ->
                calls += channel
                assertEquals("row", args.getJSONObject(1).getString("before"))
                if (calls.size == 1) throw LinkError(reason)
                JSONArray().put(row("prior"))
            })
            assertEquals("prior", api.history("s", "row").messages.single().id)
            assertEquals(listOf("local-db:messages:view", "local-db:messages:list"), calls)
        }
        for (issue in listOf(LinkError("ACCESS_REVOKED"), LinkError("TIMEOUT"),
            LinkError("PERMISSION_DENIED"), CancellationException())) {
            var calls = 0
            val api = TaskApi(modern { _, _ -> calls++; throw issue })
            assertTrue(runCatching { api.history("s") }.isFailure)
            assertEquals(1, calls)
        }
    }

    @Test fun legacyPrefetchCountsCollapsedGroupsBoundsRequestsAndCanResumeFromTheFourthPage() = runBlocking {
        var calls = 0
        val api = TaskApi { channel, args ->
            assertEquals("local-db:messages:list", channel)
            val opts = args.getJSONObject(1)
            assertEquals(20, opts.getInt("limit"))
            assertEquals("r" + calls * 20, opts.getString("before"))
            calls++
            if (calls == 7) JSONArray().put(row("old")) else
                JSONArray(List(20) { use("r" + ((calls - 1) * 20 + it + 1)) })
        }
        val first = api.history("s", "r0")
        assertEquals(4, calls)
        assertEquals("r80", first.before)
        assertEquals(80, first.messages.size)
        assertEquals(1, TimelineHistory(false).project(first.messages, emptySet()).size)
        val more = api.history("s", first.before)
        assertFalse(more.hasOlder)
        assertEquals(7, calls)
        assertEquals("old", more.messages.first().id)
    }

    @Test fun legacyStopsWhenItHasEnoughRowsAndHandlesRawPageOverlap() = runBlocking {
        var requests = 0
        val api = TaskApi { _, _ ->
            requests++
            if (requests == 1) JSONArray().put(output("call").put("agentMeta", JSONObject().put("remoteRowsTrimmed", true)))
            else JSONArray(List(20) { if (it == 0) use("call") else row("msg" + it) })
        }
        val result = api.history("s", "r")
        assertEquals(2, requests)
        assertEquals("msg19", result.before)
        assertEquals("output call", result.messages.last().tool?.result?.text)
    }

    @Test fun aCycleBetweenBatchesStopsAndCanResumeAfterManualRetry() {
        val trail = HistoryCursorTrail()
        trail.advance("a", "b")
        trail.advance("b", "c")
        assertThrows(IOException::class.java) { trail.advance("c", "a") }
        trail.advance("c", "d")
        trail.clear()
        trail.advance("d", "a")
        trail.advance("a", null)
    }

    @Test fun patchesCanOnlyUpdateTheExactRunningRangeAndDoNotRefreshTheBoard() = runBlocking {
        val rows = TaskApi(modern { _, _ -> page(group()) }).history("s").messages
        val updated = group().apply { getJSONObject("summary").put("revision", "new").put("toolCount", 562) }
        val data = JSONObject().put("version", 1).put("sessionId", "s").put("baseRevision", "base").put("item", updated)
        val change = TaskPush.parse("maker:history-work-patch", data).single()
        assertTrue(change.historyOnly)
        val patch = requireNotNull(change.workPatch)
        val next = requireNotNull(rows.applyWorkPatch(patch))
        assertEquals(562, next.single().work?.count)
        assertSame(next, next.applyWorkPatch(patch))
        assertNull(rows.applyWorkPatch(WorkPatch("stale", patch.work)))
        assertNull(rows.applyWorkPatch(WorkPatch("base", patch.work.copy(session = "other"))))
        assertTrue(TaskPush.parse("maker:history-view-changed", data).single().historyOnly)
        assertTrue(TaskPush.parse("maker:history-view-changed", JSONObject()).isEmpty())
    }
}
