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

    private fun Request.json() = JSONObject(Buffer().apply { body!!.writeTo(this) }.readUtf8())

    private fun members() = JSONArray()
        .put(JSONObject().put("id", self).put("name", "我的账号").put("state", "joined")
            .put("role", "admin").put("kind", "human"))
        .put(JSONObject().put("id", id(9)).put("name", "伙伴").put("state", "joined").put("kind", "bot"))
        .put(JSONObject().put("id", id(10)).put("name", "已退出").put("state", "left").put("kind", "human"))

    private fun reply(n: Int, source: Int) = row(n).put("content", JSONArray()
        .put(JSONObject().put("type", "card").put("namespace", "cindy.quote").put("schemaRevision", 1)
            .put("data", JSONObject().put("messageId", id(source)).put("authorName", "伙伴")
                .put("authorKind", "bot").put("excerpt", "消息$source").put("attachmentCount", 0)
                .put("attachmentName", JSONObject.NULL).put("seq", JSONObject.NULL)))
        .put(JSONObject().put("type", "text").put("text", "消息$n")))

    @Test fun joinedMemberPickerKeepsIdentityAndOnlyJoinedRoles() = runBlocking {
        replies.add(200 to actor)
        replies.add(200 to members())
        val joined = api.members(room)
        assertEquals(listOf(self, id(9)), joined.map { it.id })
        assertTrue(joined.first().mine)
        assertEquals("admin", joined.first().role)
        assertEquals("/v1/conversations/$room/members", requests.last().url.encodedPath)
        val topic = JSONObject().put("chat_mode", "topic").put("topic_post_permission", "managers")
        assertFalse(topic.group(room).canPostTopic)
        assertTrue(topic.put("role", "owner").group(room).canPostTopic)
        assertFalse(topic.put("archived", true).group(room).canPostTopic)
    }

    @Test fun threadIndexAndMemberHistoryNeverMixMainAndOtherTopics() = runBlocking {
        val cursor = "9223372036854775909"
        val root = row(20).put("title", "进展").put("locked", true)
        val other = row(25).put("threadRootId", id(21))
        val matching = row(23).put("threadRootId", id(20))
        val threads = JSONArray().put(JSONObject().put("root", root).put("latestReply", matching).put("replyCount", 7))
            .put(JSONObject().put("root", row(18).put("deleted", true)))
            .put(JSONObject().put("root", row(17)).put("latestReply", other))
        replies.add(200 to actor.put("capabilities", JSONObject().put("groupThreadIndex", 1)))
        replies.add(200 to JSONObject().put("threads", threads).put("hasMore", true).put("nextBefore", cursor))
        val page = api.threads(room, scope = ChatThreadScope.ALL)
        assertEquals("/v1/conversations/$room/threads", requests.last().url.encodedPath)
        assertEquals("all", requests.last().url.queryParameter("scope"))
        assertEquals(cursor, page.before)
        assertEquals(listOf(id(20), id(17)), page.threads.map { it.root.id })
        assertEquals(listOf(id(23), null), page.threads.map { it.latestReply?.id })
        assertEquals(7, page.threads.first().root.replyCount)
        assertTrue(page.threads.first().root.locked)
        assertEquals("进展", page.threads.first().root.title)
        replies.add(200 to JSONObject().put("threads", JSONArray()).put("hasMore", true).put("nextBefore", cursor))
        assertTrue(runCatching { api.threads(room, cursor, ChatThreadScope.ALL) }.isFailure)
        assertEquals(cursor, requests.last().url.queryParameter("before"))
        replies.add(200 to root)
        assertEquals(id(20), api.threadRoot(room, id(20)).id)
        replies.add(200 to JSONArray().put(other).put(matching).put(root))
        val history = api.history(room, threadRootId = id(20))
        assertEquals(listOf(id(23)), history.messages.map { it.id })
        assertEquals(id(20), requests.last().url.queryParameter("threadRootId"))
        replies.add(200 to JSONArray().put(other).put(matching).put(root))
        val probe = api.probeHistory(room, id(20))
        assertEquals(history.messages, probe.messages)
        assertEquals(1, probe.sampleSize)
        assertEquals(other.getString("seq"), probe.newestSequence)
        assertEquals(id(20), requests.last().url.queryParameter("threadRootId"))
    }

    @Test fun mainReplyUsesVerifiedQuoteAndInferredBotUnlessRecipientsAreExplicit() = runBlocking {
        val original = row(20, id(9)).put("author", JSONObject().put("kind", "bot").put("name", "旧名"))
        replies.add(200 to actor.put("capabilities", JSONObject().put("independentReplies", 1)))
        replies.add(200 to original)
        replies.add(200 to members())
        replies.add(200 to reply(21, 20))
        val line = api.send(room, "消息21", replyToId = id(20))
        assertEquals("消息21", line.text)
        assertEquals(ChatQuote(id(20), "伙伴", "消息20"), line.quote)
        val main = requests.last().json()
        assertFalse(main.has("replyToId"))
        assertFalse(main.has("threadRootId"))
        assertTrue(main.getBoolean("independentReplies"))
        assertEquals(id(9), main.getJSONArray("mentions").getString(0))
        val card = main.getJSONArray("content").getJSONObject(0)
        assertEquals("cindy.quote", card.getString("namespace"))
        assertEquals("伙伴", card.getJSONObject("data").getString("authorName"))
        assertTrue(card.getJSONObject("data").isNull("seq"))

        replies.add(200 to original)
        replies.add(200 to members())
        replies.add(200 to reply(22, 20).put("threadRootId", id(20)))
        api.send(room, "消息22", mentions = listOf(id(8), id(8)), replyToId = id(20), threadRootId = id(20))
        val nested = requests.last().json()
        assertEquals(id(20), nested.getString("threadRootId"))
        assertEquals(id(20), nested.getString("replyToId"))
        assertEquals(1, nested.getJSONArray("mentions").length())
        assertEquals(id(8), nested.getJSONArray("mentions").getString(0))
    }

    @Test fun deletedPrivateAndOtherThreadQuotesCannotTriggerAPost() = runBlocking {
        replies.add(200 to actor)
        val privateNotice = JSONObject().put("type", "card").put("namespace", "cindy.group-assistant")
            .put("data", JSONObject().put("requesterId", id(11)))
        for (original in listOf(row(20).put("deleted", true), row(20).put("origin", "system"),
            row(20).put("conversationId", id(66)), row(20).put("threadRootId", id(99)),
            row(20).put("content", JSONArray().put(privateNotice)), row(21))) {
            replies.add(200 to original)
            assertTrue(runCatching { api.send(room, "x", replyToId = id(20)) }.isFailure)
        }
        assertTrue(requests.all { it.method == "GET" })
        assertEquals(7, requests.size)
    }

    @Test fun topicTitlesNormalizeAndWrongThreadReceiptsAreUnconfirmed() = runBlocking {
        assertTrue(runCatching { api.send(room, "x", title = "😃".repeat(81)) }.isFailure)
        assertTrue(runCatching { api.send(room, "x", title = "T", threadRootId = id(1)) }.isFailure)
        assertTrue(runCatching { api.send(room, "x", replyToId = "../other") }.isFailure)
        assertTrue(runCatching { api.history(room, threadRootId = "x&limit=999") }.isFailure)
        assertTrue(requests.isEmpty())
        replies.add(200 to actor)
        replies.add(200 to row(90).put("title", "项目 进展"))
        api.send(room, "消息90", title = " 项目 \n 进展 ")
        assertEquals("项目 进展", requests.last().json().getString("title"))
        replies.add(200 to row(91).put("threadRootId", id(92)))
        val error = runCatching { api.send(room, "消息91", threadRootId = id(90)) }.exceptionOrNull() as ChatError
        assertEquals("MESSAGE_UNCONFIRMED", error.code)
        assertEquals(2, requests.count { it.method == "POST" })
    }

    @Test fun editRechecksOwnershipAndRevisionThenPreservesMediaQuoteAndTopic() = runBlocking {
        val original = reply(24, 20).put("threadRootId", id(20)).put("revision", 7)
        original.getJSONArray("content").put(JSONObject().put("type", "media").put("mediaId", id(3))
            .put("caption", "image.png"))
        val line = checkNotNull(original.chatLine(self, room, id(20)))
        assertTrue(line.editable)
        assertEquals("消息24", line.editText)
        replies.add(200 to actor)
        replies.add(200 to original)
        replies.add(401 to """{"error":{"code":"TOKEN_EXPIRED"}}""")
        replies.add(200 to JSONObject().put("id", line.id).put("revision", 8))
        val edited = api.edit(room, line, "更新", "test-edit-24")
        assertEquals(8L, edited.revision)
        assertEquals("更新", edited.text)
        assertEquals(line.quote, edited.quote)
        assertEquals(line.imageIds, edited.imageIds)
        assertEquals(id(20), edited.threadRootId)
        val writes = requests.filter { it.method == "PATCH" }
        assertEquals(2, writes.size)
        assertTrue(writes.all { it.body!!.isOneShot() })
        assertEquals(writes.first().json().toString(), writes.last().json().toString())
        val body = writes.first().json()
        assertEquals("test-edit-24", body.getString("operationId"))
        assertEquals(7, body.getInt("expectedRevision"))
        assertEquals("cindy.quote", body.getJSONArray("content").getJSONObject(0).getString("namespace"))
        assertEquals(id(3), body.getJSONArray("content").getJSONObject(2).getString("mediaId"))
        assertFalse(requests.any { it.method == "POST" })
    }

    @Test fun foreignStaleAndMaskedMessagesNeverPatch() = runBlocking {
        val line = checkNotNull(row(5).chatLine(self, room))
        assertFalse(checkNotNull(row(5, id(4)).chatLine(self, room)).editable)
        assertFalse(checkNotNull(row(5).put("maskAttribution", JSONObject()).chatLine(self, room)).editable)
        assertTrue(runCatching { api.edit(id(123), line, "changed") }.isFailure)
        assertTrue(requests.isEmpty())
        replies.add(200 to actor)
        replies.add(200 to row(5).put("revision", 2))
        val stale = runCatching { api.edit(room, line, "changed") }.exceptionOrNull() as ChatError
        assertEquals("REVISION_CONFLICT", stale.code)
        replies.add(200 to row(5, id(8)))
        assertTrue(runCatching { api.edit(room, line, "changed") }.isFailure)
        assertTrue(requests.all { it.method == "GET" })
    }

    private fun enabled() = actor.put("capabilities", JSONObject().put("groupMessageDelete", 1))

    @Test fun deletionChecksTheLiveActorAndOriginalBeforeOneHumanOnlyRequest() = runBlocking {
        val original = row(24).put("threadRootId", id(20)).put("revision", 3)
        replies.add(200 to enabled())
        replies.add(200 to JSONArray().put(original).put(row(23, id(22)).put("threadRootId", id(20))))
        val history = api.history(room, threadRootId = id(20))
        assertFalse(history.messages.first().canDelete)
        val own = history.messages.last()
        assertTrue(own.canDelete)
        replies.add(200 to enabled())
        replies.add(200 to original)
        replies.add(200 to JSONObject().put("deleted", true))
        api.deleteMessage(room, own, "test-delete-24")
        assertEquals(listOf("GET", "GET", "GET", "GET", "DELETE"), requests.map { it.method })
        assertEquals("/v1/me", requests.elementAt(2).url.encodedPath)
        val write = requests.last()
        assertEquals("/v1/conversations/$room/messages/" + own.id, write.url.encodedPath)
        assertEquals(write.url, requests.elementAt(3).url)
        assertNull(write.header("X-Chat-Actor"))
        assertTrue(write.body!!.isOneShot())
        assertEquals(1, write.json().length())
        assertEquals("test-delete-24", write.json().getString("operationId"))
    }

    @Test fun deletionRejectsUnsupportedMaskedStaleOrForeignMessages() = runBlocking {
        val line = checkNotNull(row(1).chatLine(self, room, supportsDelete = true))
        assertFalse(checkNotNull(row(1).chatLine(self, room)).canDelete)
        for (invalid in listOf(row(1, id(4)), row(1).put("maskAttribution", JSONObject()),
            row(1).put("actingFor", id(7)), row(1).put("canDelete", false),
            row(1).put("origin", "system"), row(1).put("author", JSONObject().put("kind", "bot")))) {
            assertNotEquals(true, invalid.chatLine(self, room, supportsDelete = true)?.canDelete)
        }
        assertTrue(runCatching { api.deleteMessage(room, line.copy(canDelete = false)) }.isFailure)
        assertTrue(runCatching { api.deleteMessage(id(9), line) }.isFailure)
        assertTrue(runCatching { api.deleteMessage(room, line, "../invalid") }.isFailure)
        assertTrue(requests.isEmpty())
        replies.add(200 to actor.put("capabilities", JSONObject().put("groupMessageDelete", "1")))
        assertTrue(runCatching { api.deleteMessage(room, line) }.isFailure)
        assertEquals(1, requests.size)
        for (changed in listOf(row(1, id(50)), row(1).put("revision", 2), row(1).put("deleted", true),
            row(1).put("threadRootId", id(33)), row(1).put("conversationId", id(9)), row(2),
            row(1).put("content", row(9).getJSONArray("content")), row(1).put("replyCount", 3))) {
            replies.add(200 to enabled())
            replies.add(200 to changed)
            assertTrue(runCatching { api.deleteMessage(room, line) }.isFailure)
        }
        changeOwner = true
        replies.add(200 to enabled())
        val failure = runCatching { api.deleteMessage(room, line) }.exceptionOrNull() as ChatError
        assertEquals("OWNER_CHANGED", failure.code)
        assertTrue(requests.all { it.method == "GET" })
    }

    @Test fun deletionDoesNotAcceptAmbiguousReceiptsOrReplayOnAuthOrServerFailures() = runBlocking {
        val line = checkNotNull(row(1).chatLine(self, room, supportsDelete = true))
        fun receipt() = JSONObject().put("deleted", true)
        val cases = listOf(
            200 to JSONObject().put("deleted", "true"), 200 to JSONObject().put("ok", true),
            200 to receipt().put("ok", false), 200 to receipt().put("error", JSONObject()),
            200 to receipt().put("success", false), 200 to (receipt().toString() + "{}"),
            200 to receipt().put("messageId", id(92)), 200 to receipt().put("threadRootId", id(2)),
            200 to receipt().put("roomId", id(801)), 200 to receipt().put("operationId", "different"),
            202 to receipt(), 204 to JSONObject(), 503 to JSONObject(),
            401 to JSONObject().put("code", "TOKEN_EXPIRED"), 403 to JSONObject().put("code", "MESSAGE_DELETE_FORBIDDEN")
        )
        for ((status, result) in cases) {
            replies.add(200 to enabled())
            replies.add(200 to row(1))
            replies.add(status to result)
            val failure = runCatching { api.deleteMessage(room, line) }.exceptionOrNull() as ChatError
            if (status !in listOf(401, 403)) assertEquals("MESSAGE_DELETE_UNCONFIRMED", failure.code)
        }
        assertEquals(cases.size, requests.count { it.method == "DELETE" })
        assertEquals(cases.size * 3, requests.size)
    }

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

    @Test fun compactReceiptUsesOnlyTheSentPayloadAndGrantsNoEditingRights() = runBlocking {
        replies.add(200 to actor.put("capabilities", JSONObject().put("groupMessageDelete", 1)))
        val ack = JSONObject().put("id", id(8)).put("seq", "9223372036854775909")
            .put("operationId", "test-message-8").put("createdAt", "2026-04-14T06:00:00Z")
        replies.add(201 to ack)
        val line = api.send(room, "First", "test-message-8", title = " Topic ")
        assertTrue(line.mine)
        assertEquals("9223372036854775909", line.seq)
        assertEquals("Topic\nFirst", line.text)
        assertEquals(self, line.authorId)
        assertFalse(line.editable)
        assertFalse(line.canDelete)
        assertEquals(listOf("GET", "POST"), requests.map { it.method })
    }

    @Test fun idAloneResolvesOneMessageWithoutReposting() = runBlocking {
        replies.add(200 to actor)
        replies.add(201 to JSONObject().put("id", id(8)))
        replies.add(200 to row(8))
        assertEquals("消息8", api.send(room, "消息8").text)
        assertEquals(listOf("GET", "POST", "GET"), requests.map { it.method })
        assertEquals("/v1/conversations/$room/messages/" + id(8), requests.last().url.encodedPath)
    }

    @Test fun invalidSendAcknowledgementsNeverBorrowIdentityOrCauseAReplay() = runBlocking {
        replies.add(200 to actor)
        val variants = listOf("id" to "../other", "authorId" to id(9), "threadRootId" to id(7),
            "seq" to "-1", "conversationId" to id(500), "operationId" to "other-message-8",
            "content" to JSONObject(), "author" to JSONObject().put("kind", "bot"),
            "deleted" to true, "ok" to false, "error" to JSONObject())
        for ((key, value) in variants) {
            replies.add(201 to JSONObject().put("id", id(8)).put("seq", "5").put(key, value))
            val failure = runCatching { api.send(room, "消息8") }.exceptionOrNull() as ChatError
            assertEquals(key, "MESSAGE_UNCONFIRMED", failure.code)
        }
        assertEquals(variants.size, requests.count { it.method == "POST" })
        assertEquals(1, requests.count { it.method == "GET" })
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
