package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.util.Base64

internal const val MAX_DELIVERED_FILE_BYTES = 512L * 1024 * 1024
private const val FILE_CHANNEL = "device-link:file-peer"
private const val READ_BLOCK = 256 * 1024
private val transferIdPattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val fileMime = Regex("[A-Za-z0-9_.+-]{1,127}/[A-Za-z0-9_.+-]{1,127}")
private val fileVersion = Regex("[0-9a-f]{64}")
// A desktop supports four connections. Leave two for images and one for the composer.
private val fileDownloads = Semaphore(1)

/**
 * Download the original into the caller's staging stream. Publish only after success.
 * The caller owns the stream and verifies the exact delivery, task, device and login
 * in [authorized]. Both callbacks run on the calling dispatcher.
 */
internal suspend fun TaskRpc.readDeliveredFile(
    file: DeliveredFile,
    output: OutputStream,
    authorized: () -> Boolean,
    progress: (Long, Long) -> Unit
) {
    suspend fun checkScope() {
        currentCoroutineContext().ensureActive()
        if (!authorized()) throw IOException()
    }
    suspend fun call(request: JSONObject): Any? {
        checkScope()
        return invoke(FILE_CHANNEL, JSONArray().put(request))
    }
    try {
        val path = deliveredFilePath(file.url) ?: throw IOException()
        if (file.size !in 1L..MAX_DELIVERED_FILE_BYTES ||
            path.substringAfterLast('/').substringAfterLast('\\') != file.name) throw IOException()
        checkScope()
        fileDownloads.withPermit {
            val caps = call(JSONObject().put("action", "caps")) as? JSONObject ?: throw IOException()
            if (caps.opt("version") != 1 || caps.opt("streamTransport") != true ||
                caps.has("maxBytes") && caps.byteCount("maxBytes") < file.size) throw IOException()
            // Keep the host's idle expiry as a fallback if the open reply never reaches us.
            val stream = call(JSONObject().put("action", "stream-open")) as? JSONObject ?: throw IOException()
            val connection = stream.transferId("connection")
            fun request(action: String) = JSONObject().put("action", action).put("connection", connection)
            try {
                // Preserve the original URL, including the remote host and workdir binding.
                val opened = call(request("open").put("url", file.url)) as? JSONObject ?: throw IOException()
                checkScope()
                val ticket = opened.transferId("ticket")
                if (opened.byteCount("size") != file.size ||
                    opened.has("preview") && opened.opt("preview") != false ||
                    opened.has("version") && opened.string("version")?.matches(fileVersion) != true ||
                    opened.string("mimeType")?.matches(fileMime) != true) throw IOException()
                var offset = 0L
                while (true) {
                    if (offset < file.size) progress(offset, file.size)
                    val count = minOf(file.size - offset, READ_BLOCK.toLong()).toInt()
                    val block = call(request("stream-read").put("ticket", ticket)
                        .put("offset", offset).put("maxBytes", count.coerceAtLeast(1))) as? String ?: throw IOException()
                    checkScope()
                    if (count == 0) {
                        // The final empty read rechecks the version and releases the host's file.
                        if (block.isNotEmpty()) throw IOException()
                        break
                    }
                    val bytes = withContext(Dispatchers.Default) { decodeBlock(block, count) }
                    checkScope()
                    runInterruptible(Dispatchers.IO) { output.write(bytes) }
                    checkScope()
                    offset += count
                }
                runInterruptible(Dispatchers.IO) { output.flush() }
            } finally {
                withContext(NonCancellable) {
                    try {
                        withTimeoutOrNull(1_000L) { invoke(FILE_CHANNEL, JSONArray().put(request("close"))) }
                    } catch (_: Exception) { /* Preserve the original result, including cancellation. */ }
                }
            }
            checkScope()
            progress(file.size, file.size)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Neither peer errors nor local storage errors may expose paths, tickets or URLs.
        currentCoroutineContext().ensureActive()
        throw IOException()
    }
}

private fun decodeBlock(block: String, count: Int): ByteArray {
    if (block.length != ((count + 2) / 3) * 4) throw IOException()
    val data = Base64.getDecoder().decode(block)
    if (data.size != count) throw IOException()
    // The strict decoder validates the alphabet. Only a padded quartet can contain
    // unused bits, so check its canonical encoding without re-encoding the whole file.
    val tail = count % 3
    if (tail != 0 && !block.endsWith(Base64.getEncoder().encodeToString(data.copyOfRange(count - tail, count))))
        throw IOException()
    return data
}

private fun JSONObject.transferId(key: String) = string(key)?.takeIf(transferIdPattern::matches) ?: throw IOException()

private fun JSONObject.byteCount(key: String): Long = when (val value = opt(key)) {
    is Long -> value
    is Int -> value.toLong()
    else -> throw IOException()
}
