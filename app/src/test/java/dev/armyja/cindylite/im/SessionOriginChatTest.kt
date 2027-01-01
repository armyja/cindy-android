package dev.armyja.cindylite.im

import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class SessionOriginChatTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val self = id(1)
    private val peer = id(2)
    private val room = id(3)
    private val partnerText = "〔来自伙伴「Cindy 管家」〕\n伙伴来信"
    private val taskText = "〔来自任务「DeviceHub 自动网络发现」〕\n任务正文"
    private val plainPrefix = "〔来自伙伴「伪造前缀」〕\n普通正文"

    private fun row(
        n: Int, author: String, kind: String, text: String,
        imported: Boolean = false, media: Boolean = false
    ) = JSONObject()
        .put("id", id(100 + n)).put("seq", n.toString()).put("authorId", author)
        .put("conversationId", room).put("revision", 1)
        .put("createdAt", "2026-01-03T09:00:0${n}Z")
        .put("author", JSONObject().put("id", author).put("kind", kind)
            .put("name", if (kind == "bot") "小安" else "我"))
        .apply { if (imported) put("origin", "import") }
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)).apply {
            if (media) put(JSONObject().put("type", "media").put("mediaId", id(88)).put("caption", "photo.png"))
        })

    private val rows = listOf(
        row(5, self, "human", partnerText, imported = true, media = true),
        row(4, self, "human", taskText, imported = true),
        row(3, self, "human", plainPrefix),
        row(2, peer, "bot", partnerText, imported = true),
        row(1, peer, "bot", "普通回复")
    )

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val body = when {
            path == "/v1/me" -> JSONObject().put("actor", JSONObject().put("id", self).put("kind", "human"))
            path == "/v1/conversations" && request.method == "POST" -> JSONObject().put("id", room)
            path == "/v1/preferences" -> JSONArray()
            path == "/v1/conversations/$room/messages" -> JSONArray(rows)
            else -> JSONObject()
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("mock")
            .body(body.toString().toResponseBody()).build()
    }.build()

    @Test fun structuredChatLineSessionSourceKeepsTransportMineButDisablesOwnEdits() {
        val source = JSONObject().put("origin", JSONObject().put("kind", "session")
            .put("senderSessionId", "device-a::session-b")
            .put("senderMessageClientId", "source-message-1")
            .put("senderSessionTitle", "来源任务")
            .put("senderBotId", "bot-1")
            .put("senderBotName", "来源伙伴"))
        val row = row(6, self, "human", "结构化来源正文").put("conversationKind", "group")
            .put("agentMeta", source)
        val line = requireNotNull(row.chatLine(self, room, supportsDelete = true))
        assertTrue(line.mine)
        assertNotNull(line.sessionOrigin)
        assertEquals("来源伙伴", line.sessionOrigin?.senderBotName)
        assertFalse(line.editable)
        assertFalse(line.canDelete)
        assertEquals("结构化来源正文", line.text)
    }

    @Test fun cloudPrivateMirrorCharsBecomeSessionMessagesWithoutChangingTransportOrOwnOps() = runBlocking {
        val api = ChatApi(http, { "account" }) { "fake" }
        val state = Conversations(this, api)
        try {
            state.open(ConversationTarget(actor = CompanionActor(peer, "writer", "小安", "mac")))
            withTimeout(5_000) { while (!state.ready || state.historyBusy) yield() }

            val partner = state.messages.single { it.id == id(105) }
            assertEquals("session", partner.role)
            assertEquals("伙伴来信", partner.text)
            assertNull(partner.author)
            assertFalse(partner.canEdit)
            assertFalse(partner.canFork)
            assertEquals("Cindy 管家", partner.sessionOrigin?.senderBotName)
            assertTrue(partner.sessionOrigin?.mirrorBuddy == true)
            assertEquals(listOf(id(88)), partner.imageIds)
            assertEquals("photo.png", partner.mediaLabels[id(88)])
            val partnerLine = requireNotNull(state.line(id(105)))
            assertTrue(partnerLine.mine)
            assertTrue(partnerLine.imported)
            assertFalse(state.canQuoteOwn(id(105)))

            val task = state.messages.single { it.id == id(104) }
            assertEquals("session", task.role)
            assertEquals("任务正文", task.text)
            assertEquals("DeviceHub 自动网络发现", task.sessionOrigin?.senderSessionTitle)
            assertFalse(task.sessionOrigin?.mirrorBuddy == true)
            assertFalse(state.canQuoteOwn(id(104)))

            val ordinary = state.messages.single { it.id == id(103) }
            assertEquals("user", ordinary.role)
            assertNull(ordinary.sessionOrigin)
            assertEquals(plainPrefix, ordinary.text)
            assertTrue(state.canQuoteOwn(id(103)))

            val bot = state.messages.single { it.id == id(102) }
            assertEquals("assistant", bot.role)
            assertNull(bot.sessionOrigin)
            assertEquals(partnerText, bot.text)
            assertFalse(state.canQuoteOwn(id(102)))
            assertEquals("普通回复", state.messages.single { it.id == id(101) }.text)
        } finally {
            state.clear()
        }
    }
}
