package dev.armyja.cindylite.im

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ChatReadsTest : LocalizedTest() {
    private val room = UUID(0, 1).toString()
    private val root = UUID(0, 2).toString()
    private val actor = UUID(0, 3).toString()
    private val main = ChatLine("message", "90000000000000000001", actor,
        "Buddy", "bot", "Hi", 15, false, roomId = room)
    private val reply = main.copy(id = "reply", seq = "90000000000000000002", threadRootId = root)
    private fun marker(key: String = "main", seq: String = "0") =
        JSONObject().put("thread_key", key).put("read_seq", seq)
    private fun snapshot(vararg reads: JSONObject) = JSONObject().put("reads", JSONArray(reads.toList()))
    private fun state(snapshot: JSONObject, vararg lines: ChatLine) =
        ChatReads.from(snapshot, room, null, lines.toList())!!

    @Test fun mainAndFollowedThreadsAdvanceIndependentlyWithOpaqueDecimalCursors() {
        val data = snapshot(marker(seq = "90000000000000000000"), marker(root).put("following", true))
        val runs = state(data, reply, main)
        assertTrue(runs.unread)
        assertTrue(runs.canAdvance(main))
        val after = runs.confirmed(null, main.seq.toBigInteger())
        assertTrue(after.unread)
        assertFalse(after.canAdvance(main))
        assertTrue(after.canAdvance(reply))
        val done = after.confirmed(root, reply.seq.toBigInteger())
        assertFalse(done.unread)
        assertFalse(done.confirmed(null, "1".toBigInteger()).unread)
        assertTrue(done.timeline(null, listOf(main.copy(seq = "90000000000000000003"))).unread)
        assertFalse(runs.timeline(null, emptyList()).timeline(root, emptyList()).unread)
    }

    @Test fun ignoresMutedRoomsOldMentionsImportsSelfAndUnrelatedMessages() {
        val mention = reply.copy(mentionsSelf = true)
        assertFalse(state(snapshot(), reply).unread)
        assertTrue(state(snapshot(), mention).unread)
        assertFalse(state(snapshot().put("mentionReadIds", JSONArray().put(reply.id)), mention).unread)
        assertFalse(state(snapshot(marker(root).put("muted", true)), mention).unread)
        assertFalse(state(snapshot(marker().put("muted", true)), main, mention).unread)
        assertFalse(state(snapshot(), main.copy(mine = true), main.copy(imported = true),
            main.copy(roomId = "other")).unread)
        val direct = ChatReads.from(snapshot(), room, actor, listOf(main.copy(authorId = "other"), mention))!!
        assertFalse(direct.unread)
    }

    @Test fun unsupportedOrMalformedReadStatesCannotAuthorizeReceipts() {
        for (bad in listOf(JSONObject(), snapshot(marker(), marker()), snapshot(marker("room")),
            snapshot(marker(seq = "-1")), snapshot(marker(seq = "1".repeat(31))),
            snapshot(marker().put("read_seq", 1)), snapshot(marker().put("muted", "false")))) {
            assertNull(ChatReads.from(bad, room, null, listOf(main)))
        }
    }

    @Test fun confirmedCoverAndPreservingSnapshotDoNotRollBackOrHideNewerReplies() {
        val older = state(snapshot(marker(seq = "90000000000000000000")), main)
        assertTrue(older.canAdvance(main))
        val confirmed = older.confirmed(null, main.seq.toBigInteger())
        assertFalse(confirmed.canAdvance(main))
        assertTrue(confirmed.covers(main))

        val stale = state(snapshot(marker(seq = "90000000000000000000")), main)
        val preserved = stale.preserving(confirmed)
        assertFalse(preserved.unread)
        assertFalse(preserved.canAdvance(main))
        assertTrue(preserved.covers(main))

        val newer = main.copy(id = "newer", seq = "90000000000000000002")
        val afterNewer = state(snapshot(marker(seq = "90000000000000000000")), newer).preserving(confirmed)
        assertTrue(afterNewer.unread)
        assertTrue(afterNewer.canAdvance(newer))
        assertFalse(afterNewer.covers(newer))
        assertFalse(confirmed.covers(reply))
    }

    @Test fun newerClearBoundaryDropsOldUnreadButKeepsNewMessagesAndTopics() {
        val old = state(snapshot(marker(seq = "90000000000000000000")), main)
        assertTrue(old.unread)
        val cleared = state(snapshot(marker(seq = "90000000000000000000")))
            .preserving(old, preserveIncoming = false)
        assertFalse(cleared.unread)

        val newer = main.copy(id = "newer", seq = "90000000000000000002")
        val withNew = state(snapshot(marker(seq = "90000000000000000000")), newer)
            .preserving(old, preserveIncoming = false)
        assertTrue(withNew.unread)

        val topic = reply.copy(seq = "90000000000000000002")
        val withTopic = state(snapshot(marker(seq = "90000000000000000000"),
            marker(root).put("following", true)), topic)
            .preserving(old, preserveIncoming = false)
        assertTrue(withTopic.unread)
    }

    @Test fun displayedMainSuppressesOnlySeenMainAndKeepsIndependentTopics() {
        val direct = ChatReads.from(snapshot(marker(seq = "1")), room, actor, listOf(main))!!
        assertTrue(direct.unread)
        assertFalse(direct.hasUnread(main.seq.toBigInteger()))
        assertTrue(direct.hasUnread("1".toBigInteger()))
        val group = state(snapshot(marker(seq = "1"), marker(root).put("following", true)), main, reply)
        assertTrue(group.hasUnread(main.seq.toBigInteger()))
    }

    @Test fun directChatCanAdvanceThroughAVisibleOwnOrImportedLatestLine() {
        val own = main.copy(id = "own", seq = "90000000000000000003", authorId = actor, mine = true)
        val imported = main.copy(id = "imported", seq = "90000000000000000003", authorId = actor, imported = true)
        val wrong = main.copy(id = "wrong", seq = "90000000000000000003", authorId = "other", mine = false)
        val thread = main.copy(id = "thread", seq = "90000000000000000003", threadRootId = root)
        val state = ChatReads.from(snapshot(marker(seq = main.seq)), room, actor, emptyList())!!
        assertTrue(state.canAdvance(own))
        assertTrue(state.canAdvance(imported))
        assertFalse(state.covers(own))
        assertFalse(state.covers(imported))
        assertFalse(state.canAdvance(wrong))
        assertFalse(state.canAdvance(thread))
        val confirmed = state.confirmed(null, own.seq.toBigInteger())
        assertTrue(confirmed.covers(own))
        assertTrue(confirmed.covers(imported))
    }

    @Test fun receiptIsBoundToThisAccountRoomThreadAndVisibleSequence() = runBlocking {
        var calls = 0
        var response = JSONObject().put("conversationId", room).put("threadRootId", root)
            .put("readSeq", "90000000000000000003")
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val request = chain.request()
            assertEquals("POST", request.method)
            assertEquals("/v1/conversations/$room/read", request.url.encodedPath)
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(3, body.length())
            assertEquals(root, body.getString("threadRootId"))
            assertEquals(reply.seq, body.getString("readSeq"))
            assertTrue(chatUuid.matches(body.getString("operationId")))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("mock")
                .body(response.toString().toResponseBody()).build()
        }.build()
        val api = ChatApi(http, { "owner" }) { "fake" }
        assertTrue(runCatching { api.markChatRead("another", room, root, reply.seq) }.isFailure)
        assertTrue(runCatching { api.markChatRead("owner", room, "../other", reply.seq) }.isFailure)
        assertTrue(runCatching { api.markChatRead("owner", room, root, "0") }.isFailure)
        assertEquals(0, calls)
        assertEquals(reply.seq.toBigInteger(), api.markChatRead("owner", room, root, reply.seq))
        for (good in listOf(
            JSONObject().put("conversationId", room),
            JSONObject().put("ok", true),
            JSONObject().put("readSeq", JSONObject.NULL)
        )) {
            response = good
            assertEquals(reply.seq.toBigInteger(), api.markChatRead("owner", room, root, reply.seq))
        }
        val badResponses = listOf(
            JSONObject().put("readSeq", "x"), JSONObject().put("readSeq", 1),
            JSONObject().put("readSeq", "1").put("ok", false), JSONObject().put("ok", false),
            JSONObject().put("error", "failed"),
            JSONObject().put("readSeq", "1").put("roomId", root),
            JSONObject().put("readSeq", "1").put("threadRootId", room),
            JSONObject().put("readSeq", "1").put("operationId", "wrong")
        )
        for (bad in badResponses) {
            response = bad
            assertTrue(runCatching { api.markChatRead("owner", room, root, reply.seq) }.isFailure)
        }
        assertEquals(1 + 3 + badResponses.size, calls)
    }
}
