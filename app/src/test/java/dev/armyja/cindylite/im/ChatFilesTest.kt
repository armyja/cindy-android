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
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class ChatFilesTest : LocalizedTest() {
    private val room = UUID.randomUUID().toString()
    private val media = UUID.randomUUID().toString()
    private val human = UUID.randomUUID().toString()
    private val pdf = TaskAttachment("report.pdf", "application/pdf", "%PDF-1.4 sample".toByteArray())
    private val seen = ConcurrentLinkedQueue<Request>()
    private val signed = "https://oss.cindy.app/fixture/report.pdf?signature=fixture-only"
    private var bytes = pdf.bytes
    private var contentType = "application/pdf"
    private var metadata = JSONObject().put("name", pdf.name).put("type", pdf.mime)
        .put("size", pdf.bytes.size.toString()).put("url", signed)
    private var downloadStatus = 200

    private fun Request.json() = JSONObject(Buffer().apply { body!!.writeTo(this) }.readUtf8())
    private fun Request.reply(code: Int, data: Any) = Response.Builder().request(this)
        .protocol(Protocol.HTTP_1_1).code(code).message("fixture")
        .body(data.toString().toResponseBody()).build()

    private val service = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        seen.add(request)
        when (request.url.pathSegments.last()) {
            "me" -> request.reply(200, JSONObject().put("actor", JSONObject().put("id", human).put("kind", "human")))
            "media" -> request.reply(200, JSONObject().put("id", media).put("uploadUrl", signed))
            media -> if (request.url.queryParameter("variant") == "thumbnail")
                request.reply(200, JSONObject(metadata.toString()).put("variant", "thumbnail")) else request.reply(200, metadata)
            "complete" -> request.reply(204, "")
            "messages" -> request.reply(201, request.json().put("id", UUID.randomUUID().toString())
                .put("seq", "5").put("authorId", human).put("createdAt", "2026-03-01T04:00:00Z")
                .put("author", JSONObject().put("name", "人").put("kind", "human")))
            else -> request.reply(400, "{}")
        }
    }.build()
    private val api = ChatApi(service, { "mock" }) { "test-token" }
    private val storage = imageUploads.newBuilder().addInterceptor { chain ->
        val request = chain.request()
        seen.add(request)
        if (request.method == "GET") {
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(downloadStatus)
                .message("fixture").body(bytes.toResponseBody(contentType.toMediaType())).build()
        } else request.reply(200, "")
    }.build()

    @Test fun genericFileUploadsWithSealedIdAndCaptionName() = runBlocking {
        val line = api.sendAttachmentVia(room, pdf, "请查收", storage)
        assertTrue(line.mine)
        assertEquals(listOf(media), line.imageIds)
        assertEquals(mapOf(media to pdf.name), line.mediaLabels)
        assertEquals("请查收", line.text)
        assertEquals(listOf("GET", "POST", "PUT", "POST", "POST"), seen.map { it.method })
        val requests = seen.toList()
        val prepare = requests[1].json()
        assertEquals("report.pdf", prepare.getString("name"))
        assertEquals("application/pdf", prepare.getString("type"))
        assertEquals(pdf.bytes.size, prepare.getInt("size"))
        val upload = requests[2]
        assertEquals("application/pdf", upload.header("Content-Type"))
        assertNull(upload.header("Authorization"))
        assertArrayEquals(pdf.bytes, Buffer().apply { upload.body!!.writeTo(this) }.readByteArray())
        assertEquals("seal:$media", requests[3].json().getString("operationId"))
        val content = requests[4].json().getJSONArray("content")
        assertEquals("请查收", content.getJSONObject(0).getString("text"))
        val block = content.getJSONObject(1)
        assertEquals("media", block.getString("type"))
        assertEquals(media, block.getString("mediaId"))
        assertEquals("report.pdf", block.getString("caption"))
        // The signed object URL belongs only to the storage PUT request, never chat bodies or receipts.
        assertTrue(requests[2].url.toString().contains("signature=fixture-only"))
        val chatRequests = requests.filter { it.url.host == "chat.cindy.app" }
        assertEquals(4, chatRequests.size)
        for (chat in chatRequests) {
            assertFalse(chat.url.toString().contains("fixture-only"))
            if (chat.body != null)
                assertFalse(Buffer().apply { chat.body!!.writeTo(this) }.readUtf8().contains("fixture-only"))
        }
    }

    @Test fun thumbnailReturnsNameStubWithoutDownloadingFileBytes() = runBlocking {
        val stub = api.readChatMediaVia(room, media, storage, thumbnail = true)
        assertEquals("report.pdf", stub.name)
        assertEquals(CHAT_FILE_STUB, stub.mime)
        assertEquals(0, stub.bytes.size)
        assertEquals(1, seen.size)
        assertEquals("variant=thumbnail", seen.single().url.query)
        assertEquals("chat.cindy.app", seen.single().url.host)
    }

    @Test fun fullSaveDownloadsOnlyAfterMetadataChecksAndButEcap() = runBlocking {
        val file = api.readChatMediaVia(room, media, storage)
        assertEquals("report.pdf", file.name)
        assertEquals("application/pdf", file.mime)
        assertArrayEquals(pdf.bytes, file.bytes)
        assertEquals(listOf("chat.cindy.app", "oss.cindy.app"), seen.map { it.url.host })
        assertNull(seen.last().header("Authorization"))
        assertNull(seen.last().header("Cookie"))
    }

    @Test fun rejectsOversizeUnsafeNamesAndBadTargetsBeforeDownload() = runBlocking {
        fun base() = JSONObject(metadata.toString())
        val bad = listOf(
            base().put("size", TaskAttachment.MAX_BYTES + 1),
            base().put("name", "../report.pdf"),
            base().put("name", "report\u202E.pdf"),
            base().put("type", "application/pdf; bad\n"),
            base().put("url", "http://oss.cindy.app/file"),
            base().put("url", "https://127.0.0.1/file?sig=x"),
            base().put("roomId", UUID.randomUUID().toString()),
            base().put("conversationId", UUID.randomUUID().toString())
        )
        for (value in bad) {
            metadata = value
            seen.clear()
            assertTrue(runCatching { api.readChatMediaVia(room, media, storage) }.isFailure)
            assertTrue(seen.all { it.url.host == "chat.cindy.app" })
        }
    }

    @Test fun normalImageAndMarkdownUseOneMetadataGetEach() = runBlocking {
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2)
        metadata = JSONObject().put("name", "photo.png").put("type", "image/png")
            .put("size", pngBytes.size).put("url", signed)
        bytes = pngBytes
        contentType = "image/png"
        seen.clear()
        val preview = api.readChatMediaVia(room, media, storage, thumbnail = true)
        assertEquals("photo.png", preview.name)
        assertArrayEquals(pngBytes, preview.bytes)
        assertEquals(listOf("chat.cindy.app", "oss.cindy.app"), seen.map { it.url.host })
        assertEquals("variant=thumbnail", seen.first().url.query)
        seen.clear()
        val full = api.readChatMediaVia(room, media, storage, thumbnail = false)
        assertArrayEquals(pngBytes, full.bytes)
        assertEquals(2, seen.size)
        assertEquals(null, seen.first().url.query)

        bytes = "# 说明\n\n正文".toByteArray()
        contentType = "text/markdown"
        metadata = JSONObject().put("name", "AGENTS.md").put("type", "text/markdown")
            .put("size", bytes.size).put("url", signed)
        seen.clear()
        val note = api.readChatMediaVia(room, media, storage, thumbnail = true)
        assertEquals(CHAT_MARKDOWN, note.mime)
        assertEquals(0, note.bytes.size)
        assertEquals(1, seen.size)
        seen.clear()
        val opened = api.readChatMediaVia(room, media, storage, thumbnail = false)
        assertEquals("# 说明\n\n正文", opened.markdownText())
        assertEquals(2, seen.size)
        assertEquals(listOf("chat.cindy.app", "oss.cindy.app"), seen.map { it.url.host })
    }

    @Test fun invalidApiArgumentsRejectedBeforeAnyRequest() = runBlocking {
        assertTrue(runCatching { api.readChatMediaVia("../$room", media, storage) }.isFailure)
        assertTrue(runCatching { api.readChatMediaVia(room, "not-a-uuid", storage) }.isFailure)
        assertTrue(runCatching { api.sendAttachmentVia("../$room", pdf, "", storage) }.isFailure)
        assertTrue(seen.isEmpty())
    }

    @Test fun unsafeAttachmentRejectedBeforeAnyRequest() = runBlocking {
        for (file in listOf(pdf.copy(name = "../report.pdf"), pdf.copy(bytes = byteArrayOf()),
            pdf.copy(name = "a".repeat(TaskAttachment.MAX_NAME_BYTES + 1)))) {
            assertTrue(runCatching { api.sendAttachmentVia(room, file, "", storage) }.isFailure)
        }
        assertTrue(seen.isEmpty())
    }
}
