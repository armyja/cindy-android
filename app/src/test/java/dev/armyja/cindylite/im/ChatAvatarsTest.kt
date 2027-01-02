package dev.armyja.cindylite.im

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class ChatAvatarsTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val room = id(10_000)
    private val google = "https://lh3.googleusercontent.com/a/photo=s96-c"
    private val cdn = "https://chat.example.org/avatar/u?size=80&v=4"

    @Test fun everySourceUsesFirstValidPicture() {
        val data = JSONObject().put("groupAvatar", PRESET_DASH).put("avatar", google)
            .put("defaultAvatarUrl", cdn).put("avatarUrl", PRESET_LIZI)
        assertEquals(PRESET_DASH, data.memberPicture())
        assertEquals(PRESET_DASH, data.groupPicture())
        assertEquals(google, data.put("groupAvatar", "http://chat.example.org").memberPicture())
        assertEquals(cdn, data.put("avatar", JSONObject.NULL).memberPicture())
        assertEquals(PRESET_LIZI, data.put("defaultAvatarUrl", 123).memberPicture())
        assertNull(data.put("avatarUrl", "plain").memberPicture())
    }

    @Test fun publicUrlsRequireCredentialFreeHttpsAndDns() {
        listOf(cdn, google, "https://oss.cindy.app/a.webp").forEach { assertEquals(it, chatPicture(it)) }
        listOf("http://chat.example.org/a", "https://@chat.example.org/a", "https://u:p@chat.example.org/",
            "https://localhost/a", "https://box.local/a", "https://127.0.0.1/a", "https://[::1]/a",
            "https://2130706433", "https://chat.example.org/\na", "file:///a", "data:image/png;base64,a",
            "https://chat.example.org/#bad", "https://chat.example.org/" + "x".repeat(4096)
        ).forEach { assertNull(it.take(60), chatPicture(it)) }
    }

    @Test fun presetsSequencesAndGraphemes() {
        listOf(PRESET_CINDY, PRESET_LIZI, PRESET_DASH, "👩🏽‍💻", "👨‍👩‍👧‍👦", "🇨🇳", "1️⃣", "☀️")
            .forEach { assertEquals(it, chatPicture(it)) }
        listOf("👩".repeat(9), "alice🥰", "cindy://avatar/preset/other", "\u202e🧊", "\u200d",
            "1234\u20e3", "#*\u20e3", "\ufe0f\u20e3", "\u20e3")
            .forEach { assertNull(chatPicture(it)) }
    }

    private fun member(n: Int) = JSONObject().put("kind", "human").put("state", "joined")
        .put("conversationId", room).put("name", "Member $n").put("id", id(n)).put("role", "member")

    @Test fun snapshotRejectsStaleMembersAndUsesActorsOnlyForMatchingFaces() {
        val members = JSONArray().put(member(1).put("avatar", "🐥"))
            .put(member(2).put("state", "left").put("avatar", google))
            .put(member(3).put("conversationId", id(7)).put("avatar", "🐦"))
            .put(member(4).put("defaultAvatarUrl", cdn)).put(member(5).put("kind", "bot"))
        val data = JSONObject().put("members", members)
            .put("room", JSONObject().put("kind", "group").put("id", room))
        assertEquals(mapOf(id(1) to "🐥", id(4) to cdn), data.snapshotPictures(room))
        val actor = CompanionActor(id(5), "bot", "Bot", "host", PRESET_CINDY)
        assertEquals(listOf(PRESET_CINDY, cdn), data.groupFaces(id(1), mapOf(id(5) to actor)).map { it.avatar })
        for (n in 6..200) members.put(member(n).put("avatar", "🐥"))
        assertEquals(128, data.snapshotPictures(room).size)
        val big = JSONArray((0..50).map { member(it).put("avatar", google + "a".repeat(3000)) })
        assertEquals(5, data.put("members", big).snapshotPictures(room).size)
    }

    @Test fun retryOnlyTransientDirectoryErrors() = runTest {
        for ((error, attempts) in listOf(503 to 2, 403 to 1, 429 to 1, 502 to 3)) {
            val calls = AtomicInteger()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                var code = 200
                val body = when (req.url.encodedPath) {
                    "/v1/me" -> JSONObject().put("actor", member(1))
                    "/v1/conversations/$room/members" -> {
                        if (calls.incrementAndGet() == 1 || error == 502) {
                            code = error
                            JSONObject().put("error", JSONObject().put("code", "NETWORK"))
                        } else JSONArray().put(member(1)).put(member(2).put("groupAvatar", PRESET_DASH))
                    }
                    else -> error("Unexpected route")
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("mock")
                    .body(body.toString().toResponseBody()).build()
            }.build()
            val revoked = mutableListOf<String>()
            val pages = GroupPages(this, ChatApi(http, { "account" }) { "fake" }, { revoked += it }) { room }
            pages.loadMembers()
            pages.loadMembers()
            coroutineContext.job.children.toList().joinAll()
            assertEquals("HTTP $error", attempts, calls.get())
            assertEquals(error == 403, pages.directoryRevoked)
            assertEquals(if (error == 403) listOf(room) else emptyList(), revoked)
            if (error == 503) assertEquals(PRESET_DASH, pages.directory?.get(id(2))?.avatar)
            else assertNull(pages.directory)
            pages.clear()
            assertFalse(pages.directoryRevoked)
        }
    }
}
