package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32

class TaskMediaReadTest : LocalizedTest() {
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )
    // Insert a private ancillary chunk between IHDR and IDAT to exercise multi-block reads.
    private fun largePng(): ByteArray {
        val chunk = "teSt".toByteArray() + ByteArray(256 * 1024) { it.toByte() }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(png, 0, 33)
            out.writeInt(chunk.size - 4)
            out.write(chunk)
            out.writeInt(CRC32().apply { update(chunk) }.value.toInt())
            out.write(png, 33, png.size - 33)
        }
        return bytes.toByteArray()
    }

    private val webp = Base64.getDecoder().decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA")
    private fun url(bytes: ByteArray, extension: String = "png"): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return "cindy-media://blobs/$hash.$extension"
    }

    /** Intercept the actual file-peer v1 actions, including the empty terminal read. */
    private class Desktop(val bytes: ByteArray, val mime: String = "image/png") : TaskRpc {
        private val connection = UUID.randomUUID().toString()
        private val ticket = UUID.randomUUID().toString()
        val actions = mutableListOf<String>()
        val offsets = mutableListOf<Int>()
        var open: JSONObject? = null
        var changeFile: (JSONObject) -> Unit = {}
        var changeChunk: (String) -> String = { it }
        var before: (String) -> Unit = {}
        override suspend fun invoke(channel: String, args: JSONArray): Any {
            assertEquals("device-link:file-peer", channel)
            assertEquals(1, args.length())
            val request = args.getJSONObject(0)
            val action = request.getString("action")
            actions.add(action)
            if (action != "caps" && action != "stream-open") assertEquals(connection, request.getString("connection"))
            before(action)
            return when (action) {
                "caps" -> JSONObject().put("version", 1).put("streamTransport", true).put("maxBytes", 2147483648L)
                "stream-open" -> JSONObject().put("connection", connection)
                "open" -> {
                    open = request
                    JSONObject().put("ticket", ticket).put("mimeType", mime).put("size", bytes.size)
                        .put("version", "e".repeat(64)).also(changeFile)
                }
                "stream-read" -> {
                    assertEquals(ticket, request.getString("ticket"))
                    val offset = request.getInt("offset")
                    val count = request.getInt("maxBytes")
                    assertTrue(count in 1..(256 * 1024))
                    offsets += offset
                    val end = minOf(bytes.size, offset + count)
                    changeChunk(Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end)))
                }
                "close" -> JSONObject().put("ok", true)
                else -> error("Unexpected RPC action")
            }
        }
    }

    private suspend fun denied(action: suspend () -> Any): IOException {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue(failure is IOException)
        return failure as IOException
    }

    @Test fun originalUsesStrictlyOrderedBlocksAndReturnsToTheCallerForScopeChecks() = runTest {
        val bytes = largePng()
        val host = Desktop(bytes)
        val ref = url(bytes)
        val caller = Thread.currentThread()
        val result = host.readTaskImage("task", ref) { id, address ->
            assertSame(caller, Thread.currentThread())
            id == "task" && address == ref
        }
        assertEquals("image.png", result.name)
        assertEquals("image/png", result.mime)
        assertArrayEquals(bytes, result.bytes)
        assertEquals(ref, host.open!!.getString("url"))
        assertEquals(3, host.open!!.length())
        assertEquals(listOf(0, 256 * 1024, bytes.size), host.offsets)
        assertEquals(listOf("caps", "stream-open", "open", "stream-read", "stream-read", "stream-read", "close"),
            host.actions)
    }

    @Test fun previewModeAcceptsOnlyADeclaredWebpOrTheVerifiedOriginal() = runTest {
        val ref = url(png)
        val host = Desktop(webp, "image/webp").apply { changeFile = { it.put("preview", true) } }
        val preview = host.readTaskImagePreview("s", ref) { _, _ -> true }
        val opts = host.open!!.getJSONObject("preview")
        assertEquals(512, opts.getInt("maxWidth"))
        assertEquals("webp", opts.getString("format"))
        assertEquals("preview.webp", preview.name)
        assertArrayEquals(webp, preview.bytes)
        val original = Desktop(png).readTaskImagePreview("s", ref) { _, _ -> true }
        assertEquals("image.png", original.name)
        assertArrayEquals(png, original.bytes)
        denied { host.readTaskImage("s", ref) { _, _ -> true } }
        denied { Desktop(webp, "image/webp").readTaskImagePreview("s", ref) { _, _ -> true } }
    }

    @Test fun jpegAndWebpOriginalsMustMatchBothExtensionAndContentDigest() = runTest {
        // The RPC layer checks JFIF framing. Pixel decoding is handled in the viewer.
        val jpeg = Base64.getDecoder().decode("/9j/4AAQSkZJRgABAQAAAQABAAD/2Q==")
        for (extension in listOf("jpg", "jpeg", "webp")) {
            val bytes = if (extension == "webp") webp else jpeg
            val host = Desktop(bytes, if (extension == "webp") "image/webp" else "image/jpeg")
            val result = host.readTaskImage("s", url(bytes, extension)) { _, _ -> true }
            assertArrayEquals(bytes, result.bytes)
            denied { host.readTaskImage("s", url(png, extension)) { _, _ -> true } }
        }
        denied { Desktop(webp).readTaskImage("s", url(webp)) { _, _ -> true } }
        val bad = webp.copyOf().apply { this[4] = 0 }
        denied { Desktop(bad, "image/webp").readTaskImage("s", url(bad, "webp")) { _, _ -> true } }
    }

    @Test fun invalidAndOutOfSessionReferencesNeverReachThePeer() = runTest {
        val host = Desktop(png)
        val ref = url(png)
        for (candidate in listOf("/tmp/sample.png", "https://example.invalid/image", "$ref?x=1", "$ref#ref",
            ref.replace("/blobs/", "/blobs/../"), ref.drop(1), ref.replace(".png", ".svg"), ref.uppercase())) {
            denied { host.readTaskImage("s", candidate) { _, _ -> true } }
        }
        denied { host.readTaskImage("", ref) { _, _ -> true } }
        denied { host.readTaskImage("foreign", ref) { id, value -> id == "task" && value == ref } }
        assertTrue(host.actions.isEmpty())
    }

    @Test fun rechecksAfterOpeningAfterEachBlockAndBeforeDeliveringEvenIfScopeChangesDuringClose() = runTest {
        for (step in listOf("stream-open", "open", "stream-read", "close")) {
            var active = true
            val host = Desktop(png).apply { before = { if (it == step) active = false } }
            denied { host.readTaskImage("s", url(png)) { _, _ -> active } }
            assertEquals("close", host.actions.last())
            assertEquals(1, host.actions.count { it == "close" })
            assertEquals(if (step == "close") 0 else 1, host.actions.lastIndex - host.actions.indexOf(step))
        }
    }

    @Test fun invalidMetadataIsRejectedBeforeAllocatingOrReading() = runTest {
        for ((key, value) in listOf("size" to -1, "size" to 2.5, "size" to "12", "size" to 0,
            "size" to (TaskAttachment.MAX_BYTES + 1), "ticket" to "not-a-ticket", "mimeType" to "text/plain",
            "preview" to "false")) {
            val host = Desktop(png).apply { changeFile = { it.put(key, value) } }
            denied { host.readTaskImage("s", url(png)) { _, _ -> true } }
            assertTrue(host.offsets.isEmpty())
            assertEquals("close", host.actions.last())
        }
    }

    @Test fun rejectsTruncatedInvalidAndExtraBytesAndRedactsPeerErrors() = runTest {
        val failures = listOf<(String) -> String>({ it.dropLast(1) }, { "!".repeat(it.length) },
            { it.ifEmpty { "AA==" } }, { throw IOException("private-ticket") })
        for (failure in failures) {
            val host = Desktop(png).apply { changeChunk = failure }
            val error = denied { host.readTaskImage("s", url(png)) { _, _ -> true } }
            // Coroutine stack recovery can add a second copy of the sanitized IOException.
            assertFalse(error.stackTraceToString().contains("private-ticket"))
            assertTrue(generateSequence<Throwable>(error) { it.cause }.all { it.message == error.message })
            assertEquals("close", host.actions.last())
        }
    }

    @Test fun cancellationStillClosesThePeerAndCleanupCannotMaskIt() = runTest {
        val host = Desktop(png).apply {
            before = {
                if (it == "stream-read") throw CancellationException("cancel")
                if (it == "close") throw IOException("close")
            }
        }
        val error = runCatching { host.readTaskImage("s", url(png)) { _, _ -> true } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals("close", host.actions.last())
    }
}
