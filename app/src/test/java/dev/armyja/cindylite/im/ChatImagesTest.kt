package dev.armyja.cindylite.im

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.TaskAttachment
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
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

class ChatImagesTest : LocalizedTest() {
    private val room = UUID.randomUUID().toString()
    private val media = UUID.randomUUID().toString()
    private val human = UUID.randomUUID().toString()
    private val png = TaskAttachment("demo.png", "image/png", Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII="))
    private val seen = ConcurrentLinkedQueue<Request>()
    @Volatile private var account = "mock"
    private var shortReceipt = false
    private var location = "https://store.example.invalid/item?sig=not-real"
    private var putStatus = 200
    private var switchOwner = false
    private val signed = "https://oss.cindy.app/fixture/image?signature=fixture-only"
    private fun metadata() = JSONObject().put("name", png.name).put("type", png.mime)
        .put("size", png.bytes.size.toString()).put("url", signed)
    private var download = metadata()
    private var thumbnail = metadata().put("variant", "thumbnail").put("url", "https://oss.cindy.app/preview")
    private var thumbnailStatus = 200
    private var previewStatus = 200
    private var file = png.bytes
    private var downloadStatus = 200
    private var contentType = png.mime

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
            media -> if (request.url.queryParameter("variant") == "thumbnail")
                request.reply(thumbnailStatus, thumbnail) else request.reply(200, download)
            "complete" -> request.reply(204, "")
            "messages" -> if (shortReceipt) request.reply(201, JSONObject().put("id", UUID.randomUUID().toString())
                .put("seq", "5")) else request.reply(201, request.json().put("id", UUID.randomUUID().toString())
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
        if (request.method == "GET") {
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (request.url.encodedPath == "/preview") previewStatus else downloadStatus)
                .message("fixture").body(file.toResponseBody(contentType.toMediaType()))
                .build()
        } else request.reply(putStatus, "")
    }.build()

    @Test fun compactReceiptPreservesUploadedAttachmentAndDoesNotUploadAgain() = runBlocking {
        shortReceipt = true
        val line = api.sendImageVia(room, png, "图片说明", storage)
        assertEquals(listOf(media), line.imageIds)
        assertEquals("图片说明", line.text)
        assertEquals(mapOf(media to png.name), line.mediaLabels)
        assertEquals(listOf("GET", "POST", "PUT", "POST", "POST"), seen.map { it.method })
    }

    @Test fun transferIsIsolatedAndMessageUsesSealedId() = runBlocking {
        val line = api.sendImageVia(room, png, "图片说明", storage)
        assertTrue(line.mine)
        assertEquals(listOf(media), line.imageIds)
        assertEquals("图片说明", line.text)
        assertEquals(mapOf(media to png.name), line.mediaLabels)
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

    @Test fun imageOnlyTopicPostRetainsMentionAndDoesNotExposeStorageUrl() = runBlocking {
        val root = UUID.randomUUID().toString()
        val member = UUID.randomUUID().toString()
        val line = api.sendImageVia(room, png, "", storage, listOf(member), threadRootId = root)
        assertEquals(root, line.threadRootId)
        assertEquals(listOf(media), line.imageIds)
        val message = seen.last().json()
        assertEquals(member, message.getJSONArray("mentions").getString(0))
        assertEquals(root, message.getString("threadRootId"))
        assertFalse(message.toString().contains(location))
        assertEquals(1, message.getJSONArray("content").length())
    }

    @Test fun verifiedBoundsArriveBeforePixelsWithoutFetchingOriginal() = runBlocking {
        thumbnail.put("width", 360).put("height", 180).put("mediaId", media).put("roomId", room)
        val widths = mutableListOf<Int>()
        val photo = api.readChatMediaVia(room, media, storage, thumbnail = true) {
            assertEquals(1, seen.size)
            assertEquals(180, it.height)
            widths.add(it.width)
        }
        assertEquals(listOf(360), widths)
        assertEquals(360, photo.pictureSize?.width)
        assertEquals(2, seen.size)
        assertEquals("/preview", seen.last().url.encodedPath)
        thumbnail.put("roomId", UUID.randomUUID().toString())
        runCatching { api.readChatMediaVia(room, media, storage, thumbnail = true) { widths.add(it.width) } }
        assertEquals(listOf(360), widths)
    }

    @Test fun thumbnailCanRenderWithoutFetchingAnOversizedOriginal() = runBlocking {
        download = metadata().put("size", TaskAttachment.MAX_BYTES + 1)
        val picture = api.readImageVia(room, media, storage, thumbnail = true)
        assertArrayEquals(png.bytes, picture.bytes)
        assertEquals(2, seen.size)
        assertEquals("variant=thumbnail", seen.first().url.query)
        assertEquals("/preview", seen.last().url.encodedPath)
        assertNull(seen.last().header("Authorization"))
        assertTrue(runCatching { api.readImageVia(room, media, storage, thumbnail = false) }.isFailure)
        assertNull(seen.last().url.query)
        assertEquals(3, seen.size)
    }

    private fun document(type: String? = "application/octet-stream") = metadata()
        .put("name", "AGENTS.md").put("type", type).put("size", file.size)

    @Test fun markdownRecognizesGenericAndMissingMimeWithoutDownloadingUntilOpened() = runBlocking {
        file = "\uFEFF# 说明\r\n\r\n第一段".toByteArray()
        contentType = "text/plain; charset=utf-8"
        for (type in listOf(null, "", "application/octet-stream", "text/plain", "text/markdown; charset=UTF-8")) {
            seen.clear()
            thumbnail = document(type)
            download = document(type)
            val stub = api.readImageVia(room, media, storage, thumbnail = true)
            assertEquals("AGENTS.md", stub.name)
            assertEquals(CHAT_MARKDOWN, stub.mime)
            assertTrue(stub.bytes.isEmpty())
            assertEquals("chat.cindy.app", seen.single().url.host)
            val original = api.readImageVia(room, media, storage)
            assertEquals("# 说明\n\n第一段", original.markdownText())
            assertEquals(listOf("variant=thumbnail", null, "signature=fixture-only"), seen.map { it.url.query })
            assertNull(seen.last().header("Authorization"))
            assertNull(seen.last().header("Cookie"))
        }
    }

    @Test fun documentsRejectDangerousLocationsCrossRoomFilesAndOversizeBeforeObjectRead() = runBlocking {
        for (invalid in listOf(
            document().put("size", MAX_CHAT_MARKDOWN + 1), document().put("name", "../AGENTS.md"),
            document().put("name", "evil\u202E.md"), document().put("name", "AGENTS.md.exe"),
            document("text/plain;charset=iso-8859-1"), document("text/html"), document("image/svg+xml"),
            document().put("url", "file:///private.md"), document().put("url", "https://127.0.0.1/a?sig=x"),
            document().put("roomId", "elsewhere"), document().put("mediaId", UUID.randomUUID().toString()),
            document().put("variant", "thumbnail")
        )) {
            download = invalid
            assertTrue(runCatching { api.readImageVia(room, media, storage) }.isFailure)
        }
        assertTrue(seen.all { it.url.host == "chat.cindy.app" })
    }

    @Test fun markdownRequiresUnambiguousUtf8AndAStableOwner() = runBlocking {
        contentType = "application/octet-stream"
        for (bad in listOf(byteArrayOf(0xc3.toByte(), 0x28), "hi\u0000there".toByteArray(),
            "hello\u202Eexample".toByteArray(), png.bytes, "   \n".toByteArray())) {
            file = bad
            download = document()
            assertTrue(runCatching { api.readImageVia(room, media, storage) }.isFailure)
        }
        file = "Hello".toByteArray()
        download = document()
        for (invalid in listOf("text/html", "text/plain; charset=utf-16", "image/jpeg")) {
            contentType = invalid
            assertTrue(runCatching { api.readImageVia(room, media, storage) }.isFailure)
        }
        contentType = "text/markdown"
        switchOwner = true
        val failure = runCatching { api.readImageVia(room, media, storage) }.exceptionOrNull() as ChatError
        assertEquals("OWNER_CHANGED", failure.code)
    }

    @Test fun absentOrBrokenThumbnailFallsBackToTheAuthorizedOriginalAtMostOnce() = runBlocking {
        thumbnailStatus = 404
        assertArrayEquals(png.bytes, api.readImageVia(room, media, storage, thumbnail = true).bytes)
        assertEquals(listOf("variant=thumbnail", null, "signature=fixture-only"), seen.map { it.url.query })
        seen.clear()
        thumbnailStatus = 200
        previewStatus = 403
        assertArrayEquals(png.bytes, api.readImageVia(room, media, storage, thumbnail = true).bytes)
        assertEquals(listOf("chat.cindy.app", "oss.cindy.app", "chat.cindy.app", "oss.cindy.app"),
            seen.map { it.url.host })
        seen.clear()
        thumbnail = metadata() // The server already provided the original.
        downloadStatus = 403
        assertTrue(runCatching { api.readImageVia(room, media, storage, thumbnail = true) }.isFailure)
        assertEquals(2, seen.size)
    }

    @Test fun deniedInvalidOrCrossAccountPreviewDoesNotFallBack() = runBlocking {
        for (status in listOf(403, 429)) {
            thumbnailStatus = status
            assertTrue(runCatching { api.readImageVia(room, media, storage, thumbnail = true) }.isFailure)
        }
        thumbnailStatus = 200
        val valid = thumbnail
        thumbnail = metadata().put("variant", "thumbnail").put("url", "https://untrusted.invalid/image.png")
        assertTrue(runCatching { api.readImageVia(room, media, storage, thumbnail = true) }.isFailure)
        assertEquals(3, seen.size)
        assertTrue(seen.all { it.url.host == "chat.cindy.app" && it.url.query == "variant=thumbnail" })
        seen.clear()
        thumbnail = valid
        switchOwner = true
        val result = runCatching { api.readImageVia(room, media, storage, thumbnail = true) }.exceptionOrNull()
        assertEquals("OWNER_CHANGED", (result as ChatError).code)
        assertEquals(2, seen.size)
    }

    @Test fun roomCanAuthorizeAnExternalSignedObjectWithoutSharingCredentials() = runBlocking {
        val target = "https://bucket.storage.example/video/photo.png?X-Amz-Signature=fixture-only"
        thumbnail.put("url", target).put("name", "screenshot 12:45.png")
        val result = api.readImageVia(room, media, storage, thumbnail = true)
        assertEquals("screenshot 12_45.png", result.name)
        assertArrayEquals(png.bytes, result.bytes)
        assertEquals(target, seen.last().url.toString())
        assertNull(seen.last().header("Authorization"))
        assertNull(seen.last().header("Cookie"))
        thumbnail.put("name", "long".repeat(80))
        assertEquals("image.png", api.readImageVia(room, media, storage, thumbnail = true).name)
        for (bad in listOf("http://bucket.storage.example/file?signature=x", "https://127.0.0.1/a?signature=x",
                "https://storage.local/a?signature=x", "https://storage.internal/a?signature=x")) {
            thumbnail.put("url", bad)
            assertTrue(runCatching { api.readImageVia(room, media, storage, thumbnail = true) }.isFailure)
            assertEquals("chat.cindy.app", seen.last().url.host)
        }
    }

    @Test fun readsMetadataFromTheRoomAndDownloadsWithoutChatCredentials() = runBlocking {
        val image = api.readImageVia(room, media, storage)
        assertEquals(png.name, image.name)
        assertEquals(png.mime, image.mime)
        assertArrayEquals(png.bytes, image.bytes)
        assertEquals(listOf("GET", "GET"), seen.map { it.method })
        val request = seen.first()
        assertEquals("https://chat.cindy.app/v1/conversations/$room/media/$media", request.url.toString())
        assertEquals("Bearer test-token", request.header("Authorization"))
        val objectRequest = seen.last()
        assertEquals(signed, objectRequest.url.toString())
        for (header in listOf("Authorization", "Cookie", "X-Chat-Actor", "X-Chat-Join-Control")) {
            assertNull(objectRequest.header(header))
        }
        assertFalse(storage.followRedirects)
        assertFalse(storage.followSslRedirects)
        download = metadata().put("size", png.bytes.size).put("conversationId", room).put("id", media)
        contentType = "application/octet-stream"
        assertArrayEquals(png.bytes, api.readImageVia(room, media, storage).bytes)
    }

    @Test fun metadataIsBoundToTheRequestedRoomAndAValidatedDownloadTarget() = runBlocking {
        assertTrue(runCatching { api.readImageVia("../$room", media, storage) }.isFailure)
        assertTrue(runCatching { api.readImageVia(room, "https://oss.cindy.app/", storage) }.isFailure)
        assertTrue(seen.isEmpty())
        for (value in listOf(
            metadata().put("url", "https://oss.cindy.app.example.invalid/photo"),
            metadata().put("url", "https://oss.cindy.app:8080/photo"),
            metadata().put("url", "http://oss.cindy.app/photo"),
            metadata().put("url", "https://other.invalid@oss.cindy.app/photo"),
            metadata().put("url", "https://127.0.0.1/photo"),
            metadata().put("name", "../photo.png"),
            metadata().put("type", "image/svg+xml"),
            metadata().put("type", "application/pdf"),
            metadata().put("size", 1.25),
            metadata().put("size", 0),
            metadata().put("size", TaskAttachment.MAX_BYTES + 1),
            metadata().put("id", UUID.randomUUID().toString()),
            metadata().put("conversationId", UUID.randomUUID().toString())
        )) {
            download = value
            assertTrue(runCatching { api.readImageVia(room, media, storage) }.isFailure)
        }
        assertTrue(seen.all { it.url.host == "chat.cindy.app" })
    }

    @Test fun noPartialRedirectedSpoofedOrPreviousAccountBytesAreReturned() = runBlocking {
        for (bytes in listOf(png.bytes + byteArrayOf(1), png.bytes.dropLast(1).toByteArray(),
            ByteArray(png.bytes.size))) {
            file = bytes
            assertTrue(runCatching { api.readImageVia(room, media, storage) }.isFailure)
        }
        file = png.bytes
        contentType = "text/html"
        assertTrue(runCatching { api.readImageVia(room, media, storage) }.isFailure)
        contentType = png.mime
        downloadStatus = 307
        val failure = runCatching { api.readImageVia(room, media, storage) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(failure?.message.orEmpty().contains("fixture-only"))
        downloadStatus = 200
        switchOwner = true
        val stale = runCatching { api.readImageVia(room, media, storage) }.exceptionOrNull() as ChatError
        assertEquals("OWNER_CHANGED", stale.code)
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
