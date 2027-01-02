package dev.armyja.cindylite.im

import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.WorkspaceApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class ChatPreviewsTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val self = id(1)
    private val bot = id(2)
    private val group = id(3)
    private val picture = "https://oss.cindy.app/cindy/public/avatar/sample/group.jpg"
    private val direct = id(4)
    private var account = "one"
    private var head = "2"
    private var clearedAt = 0L
    private var peer = bot
    private var sent = false
    private val calls = ConcurrentLinkedQueue<Request>()
    private fun message(n: Int, author: String, text: String) = JSONObject()
        .put("seq", n.toString()).put("id", id(n + 40)).put("authorId", author)
        .put("createdAt", "2026-01-03T09:00:00Z").put("author", JSONObject().put("kind", "human"))
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    // All paths terminate at this interceptor, including unexpected calls.
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        calls.add(req)
        val reply = when (req.url.encodedPath) {
            "/v1/me" -> JSONObject("""{"actor":{"id":"$self","kind":"human"}}""")
            "/v1/actors" -> JSONArray("""[{"id":"$bot","kind":"bot","name":"Same","externalId":"cloud","homeDeviceId":"pc"}]""")
            "/v1/conversations" -> if (req.method == "POST") JSONObject().put("id", direct) else JSONArray("""[
                {"id":"$direct","state":"joined","kind":"direct","name":"Same","head":"$head"},
                {"id":"$group","state":"joined","kind":"group","name":"Same","description":"About","head":"$head","avatar":"$picture"}
            ]""")
            "/v1/conversations/$direct/snapshot" -> JSONObject("""{
                "room":{"id":"$direct","kind":"direct"},
                "reads":[{"thread_key":"main","read_seq":"1"}],
                "members":[{"kind":"human","id":"$self","state":"joined"},
                           {"kind":"bot","id":"$peer","name":"Same","ownerActorId":"$self","state":"joined"}]
            }""").put("messages", JSONArray().put(message(2, bot, "[**Reply**](https://example.org/link)")).put(message(1, self, "Earlier")))
            "/v1/conversations/$group/snapshot" -> JSONObject("""{
                "room":{"id":"$group","kind":"group"},
                "reads":[{"thread_key":"main","read_seq":"1"}],
                "members":[{"kind":"human","id":"$self","state":"joined"}]
            }""").put("messages", JSONArray().put(message(4, self, "Thread").put("threadRootId", id(43))))
            "/v1/preferences" -> JSONArray().put(JSONObject().put("key", CLEAR_KEY)
                .put("value", JSONObject().put("clearedAtMs", clearedAt)))
            "/v1/conversations/$direct/messages" -> JSONArray()
                .put(message(2, bot, "Reply")).put(message(1, self, "Earlier"))
            "/v1/conversations/$direct/read", "/v1/conversations/$group/read" ->
                JSONObject().put("readSeq", "2").put("conversationId", req.url.pathSegments[2])
            "/v1/conversations/$group/messages" -> when {
                req.method == "POST" -> message(5, self, "**Sent**").also { sent = true }
                sent -> JSONArray().put(message(5, self, "**Sent**"))
                else -> JSONArray().put(message(4, self, "Thread").put("threadRootId", id(43)))
                    .put(message(3, self, "Deleted").put("deleted", true)).put(message(2, bot, "**Last**\n`line`"))
            }
            else -> JSONObject()
        }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("mock")
            .body(reply.toString().toResponseBody()).build()
    }.build()
    private val api = ChatApi(http, { account }) { "fake" }

    private suspend fun CoroutineScope.joinReads() {
        while (true) {
            val pending = coroutineContext.job.children.toList()
            if (pending.isEmpty()) return
            pending.joinAll()
        }
    }

    @Test fun groupPictureIsPreferredAndOnlyCurrentMembersCanSupplyFallbackFaces() {
        val room = JSONObject().put("id", group).put("kind", "group").put("name", "Design")
        val members = JSONArray()
        fun add(id: String, name: String, kind: String, state: String = "joined") = JSONObject()
            .put("id", id).put("name", name).put("kind", kind).put("state", state).also { members.put(it) }
        add(self, "Me", "human")
        add(id(7), "Left", "bot", "left")
        add(id(8), "Assistant", "bot").put("assistant", true)
        add(id(9), "Member", "human").put("avatar", "https://example.invalid/private.png")
        add(bot, "Partner", "bot").put("groupAvatar", picture).put("avatar", picture.replace("group", "actor"))
        val snapshot = JSONObject().put("room", room).put("members", members)
        assertEquals(listOf(GroupFace("Partner", picture), GroupFace("Member", null)), snapshot.groupFaces(self))
        room.put("avatar", picture)
        assertEquals(listOf(GroupFace("Design", picture)), snapshot.groupFaces(self))
        room.put("kind", "direct")
        assertNull(room.group(direct).avatar)
        assertTrue(snapshot.groupFaces(self).isEmpty())
        room.put("kind", "group").put("avatar", "$picture?signature=unknown")
        assertEquals("$picture?signature=unknown", room.group(group).avatar)
    }

    @Test fun rosterReadsOnlyJoinedRoomsAndReusesMatchingHeads() = runBlocking {
        val state = Conversations(this, api)
        state.refreshRoster()
        joinReads()
        val actor = state.actors.single()
        val room = state.groups.single()
        assertEquals(picture, room.avatar)
        assertEquals("Last line", state.preview(room))
        assertEquals("Reply", state.preview(actor))
        val lastAt = java.time.Instant.parse("2026-01-03T09:00:00Z").toEpochMilli()
        assertEquals(lastAt, state.snippet(room)?.createdAt)
        assertEquals(lastAt, state.snippet(actor)?.createdAt)
        assertTrue(state.unread(room))
        assertTrue(state.unread(actor))
        assertTrue(state.hasUnread)
        assertTrue(calls.all { it.method == "GET" })
        assertEquals("8", calls.single { it.url.encodedPath.endsWith("/messages") }.url.queryParameter("limit"))
        assertEquals(bot, calls.single { it.url.encodedPath.endsWith("/preferences") }.header("X-Chat-Actor"))
        calls.clear()
        state.refreshRoster()
        assertEquals("Reply", state.preview(actor))
        joinReads()
        assertTrue(calls.none { it.url.encodedPath.endsWith("/messages") || it.url.encodedPath.endsWith("/snapshot") })
        head = "3"
        clearedAt = 1_800_000_000_000L
        state.refreshRoster()
        joinReads()
        assertEquals("", state.preview(actor))
        assertFalse(state.unread(actor))
        account = "two"
        assertEquals("", state.preview(room))
        assertFalse(state.unread(room))
        assertFalse(state.hasUnread)
        state.clear()
        assertTrue(state.groups.isEmpty())
    }

    @Test fun sameNameCannotBindAnUnrelatedDirectRoomToAnActor() = runBlocking {
        peer = id(20)
        val state = Conversations(this, api)
        state.refreshRoster()
        joinReads()
        assertEquals("", state.preview(state.actors.single()))
        assertFalse(state.unread(state.actors.single()))
        assertTrue(calls.none { it.url.encodedPath.endsWith("/preferences") })
    }

    @Test fun onlyVisibleMessagesAdvanceTheirOwnRoomAndRefreshesDoNotRepeatTheWrite() = runBlocking {
        val state = Conversations(this, api)
        try {
            state.refreshRoster()
            joinReads()
            val actor = state.actors.single()
            val room = state.groups.single()
            val before = calls.count { it.url.encodedPath.endsWith("/snapshot") }
            fun receipts() = calls.filter { it.url.encodedPath.endsWith("/read") }
            suspend fun settle() = withTimeout(5_000) {
                while (state.historyBusy) yield()
                assertTrue(state.ready)
            }
            state.open(ConversationTarget(group = room))
            settle()
            val message = state.messages.last().id
            state.markVisible(id(900))
            state.foreground(false)
            state.markVisible(message)
            assertTrue(receipts().isEmpty())
            assertTrue(state.unread(room))
            state.foreground(true)
            settle()
            state.markVisible(message)
            state.markVisible(message)
            withTimeout(5_000) { while (state.unread(room)) yield() }
            state.markVisible(message)
            state.refresh()
            settle()
            assertFalse(state.unread(room))
            assertTrue(state.unread(actor))
            assertTrue(state.hasUnread)
            state.open(ConversationTarget(actor = actor))
            settle()
            state.markVisible(state.messages.last().id)
            // The visible dot clears before the asynchronous read request completes.
            withTimeout(5_000) { while (state.unread(actor) || state.hasPendingReceipts) yield() }
            assertFalse(state.hasUnread)
            assertEquals(before, calls.count { it.url.encodedPath.endsWith("/snapshot") })
            assertEquals(listOf(group, direct), receipts().map { it.url.pathSegments[2] })
            for (request in receipts()) {
                assertEquals("POST", request.method)
                assertNull(request.header("X-Chat-Actor"))
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(2, body.length())
                assertEquals("2", body.getString("readSeq"))
                assertTrue(chatUuid.matches(body.getString("operationId")))
            }
        } finally { state.clear() }
    }

    @Test fun successfulSendUpdatesBothRosterAndRecentWindow() = runBlocking {
        val state = Conversations(this, api)
        state.refreshRoster()
        joinReads()
        val room = state.groups.single()
        state.open(ConversationTarget(group = room))
        state.foreground(false)
        joinReads()
        state.draft = "**Sent**"
        state.send()
        joinReads()
        state.close()
        assertEquals("Sent", state.preview(room))
        state.open(ConversationTarget(group = room))
        assertEquals("**Sent**", state.messages.last().text)
        state.close()
    }

    @Test fun localRosterUsesMessagePreviewAndNeverSubtitleOrActivity() = runBlocking {
        val workspace = WorkspaceApi { _, _ ->
            JSONObject("""{"collectionId":"teammates","items":[
                {"ref":{"id":"a","kind":"bot","collectionId":"teammates"},
                 "display":{"title":"A","subtitle":"Description","preview":"## **First**   [message](url)"}},
                {"ref":{"id":"b","kind":"bot","collectionId":"teammates"},
                 "display":{"title":"B","subtitle":"Description","teammateActivity":{"phase":"running"}}}
            ]}""")
        }
        assertEquals(listOf("First message", ""), workspace.buddies().map { it.preview })
    }
}
