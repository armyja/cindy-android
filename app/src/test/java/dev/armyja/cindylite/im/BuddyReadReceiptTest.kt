package dev.armyja.cindylite.im

import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Buddy
import dev.armyja.cindylite.tasks.BuddyReadCache
import dev.armyja.cindylite.auth.SessionVault
import dev.armyja.cindylite.tasks.BuddyUnread
import dev.armyja.cindylite.tasks.CloudPartner
import dev.armyja.cindylite.tasks.buildBuddyRoster
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BuddyReadReceiptTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val self = id(1)
    private val peer = id(2)
    private val room = id(3)
    private val times = listOf(
        "2026-01-03T09:00:00Z", "2026-01-03T09:00:01Z", "2026-01-03T09:00:02Z"
    )
    private fun message(seq: Int, author: String, kind: String, text: String) = JSONObject()
        .put("id", id(100 + seq)).put("seq", seq.toString()).put("authorId", author)
        .put("conversationId", room).put("revision", 1).put("createdAt", times[seq - 1])
        .put("author", JSONObject().put("id", author).put("kind", kind).put("name", if (kind == "bot") "小安" else "我"))
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private val initialRows = listOf(
        message(2, peer, "bot", "伙伴新消息"),
        message(1, self, "human", "之前消息")
    )
    @Volatile private var rows = initialRows
    @Volatile private var snapshotReadSeq = 1
    @Volatile private var snapshotHasReads = true
    @Volatile private var account = "account"
    @Volatile private var failRead = false
    @Volatile private var readGate: CountDownLatch? = null
    @Volatile private var readEntered: CompletableDeferred<Unit>? = null
    private val snapshotCalls = AtomicInteger()
    private val readCalls = AtomicInteger()
    private val readFinished = AtomicInteger()
    private val readSeqs = ConcurrentLinkedQueue<String>()

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val body = request.body?.let { data -> JSONObject(Buffer().apply { data.writeTo(this) }.readUtf8()) }
        val currentRows = rows
        var status = 200
        val reply = when {
            path == "/v1/me" -> JSONObject().put("actor", JSONObject().put("id", self).put("kind", "human"))
            path == "/v1/actors" -> JSONArray().put(JSONObject().put("id", peer).put("kind", "bot")
                .put("externalId", "writer").put("name", "小安").put("homeDeviceId", "mac"))
            path == "/v1/conversations" -> if (request.method == "POST") JSONObject().put("id", room)
            else JSONArray().put(JSONObject().put("id", room).put("kind", "direct").put("state", "joined")
                .put("head", "2"))
            path == "/v1/conversations/$room/snapshot" -> {
                snapshotCalls.incrementAndGet()
                JSONObject()
                    .apply {
                        if (snapshotHasReads) put("reads", JSONArray().put(JSONObject()
                            .put("thread_key", "main").put("read_seq", snapshotReadSeq.toString())))
                    }
                    .put("room", JSONObject().put("id", room).put("kind", "direct"))
                    .put("members", JSONArray()
                        .put(JSONObject().put("id", self).put("kind", "human").put("state", "joined"))
                        .put(JSONObject().put("id", peer).put("kind", "bot").put("state", "joined")
                            .put("ownerActorId", self)))
                    .put("messages", JSONArray(currentRows))
            }
            path == "/v1/conversations/$room/messages" -> JSONArray(currentRows)
            path == "/v1/preferences" -> JSONArray()
            path == "/v1/conversations/$room/read" -> {
                readCalls.incrementAndGet()
                readSeqs.add(body?.getString("readSeq") ?: "")
                readEntered?.complete(Unit)
                readGate?.await(5, TimeUnit.SECONDS)
                val failed = failRead
                readFinished.incrementAndGet()
                if (failed) {
                    status = 500
                    JSONObject().put("error", "FAILED")
                } else {
                    JSONObject().put("conversationId", room)
                        .put("readSeq", body?.getString("readSeq") ?: "1")
                }
            }
            else -> JSONObject()
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
            .message(if (status == 200) "mock" else "failed")
            .body(reply.toString().toResponseBody()).build()
    }.build()
    private val api = ChatApi(http, { account }) { "fake" }

    private suspend fun until(condition: () -> Boolean) {
        withTimeout(5_000) { while (!condition()) yield() }
    }

    private fun confirmed(seq: Int) = Instant.parse(times[seq - 1]).toEpochMilli()

    private fun mergedRow(state: Conversations, actor: CompanionActor, unread: BuddyUnread): Boolean {
        val computer = Computer(actor.homeDeviceId, "MacBook", "darwin", true, true, false)
        val local = Buddy(actor.externalId, actor.name, "", "room-writer", actor.avatar, "电脑预览", unread)
        return buildBuddyRoster(
            cloud = listOf(CloudPartner(actor, state.unread(actor), state.preview(actor),
                state.confirmedMainReadAt(actor), state.optimisticMainReadAt(actor))),
            local = mapOf(computer to listOf(local)),
            boards = emptyList(),
            account = "account",
            cloudAccount = "account"
        ).single().unread
    }

    @Test fun processRestartDoesNotRelightReadDirectMessagesOrHideLaterOnes() = runBlocking {
        val vault = object : SessionVault {
            override val deviceId = "fixture"
            @Volatile var contents: String? = null
            override fun read() = contents
            override fun write(refreshToken: String?) { contents = refreshToken }
        }
        val first = Conversations(this, api, BuddyReadCache(this, vault))
        try {
            first.refreshRoster()
            until { first.currentActors.isNotEmpty() && first.unread(first.currentActors.single()) }
            first.open(ConversationTarget(actor = first.currentActors.single()))
            until { first.ready && !first.historyBusy }
            first.markVisible(first.messages.last().id)
            first.close()
            until { !first.hasPendingReceipts && vault.contents != null }
        } finally { first.clear() }
        val cache = BuddyReadCache(this, vault)
        cache.restore()
        val second = Conversations(this, api, cache)
        try {
            second.refreshRoster()
            until { second.currentActors.isNotEmpty() && second.preview(second.currentActors.single()) == "伙伴新消息" }
            val actor = second.currentActors.single()
            val unread = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertFalse(second.unread(actor))
            assertFalse(mergedRow(second, actor, unread))
            assertNull(second.confirmedMainReadAt(actor))
            assertTrue(mergedRow(second, actor, unread.copy(topicUnreadCount = 1)))
            assertEquals(1, readCalls.get())
            rows = listOf(message(3, peer, "bot", "更新消息")) + initialRows
            second.open(ConversationTarget(actor = actor))
            until { second.ready && !second.historyBusy }
            assertTrue(second.unread(actor))
        } finally { second.clear() }
    }

    @Test fun coldRosterMapsAlreadyReadCloudReplyToTheSameComputerWithoutOpeningChat() = runBlocking {
        snapshotReadSeq = 2
        rows = listOf(message(3, self, "human", "我的回复")) + initialRows
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() && state.preview(state.currentActors.single()) == "我的回复" }
            val actor = state.currentActors.single()
            val old = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertFalse(mergedRow(state, actor, old))
            assertTrue(mergedRow(state, actor, old.copy(lastReplyAt = confirmed(3))))
            assertTrue(mergedRow(state, actor, old.copy(topicUnreadCount = 1)))
            assertEquals(0, readCalls.get())
        } finally { state.clear() }
    }

    @Test fun onlyAServerConfirmedMainReceiptAdvancesTheLocalPartnerReadPosition() = runBlocking {
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() }
            val actor = state.currentActors.single()
            until { state.unread(actor) }
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val gate = CountDownLatch(1)
            val entered = CompletableDeferred<Unit>()
            readGate = gate
            readEntered = entered
            val latest = state.messages.last()
            assertEquals(id(102), latest.id)
            state.markVisible(latest.id)
            withTimeout(5_000) { entered.await() }
            assertFalse(state.unread(actor))
            assertNull(state.confirmedMainReadAt(actor))
            assertEquals(confirmed(2), state.optimisticMainReadAt(actor))
            val staleLocal = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertFalse(mergedRow(state, actor, staleLocal))
            assertTrue(mergedRow(state, actor, staleLocal.copy(topicUnreadCount = 1)))
            gate.countDown()
            until { state.confirmedMainReadAt(actor) == confirmed(2) }
            assertFalse(state.unread(actor))
            assertFalse(mergedRow(state, actor, staleLocal))
        } finally {
            readGate?.countDown()
            state.clear()
        }
    }

    @Test fun delayedOldReceiptLeavesANewerMessageUnreadAndCannotLowerTheWatermark() = runBlocking {
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() }
            val actor = state.currentActors.single()
            until { state.unread(actor) }
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val gate = CountDownLatch(1)
            val entered = CompletableDeferred<Unit>()
            readGate = gate
            readEntered = entered
            state.markVisible(state.messages.last().id)
            withTimeout(5_000) { entered.await() }
            rows = listOf(message(3, peer, "bot", "更新消息")) + initialRows
            state.refresh()
            until { state.ready && !state.historyBusy && state.messages.last().id == id(103) }
            gate.countDown()
            until { !state.hasPendingReceipts }
            assertEquals(confirmed(2), state.confirmedMainReadAt(actor))
            assertTrue(state.unread(actor))
            readGate = null
            readEntered = null
            state.markVisible(state.messages.last().id)
            until { state.confirmedMainReadAt(actor) == confirmed(3) }
            assertFalse(state.unread(actor))
            state.markVisible(id(102))
            assertEquals(confirmed(3), state.confirmedMainReadAt(actor))
        } finally {
            readGate?.countDown()
            state.clear()
        }
    }

    @Test fun cloudConfirmedLatestMessageSuppressesLaggingLocalMainCursorDuringReturnAndRefresh() = runBlocking {
        snapshotReadSeq = 2
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() && state.preview(state.currentActors.single()) == "伙伴新消息" }
            val actor = state.currentActors.single()
            assertFalse(state.unread(actor))
            val callsBefore = readCalls.get()
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            state.markVisible(state.messages.last().id)
            until { state.confirmedMainReadAt(actor) == confirmed(2) }
            assertFalse(state.unread(actor))
            assertEquals(callsBefore, readCalls.get())
            val staleLocal = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertFalse(mergedRow(state, actor, staleLocal))
            assertTrue(mergedRow(state, actor, staleLocal.copy(topicUnreadCount = 1)))

            state.close()
            assertFalse(mergedRow(state, actor, staleLocal))
            snapshotReadSeq = 1
            rows = listOf(message(2, peer, "bot", "旧快照"), message(1, self, "human", "之前消息"))
            state.refreshRoster()
            until { state.preview(actor) == "旧快照" }
            assertFalse(state.unread(actor))
            assertEquals(confirmed(2), state.confirmedMainReadAt(actor))
            assertFalse(mergedRow(state, actor, staleLocal))
        } finally {
            state.clear()
        }
    }

    @Test fun receiptFinishingAfterCloseStillConfirmsReadAndClearsLocalMainCursor() = runBlocking {
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() }
            val actor = state.currentActors.single()
            until { state.unread(actor) }
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val gate = CountDownLatch(1)
            val entered = CompletableDeferred<Unit>()
            readGate = gate
            readEntered = entered
            state.markVisible(state.messages.last().id)
            withTimeout(5_000) { entered.await() }
            state.close()
            assertNull(state.confirmedMainReadAt(actor))
            assertFalse(state.unread(actor))
            gate.countDown()
            until { state.confirmedMainReadAt(actor) == confirmed(2) }
            assertFalse(state.unread(actor))
            val staleLocal = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertFalse(mergedRow(state, actor, staleLocal))
        } finally {
            readGate?.countDown()
            state.clear()
        }
    }

    @Test fun ownLatestMessageUsesTheDisplayedPartnerReplyAsCursor() = runBlocking {
        snapshotReadSeq = 2
        rows = listOf(
            message(3, self, "human", "我的回复"),
            message(2, peer, "bot", "伙伴新消息"),
            message(1, self, "human", "之前消息")
        )
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() }
            val actor = state.currentActors.single()
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val latest = state.messages.last()
            assertEquals(id(103), latest.id)
            state.markVisible(latest.id)
            until { state.confirmedMainReadAt(actor) == confirmed(2) }
            assertFalse(state.unread(actor))
            val staleLocal = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertFalse(mergedRow(state, actor, staleLocal))
            assertTrue(mergedRow(state, actor, staleLocal.copy(topicUnreadCount = 1)))
            assertEquals(listOf("3"), readSeqs.toList())
        } finally {
            state.clear()
        }
    }

    @Test fun importedPartnerLatestMessageIsVisibleAndConfirmsItsOwnCursor() = runBlocking {
        snapshotReadSeq = 2
        rows = listOf(
            message(3, peer, "bot", "导入回复").put("origin", "import"),
            message(2, peer, "bot", "伙伴新消息"),
            message(1, self, "human", "之前消息")
        )
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() }
            val actor = state.currentActors.single()
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val latest = state.messages.last()
            assertEquals(id(103), latest.id)
            state.markVisible(latest.id)
            until { state.confirmedMainReadAt(actor) == confirmed(3) }
            assertFalse(state.unread(actor))
            val staleLocal = BuddyUnread(lastReplyAt = confirmed(3), lastReadAt = 0, unreadCount = 1)
            assertFalse(mergedRow(state, actor, staleLocal))
            assertEquals(listOf("3"), readSeqs.toList())
        } finally {
            state.clear()
        }
    }

    @Test fun nullServerReadStateStillClearsLocalDisplayAndRecoversThroughVisit() = runBlocking {
        snapshotHasReads = false
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() && state.preview(state.currentActors.single()) == "伙伴新消息" }
            val actor = state.currentActors.single()
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val staleLocal = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertTrue(mergedRow(state, actor, staleLocal))
            val beforeVisit = snapshotCalls.get()
            state.markVisible(state.messages.last().id)
            until { state.optimisticMainReadAt(actor) == confirmed(2) }
            assertNull(state.confirmedMainReadAt(actor))
            assertFalse(mergedRow(state, actor, staleLocal))
            until { snapshotCalls.get() > beforeVisit }
            until { !state.hasPendingReceipts }
            assertEquals(0, readCalls.get())

            snapshotHasReads = true
            snapshotReadSeq = 1
            state.markVisible(state.messages.last().id)
            until { state.confirmedMainReadAt(actor) == confirmed(2) }
            assertFalse(mergedRow(state, actor, staleLocal))
            assertEquals(listOf("2"), readSeqs.toList())
        } finally {
            state.clear()
            snapshotHasReads = true
        }
    }

    @Test fun pendingOptimisticReadSurvivesStaleSnapshotButNewReplyAndTopicRemainUnread() = runBlocking {
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() }
            val actor = state.currentActors.single()
            until { state.unread(actor) }
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val gate = CountDownLatch(1)
            val entered = CompletableDeferred<Unit>()
            readGate = gate
            readEntered = entered
            state.markVisible(state.messages.last().id)
            withTimeout(5_000) { entered.await() }
            assertFalse(state.unread(actor))
            assertNull(state.confirmedMainReadAt(actor))
            val staleLocal = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertFalse(mergedRow(state, actor, staleLocal))

            state.close()
            snapshotReadSeq = 1
            rows = listOf(message(2, peer, "bot", "旧快照"), message(1, self, "human", "之前消息"))
            val beforeSnapshot = snapshotCalls.get()
            state.refreshRoster()
            until { snapshotCalls.get() > beforeSnapshot }
            until { state.preview(actor) == "旧快照" }
            assertFalse(state.unread(actor))
            assertFalse(mergedRow(state, actor, staleLocal))

            gate.countDown()
            until { state.confirmedMainReadAt(actor) == confirmed(2) }
            assertFalse(state.unread(actor))
            rows = listOf(message(3, peer, "bot", "更新消息")) + initialRows
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy && state.messages.last().id == id(103) }
            assertTrue(state.unread(actor))
            val newLocal = BuddyUnread(lastReplyAt = confirmed(3), lastReadAt = 0, unreadCount = 1)
            assertTrue(mergedRow(state, actor, newLocal))
            assertTrue(mergedRow(state, actor, staleLocal.copy(topicUnreadCount = 1)))
        } finally {
            readGate?.countDown()
            state.clear()
        }
    }

    @Test fun failedReceiptNeverConfirmsOrClearsUnread() = runBlocking {
        failRead = true
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() }
            val actor = state.currentActors.single()
            until { state.unread(actor) }
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val finished = readFinished.get()
            state.markVisible(state.messages.last().id)
            until { readFinished.get() > finished }
            until { state.unread(actor) }
            assertNull(state.confirmedMainReadAt(actor))
            assertNull(state.optimisticMainReadAt(actor))
            assertTrue(state.unread(actor))
            val staleLocal = BuddyUnread(lastReplyAt = confirmed(2), lastReadAt = 0, unreadCount = 1)
            assertTrue(mergedRow(state, actor, staleLocal))
        } finally {
            state.clear()
        }
    }

    @Test fun lateReceiptFromAnotherAccountCannotConfirmOrClearThisAccount() = runBlocking {
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            until { state.currentActors.isNotEmpty() }
            val actor = state.currentActors.single()
            until { state.unread(actor) }
            state.open(ConversationTarget(actor = actor))
            until { state.ready && !state.historyBusy }
            val gate = CountDownLatch(1)
            val entered = CompletableDeferred<Unit>()
            readGate = gate
            readEntered = entered
            state.markVisible(state.messages.last().id)
            withTimeout(5_000) { entered.await() }
            state.close()
            val finished = readFinished.get()
            account = "other"
            gate.countDown()
            // The HTTP interceptor returns before the UI coroutine processes the result.
            until { readFinished.get() > finished && !state.hasPendingReceipts }
            account = "account"
            assertNull(state.confirmedMainReadAt(actor))
            assertNull(state.optimisticMainReadAt(actor))
            assertTrue(state.unread(actor))
        } finally {
            readGate?.countDown()
            account = "account"
            state.clear()
        }
    }
}
