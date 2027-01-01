package dev.armyja.cindylite.im

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GroupTopicsTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val room = id(600)
    private val self = id(700)
    private val peer = id(701)
    private val queries = ConcurrentLinkedQueue<String>()
    private val searchTerms = ConcurrentLinkedQueue<String>()
    private val threadRequests = ConcurrentLinkedQueue<JSONObject>()
    private val requests = AtomicInteger()
    @Volatile private var gateEnabled = false
    @Volatile private var failThreads = false
    @Volatile private var mineMode = "normal"
    @Volatile private var enterGate: CompletableDeferred<Unit>? = null
    @Volatile private var releaseGate: CompletableDeferred<Unit>? = null
    private val gateChecks = AtomicInteger()

    private fun row(n: Int, author: String = peer, text: String = "内容$n", name: String = "小林") =
        JSONObject().put("id", id(n)).put("seq", n.toString()).put("authorId", author)
            .put("conversationId", room).put("revision", 1).put("createdAt", "2026-01-01T00:00:00Z")
            .put("author", JSONObject().put("name", name).put("kind", "human"))
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private fun thread(root: JSONObject, latest: JSONObject? = null, replyCount: Int = 1,
                       lastReplyAt: String? = null): JSONObject = JSONObject().put("root", root)
        .put("latestReply", latest ?: JSONObject.NULL).put("replyCount", replyCount)
        .apply { if (lastReplyAt != null) put("lastReplyAt", lastReplyAt) }

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.incrementAndGet()
        val path = request.url.encodedPath
        if (path != "/v1/me") queries.add(request.url.encodedQuery.orEmpty())
        if (path == "/v1/conversations/$room/threads") {
            request.url.queryParameter("q")?.let(searchTerms::add)
            threadRequests.add(JSONObject()
                .put("scope", request.url.queryParameter("scope") ?: JSONObject.NULL)
                .put("q", request.url.queryParameter("q") ?: JSONObject.NULL)
                .put("before", request.url.queryParameter("before") ?: JSONObject.NULL)
                .put("limit", request.url.queryParameter("limit") ?: JSONObject.NULL))
        }
        var status = 200
        val result = when (path) {
            "/v1/me" -> JSONObject().put("actor", JSONObject().put("id", self).put("kind", "human"))
                .put("capabilities", JSONObject().put("groupThreadIndex", 1))
            "/v1/conversations/$room/threads" -> if (failThreads) {
                status = 500
                JSONObject().put("error", "failed")
            } else {
                val scope = request.url.queryParameter("scope") ?: "all"
                val q = request.url.queryParameter("q").orEmpty()
                val before = request.url.queryParameter("before")
                val mode = if (scope == "mine" && q.isEmpty() && before == null) mineMode else "normal"
                val one = when {
                    mode == "complete" -> thread(row(14, self, "只剩话题"), null, 1)
                    mode == "disjoint" -> thread(row(15, self, "全新话题"), null, 1)
                    q == "搜索" -> thread(row(30, self, "搜索结果"), null, 1)
                    scope == "mine" && before == "99" -> thread(row(11, self, "旧话题"), null, 2)
                    scope == "mine" -> thread(row(12, self, "我的话题"),
                        row(13, self, "我的回复").put("threadRootId", id(12)), 1)
                    before == "99" -> thread(row(21, peer, "全部旧话题"), null, 1)
                    else -> thread(row(22, peer, "全部话题"),
                        row(23, self, "回复").put("threadRootId", id(22)), 1)
                }
                val hasMore = mode == "disjoint" || (mode == "normal" && scope == "mine" && q.isEmpty() && before == null)
                JSONObject().put("threads", JSONArray().put(one)).put("hasMore", hasMore)
                    .apply { if (hasMore) put("nextBefore", if (mode == "disjoint") "88" else "99") }
            }
            else -> JSONObject()
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("mock")
            .body(result.toString().toResponseBody()).build()
    }.build()

    private fun api() = ChatApi(http, { "account" }) { refresh ->
        requests.incrementAndGet()
        if (gateEnabled && gateChecks.getAndIncrement() == 0) {
            enterGate?.complete(Unit)
            releaseGate?.await()
        }
        "token"
    }

    @Test fun threadRequestsUseMineDefaultServerQueryAndEncodedCursor() = runBlocking {
        val api = api()
        assertEquals(self, api.me())
        queries.clear()
        threadRequests.clear()
        requests.set(0)
        val mine = api.threads(room)
        assertEquals(1, threadRequests.size)
        val first = threadRequests.single()
        assertEquals("mine", first.getString("scope"))
        assertEquals("20", first.getString("limit"))
        assertTrue(first.isNull("q"))
        assertTrue(first.isNull("before"))
        assertEquals(id(12), mine.threads.single().root.id)
        assertEquals("99", mine.before)

        val all = api.threads(room, scope = ChatThreadScope.ALL, query = "设计 评审&x")
        val allQuery = threadRequests.last()
        assertEquals("all", allQuery.getString("scope"))
        assertEquals("20", allQuery.getString("limit"))
        assertEquals("设计 评审&x", allQuery.getString("q"))
        assertTrue(allQuery.isNull("before"))
        assertEquals("设计 评审&x", searchTerms.last())
        assertTrue(queries.last().contains("q=") && !queries.last().contains(" "))
        assertEquals(id(22), all.threads.single().root.id)
        assertEquals("全部话题", all.threads.single().root.text)

        val older = api.threads(room, before = "99")
        val olderQuery = threadRequests.last()
        assertEquals("mine", olderQuery.getString("scope"))
        assertEquals("99", olderQuery.getString("before"))
        assertEquals("20", olderQuery.getString("limit"))
        assertTrue(olderQuery.isNull("q"))
        assertEquals(id(11), older.threads.single().root.id)
        assertNull(older.before)

        assertTrue(runCatching { api.threads(room, query = "bad\u0001") }.isFailure)
        assertTrue(runCatching { api.threads(room, query = "x".repeat(201)) }.isFailure)
        assertTrue(runCatching { api.threads(room, before = "../bad") }.isFailure)
        assertEquals(3, threadRequests.size)
    }

    @Test fun pagesStartOnMineFilterSearchAndResetPaginationWhenScopeChanges() = runBlocking {
        val api = api()
        api.me()
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val pages = GroupPages(scope, api) { room }
            assertEquals(ChatThreadScope.MINE, pages.threadScope)
            pages.loadThreads(older = false)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.isEmpty()) delay(5) }
            val first = threadRequests.last()
            assertEquals("mine", first.getString("scope"))
            assertEquals("20", first.getString("limit"))
            assertTrue(first.isNull("before"))
            assertTrue(first.isNull("q"))
            assertEquals(listOf("我的话题"), pages.threads.map { it.root.text })
            assertTrue(pages.hasOlderThreads)
            pages.loadThreads(older = true)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.size < 2) delay(5) }
            val second = threadRequests.last()
            assertEquals("mine", second.getString("scope"))
            assertEquals("99", second.getString("before"))
            assertEquals("20", second.getString("limit"))
            assertEquals(listOf("我的话题", "旧话题"), pages.threads.map { it.root.text })
            assertFalse(pages.hasOlderThreads)

            pages.filterThreads(ChatThreadScope.ALL, " 搜索 ")
            delay(350)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.singleOrNull()?.root?.text != "搜索结果") delay(5) }
            val searched = threadRequests.last()
            assertEquals("all", searched.getString("scope"))
            assertEquals("搜索", searched.getString("q"))
            assertTrue(searched.isNull("before"))
            assertFalse(pages.hasOlderThreads)
            val count = threadRequests.size
            pages.loadThreads(older = true)
            assertEquals(count, threadRequests.size)

            pages.filterThreads(ChatThreadScope.ALL, "")
            delay(350)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.singleOrNull()?.root?.text != "全部话题") delay(5) }
            val allPage = threadRequests.last()
            assertEquals("all", allPage.getString("scope"))
            assertTrue(allPage.isNull("q"))
            assertTrue(allPage.isNull("before"))
            assertFalse(pages.hasOlderThreads)
            pages.dismissThreads()
            assertEquals(ChatThreadScope.MINE, pages.threadScope)
            assertEquals("", pages.threadQuery)
        } finally {
            scope.cancel()
        }
    }

    @Test fun staleScopeResponseCannotOverwriteANewScopeSelection() = runBlocking {
        val api = api()
        api.me()
        gateEnabled = true
        gateChecks.set(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        enterGate = entered
        releaseGate = release
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val pages = GroupPages(scope, api) { room }
            pages.loadThreads(older = false)
            withTimeout(3_000) { entered.await() }
            pages.filterThreads(ChatThreadScope.ALL, "")
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.singleOrNull()?.root?.text != "全部话题") delay(5) }
            release.complete(Unit)
            delay(150)
            assertEquals(listOf("全部话题"), pages.threads.map { it.root.text })
            assertEquals(ChatThreadScope.ALL, pages.threadScope)
            assertTrue(threadRequests.any { it.getString("scope") == "all" })
            val allRequest = threadRequests.last()
            assertEquals("all", allRequest.getString("scope"))
            assertTrue(allRequest.isNull("before"))
            assertFalse(pages.hasOlderThreads)
        } finally {
            release.complete(Unit)
            scope.cancel()
        }
    }

    @Test fun refreshMergesNewestPageKeepsOlderPagesCursorAndCurrentFilter() = runBlocking {
        val api = api()
        api.me()
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val pages = GroupPages(scope, api) { room }
            pages.loadThreads(older = false)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.isEmpty()) delay(5) }
            pages.loadThreads(older = true)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.size < 2) delay(5) }
            assertEquals(listOf("我的话题", "旧话题"), pages.threads.map { it.root.text })
            assertFalse(pages.hasOlderThreads)

            val count = threadRequests.size
            pages.refreshThreads()
            withTimeout(3_000) { while (threadRequests.size < count + 1 || pages.threadsRefreshing) delay(5) }
            val refreshRequest = threadRequests.last()
            assertEquals("mine", refreshRequest.getString("scope"))
            assertTrue(refreshRequest.isNull("before"))
            assertTrue(refreshRequest.isNull("q"))
            assertEquals(listOf("我的话题", "旧话题"), pages.threads.map { it.root.text })
            assertFalse(pages.hasOlderThreads)
            assertFalse(pages.threadsLoading)

            pages.filterThreads(ChatThreadScope.ALL, " 搜索 ")
            delay(350)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.singleOrNull()?.root?.text != "搜索结果") delay(5) }
            val searchCount = threadRequests.size
            pages.refreshThreads()
            withTimeout(3_000) { while (threadRequests.size < searchCount + 1 || pages.threadsRefreshing) delay(5) }
            val searched = threadRequests.last()
            assertEquals("all", searched.getString("scope"))
            assertEquals("搜索", searched.getString("q"))
            assertTrue(searched.isNull("before"))
            assertEquals(ChatThreadScope.ALL, pages.threadScope)
            assertEquals(" 搜索 ", pages.threadQuery)
            assertEquals(listOf("搜索结果"), pages.threads.map { it.root.text })
        } finally {
            scope.cancel()
        }
    }

    @Test fun refreshAuthoritativeCompletePageRemovesDeletedOrNoLongerMatchingRows() = runBlocking {
        val api = api()
        api.me()
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val pages = GroupPages(scope, api) { room }
            pages.loadThreads(older = false)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.isEmpty()) delay(5) }
            pages.loadThreads(older = true)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.size < 2) delay(5) }
            assertEquals(listOf("我的话题", "旧话题"), pages.threads.map { it.root.text })
            mineMode = "complete"
            pages.refreshThreads()
            withTimeout(3_000) { while (pages.threadsRefreshing) delay(5) }
            assertEquals(listOf("只剩话题"), pages.threads.map { it.root.text })
            assertFalse(pages.hasOlderThreads)
            assertFalse(pages.threadsLoading)
        } finally {
            mineMode = "normal"
            scope.cancel()
        }
    }

    @Test fun refreshFromCompleteToMoreDisjointPageKeepsCursorForTheGap() = runBlocking {
        val api = api()
        api.me()
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val pages = GroupPages(scope, api) { room }
            pages.loadThreads(older = false)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.isEmpty()) delay(5) }
            pages.loadThreads(older = true)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.size < 2) delay(5) }
            assertFalse(pages.hasOlderThreads)
            mineMode = "disjoint"
            pages.refreshThreads()
            withTimeout(3_000) { while (pages.threadsRefreshing) delay(5) }
            assertEquals(listOf("全新话题"), pages.threads.map { it.root.text })
            assertTrue(pages.hasOlderThreads)
        } finally {
            mineMode = "normal"
            scope.cancel()
        }
    }

    @Test fun refreshFailureKeepsRowsAndClearsOnExplicitRetry() = runBlocking {
        val api = api()
        api.me()
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val pages = GroupPages(scope, api) { room }
            pages.loadThreads(older = false)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.isEmpty()) delay(5) }
            val rows = pages.threads
            failThreads = true
            pages.refreshThreads()
            withTimeout(3_000) { while (pages.threadsRefreshing) delay(5) }
            assertNotNull(pages.threadsError)
            assertSame(rows, pages.threads)
            failThreads = false
            pages.refreshThreads()
            withTimeout(3_000) { while (pages.threadsRefreshing) delay(5) }
            assertNull(pages.threadsError)
            assertEquals(listOf("我的话题"), pages.threads.map { it.root.text })
            assertEquals("", pages.threadQuery)
        } finally {
            failThreads = false
            scope.cancel()
        }
    }

    @Test fun leavingPanelCancelsSilentRefreshWithoutDroppingRowsOrShowingError() = runBlocking {
        val api = api()
        api.me()
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val pages = GroupPages(scope, api) { room }
            pages.loadThreads(older = false)
            withTimeout(3_000) { while (pages.threadsLoading || pages.threads.isEmpty()) delay(5) }
            val rows = pages.threads
            gateEnabled = true
            gateChecks.set(0)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            enterGate = entered
            releaseGate = release
            pages.refreshThreads()
            withTimeout(3_000) { entered.await() }
            pages.threadsForeground(false)
            release.complete(Unit)
            delay(100)
            assertFalse(pages.threadsRefreshing)
            assertSame(rows, pages.threads)
            assertNull(pages.threadsError)
            pages.dismissThreads()
        } finally {
            releaseGate?.complete(Unit)
            scope.cancel()
        }
    }

    @Test fun backgroundStopCancelsSearchAndKeepsScopeForNextOpen() = runBlocking {
        val api = api()
        api.me()
        gateEnabled = true
        gateChecks.set(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        enterGate = entered
        releaseGate = release
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val pages = GroupPages(scope, api) { room }
            pages.filterThreads(ChatThreadScope.MINE, "搜索")
            withTimeout(3_000) { entered.await() }
            pages.stop()
            release.complete(Unit)
            delay(100)
            assertFalse(pages.threadsLoading)
            assertEquals(emptyList<String>(), pages.threads.map { it.root.text })
            pages.dismissThreads()
            assertEquals(ChatThreadScope.MINE, pages.threadScope)
            assertEquals("", pages.threadQuery)
        } finally {
            release.complete(Unit)
            scope.cancel()
        }
    }
}
