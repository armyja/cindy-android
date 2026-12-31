package dev.armyja.cindylite.im

import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.WorkspaceApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
            "/v1/conversations" -> JSONArray("""[
                {"id":"$direct","state":"joined","kind":"direct","name":"Same","head":"$head"},
                {"id":"$group","state":"joined","kind":"group","name":"Same","description":"About","head":"$head"}
            ]""")
            "/v1/conversations/$direct/snapshot" -> JSONObject("""{
                "room":{"id":"$direct","kind":"direct"},
                "members":[{"kind":"human","id":"$self","state":"joined"},
                           {"kind":"bot","id":"$peer","name":"Same","ownerActorId":"$self","state":"joined"}]
            }""").put("messages", JSONArray().put(message(2, bot, "Reply")).put(message(1, self, "Earlier")))
            "/v1/preferences" -> JSONArray().put(JSONObject().put("key", CLEAR_KEY)
                .put("value", JSONObject().put("clearedAtMs", clearedAt)))
            "/v1/conversations/$group/messages" -> when {
                req.method == "POST" -> message(5, self, "Sent").also { sent = true }
                sent -> JSONArray().put(message(5, self, "Sent"))
                else -> JSONArray().put(message(4, self, "Thread").put("threadRootId", id(43)))
                    .put(message(3, self, "Deleted").put("deleted", true)).put(message(2, bot, "Last\nline"))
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

    @Test fun rosterReadsOnlyJoinedRoomsAndReusesMatchingHeads() = runBlocking {
        val state = Conversations(this, api)
        state.refreshRoster()
        joinReads()
        val actor = state.actors.single()
        val room = state.groups.single()
        assertEquals("Last line", state.preview(room))
        assertEquals("Reply", state.preview(actor))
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
        account = "two"
        assertEquals("", state.preview(room))
        state.clear()
        assertTrue(state.groups.isEmpty())
    }

    @Test fun sameNameCannotBindAnUnrelatedDirectRoomToAnActor() = runBlocking {
        peer = id(20)
        val state = Conversations(this, api)
        state.refreshRoster()
        joinReads()
        assertEquals("", state.preview(state.actors.single()))
        assertTrue(calls.none { it.url.encodedPath.endsWith("/preferences") })
    }

    @Test fun successfulSendUpdatesBothRosterAndRecentWindow() = runBlocking {
        val state = Conversations(this, api)
        state.refreshRoster()
        joinReads()
        val room = state.groups.single()
        state.open(ConversationTarget(group = room))
        state.foreground(false)
        joinReads()
        state.draft = "Sent"
        state.send()
        joinReads()
        state.close()
        assertEquals("Sent", state.preview(room))
        state.open(ConversationTarget(group = room))
        assertEquals("Sent", state.messages.last().text)
        state.close()
    }

    @Test fun localRosterUsesMessagePreviewAndNeverSubtitleOrActivity() = runBlocking {
        val workspace = WorkspaceApi { _, _ ->
            JSONObject("""{"collectionId":"teammates","items":[
                {"ref":{"id":"a","kind":"bot","collectionId":"teammates"},
                 "display":{"title":"A","subtitle":"Description","preview":"First   message"}},
                {"ref":{"id":"b","kind":"bot","collectionId":"teammates"},
                 "display":{"title":"B","subtitle":"Description","teammateActivity":{"phase":"running"}}}
            ]}""")
        }
        assertEquals(listOf("First message", ""), workspace.buddies().map { it.preview })
    }
}
