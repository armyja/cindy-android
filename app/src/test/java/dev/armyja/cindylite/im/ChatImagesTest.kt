package dev.armyja.cindylite.im

import dev.armyja.cindylite.tasks.TaskAttachment
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class ChatImagesTest {
    private val room = UUID.randomUUID().toString()
    private val media = UUID.randomUUID().toString()
    private val human = UUID.randomUUID().toString()
    private val png = TaskAttachment("demo.png", "image/png", Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII="))
    private val seen = ConcurrentLinkedQueue<Request>()
    @Volatile private var account = "mock"
    private var location = "https://store.example.invalid/item?sig=not-real"
    private var putStatus = 200
    private var switchOwner = false

    private fun Request.bodyBytes(): ByteArray = Buffer().apply { body!!.writeTo(this) }.readByteArray()
    private fun Request.json() = JSONObject(bodyBytes().decodeToString())
    private fun Request.reply(code: Int, data: Any) = Response.Builder().request(this)
        .protocol(Protocol.HTTP_1_1).code(code).message("fixture")
        .body(data.toString().toResponseBody()).build()

    // Both mock interceptors terminate here. Neither has a path to chain.proceed.
    private val service = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        seen.add(request)
        when (request.url.pathSegments.last()) {
            "me" -> request.reply(200, JSONObject().put("actor", JSONObject().put("id", human).put("kind", "human")))
            "media" -> request.reply(200, JSONObject().put("id", media).put("uploadUrl", location))
            "complete" -> request.reply(204, "")
            "messages" -> request.reply(201, request.json().put("id", UUID.randomUUID().toString())
                .put("seq", "5").put("authorId", human).put("createdAt", "2026-03-01T04:00:00Z")
                .put("author", JSONObject().put("name", "人").put("kind", "human")))
            else -> request.reply(400, "{}")
        }
    }.build()
    private val api = ChatApi(service, { account }) { "test-token" }
    private val storage = imageUploads.newBuilder().addInterceptor { chain ->
        val request = chain.request()
        seen.add(request)
        if (switchOwner) account = "other"
        request.reply(putStatus, "")
    }.build()

    @Test fun transferIsIsolatedAndMessageUsesSealedId() = runBlocking {
        val line = api.sendImageVia(room, png, "图片说明", storage)
        assertTrue(line.mine)
        assertTrue(line.text.contains("图片说明"))
        assertEquals(listOf("GET", "POST", "PUT", "POST", "POST"), seen.map { it.method })
        val requests = seen.toList()
        assertEquals("/v1/conversations/$room/media", requests[1].url.encodedPath)
        assertEquals(png.bytes.size, requests[1].json().getInt("size"))
        val upload = requests[2]
        assertEquals(location, upload.url.toString())
        assertEquals("image/png", upload.header("Content-Type"))
        assertNull(upload.header("Authorization"))
        assertNull(upload.header("Cookie"))
        assertNull(upload.header("X-Chat-Join-Control"))
        assertArrayEquals(png.bytes, upload.bodyBytes())
        assertFalse(storage.followRedirects)
        assertEquals("/v1/conversations/$room/media/$media/complete", requests[3].url.encodedPath)
        assertEquals("seal:$media", requests[3].json().getString("operationId"))
        val message = requests[4].json()
        assertFalse(message.toString().contains("not-real"))
        assertEquals(media, message.getJSONArray("content").getJSONObject(1).getString("mediaId"))
    }

    @Test fun rejectsUnsafeDestinationOrInvalidImage() = runBlocking {
        for (bad in listOf("http://store.invalid/file", "https://user:pass@store.invalid/file",
            "https://127.0.0.1/file", "https://[::1]/file", "file:///image", "https://store.invalid/file#a")) {
            assertThrows(ChatError::class.java) { uploadTarget(bad) }
        }
        for (bad in listOf(png.copy(name = "../demo.png"), png.copy(bytes = byteArrayOf()),
            png.copy(mime = "image/jpeg"), png.copy(bytes = "not an image".toByteArray()))) {
            assertTrue(runCatching { api.sendImageVia(room, bad, "", storage) }.isFailure)
        }
        assertTrue(seen.isEmpty())
    }

    @Test fun redirectOrMembershipChangePreventsCompletion() = runBlocking {
        putStatus = 307
        assertTrue(runCatching { api.sendImageVia(room, png, "", storage) }.exceptionOrNull() is IOException)
        assertEquals("PUT", seen.last().method)
        putStatus = 200
        switchOwner = true
        val failure = runCatching { api.sendImageVia(room, png, "", storage) }.exceptionOrNull() as ChatError
        assertEquals("OWNER_CHANGED", failure.code)
        assertFalse(seen.any { it.url.pathSegments.last() in listOf("complete", "messages") })
    }
}
