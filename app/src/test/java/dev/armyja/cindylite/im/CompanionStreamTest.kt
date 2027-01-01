package dev.armyja.cindylite.im

import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Push
import dev.armyja.cindylite.net.SessionInbox
import dev.armyja.cindylite.tasks.HostTurn
import dev.armyja.cindylite.tasks.TaskChange
import dev.armyja.cindylite.tasks.TaskRpc
import kotlinx.coroutines.awaitCancellation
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
import java.math.BigInteger
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CompanionStreamTest : LocalizedTest() {
    private fun id(i: Int) = UUID(0, i.toLong()).toString()
    private val actor = CompanionActor(id(2), "luna", "Luna", "host")
    private val target = ConversationTarget(actor)
    private val room = id(3)
    private val reads = AtomicInteger()
    @Volatile private var owner = "owner"
    @Volatile private var status = 200
    @Volatile private var reply: String? = null
    @Volatile private var cleared = false

    private fun row(seq: Int, text: String, mine: Boolean) = JSONObject()
        .put("id", id(10 + seq)).put("seq", seq.toString()).put("authorId", if (mine) id(1) else actor.id)
        .put("conversationId", room).put("revision", 1).put("createdAt", "2026-01-02T00:00:00Z")
        .put("author", JSONObject().put("kind", if (mine) "human" else "bot").put("name", "Test"))
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val body = when (path) {
            "/v1/me" -> JSONObject().put("actor", JSONObject().put("id", id(1)).put("kind", "human"))
            "/v1/conversations" -> JSONObject().put("id", room)
            "/v1/preferences" -> if (cleared) JSONArray().put(JSONObject().put("key", CLEAR_KEY)
                .put("value", JSONObject().put("clearedAtMs", 1800000000000L))) else JSONArray()
            "/v1/conversations/$room/messages" -> {
                reads.incrementAndGet()
                if (status == 0) throw java.io.IOException("fixture offline")
                JSONArray().apply {
                    reply?.let { put(row(2, it, false)) }
                    put(row(1, "hello", true))
                }
            }
            else -> error("Unexpected cloud request")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (path.endsWith("/messages")) status else 200).message("fixture")
            .body(body.toString().toResponseBody()).build()
    }.build()
    private val api = ChatApi(http, { owner }) { "fixture" }
    private var inbox = SessionInbox()
    private val topics = mutableListOf<String>()
    private var onSubscribe: () -> Unit = {}
    private var members = JSONArray().put(member())

    private fun member(bot: String = "luna", session: String = "main") = JSONObject()
        .put("ref", JSONObject().put("id", bot).put("kind", "bot").put("collectionId", "teammates"))
        .put("display", JSONObject().put("title", "Luna"))
        .put("links", JSONArray().put(link("following", "other")).put(link("conversation", session)))

    private fun link(rel: String, session: String) = JSONObject().put("rel", rel)
        .put("target", JSONObject().put("kind", "session").put("sessionId", session))

    private val rpc = TaskRpc { method, args ->
        when (method) {
            "maker:remote-resources:list" -> JSONObject().put("collectionId", "teammates").put("items", members)
            "device-link:subscribe", "device-link:unsubscribe" -> {
                val topic = args.getJSONObject(0).getJSONArray("topics").getString(0)
                topics += method.substringAfter(':') + " " + topic
                if (method == "device-link:subscribe") onSubscribe()
                JSONObject().put("ok", true)
            }
            else -> error("Unexpected desktop request")
        }
    }

    private fun event(text: String, session: String = "main", full: Boolean = false, final: Boolean = false) =
        JSONObject().put("sessionId", session).put("event", JSONObject().put("type", "text")
            .put("data", JSONObject().put("text", text).put("isFullText", full).put("isFinal", final)))

    private fun TestScope.newRoom() = Conversations(backgroundScope, api).apply {
        companionSource = { partner, receive ->
            streamCompanion(partner, "host", rpc, inbox, { true }, receive)
        }
        open(this@CompanionStreamTest.target)
    }

    private suspend fun TestScope.settle(state: Conversations, millis: Long = 0) {
        testScheduler.advanceTimeBy(millis)
        testScheduler.runCurrent()
        while (state.historyBusy || state.sending) yield()
        testScheduler.runCurrent()
    }

    @Test fun stayInRoomDuringSnapshotDeltasAndLaggingCloudCommit() = runTest {
        onSubscribe = { assertTrue(inbox.route(Push("maker:session-sync", event("hel", full = true)))) }
        val state = newRoom()
        settle(state)
        assertTrue(state.ready)
        assertEquals(listOf("subscribe session:main"), topics)
        settle(state, 48)
        assertEquals("hel", state.live)
        assertTrue(state.running)
        assertFalse(inbox.route(Push("maker:event", event("wrong", "other"))))
        val events = JSONArray().put(event("lo ")).put(event("bad", "other")).put(event("world"))
        inbox.route(Push("maker:event:batch", JSONObject().put("sessionId", "main").put("events", events)))
        settle(state, 48)
        assertEquals("hello world", state.live)
        assertEquals(1, reads.get())
        inbox.route(Push("maker:event", event("hello world!", final = true)))
        settle(state, 48)
        assertFalse(state.running)
        assertEquals("hello world!", state.live)
        settle(state, 350)
        assertEquals(2, reads.get())
        assertEquals("hello world!", state.live)
        reply = "hello world!"
        settle(state, 1200)
        assertEquals("", state.live)
        assertEquals(listOf("hello", reply), state.messages.map { it.text })
        assertEquals(3, reads.get())
        state.close()
        testScheduler.runCurrent()
        assertEquals("unsubscribe session:main", topics.last())
        assertFalse(inbox.route(Push("maker:event", event("late"))))
    }

    @Test fun leavingOrBackgroundingStopsTheStreamAndResumeResubscribesOnce() = runTest {
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("partial")))
        settle(state, 48)
        assertEquals("partial", state.live)
        state.foreground(false)
        settle(state, 65_000)
        assertFalse(state.running)
        assertEquals("", state.live)
        assertEquals(1, reads.get())
        assertEquals(listOf("subscribe session:main", "unsubscribe session:main"), topics)
        state.foreground(true)
        state.foreground(true)
        settle(state)
        assertEquals(2, reads.get())
        assertEquals(3, topics.size)
        state.close()
    }

    @Test fun droppedLinkResubscribesWithoutReopeningOrAppendingToAnOldPrefix() = runTest {
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("old")))
        settle(state, 48)
        inbox.close()
        inbox = SessionInbox()
        onSubscribe = { inbox.route(Push("maker:session-sync", event("restored", full = true))) }
        settle(state, 1548)
        assertEquals(2, topics.size)
        assertEquals("restored", state.live)
        assertEquals(2, reads.get())
        state.close()
    }

    @Test fun transientHistoryFailureKeepsRowsAndAutomaticallyFindsANewCloudReply() = runTest {
        val state = newRoom()
        settle(state)
        status = 503
        settle(state, 6000)
        assertTrue(state.ready)
        assertEquals("hello", state.messages.single().text)
        assertNull(state.error)
        status = 200
        reply = "received after interruption"
        settle(state, 2000)
        assertEquals(reply, state.messages.last().text)
        assertEquals(3, reads.get())
        state.close()
    }

    @Test fun socketFailureWhileIdleDoesNotStopHistoryRefreshAndRetriesBackOff() = runTest {
        val state = newRoom()
        settle(state)
        status = 0
        settle(state, 6000)
        settle(state, 2000)
        assertNull(state.error)
        assertEquals(3, reads.get())
        settle(state, 3999)
        assertEquals(3, reads.get())
        status = 200
        reply = "online again"
        settle(state, 1)
        assertEquals(reply, state.messages.last().text)
        assertEquals(4, reads.get())
        state.close()
    }

    @Test fun firstHistoryFailureAlsoRecoversButPermissionLossStopsEverything() = runTest {
        status = 503
        val state = newRoom()
        settle(state)
        assertFalse(state.ready)
        assertTrue(topics.isEmpty())
        status = 200
        settle(state, 2000)
        assertTrue(state.ready)
        assertNull(state.error)
        assertEquals(1, topics.size)
        status = 403
        settle(state, 6000)
        assertFalse(state.ready)
        assertTrue(state.messages.isEmpty())
        assertEquals("unsubscribe session:main", topics.last())
        settle(state, 65_000)
        assertEquals(3, reads.get())
        state.close()
    }

    @Test fun ambiguousMappingsAndWrongHostNeverSubscribe() = runTest {
        suspend fun probe(host: String = "host", allowed: Boolean = true) {
            streamCompanion(actor, host, rpc, inbox, { allowed }) { fail() }
        }
        probe("another")
        probe(allowed = false)
        members = JSONArray().put(member("other"))
        probe()
        members = JSONArray().put(member()).put(member("other"))
        probe()
        members = JSONArray().put(member()).put(member(session = "duplicate"))
        probe()
        members = JSONArray().put(member().apply { getJSONArray("links").put(link("conversation", "extra")) })
        probe()
        assertTrue(topics.isEmpty())
    }

    @Test fun oldVisitOwnerChangeAndGroupNeverReceiveACompanionPush() = runTest {
        val state = Conversations(backgroundScope, api)
        val callbacks = mutableListOf<(List<TaskChange>) -> Unit>()
        state.companionSource = { _, sink -> callbacks += sink; awaitCancellation() }
        state.open(target)
        settle(state)
        val change = listOf(TaskChange("main", refresh = false, running = true, text = "tip"))
        state.open(target)
        settle(state)
        callbacks.first()(change)
        assertEquals("", state.live)
        callbacks.last()(change)
        assertEquals("tip", state.live)
        state.open(ConversationTarget(group = ChatGroup(room, "Group", 0, false, "", false)))
        settle(state)
        callbacks.last()(change)
        assertEquals("", state.live)
        assertEquals(2, callbacks.size)
        state.open(target)
        settle(state)
        owner = "changed"
        callbacks.last()(change)
        assertEquals("", state.live)
        state.close()
    }

    @Test fun alreadySyncedFinalIsNotDuplicated() = runTest {
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("next")))
        settle(state, 48)
        reply = "next response"
        settle(state, 6000)
        assertEquals("", state.live)
        inbox.route(Push("maker:event", event(" response")))
        settle(state, 48)
        assertEquals("", state.live)
        inbox.route(Push("maker:event", event("next response", final = true)))
        settle(state, 48)
        assertEquals("", state.live)
        assertEquals(reply, state.messages.last().text)
        state.close()
    }

    @Test fun finalReplayIsNotDuplicatedButAnIdenticalNewStreamIsNotErasedByOldHistory() = runTest {
        reply = "same"
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("same", final = true)))
        settle(state, 48)
        assertEquals("", state.live)
        inbox.route(Push("maker:event", event("same")))
        settle(state, 48)
        inbox.route(Push("maker:event", event("same", final = true)))
        settle(state, 48)
        assertEquals("same", state.live)
        settle(state, 350)
        assertEquals("same", state.live)
        status = 403
        settle(state, 1200)
        assertEquals("", state.live)
        assertTrue(state.messages.isEmpty())
        state.close()
    }

    @Test fun onlyNewerTextFromThisPartnerReplacesPreviewEvenWhenFollowedByAnotherMessage() {
        val feed = CompanionStream()
        val floor = BigInteger.valueOf(Long.MAX_VALUE)
        val value = "答案"
        val full = TaskChange("main", text = value)
        feed.accept(listOf(full), floor.toString())
        fun line(offset: Int, body: String, who: String, mine: Boolean = false) = ChatLine(
            id(offset), (floor + offset.toBigInteger()).toString(), who, "name", "bot", body, 1L, mine)
        val wrong = listOf(line(0, value, actor.id), line(1, value, "other"), line(2, value, actor.id, true))
        repeat(10) { feed.reconcile(wrong, actor.id) }
        assertEquals(value, feed.text)
        assertNull(feed.nextCheckMillis)
        feed.reconcile(wrong + line(3, "  答案  ", actor.id) + line(4, "extra", actor.id), actor.id)
        assertEquals("", feed.text)
    }

    @Test fun oldHistoryPageAfterHandoffCannotMakeTheDeliveredReplyDisappear() = runTest {
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("visible", final = true)))
        settle(state, 48)
        reply = "visible"
        settle(state, 350)
        assertEquals("", state.live)
        assertEquals("visible", state.messages.last().text)
        reply = null
        settle(state, 6000)
        assertEquals("visible", state.messages.last().text)
        cleared = true
        settle(state, 6000)
        assertTrue(state.messages.isEmpty())
        state.close()
    }

    @Test fun oldTurnOrShorterRunningSnapshotCannotRewindAnActiveStream() = runTest {
        fun marked(value: String, turn: Int, final: Boolean = false) =
            event(value, full = true, final = final).apply {
                getJSONObject("event").put("hostTurn", JSONObject().put("runtime", "host").put("seq", turn))
            }
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", marked("abc", 2)))
        settle(state, 48)
        inbox.route(Push("maker:event", marked("old", 1, final = true)))
        settle(state, 48)
        assertEquals("abc", state.live)
        inbox.route(Push("maker:session-sync", marked("a", 2)))
        settle(state, 48)
        assertEquals("abc", state.live)
        inbox.route(Push("maker:event", marked("updated", 2, final = true)))
        settle(state, 48)
        assertEquals("updated", state.live)
        inbox.route(Push("maker:event", marked("new", 3)))
        settle(state, 48)
        assertEquals("new", state.live)
        state.close()
    }

    @Test fun finalAndActivityInTheSameBatchLeaveNoBlankFrameOrExtraRead() = runTest {
        val state = newRoom()
        settle(state)
        val events = JSONArray().put(event("看")).put(event("看完了", final = true))
            .put(JSONObject().put("sessionId", "main").put("event", JSONObject()
                .put("type", "status").put("data", JSONObject().put("isRunning", true))))
        inbox.route(Push("maker:event:batch", JSONObject().put("sessionId", "main").put("events", events)))
        settle(state, 48)
        assertEquals("看完了", state.live)
        assertEquals(1, reads.get())
        state.foreground(false)
        settle(state, 30_000)
        assertEquals(1, reads.get())
        assertEquals("", state.live)
        state.close()
    }

    @Test fun statusAfterFinalCannotEraseTheReplyBeforeCloudDelivery() = runTest {
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("先看", full = true)))
        settle(state, 48)
        assertEquals("先看", state.live)
        inbox.route(Push("maker:event", event("先看这里", final = true)))
        settle(state, 48)
        inbox.route(Push("local-db:sessions:activity",
            JSONObject().put("sessionId", "main").put("phase", "running")))
        settle(state)
        assertEquals("先看这里", state.live)
        assertTrue(state.running)
        reply = "先看这里"
        settle(state, 350)
        assertEquals("", state.live)
        assertEquals(listOf("hello", reply), state.messages.map { it.text })
        state.close()
    }

    @Test fun slowPublishOutlivesFastReadsAndThenReplacesExactlyOnePreview() = runTest {
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("delayed", final = true)))
        settle(state, 48)
        for (ms in listOf(350L, 1200L, 3500L, 6000L, 6000L)) {
            settle(state, ms)
            assertEquals("delayed", state.live)
        }
        assertEquals(6, reads.get())
        reply = "delayed"
        settle(state, 6000)
        assertEquals("", state.live)
        assertEquals(listOf("hello", reply), state.messages.map { it.text })
        state.close()
    }

    @Test fun unrelatedOrShorterCloudMessageDoesNotConsumeTheFullReply() = runTest {
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("完整的回复", final = true)))
        settle(state, 48)
        reply = "正在查找"
        settle(state, 350)
        assertEquals("完整的回复", state.live)
        reply = "完整"
        settle(state, 1200)
        assertEquals("完整的回复", state.live)
        reply = "完整的回复"
        settle(state, 3500)
        assertEquals("", state.live)
        assertEquals(listOf("hello", reply), state.messages.map { it.text })
        state.close()
    }

    @Test fun clearedRoomInvalidatesUncommittedTextAndIgnoresLateFrames() = runTest {
        val state = newRoom()
        settle(state)
        inbox.route(Push("maker:event", event("old")))
        settle(state, 48)
        cleared = true
        settle(state, 6000)
        assertTrue(state.messages.isEmpty())
        assertEquals("", state.live)
        assertFalse(state.running)
        state.close()
    }

    @Test fun replacementIdsOldTurnsAndHugeBurstsStayBounded() {
        val feed = CompanionStream()
        fun post(id: String, text: String, turn: Long) = feed.accept(listOf(
            TaskChange("main", false, true, text, append = true, messageId = id,
                hostTurn = HostTurn("host", turn))), "5")
        post("one", "start", 3)
        post("one", "ignored", 2)
        assertEquals("start", feed.text)
        post("two", "new", 4)
        assertEquals("new", feed.text)
        post("two", "z".repeat(120_000), 4)
        assertEquals(100_000, feed.text.length)
        feed.reset()
        assertEquals("", feed.text)
    }
}
