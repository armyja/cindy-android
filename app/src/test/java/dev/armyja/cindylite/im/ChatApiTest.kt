package dev.armyja.cindylite.im

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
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

class ChatApiTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val self = id(700)
    private val room = id(600)
    private val actor = JSONObject().put("actor", JSONObject().put("id", self).put("kind", "human"))
    private val requests = ConcurrentLinkedQueue<Request>()
    private val replies = ConcurrentLinkedQueue<Pair<Int, Any>>()
    @Volatile private var owner = "test-membership"
    private var changeOwner = false

    // No chain.proceed: even an unexpected request cannot leave this JVM.
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        requests.add(chain.request())
        val (status, data) = replies.poll() ?: (500 to "{}")
        if (changeOwner) owner = "different-membership"
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(status).message("mock").body(data.toString().toResponseBody()).build()
    }.build()
    private val api = ChatApi(http, { owner }) { if (it) "rotated" else "initial" }

    private fun row(n: Int, authorId: String = self) = JSONObject()
        .put("id", id(n)).put("authorId", authorId)
        .put("author", JSONObject().put("name", "成员").put("kind", "human"))
        .put("seq", "99887766554433221100" + n.toString().padStart(3, '0'))
        .put("createdAt", "2026-04-14T06:00:00Z")
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "消息$n")))

    @Test fun groupListExcludesHiddenInvitedAndDirectRoomsAcrossPages() = runBlocking {
        replies.add(200 to actor.put("capabilities", JSONObject().put("conversationListStateVersion", 1)))
        replies.add(200 to JSONArray().put(JSONObject().put("conversationId", id(1)).put("hidden", true)))
        fun group(n: Int) = JSONObject().put("id", id(n)).put("name", "小组$n")
            .put("state", "joined").put("kind", "group").put("updated_at", "2026-05-01T00:00:00Z")
        val page = JSONArray().put(group(1)).put(group(2)).put(group(3).put("state", "invited"))
        for (i in 4..100) page.put(group(i).put("kind", "direct"))
        replies.add(200 to page)
        replies.add(200 to JSONArray().put(group(101).put("chat_mode", "topic")))
        val rows = api.groups()
        assertEquals(listOf("小组2", "小组101"), rows.map { it.name })
        assertTrue(rows.last().topicMode)
        assertTrue(rows.first().updatedAt > 0)
        assertEquals("limit=100&after=" + id(100), requests.last().url.query)
        assertEquals(self, api.me())
        assertEquals(4, requests.size)
    }

    @Test fun historyOrdersMainChatAndAdvancesOverHiddenLastRow() = runBlocking {
        val page = JSONArray().put(row(100)).put(row(99, id(20)))
        page.put(row(98).put("threadRootId", id(20)))
        page.put(row(97).put("origin", "system"))
        val notice = JSONObject().put("type", "card").put("namespace", "cindy.group-assistant")
            .put("fallback", "其他成员的提示").put("data", JSONObject().put("requesterId", id(8)))
        page.put(row(96).put("content", JSONArray().put(notice)))
        for (n in 95 downTo 1) page.put(row(n).put("deleted", true))
        replies.add(200 to actor)
        replies.add(200 to page)
        replies.add(200 to JSONArray().put(row(0)))
        val first = api.history(room)
        assertEquals(listOf("消息99", "消息100"), first.messages.map { it.text })
        assertEquals(listOf(false, true), first.messages.map { it.mine })
        assertEquals(row(1).getString("seq"), first.before)
        val older = api.history(room, first.before)
        assertEquals("消息0", older.messages.single().text)
        assertNull(older.before)
        assertEquals(first.before, requests.last().url.queryParameter("before"))
    }

    @Test fun historyExposesOnlyStructuredAttachmentIdsFromVisibleMessages() = runBlocking {
        val picture = JSONObject().put("type", "media").put("mediaId", id(44)).put("caption", "image.png")
        val blocks = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "![图](https://untrusted.invalid/a.png)")
                .put("mediaId", id(43)))
            .put(JSONObject().put("type", "media").put("url", "https://untrusted.invalid/b.png"))
            .put(JSONObject().put("type", "media").put("mediaId", "../" + id(43)))
            .put(picture).put(picture)
        val fromBuddy = row(9, id(8)).put("author", JSONObject().put("kind", "bot").put("name", "伙伴"))
            .put("conversationId", room).put("content", blocks)
        val fromMe = row(8).put("content", JSONArray().put(picture))
        replies.add(200 to actor)
        replies.add(200 to JSONArray().put(fromBuddy).put(fromMe)
            .put(row(7).put("deleted", true).put("content", blocks))
            .put(row(6).put("threadRootId", id(8)).put("content", blocks)))
        val messages = api.history(room).messages
        assertEquals(2, messages.size)
        assertTrue(messages.first().mine)
        assertEquals("", messages.first().text)
        assertEquals("bot", messages.last().kind)
        messages.forEach {
            assertEquals(listOf(id(44)), it.imageIds)
            assertEquals(mapOf(id(44) to "image.png"), it.mediaLabels)
            assertFalse(it.text.contains("image.png"))
        }
        // Both malformed media blocks retain a safe text fallback.
        assertEquals(3, messages.last().text.lines().size)
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.url.host == "chat.cindy.app" })
        replies.add(200 to JSONArray().put(fromBuddy.put("conversationId", id(12))))
        assertTrue(runCatching { api.history(room) }.exceptionOrNull() is ChatError)
    }

    @Test fun mediaDescriptionsSurviveWithoutDuplicatingTextOrTurningNamesIntoMessages() {
        fun picture(n: Int, caption: String?) = JSONObject().put("type", "media")
            .put("mediaId", id(n)).put("caption", caption)
        val blocks = JSONArray().put(picture(7, "这张是旧版本"))
            .put(picture(8, "新版本，按钮在右边"))
            .put(JSONObject().put("type", "text").put("text", "这张是旧版本"))
            .put(picture(9, "周末拍摄 2027.01.JPEG"))
            .put(picture(10, null))
        val message = checkNotNull(row(5).put("content", blocks).chatLine(self, room))
        assertEquals("这张是旧版本\n新版本，按钮在右边", message.text)
        assertEquals(listOf(id(7), id(8), id(9), id(10)), message.imageIds)
        assertEquals("新版本，按钮在右边", message.mediaLabels[id(8)])
        assertEquals("周末拍摄 2027.01.JPEG", message.mediaLabels[id(9)])
        assertTrue(message.mediaLabels.getValue(id(10)).isNotBlank())
        val otherRoom = picture(11, "photo.png").put("conversationId", id(333))
        assertThrows(ChatError::class.java) {
            row(4).put("content", JSONArray().put(otherRoom)).chatLine(self, room)
        }
    }

    @Test fun textSendKeepsOperationIdentityOnExplicitTokenRefresh() = runBlocking {
        replies.add(200 to actor)
        replies.add(401 to """{"error":{"code":"TOKEN_EXPIRED"}}""")
        replies.add(200 to row(8))
        val line = api.send(room, "消息8", "test-message-8")
        assertTrue(line.mine)
        val writes = requests.filter { it.method == "POST" }
        assertEquals(listOf("Bearer initial", "Bearer rotated"), writes.map { it.header("Authorization") })
        val bodies = writes.map { req ->
            assertEquals("https://chat.cindy.app/v1/conversations/$room/messages", req.url.toString())
            assertEquals("1", req.header("X-Chat-Join-Control"))
            assertNull(req.header("X-Chat-Actor"))
            assertTrue(req.body!!.isOneShot())
            Buffer().apply { req.body!!.writeTo(this) }.readUtf8()
        }
        assertEquals(bodies.first(), bodies.last())
        val result = JSONObject(bodies.first())
        assertEquals("test-message-8", result.getString("operationId"))
        assertEquals(0, result.getJSONArray("mentions").length())
        assertEquals("消息8", result.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test fun actorHeaderIsScopedAndConflictDoesNotReplay() = runBlocking {
        replies.add(200 to "[]")
        replies.add(409 to """{"error":{"code":"OPERATION_CONFLICT","message":"private"}}""")
        api.get("/preferences?key=companion.session-clear.v1", id(20))
        val error = runCatching {
            api.post("/conversations", JSONObject().put("operationId", "test-room"))
        }.exceptionOrNull() as ChatError
        assertEquals(id(20), requests.first().header("X-Chat-Actor"))
        assertNull(requests.last().header("X-Chat-Actor"))
        assertEquals(409, error.status)
        assertEquals("OPERATION_CONFLICT", error.code)
        assertFalse(error.message.orEmpty().contains("private"))
        assertEquals(2, requests.size)
    }

    @Test fun staleSessionAndMalformedRequestsCannotExposeData() = runBlocking {
        assertTrue(runCatching { api.get("//other.invalid") }.isFailure)
        assertTrue(runCatching { api.get("/../other") }.isFailure)
        assertTrue(runCatching { api.history(room, "1&limit=2") }.isFailure)
        assertTrue(runCatching { api.send(room, "😃".repeat(8001)) }.isFailure)
        assertEquals(0, requests.size)
        changeOwner = true
        replies.add(200 to actor)
        val error = runCatching { api.me() }.exceptionOrNull() as ChatError
        assertEquals("OWNER_CHANGED", error.code)
    }
}
