package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.ui.Part
import dev.armyja.cindylite.ui.addParts
import dev.armyja.cindylite.ui.stageVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

class MessageAttachmentsTest : LocalizedTest() {
    @Test fun mobileUploadAndBothHistoryRepresentationsKeepTheSameFile() = runBlocking {
        val host = AttachmentTest.Desktop()
        val file = TaskAttachment("my clip.MP4", "video/mp4", ByteArray(64) { 1 })
        TaskApi(host).send("s", "", "input", listOf(file))
        assertEquals("file", host.input.getJSONArray("files").getJSONObject(0).getString("category"))
        val persisted = JSONObject(host.input.getString("persistedContent"))
        for (view in listOf(persisted, host.input.getJSONObject("chatMessage"))) {
            val record = view.getJSONArray("files").getJSONObject(0)
            assertTrue(record.getString("path").startsWith("cindy-peer-attach://"))
            record.put("path", "/cache/cc-agent/images/s/uuid-123.mp4")
            val attachment = row().put("content", view).message()!!.attachments.single()
            assertTrue(attachment.video)
            assertEquals(file.name, attachment.name)
            assertEquals(file.mime, attachment.mime)
            assertEquals("xdt-image://s/uuid-123.mp4", attachment.videoReference("s"))
            assertEquals(64L, attachment.size)
            assertEquals(64, attachment.digest?.length)
        }
    }
    private fun row() = JSONObject().put("sessionId", "s").put("id", "r").put("role", "user").put("clientId", "c")
    private fun content(path: String, text: String = "") = JSONObject().put("text", text)
        .put("files", JSONArray().put(JSONObject().put("name", "clip.mp4").put("path", path).put("size", 56)))

    @Test fun onlyVideoAndTextWithVideoKeepOneStablePillAndNoEdit() {
        for (text in listOf("", "x".repeat(4000))) {
            val body = content("C:\\cache\\cc-agent\\images\\s\\uuid-1.mp4", text)
            for (msg in listOf(row().put("content", body), row().put("content", body.toString()),
                    row().put("persistedContent", body.toString()), row().put("content", text).put("persistedContent", body))) {
                val value = msg.message()!!
                assertEquals(text, value.text)
                assertFalse(value.canEdit)
                assertNull(HistoryText.encode(listOf(value), 0))
                val parts = buildList<Part> { addParts(value) }
                val file = parts.flatMap { it.attachments }.single()
                assertEquals("r/0", parts.first().key)
                assertEquals("c", parts.first().client)
                assertTrue(file.video)
                assertEquals(56L, file.size)
                assertEquals("xdt-image://s/uuid-1.mp4", file.videoReference("s"))
                assertNull(file.videoReference("other"))
                assertFalse(file.toString().contains("uuid"))
            }
        }
    }

    @Test fun pictureAndDocumentCoexistAndDoNotBecomeRawText() {
        val url = "cindy-media://blobs/" + "f".repeat(64) + ".jpg"
        val body = JSONObject().put("images", JSONArray().put(JSONObject().put("url", url).put("originalName", "a.jpg")))
            .put("files", JSONArray().put(JSONObject().put("url", "/x/readme.md").put("originalName", "note.md")))
        val msg = row().put("content", body).message()!!
        assertEquals("", msg.text)
        assertEquals(listOf("a.jpg", "note.md"), msg.attachments.map { it.name })
        assertEquals(url, msg.attachments.first().ref)
        assertFalse(msg.attachments.last().video)
        assertTrue(msg.attachments.first().image)
    }

    @Test fun userPathsAreNeverArbitraryFileOrNetworkReads() {
        for (path in listOf("/downloads/clip.mp4", "file:///a.mp4", "https://host/clip.mp4", "content://files/a.mp4",
            "/cache/cc-agent/images/other/a.mp4", "/a/../cc-agent/images/s/a.mp4", "xdt-file://open?path=/a.mp4",
            "xdt-image://s/../a.mp4", "xdt-image://s/a.mp4?x", "xdt-image://other/a.mp4", "cindy-peer-attach://ticket")) {
            val msg = row().put("content", content(path)).message()!!
            assertNull(msg.attachments.single().videoReference("s"))
            assertFalse(msg.toString().contains(path))
        }
        val plain = row().put("content", "try /cache/cc-agent/images/s/a.mp4").message()!!
        assertTrue(plain.attachments.isEmpty())
        val synthetic = row().put("agentMeta", JSONObject().put("synthetic", true))
            .put("content", content("xdt-image://s/a.mp4", "test")).message()!!
        assertTrue(synthetic.attachments.isEmpty())
    }

    @Test fun generatedVideoOnlyAcceptsExplicitSuccessfulManagedOutputs() {
        val url = "cindy-media://blobs/" + "a".repeat(64) + ".mp4"
        val body = JSONObject().put("xdt_video_url", url).put("xdt_video_urls", JSONArray().put(url))
        assertEquals(url, generatedVideos(body.toString()).single().videoReference("s"))
        assertTrue(generatedVideos(JSONObject().put("args", body)).isEmpty())
        assertTrue(generatedVideos(body.put("ok", false)).isEmpty())
        assertNull(generatedVideos(JSONObject().put("xdt_video_url", "https://host/a.mp4")).single().videoReference("s"))
    }

    @Test fun anonymousStagingKeepsNoNamedFileEvenOnFailureOrCancellation() = runBlocking {
        val dir = Files.createTempDirectory("lite-test").toFile()
        try {
            for (failure in listOf(null, IOException(), CancellationException())) {
                var opened = false
                val result = runCatching {
                    stageVideo(dir, { out, _ ->
                        assertEquals(0, dir.list()!!.size)
                        out.write(42)
                        if (failure != null) throw failure
                    }, { _, _ -> }) {
                        assertEquals(42, it.read())
                        opened = true
                    }
                }
                assertEquals(failure?.javaClass, result.exceptionOrNull()?.javaClass)
                assertEquals(failure == null, opened)
                assertEquals(0, dir.list()!!.size)
            }
        } finally { dir.delete() }
    }
}
