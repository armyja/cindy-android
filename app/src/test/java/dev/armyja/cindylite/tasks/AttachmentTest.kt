package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID

class AttachmentTest : LocalizedTest() {
    private val document = TaskAttachment("样例 + 1.kt", "text/plain; charset=UTF-8", "abc".toByteArray())
    private val image = TaskAttachment("图.png", "image/png", ByteArray(512 * 1024 + 13) { -1 })

    /** Simulate only the controller protocol. No network, credentials or real destination. */
    internal class Desktop : TaskRpc {
        val events = mutableListOf<String>()
        val uploads = linkedMapOf<String, ByteArrayOutputStream>()
        val cancelled = mutableListOf<String>()
        val connection = UUID.randomUUID().toString()
        lateinit var input: JSONObject
        var supported = true
        var accepted = true
        var failEnqueue = false
        var failClose = false
        var beforeWrite: (String) -> Unit = {}

        override suspend fun invoke(channel: String, args: JSONArray): Any {
            return when (channel) {
                "local-db:sessions:get" -> {
                    assertEquals("s", args.getString(0))
                    JSONObject("""{"id":"s","status":"active","agentKind":"codex","model":"default"}""")
                }
                "maker:input:enqueue" -> {
                    events.add("enqueue")
                    assertEquals("s", args.getString(0))
                    input = args.getJSONObject(1)
                    if (failEnqueue) throw IOException("lost response")
                    JSONObject().put("accepted", accepted).put("sessionId", "s")
                }
                "device-link:file-peer" -> {
                    val action = args.getJSONObject(0)
                    when (val op = action.getString("action")) {
                        "caps" -> {
                            events.add(op)
                            JSONObject().put("version", 1).put("streamTransport", true)
                                .put("attachments", supported).put("streamAttachments", true)
                        }
                        "stream-open" -> {
                            events.add(op)
                            JSONObject().put("connection", connection)
                        }
                        "stream-rpc" -> stream(action)
                        "close" -> {
                            events.add(op)
                            assertEquals(connection, action.getString("connection"))
                            if (failClose) throw IOException("cleanup failed")
                            JSONObject().put("ok", true)
                        }
                        else -> error("unexpected action $op")
                    }
                }
                else -> error("unexpected channel $channel")
            }
        }

        private fun stream(action: JSONObject): String {
            assertEquals(connection, action.getString("connection"))
            val payload = JSONObject(action.getString("payload"))
            assertEquals("device-link:file-peer", payload.getString("channel"))
            val attachment = payload.getJSONArray("args").getJSONObject(0)
            assertEquals("attachment", attachment.getString("action"))
            assertEquals(connection, attachment.getString("connection"))
            val request = attachment.getJSONObject("request")
            val op = request.getString("op")
            events.add(op)
            val result = when (op) {
                "begin" -> {
                    val ticket = UUID.randomUUID().toString()
                    uploads[ticket] = ByteArrayOutputStream()
                    assertTrue(request.getString("sha256").matches(Regex("[a-f0-9]{64}")))
                    assertTrue(request.getLong("size") > 0)
                    assertFalse(action.has("body"))
                    JSONObject().put("ticket", ticket)
                }
                "write" -> {
                    val ticket = request.getString("ticket")
                    beforeWrite(ticket)
                    val stream = uploads.getValue(ticket)
                    val block = Base64.getDecoder().decode(action.getString("body"))
                    assertTrue(block.size in 1..1024 * 1024)
                    assertEquals(stream.size(), request.getInt("offset"))
                    assertFalse(request.has("data"))
                    stream.write(block)
                    JSONObject().put("ok", true)
                }
                "finish" -> {
                    assertTrue(uploads.getValue(request.getString("ticket")).size() > 0)
                    JSONObject().put("ok", true)
                }
                "cancel" -> {
                    cancelled.add(request.getString("ticket"))
                    JSONObject().put("ok", true)
                }
                else -> error("unexpected attachment operation $op")
            }
            return JSONObject().put("ok", true).put("result", result).toString()
        }
    }

    @Test fun binaryAndTextUseVerifiedReferencesInBothMessageRepresentations() = runBlocking {
        val host = Desktop()
        TaskApi(host).send("s", "", "client", listOf(document, image))
        assertEquals(listOf("caps", "stream-open", "begin", "write", "finish", "begin",
            "write", "write", "finish", "enqueue", "close"), host.events)
        val files = host.input.getJSONArray("files")
        assertEquals("client", host.input.getString("clientId"))
        assertEquals("", host.input.getString("text"))
        val doc = files.getJSONObject(0)
        assertEquals("text", doc.getString("category"))
        assertEquals(".kt", doc.getString("ext"))
        assertEquals("text/plain", doc.getString("mimeType"))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", doc.getString("sha256"))
        val path = doc.getString("path")
        assertTrue(path.startsWith("cindy-peer-attach://"))
        assertTrue(path.contains("%20%2B%20"))
        val ref = JSONObject(URLDecoder.decode(path.substringAfter("://"), "UTF-8"))
        assertEquals(document.name, ref.getString("originalName"))
        assertEquals(doc.getString("sha256"), ref.getString("sha256"))
        assertArrayEquals(document.bytes, host.uploads.getValue(ref.getString("ticket")).toByteArray())
        assertArrayEquals(image.bytes, host.uploads.values.last().toByteArray())
        val pic = files.getJSONObject(1)
        assertEquals("image", pic.getString("category"))
        assertEquals(pic.getString("path"), pic.getString("url"))
        for (view in listOf(host.input.getJSONObject("chatMessage"),
            JSONObject(host.input.getString("persistedContent")))) {
            assertEquals(path, view.getJSONArray("files").getJSONObject(0).getString("path"))
            assertEquals(pic.getString("url"), view.getJSONArray("images").getJSONObject(0).getString("url"))
        }
        assertFalse(host.input.toString().contains("base64"))
    }

    @Test fun partialUploadCancelsAllAllocatedTicketsBeforeClosing() = runBlocking {
        val host = Desktop()
        host.beforeWrite = { if (host.uploads.size == 2) throw IOException("write failed") }
        val result = runCatching { TaskApi(host).send("s", "test", attachments = listOf(document, image)) }
        assertEquals("write failed", result.exceptionOrNull()?.message)
        assertEquals(host.uploads.keys.toList(), host.cancelled)
        assertFalse("enqueue" in host.events)
        assertEquals("close", host.events.last())
    }

    @Test fun cancellationPropagatesEvenWhenClosingFails() = runBlocking {
        val host = Desktop()
        host.beforeWrite = { throw CancellationException("stop") }
        host.failClose = true
        val result = runCatching { TaskApi(host).send("s", "test", attachments = listOf(document)) }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(listOf("cancel", "close"), host.events.takeLast(2))
    }

    @Test fun explicitRejectionCleansUpButLostReplyNeverDeletesOrReplays() = runBlocking {
        for (lost in listOf(false, true)) {
            val host = Desktop().apply { accepted = false; failEnqueue = lost }
            val result = runCatching { TaskApi(host).send("s", "test", attachments = listOf(document)) }
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(1, host.events.count { it == "enqueue" })
            assertEquals(if (lost) 0 else 1, host.cancelled.size)
            assertEquals("close", host.events.last())
        }
    }

    @Test fun unsupportedPeerNeverReceivesFileOrTaskContent() = runBlocking {
        val host = Desktop().apply { supported = false }
        val result = runCatching { TaskApi(host).send("s", "test", attachments = listOf(document)) }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(listOf("caps"), host.events)
    }

    @Test fun fileCountByteBudgetAndPathAreCheckedBeforeAnyRpc() = runBlocking {
        val api = TaskApi { _, _ -> error("unexpected request") }
        val large = document.copy(bytes = ByteArray(TaskAttachment.MAX_BYTES))
        val invalid = listOf(listOf(large, document), List(TaskAttachment.MAX_COUNT + 1) { document },
            listOf(document.copy(name = "../other")), listOf(document.copy(name = "文".repeat(61))),
            listOf(document.copy(bytes = byteArrayOf())))
        for (files in invalid) {
            val result = runCatching { api.send("s", "test", attachments = files) }
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
