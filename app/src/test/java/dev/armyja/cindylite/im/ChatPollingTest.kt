package dev.armyja.cindylite.im

import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatPollingTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val room = id(201)
    private val target = ConversationTarget(group = ChatGroup(room, "Group", 0, false, "", false))
    private val limits = ConcurrentLinkedQueue<Int>()
    private val routes = ConcurrentLinkedQueue<String>()
    private val threadRequests = ConcurrentLinkedQueue<String>()
    @Volatile private var count = 100
    @Volatile private var threadReply = "T0"
    @Volatile private var hidden = false
    @Volatile private var cleared = false
    @Volatile private var gate: CompletableDeferred<Unit>? = null

    private fun line(n: Int) = JSONObject().put("id", id(n)).put("seq", n.toString())
        .put("authorId", id(200)).put("createdAt", "2026-01-01T00:00:00Z")
        .put("author", JSONObject().put("kind", "human").put("name", "A"))
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "M$n")))

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        routes.add(request.url.encodedPath)
        val reply = when (request.url.encodedPath) {
            "/v1/me" -> JSONObject().put("actor", JSONObject().put("id", id(200)).put("kind", "human"))
                .put("capabilities", JSONObject().put("groupThreadIndex", 1))
            "/v1/conversations/$room/threads" -> {
                threadRequests.add(request.url.encodedQuery.orEmpty())
                val root = line(500).apply {
                    put("conversationId", room).put("revision", 1)
                    put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "Topic")))
                }
                val latest = line(501).apply {
                    put("conversationId", room).put("revision", 1).put("threadRootId", id(500))
                    put("content", JSONArray().put(JSONObject().put("type", "text").put("text", threadReply)))
                }
                JSONObject().put("threads", JSONArray().put(JSONObject()
                    .put("root", root).put("latestReply", latest).put("replyCount", 1)
                    .put("lastReplyAt", "2026-01-01T00:00:00Z"))).put("hasMore", false)
            }
            "/v1/conversations/$room/messages" -> if (request.method == "POST") line(++count) else {
                val limit = request.url.queryParameter("limit")!!.toInt()
                limits.add(limit)
                val start = request.url.queryParameter("before")?.toInt()?.minus(1) ?: count
                JSONArray().apply {
                    for (i in start downTo (start - limit + 1).coerceAtLeast(1))
                        put(line(i).apply { if (hidden && i == count) put("deleted", true) })
                }
            }
            "/v1/conversations" -> if (request.method == "POST") JSONObject().put("id", room) else JSONArray()
            "/v1/actors" -> JSONArray()
            "/v1/preferences" -> if (cleared) JSONArray().put(JSONObject().put("key", CLEAR_KEY)
                .put("value", JSONObject().put("clearedAtMs", 1800000000000L))) else JSONArray()
            else -> JSONObject()
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("mock")
            .body(reply.toString().toResponseBody()).build()
    }.build()
    private val api = ChatApi(http, { "account" }) { gate?.await(); "fake" }

    // Keep virtual time still while the HTTP interceptor and the IO dispatcher finish.
    private suspend fun TestScope.settle(state: Conversations, advance: Long = 0) {
        if (advance > 0) testScheduler.advanceTimeBy(advance)
        testScheduler.runCurrent()
        while (state.historyBusy || state.sending || state.rosterLoading ||
            state.threadsLoading || state.threadsRefreshing) yield()
        assertNull(state.error)
    }

    @Test fun idleChecksStaySmallAndBurstAfterAnIdlePeriodIsReconciledInOrder() = runTest {
        val state = Conversations(backgroundScope, api)
        state.open(target)
        settle(state)
        val original = state.messages
        val cursor = state.cursor
        repeat(5) { settle(state, 6000) }
        assertEquals(listOf(100, 100, 8, 8, 8, 8), limits.toList())
        assertSame(original, state.messages)
        assertEquals(cursor, state.cursor)
        settle(state, 6000)
        assertEquals(6, limits.size)
        settle(state, 6000)
        assertEquals(100, limits.last())
        count = 117
        settle(state, 12000)
        assertEquals(listOf(8, 100), limits.toList().takeLast(2))
        assertEquals((1..117).map { "M$it" }, state.messages.map { it.text })
        assertEquals(cursor, state.cursor)
        settle(state, 6000)
        hidden = true
        settle(state, 6000)
        assertEquals("M116", state.messages.last().text)
        assertEquals(listOf(8, 100), limits.toList().takeLast(2))
        state.clear()
    }

    @Test fun groupTopicsFollowExistingPollOnlyWhileOpenAndRefreshOnChangesAndResume() = runTest {
        val state = Conversations(backgroundScope, api)
        try {
            state.open(target)
            settle(state)
            settle(state, 6000)
            assertEquals(0, threadRequests.size)

            state.loadThreads()
            settle(state)
            assertEquals(1, threadRequests.size)
            assertEquals("T0", state.threads.single().latestReply?.text)

            count = 117
            threadReply = "T1"
            settle(state, 6000)
            assertEquals(2, threadRequests.size)
            assertEquals("T1", state.threads.single().latestReply?.text)

            val same = state.threads
            settle(state, 6000)
            assertEquals(3, threadRequests.size)
            assertSame(same, state.threads)

            state.foreground(false)
            settle(state, 120000)
            assertEquals(3, threadRequests.size)
            state.foreground(true)
            settle(state)
            assertEquals(4, threadRequests.size)

            state.dismissThreads(room)
            settle(state, 6000)
            settle(state, 6000)
            assertEquals(4, threadRequests.size)
        } finally {
            state.clear()
        }
    }

    @Test fun aBuddyClearIsHonoredBeforeSamplingAndSurvivesReopening() = runTest {
        val state = Conversations(backgroundScope, api)
        val buddy = ConversationTarget(actor = CompanionActor(id(202), "external", "Buddy", "desktop"))
        state.open(buddy)
        settle(state)
        settle(state, 6000)
        assertTrue(state.messages.isNotEmpty())
        cleared = true
        settle(state, 6000)
        assertTrue(state.messages.isEmpty())
        assertFalse(state.hasOlder)
        assertEquals(3, routes.count { it == "/v1/preferences" })
        assertEquals(listOf(100, 100, 100), limits.toList())
        state.open(buddy)
        assertTrue(state.messages.isEmpty())
        state.clear()
    }

    @Test fun backgroundStopsAutomaticReadsAndResumeRefreshesOnlyOnce() = runTest {
        val state = Conversations(backgroundScope, api)
        state.open(target)
        settle(state)
        gate = CompletableDeferred()
        testScheduler.advanceTimeBy(6000)
        testScheduler.runCurrent()
        assertTrue(state.historyBusy)
        state.foreground(false)
        gate!!.complete(Unit)
        settle(state, 120000)
        assertEquals(1, limits.size)
        assertFalse(state.historyBusy)
        state.foreground(true)
        state.foreground(true)
        settle(state)
        assertEquals(listOf(100, 100), limits.toList())
        state.clear()
    }

    @Test fun sendingCanFinishInBackgroundWithoutStartingAnotherHistoryRead() = runTest {
        val state = Conversations(backgroundScope, api)
        state.open(target)
        settle(state)
        state.draft = "Sent"
        state.send()
        state.foreground(false)
        settle(state)
        assertEquals("", state.draft)
        assertEquals("M101", state.messages.last().text)
        assertEquals(1, limits.size)
        state.foreground(true)
        settle(state)
        assertEquals(2, limits.size)
        assertEquals(1, state.messages.count { it.text == "M101" })
        state.clear()
    }

    @Test fun interruptedRosterResumesOnlyOnThePeoplePage() = runTest {
        val state = Conversations(backgroundScope, api)
        gate = CompletableDeferred()
        state.refreshRoster()
        testScheduler.runCurrent()
        state.rosterForeground(false, false)
        gate!!.complete(Unit)
        state.refreshRoster()
        state.rosterForeground(true, false)
        settle(state)
        assertTrue(routes.isEmpty())
        state.rosterForeground(true, true)
        settle(state)
        state.rosterForeground(true, true)
        settle(state)
        assertEquals(1, routes.count { it == "/v1/actors" })
        state.clear()
    }
}
