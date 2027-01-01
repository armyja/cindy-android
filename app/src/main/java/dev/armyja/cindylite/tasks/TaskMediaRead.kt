package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

private const val MEDIA_PEER = "device-link:file-peer"
private const val MEDIA_BLOCK_BYTES = 256 * 1024
private val peerId = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
// The desktop allows four peer connections. Reserve capacity for uploads and other reads.
private val imageTransfers = Semaphore(2)

/**
 * File-peer's open action has no task ID. sessionBound controls connection lifetime only.
 * The caller must verify the active account, device, RPC and the exact structured media
 * reference in this session's messages. Run that predicate on the caller's dispatcher.
 */
internal suspend fun TaskRpc.readTaskImage(
    sessionId: String, url: String, authorized: (String, String) -> Boolean
): TaskAttachment = fetchImage(sessionId, url, false, authorized)

/** A peer may return the original if it is smaller, or if preview generation is unavailable. */
internal suspend fun TaskRpc.readTaskImagePreview(
    sessionId: String, url: String, authorized: (String, String) -> Boolean
): TaskAttachment = fetchImage(sessionId, url, true, authorized)

private fun imageFailure(reason: Int = R.string.lite_image_read_retry): Nothing = throw IOException(tr(reason))

private suspend fun TaskRpc.fetchImage(
    sessionId: String, url: String, preview: Boolean, authorized: (String, String) -> Boolean
): TaskAttachment {
    if (sessionId.isBlank() || sessionId.length > 512 || sessionId.any { it.isISOControl() } ||
        !isManagedImageUrl(url)) imageFailure(R.string.lite_image_invalid_address)
    suspend fun checkScope() {
        currentCoroutineContext().ensureActive()
        if (!authorized(sessionId, url)) imageFailure(R.string.lite_image_invalid_address)
    }
    suspend fun call(request: JSONObject): Any? {
        checkScope()
        // RPC failures may include host paths, peer ticket values or transport diagnostics.
        return try {
            invoke(MEDIA_PEER, JSONArray().put(request))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            imageFailure()
        }
    }
    return imageTransfers.withPermit {
        val caps = call(JSONObject().put("action", "caps")) as? JSONObject ?: imageFailure()
        if (caps.opt("version") != 1 || caps.opt("streamTransport") != true) imageFailure()
        val stream = call(JSONObject().put("action", "stream-open")) as? JSONObject ?: imageFailure()
        val connection = (stream.opt("connection") as? String)?.takeIf(peerId::matches) ?: imageFailure()
        fun request(action: String) = JSONObject().put("action", action).put("connection", connection)
        val image = try {
            val open = request("open").put("url", url)
            if (preview) open.put("preview", JSONObject().put("maxWidth", 512).put("format", "webp"))
            val file = call(open) as? JSONObject ?: imageFailure()
            checkScope()
            val ticket = (file.opt("ticket") as? String)?.takeIf(peerId::matches) ?: imageFailure()
            val size = file.opt("size") as? Number ?: imageFailure()
            if (size.toDouble() > TaskAttachment.MAX_BYTES) imageFailure(R.string.lite_image_size)
            if (size.toInt() <= 0 || size.toDouble() != size.toInt().toDouble()) imageFailure()
            val thumb = file.opt("preview") == true
            if (thumb && !preview || file.has("preview") && file.opt("preview") !is Boolean) imageFailure()
            val ext = if (thumb) "webp" else url.substringAfterLast('.')
            val mime = if (ext == "jpg") "image/jpeg" else "image/$ext"
            if (file.opt("mimeType") != mime) imageFailure(R.string.lite_image_format)

            val bytes = withContext(Dispatchers.Default) { ByteArray(size.toInt()) }
            // The peer advances a single sequential cursor per ticket. The final empty
            // response confirms EOF and releases the source after its last version check.
            var offset = 0
            while (true) {
                val count = minOf(MEDIA_BLOCK_BYTES, bytes.size - offset)
                val chunk = call(request("stream-read").put("ticket", ticket)
                    .put("offset", offset).put("maxBytes", maxOf(1, count))) as? String ?: imageFailure()
                checkScope()
                if (count == 0) {
                    if (chunk.isNotEmpty()) imageFailure()
                    break
                }
                withContext(Dispatchers.Default) {
                    if (chunk.length != ((count + 2) / 3) * 4) imageFailure()
                    val data = try { Base64.getDecoder().decode(chunk) }
                        catch (_: IllegalArgumentException) { imageFailure() }
                    if (data.size != count || Base64.getEncoder().encodeToString(data) != chunk) imageFailure()
                    data.copyInto(bytes, offset)
                }
                offset += count
            }
            withContext(Dispatchers.Default) {
                if (!matchesImage(bytes, mime)) imageFailure(R.string.lite_image_format)
                if (!thumb) {
                    // File-peer version identifies an open file, not a content digest.
                    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                        .joinToString("") { "%02x".format(Locale.ROOT, it) }
                    if (digest != url.substringAfterLast('/').substringBefore('.')) imageFailure()
                }
                TaskAttachment(if (thumb) "preview.webp" else "image.$ext", mime, bytes)
            }
        } finally {
            // Close only this transfer, including after navigation or cancellation.
            withContext(NonCancellable) {
                try {
                    withTimeoutOrNull(1_000L) { invoke(MEDIA_PEER, JSONArray().put(request("close"))) }
                } catch (_: Exception) { /* Never replace the original read outcome. */ }
            }
        }
        checkScope()
        image
    }
}

// Reject a disguised payload before caching. The preview decoder separately limits pixel count.
private fun matchesImage(bytes: ByteArray, mime: String): Boolean {
    fun marker(value: String, start: Int = 0) = value.indices.all {
        (bytes[start + it].toInt() and 255) == value[it].code
    }
    return when (mime) {
        "image/jpeg" -> bytes.size >= 12 && marker("\u00ff\u00d8\u00ff") &&
            marker("\u00ff\u00d9", bytes.size - 2)
        "image/png" -> bytes.size >= 45 && marker("\u0089PNG\r\n\u001a\n\u0000\u0000\u0000\rIHDR") &&
            marker("IEND\u00ae\u0042\u0060\u0082", bytes.size - 8)
        "image/webp" -> bytes.size >= 24 && marker("RIFF") && marker("WEBP", 8) &&
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(4) == bytes.size - 8 &&
            (marker("VP8 ", 12) || marker("VP8L", 12) || marker("VP8X", 12))
        else -> false
    }
}
