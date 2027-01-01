package dev.armyja.cindylite.notify

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.auth.AccountVault
import dev.armyja.cindylite.auth.CindyAuth
import dev.armyja.cindylite.auth.SessionVault
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class NoticeStreamsTest : LocalizedTest() {
    private val owner = "user-1"
    private val actor = UUID(0, 10).toString()
    private val event = UUID(0, 11).toString()

    private fun payload(category: String, recipient: String, extra: JSONObject = JSONObject()) = JSONObject()
        .put("category", category).put("recipientId", recipient)
        .put("collapseId", event).put("title", "标题").put("body", "正文预览").apply {
            for (key in extra.keys()) put(key, extra.opt(key))
        }

    @Test fun classifiesOnlyVerifiedMatchedCategoriesAndHidesUnsafePreview() {
        val chat = checkNotNull(parseNoticePayload(payload("chat-message", actor), actor, owner))
        assertEquals(NoticeKind.CHAT, chat.kind)
        assertEquals("chat/$event", chat.key)
        assertEquals("标题", chat.title)
        assertEquals("正文预览", chat.text)

        val done = checkNotNull(parseNoticePayload(
            payload("session-done", owner, JSONObject().put("notificationId", event)), actor, owner))
        assertEquals(NoticeKind.DONE, done.kind)
        assertEquals("done/$event", done.key)
        val error = checkNotNull(parseNoticePayload(payload("session-error", owner), actor, owner))
        assertEquals(NoticeKind.ERROR, error.kind)
        val reply = checkNotNull(parseNoticePayload(payload("session-needs-reply", owner), actor, owner))
        assertEquals(NoticeKind.REPLY, reply.kind)

        // Recipients must match the chat actor for chat messages and the account for task events.
        assertNull(parseNoticePayload(payload("chat-message", owner), actor, owner))
        assertNull(parseNoticePayload(payload("session-done", actor), actor, owner))
        assertNull(parseNoticePayload(JSONObject(payload("chat-message", actor).toString()).apply { remove("recipientId") }, actor, owner))
        // Hidden/encrypted or unrelated categories never emit.
        assertNull(parseNoticePayload(payload("chat-message", actor, JSONObject().put("deepLink", "cindy://agent-net-notification?x=1")), actor, owner))
        assertNull(parseNoticePayload(payload("chat-message", actor, JSONObject().put("encryptedPayload", "opaque")), actor, owner))
        assertNull(parseNoticePayload(payload("task-badge", actor), actor, owner))
        assertNull(parseNoticePayload(payload("live-activity", owner), actor, owner))
        assertNull(parseNoticePayload(payload("other", actor), actor, owner))
        // Generic type is allowed when preview text is absent; unsafe markup hides preview fields.
        val generic = checkNotNull(parseNoticePayload(
            JSONObject().put("category", "session-error").put("recipientId", owner)
                .put("notificationId", event).put("body", "\u202Ehidden"), actor, owner))
        assertNull(generic.title)
        assertNull(generic.text)
        val over = "路".repeat(500)
        val clipped = checkNotNull(parseNoticePayload(
            payload("chat-message", actor, JSONObject().put("body", over)), actor, owner))
        assertTrue(clipped.text!!.length <= NOTICE_PREVIEW_TEXT)
        // Malformed event IDs are dropped; the key never contains message text.
        assertNull(parseNoticePayload(payload("chat-message", actor, JSONObject().put("collapseId", "../${event}")), actor, owner))
        assertFalse(chat.key.contains("正文预览"))
        assertNull(parseNoticePayload(payload("chat-message", actor, JSONObject().put("collapseId", "bad")), null, owner))
    }

    @Test fun inboxRowsAreBoundedUuidAndCursorValidated() {
        val valid = JSONObject().put("cursor", "2026-01-01T00:00:00Z").put("id", event)
            .put("payload", payload("chat-message", actor))
        val page = org.json.JSONArray().put(valid).put(JSONObject().put("cursor", "x"))
            .put(JSONObject().put("cursor", "y").put("id", "not-uuid").put("payload", JSONObject()))
        val rows = parseInboxPage(page.toString())
        assertEquals(1, rows.size)
        assertEquals("2026-01-01T00:00:00Z", rows.single().cursor)
        assertEquals(event, rows.single().id)
        assertTrue(parseInboxPage("{").isEmpty())
        assertTrue(parseInboxPage("[" + (0..NOTICE_INBOX_PAGE).joinToString(",") { "{}" } + "]").isEmpty())
        assertNull(safeInboxCursor("bad\ncursor"))
        assertNull(safeInboxCursor("x".repeat(129)))
    }

    @Test fun sseDecoderHandlesCommentsMultipleDataLinesCursorAndOverflow() {
        val decoder = NoticeSseDecoder()
        assertNull(decoder.line(": keepalive"))
        assertNull(decoder.line("event: notification"))
        assertNull(decoder.line("id: 123-7"))
        assertNull(decoder.line("data: {\"category\":\"session-done\","))
        assertNull(decoder.line("data: \"recipientId\":\"user-1\"}"))
        val event = checkNotNull(decoder.line(""))
        assertEquals("notification", event.event)
        assertEquals("123-7", event.id)
        assertTrue(event.data.contains("session-done"))
        assertEquals("123-7", sseAfterCandidate(event))
        // Invalid SSE IDs never become after cursors.
        val cursor = checkNotNull(decoder.line("event: cursor").let { decoder.line("data: 12-3") }.let { decoder.line("") })
        assertEquals("12-3", sseAfterCandidate(cursor))
        val invalid = checkNotNull(decoder.line("id: ../bad").let { decoder.line("event: cursor") }.let { decoder.line("data: 1:1") }.let { decoder.line("") })
        assertNull(sseAfterCandidate(invalid))
        // Oversized data is discarded instead of retained.
        val small = NoticeSseDecoder(maxData = 8)
        small.line("event: notification")
        small.line("data: ${"x".repeat(32)}")
        assertNull(small.line(""))
    }

    @Test fun backoffIsExponentialAndSeenDeduplicatesWithBound() {
        val backoff = NoticeBackoff(1_000L, 4_000L)
        assertEquals(1_000L, backoff.nextDelay())
        assertEquals(2_000L, backoff.nextDelay())
        assertEquals(4_000L, backoff.nextDelay())
        assertEquals(4_000L, backoff.nextDelay())
        backoff.reset()
        assertEquals(1_000L, backoff.nextDelay())

        val seen = NoticeSeen(limit = 3)
        assertTrue(seen.add("chat/$event"))
        assertFalse(seen.add("chat/$event"))
        assertTrue(seen.add("done/1"))
        assertTrue(seen.add("error/2"))
        assertTrue(seen.add("reply/3"))
        // Oldest entry evicted at the bound; key length is bounded too.
        assertTrue(seen.add("chat/$event"))
        assertFalse(seen.add("x".repeat(257)))
    }

    private class Vault : SessionVault {
        var stored: String? = null
        override val deviceId = UUID(0, 99).toString()
        override fun read(): String? = stored
        override fun write(refreshToken: String?) { stored = refreshToken }
    }

    private fun auth(id: String = owner): CindyAuth {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer().apply { request.body!!.writeTo(this) }.readUtf8()
            assertTrue(request.url.host == "auth.cindy.app")
            val reply = JSONObject().put("accessToken", "access").put("refreshToken", "next")
                .put("membership", JSONObject().put("id", id).put("displayName", "User"))
                .put("status", "ok")
            assertEquals(true, body.contains("refresh"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("ok").body(reply.toString().toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val accounts = AccountVault(Vault())
        accounts.save(id, "User", "refresh")
        accounts.pause()
        val auth = CindyAuth(accounts, client, "Test")
        runBlocking { auth.resumeAccount(id) }
        return auth
    }

    @Test fun runExitsImmediatelyForMismatchedOwnerWithoutTouchingNetwork() = runBlocking {
        val auth = auth()
        val network = OkHttpClient.Builder().addInterceptor { error("No network expected") }.build()
        NoticeStreams.run(network, auth, "other-owner") { fail("No notice should emit") }
    }
}
