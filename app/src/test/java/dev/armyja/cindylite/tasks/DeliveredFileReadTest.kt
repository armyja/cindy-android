package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID

class DeliveredFileReadTest {
    @Test fun taskVideoChecksSessionMetadataDigestAndCancellationBeforePublishing() = runTest {
        val bytes = ByteArray(280000).apply { "ftyp".toByteArray().copyInto(this, 4) }
        val url = "xdt-image://s/clip.mp4"
        val clip = MessageAttachment("clip.mp4", "video/mp4", bytes.size.toLong(), url)
        fun peer() = Desktop(bytes, url).apply { metadata.put("mimeType", "application/octet-stream") }
        val desktop = peer()
        val sink = Sink()
        desktop.readTaskVideo("s", clip, sink, { true }) { _, _ -> }
        assertArrayEquals(bytes, sink.toByteArray())
        assertEquals(listOf(0L, 262144L, bytes.size.toLong()), desktop.offsets)
        assertEquals("close", desktop.actions.last())
        for (bad in listOf(clip.copy(ref = "xdt-image://other/clip.mp4"), clip.copy(ref = "/tmp/f.mp4"),
                clip.copy(size = MAX_VIDEO_BYTES + 1), clip.copy(mime = "application/pdf"))) {
            val host = peer()
            assertTrue(runCatching { host.readTaskVideo("s", bad, Sink(), { true }) { _, _ -> } }.isFailure)
            assertTrue(host.actions.isEmpty())
        }
        for (scenario in listOf("digest", "mime", "signature", "size", "revoked", "cancel")) {
            val host = peer()
            val file = if (scenario == "digest") clip.copy(digest = "0".repeat(64)) else clip
            when (scenario) {
                "mime" -> host.metadata.put("mimeType", "image/png")
                "signature" -> host.changeBlock = { "AAAAAAAABBBB" + it.drop(12) }
                "size" -> host.metadata.put("size", MAX_VIDEO_BYTES + 1)
                "cancel" -> host.before = { if (it == "stream-read") throw kotlinx.coroutines.CancellationException() }
            }
            val failed = runCatching {
                host.readTaskVideo("s", file, Sink(), { scenario != "revoked" || host.offsets.isEmpty() }) { _, _ -> }
            }.exceptionOrNull()
            assertTrue(scenario, if (scenario == "cancel") failed is kotlinx.coroutines.CancellationException
                else failed is IOException)
            assertEquals("close", host.actions.last())
        }
    }
    private class Desktop(
        val bytes: ByteArray = byteArrayOf(1),
        url: String = "xdt-file://open?path=%2Fexports%2Fdemo.zip"
    ) : TaskRpc {
        val file = DeliveredFile(url, "demo.zip", bytes.size.toLong())
        val actions = mutableListOf<String>()
        val offsets = mutableListOf<Long>()
        val caps = JSONObject().put("version", 1).put("streamTransport", true).put("maxBytes", 2147483648L)
        private val connection = UUID.randomUUID().toString()
        private val ticket = UUID.randomUUID().toString()
        val stream = JSONObject().put("connection", connection)
        val metadata = JSONObject().put("size", file.size).put("ticket", ticket)
            .put("mimeType", "application/zip").put("version", "a".repeat(64))
        var before: suspend (String) -> Unit = {}
        var changeBlock: (String) -> String = { it }

        override suspend fun invoke(channel: String, args: JSONArray): Any {
            assertEquals("device-link:file-peer", channel)
            assertEquals(1, args.length())
            val body = args.getJSONObject(0)
            val action = body.getString("action")
            actions.add(action)
            if (action != "caps" && action != "stream-open") assertEquals(connection, body.getString("connection"))
            before(action)
            return when (action) {
                "caps" -> caps
                "stream-open" -> stream
                "open" -> {
                    assertEquals(3, body.length())
                    assertEquals(file.url, body.getString("url"))
                    metadata
                }
                "stream-read" -> {
                    assertEquals(ticket, body.getString("ticket"))
                    val offset = body.getLong("offset")
                    offsets.add(offset)
                    val count = body.getInt("maxBytes")
                    assertTrue(count in 1..(256 * 1024))
                    val data = bytes.copyOfRange(offset.toInt(), minOf(offset.toInt() + count, bytes.size))
                    changeBlock(Base64.getEncoder().encodeToString(data))
                }
                "close" -> JSONObject().put("ok", true)
                else -> error("unexpected action")
            }
        }
    }

    private class Sink : ByteArrayOutputStream() {
        val blocks = mutableListOf<Int>()
        var closed = false
        var flushed = false
        var broken = false
        override fun write(bytes: ByteArray, start: Int, length: Int) {
            if (broken) throw IOException("private-path")
            blocks.add(length)
            super.write(bytes, start, length)
        }
        override fun flush() { flushed = true }
        override fun close() { closed = true }
    }

    private suspend fun Desktop.read(
        output: Sink = Sink(), card: DeliveredFile = file, current: () -> Boolean = { true }
    ) = readDeliveredFile(card, output, current) { _, _ -> }

    private suspend fun fails(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue(error is IOException)
        assertFalse(error!!.stackTraceToString().contains("private-"))
    }

    @Test fun savesTheExactOriginalInBoundedBlocksAndReportsSuccessOnlyAfterEof() = runTest {
        val bytes = ByteArray(256 * 1024 + 3) { it.toByte() }
        val pc = Desktop(bytes)
        val output = Sink()
        val reported = mutableListOf<Long>()
        val caller = Thread.currentThread()
        pc.readDeliveredFile(pc.file, output, { assertSame(caller, Thread.currentThread()); true }) { offset, total ->
            assertSame(caller, Thread.currentThread())
            assertEquals(bytes.size.toLong(), total)
            if (offset == total) {
                assertEquals("close", pc.actions.last())
                assertTrue(output.flushed)
            }
            reported.add(offset)
        }
        assertArrayEquals(bytes, output.toByteArray())
        assertFalse(output.closed)
        assertEquals(listOf(256 * 1024, 3), output.blocks)
        assertEquals(listOf(0L, 262144L, bytes.size.toLong()), reported)
        assertEquals(reported, pc.offsets)
        assertEquals(listOf("caps", "stream-open", "open", "stream-read", "stream-read", "stream-read", "close"),
            pc.actions)
    }

    @Test fun preservesSshBindingAndAcceptsGenericBinaryWithoutVersion() = runTest {
        val pc = Desktop(byteArrayOf(1, 2),
            "xdt-file://open?path=%2Fexports%2Fdemo.zip&sessionId=task&remoteHostId=host&workdir=%2Fexports")
        val output = Sink()
        pc.metadata.remove("version")
        pc.metadata.put("mimeType", "application/octet-stream")
        pc.read(output, current = { pc.file.validForSession("task") })
        assertEquals(listOf(0L, 2L), pc.offsets)
        assertEquals(listOf(2), output.blocks)
        assertArrayEquals(pc.bytes, output.toByteArray())
        assertTrue(output.flushed)
        assertFalse(output.closed)
    }

    @Test fun unsupportedUrlsAndStaleOrOversizedCardsNeverContactThePeer() = runTest {
        val pc = Desktop()
        for (url in listOf("file:///exports/demo.zip", "https://example.invalid/a", "xdt-file://open?path=relative")) {
            fails { pc.read(card = pc.file.copy(url = url)) }
        }
        for (size in listOf(-1L, 0L, MAX_DELIVERED_FILE_BYTES + 1, Long.MAX_VALUE)) {
            fails { pc.read(card = pc.file.copy(size = size)) }
        }
        fails { pc.read(card = pc.file.copy(name = "different.zip")) }
        fails { pc.read(current = { false }) }
        assertTrue(pc.actions.isEmpty())
    }

    @Test fun rejectsIncompatibleCapsAndMalformedIdentifiersBeforeOpening() = runTest {
        for ((key, value) in listOf("version" to 2, "streamTransport" to "true", "maxBytes" to 0)) {
            val pc = Desktop()
            pc.caps.put(key, value)
            fails { pc.read() }
            assertEquals(listOf("caps"), pc.actions)
        }
        val pc = Desktop()
        pc.stream.put("connection", "private-connection")
        fails { pc.read() }
        assertEquals(listOf("caps", "stream-open"), pc.actions)
    }

    @Test fun refusesPreviewsAndChangedOrMalformedMetadataAndClosesOnlyItsConnection() = runTest {
        for ((key, value) in listOf("preview" to true, "preview" to "false", "size" to 2, "size" to "1",
            "size" to 1.2, "ticket" to "private-ticket", "version" to "bad", "mimeType" to "not a type")) {
            val pc = Desktop()
            pc.metadata.put(key, value)
            fails { pc.read() }
            assertEquals(listOf("caps", "stream-open", "open", "close"), pc.actions)
        }
    }

    @Test fun rejectsDamagedBlocksExtraBytesAndStorageErrorsWithoutLeakingDetails() = runTest {
        val damage = listOf<(String) -> String>(
            { "" }, { "!!!!" }, { "AR==" }, { "AQI=" }, { it.ifEmpty { "AQ==" } },
            { throw IOException("private-ticket") }
        )
        for (change in damage) {
            val pc = Desktop().apply { changeBlock = change }
            val sink = Sink()
            fails { pc.read(sink) }
            assertFalse(sink.flushed || sink.closed)
            assertEquals("close", pc.actions.last())
        }
        val pc = Desktop()
        fails { pc.read(Sink().apply { broken = true }) }
        assertEquals("close", pc.actions.last())
    }

    @Test fun navigationWhileOpeningOrReadingPreventsFurtherOutput() = runTest {
        for (step in listOf("stream-open", "open", "stream-read")) {
            val pc = Desktop()
            var current = true
            pc.before = { if (it == step) current = false }
            val sink = Sink()
            fails { pc.read(sink, current = { current }) }
            assertTrue(sink.blocks.isEmpty())
            assertEquals(listOf(step, "close"), pc.actions.takeLast(2))
        }
    }

    @Test fun cancellationReleasesTheDownloadSlotEvenWhenClosingFails() = runTest {
        val pc = Desktop()
        val reading = CompletableDeferred<Unit>()
        pc.before = {
            if (it == "stream-read") {
                reading.complete(Unit)
                awaitCancellation()
            }
            if (it == "close") throw IOException("private-close")
        }
        val job = launch { pc.read() }
        reading.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals("close", pc.actions.last())
        Desktop().read()
    }
}
