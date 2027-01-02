package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID

class ComputerBinaryTest : LocalizedTest() {
    private class Host(val name: String = "a b.mp4") : TaskRpc {
        val path = "/work/$name"
        val bytes = "0000ftypisom".toByteArray()
        val id = UUID.randomUUID().toString()
        val calls = mutableListOf<String>()
        var url = "xdt-file://open?path=%2Fwork%2F" + name.replace(" ", "+") + "&baseDir=%2Fwork&maxBytes=12"
        var current = true
        var symlink = false
        var modified = 42
        var after: (String) -> Unit = {}
        val api = ComputerFiles(this) { current }
        override suspend fun invoke(channel: String, args: JSONArray): Any {
            val req = args.getJSONObject(0)
            val op = req.optString("op").ifEmpty { req.optString("action").ifEmpty { channel } }
            calls.add(op)
            val reply = JSONObject()
            val result = when (channel) {
                "fs:stat-path" -> {
                    assertEquals(path, req.getString("path"))
                    reply.put("kind", "file").put("resolvedPath", path)
                }
                "file-browser:remote-op" -> {
                    assertEquals("/work", req.getString("workdir"))
                    assertEquals(name, req.getString("relPath"))
                    reply.put("size", 12).put("mtimeMs", modified)
                    when (op) {
                        "stat" -> reply.put("type", "file").put("relPath", name)
                            .put("symlinkTarget", if (symlink) "another.mp4" else null)
                        "fileUrl" -> reply.put("ok", true).put("url", url)
                        else -> error("unexpected metadata request")
                    }
                }
                "device-link:file-peer" -> when (op) {
                    "caps" -> reply.put("version", 1).put("streamTransport", true)
                    "stream-open" -> reply.put("connection", id)
                    "open" -> {
                        assertEquals(url, req.getString("url"))
                        reply.put("ticket", id).put("size", 12).put("mimeType", "application/octet-stream")
                    }
                    "stream-read" -> if (req.getLong("offset") == 0L) Base64.getEncoder().encodeToString(bytes) else ""
                    "close" -> reply
                    else -> error("unexpected peer action")
                }
                else -> error("unexpected channel")
            }
            after(op)
            return result
        }
        suspend fun transfer(file: ComputerBinary): ByteArray = ByteArrayOutputStream().use {
            api.transfer(file, file.playable, it) { _, _ -> }
            it.toByteArray()
        }
    }

    @Test fun mp4PdfAndOfficeUseVerifiedFilePeerOnlyAfterExplicitRequest() = runTest {
        for (name in listOf("a b.mp4", "file.pdf", "notes.docx", "report.xlsx", "deck.pptx")) {
            val h = Host(name)
            val file = h.api.open(h.path) as ComputerBinary
            assertEquals(name.endsWith(".mp4"), file.playable)
            assertEquals(listOf("fs:stat-path", "stat"), h.calls)
            assertArrayEquals(h.bytes, h.transfer(file))
            assertEquals(listOf("fs:stat-path", "stat", "fileUrl", "caps", "stream-open", "open",
                "stream-read", "stream-read", "close"), h.calls.drop(2))
        }
    }

    @Test fun changedOrRedirectedReferencesNeverOpenFilePeer() = runTest {
        val h = Host()
        val file = h.api.open(h.path) as ComputerBinary
        val valid = h.url
        for (url in listOf(valid.replace("a+b", "other"), valid.replace("baseDir=%2Fwork", "baseDir=%2F"),
            valid + "&path=%2Fetc", valid.replace("12", "13"), valid + "&sessionId=x",
            "file:///work/a%20b.mp4", valid.replace("%2Fwork", "%252Fwork"))) {
            h.url = url
            assertTrue(runCatching { h.transfer(file) }.exceptionOrNull() is IOException)
        }
        h.url = valid
        h.modified++
        assertTrue(runCatching { h.transfer(file) }.exceptionOrNull() is IOException)
        h.modified--
        h.symlink = true
        assertTrue(runCatching { h.transfer(file) }.exceptionOrNull() is IOException)
        h.symlink = false
        h.after = { if (it == "fileUrl") h.current = false }
        assertTrue(runCatching { h.transfer(file) }.exceptionOrNull() is IOException)
        assertFalse("caps" in h.calls)
    }

    @Test fun invalidVideoAndLostBindingCloseStream() = runTest {
        for (invalid in listOf(false, true)) {
            val h = Host()
            val file = h.api.open(h.path) as ComputerBinary
            if (invalid) h.bytes.fill(0) else h.after = { if (it == "stream-read") h.current = false }
            val failure = runCatching { h.transfer(file) }.exceptionOrNull()
            assertTrue(if (invalid) failure is VideoFormat else failure is IOException)
            assertEquals("close", h.calls.last())
        }
    }
}
