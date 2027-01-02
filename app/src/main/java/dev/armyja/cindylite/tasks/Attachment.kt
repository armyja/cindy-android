package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

data class TaskAttachment(val name: String, val mime: String, val bytes: ByteArray) {
    // Cached with these exact bytes. Never serialized or keyed across accounts.
    @Volatile internal var pictureSize: PictureSize? = null
    // Issued only after an authorized media read or send receipt. Never part of a copy or upload.
    internal var previewTicket: PreviewDisk.Ticket? = null
    internal var receivedOriginal: Boolean = false

    companion object {
        const val MAX_COUNT = 4
        const val MAX_BYTES = 8 * 1024 * 1024
        const val MAX_NAME_BYTES = 180
    }

    override fun toString() = "TaskAttachment(size=${bytes.size})"
}

private const val PEER = "device-link:file-peer"
// Includes headroom for base64 and escaped slashes in Android's JSON writer.
private const val BLOCK = 512 * 1024
private val token = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val mimePattern = Regex("[a-z0-9_.+-]+/[a-z0-9_.+-]+")
private val pictures = mapOf(".jpg" to "image/jpeg", ".jpeg" to "image/jpeg",
    ".png" to "image/png", ".gif" to "image/gif", ".webp" to "image/webp")
private val office = setOf(".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx")
private val textFiles = setOf(".txt", ".md", ".csv", ".json", ".xml", ".yaml", ".yml", ".log",
    ".kt", ".kts", ".java", ".swift", ".js", ".ts", ".tsx", ".py", ".go", ".rs", ".sh",
    ".html", ".css", ".c", ".cpp", ".h", ".sql", ".diff", ".patch")

internal fun validateAttachmentFile(file: TaskAttachment): String? {
    if (file.bytes.isEmpty()) return tr(R.string.task_attachment_empty)
    val name = file.name.trim()
    val valid = name.isNotEmpty() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() } &&
        name.toByteArray().size <= TaskAttachment.MAX_NAME_BYTES
    return if (valid) null else tr(R.string.task_attachment_name_invalid)
}

internal fun validateAttachments(files: List<TaskAttachment>) {
    require(files.size <= TaskAttachment.MAX_COUNT) { tr(R.string.task_attachment_count) }
    require(files.sumOf { it.bytes.size.toLong() } <= TaskAttachment.MAX_BYTES) { tr(R.string.task_attachment_total_size) }
    for (file in files) {
        validateAttachmentFile(file)?.let { throw IllegalArgumentException(it) }
    }
}

/** Upload only to the selected peer. The task input carries authenticated tickets, never device paths. */
internal suspend fun TaskRpc.enqueueAttachments(
    files: List<TaskAttachment>,
    item: JSONObject,
    checkTarget: suspend (beforeEnqueue: Boolean) -> Unit = {},
    enqueue: suspend () -> Any?
): Any? = withContext(Dispatchers.Default) {
    checkTarget(false)
    val caps = filePeer(JSONObject().put("action", "caps")) as? JSONObject
    if (caps?.optInt("version") != 1 || !caps.optBoolean("attachments") ||
        !caps.optBoolean("streamTransport") || !caps.optBoolean("streamAttachments")) {
        throw IOException(tr(R.string.task_attachment_unsupported))
    }
    if (files.any { it.bytes.size > caps.optLong("maxBytes", Long.MAX_VALUE) }) {
        throw IOException(tr(R.string.task_attachment_too_large))
    }
    checkTarget(false)
    val opened = filePeer(JSONObject().put("action", "stream-open")) as? JSONObject
    val connection = opened?.string("connection")?.takeIf(token::matches)
        ?: throw IOException(tr(R.string.task_attachment_connect_failed))
    val upload = PeerUpload(this@enqueueAttachments, connection, checkTarget)
    var submitted = false
    try {
        val descriptors = JSONArray()
        val images = JSONArray()
        val documents = JSONArray()
        for (file in files) {
            val descriptor = upload.send(file)
            descriptors.put(descriptor)
            val ref = JSONObject().put("size", descriptor.getLong("size"))
                .put("sha256", descriptor.getString("sha256"))
            if (descriptor.getString("category") == "image") {
                images.put(ref.put("url", descriptor.getString("url"))
                    .put("originalName", descriptor.getString("name"))
                    .put("mimeType", descriptor.getString("mimeType")))
            } else {
                documents.put(ref.put("name", descriptor.getString("name")).put("mimeType", descriptor.getString("mimeType"))
                    .put("path", descriptor.getString("path")))
            }
        }
        val chat = item.getJSONObject("chatMessage")
        if (images.length() > 0) chat.put("images", images)
        if (documents.length() > 0) chat.put("files", documents)
        val persisted = JSONObject(item.getString("persistedContent")).put("images", images).put("files", documents)
        item.put("files", descriptors).put("persistedContent", persisted.toString())
        checkTarget(true)
        currentCoroutineContext().ensureActive()
        // A lost response can mean the desktop already owns the input and its attachments.
        submitted = true
        enqueue().also { result ->
            if ((result as? JSONObject)?.opt("accepted") == false) submitted = false
        }
    } finally {
        upload.close(cancelFiles = !submitted)
    }
}

private suspend fun TaskRpc.filePeer(request: JSONObject) = invoke(PEER, JSONArray().put(request))

private class PeerUpload(
    private val rpc: TaskRpc,
    private val connection: String,
    private val checkTarget: suspend (Boolean) -> Unit
) {
    private val tickets = mutableListOf<String>()

    private suspend fun transfer(request: JSONObject, body: String? = null): JSONObject {
        // Cleanup must still reach the original peer after a member or account switch.
        if (request.optString("op") != "cancel") checkTarget(false)
        currentCoroutineContext().ensureActive()
        val action = JSONObject().put("action", "attachment").put("connection", connection).put("request", request)
        val payload = JSONObject().put("channel", PEER).put("args", JSONArray().put(action))
        val envelope = JSONObject().put("action", "stream-rpc").put("connection", connection)
            .put("payload", payload.toString()).put("body", body)
        val raw = rpc.filePeer(envelope) as? String ?: throw IOException(tr(R.string.task_attachment_receipt_invalid))
        val reply = try { JSONObject(raw) } catch (_: JSONException) {
            throw IOException(tr(R.string.task_attachment_receipt_invalid))
        }
        val result = reply.optJSONObject("result")
        if (reply.opt("ok") != true || result == null ||
            (request.opt("op") != "begin" && result.opt("ok") != true)) {
            throw IOException(tr(R.string.task_attachment_receive_failed))
        }
        return result
    }

    suspend fun send(file: TaskAttachment): JSONObject {
        currentCoroutineContext().ensureActive()
        val name = file.name.trim()
        val ext = if ('.' in name) "." + name.substringAfterLast('.').lowercase() else ""
        val mime = pictures[ext] ?: file.mime.substringBefore(';').trim().lowercase()
            .takeIf { it.length <= 127 && mimePattern.matches(it) } ?: "application/octet-stream"
        val category = when {
            ext in pictures -> "image"
            ext == ".pdf" -> "pdf"
            ext in office -> "office"
            ext in textFiles || mime.startsWith("text/") -> "text"
            else -> "file"
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(file.bytes).joinToString("") { "%02x".format(it) }
        val metadata = JSONObject().put("size", file.bytes.size).put("sha256", hash)
            .put("mimeType", mime).put("originalName", name)
        val begin = transfer(JSONObject(metadata.toString()).put("op", "begin"))
        val ticket = begin.string("ticket")?.takeIf(token::matches)
            ?: throw IOException(tr(R.string.task_attachment_ref_invalid))
        tickets.add(ticket)
        for (offset in file.bytes.indices step BLOCK) {
            currentCoroutineContext().ensureActive()
            val end = minOf(file.bytes.size, offset + BLOCK)
            val data = Base64.getEncoder().encodeToString(file.bytes.copyOfRange(offset, end))
            transfer(JSONObject().put("op", "write").put("ticket", ticket).put("offset", offset), data)
        }
        transfer(JSONObject().put("op", "finish").put("ticket", ticket))
        val encoded = URLEncoder.encode(metadata.put("ticket", ticket).toString(), "UTF-8").replace("+", "%20")
        val ref = "cindy-peer-attach://$encoded"
        metadata.remove("ticket")
        return metadata.put("id", "mobile-upload:$ticket").put("name", name)
            .put("category", category).put("ext", ext).put("path", ref)
            .apply { if (category == "image") put("url", ref) }
    }

    suspend fun close(cancelFiles: Boolean) = withContext(NonCancellable) {
        // Cleanup is bounded and must never replace the original send outcome.
        if (cancelFiles) for (ticket in tickets) {
            bestEffort { transfer(JSONObject().put("op", "cancel").put("ticket", ticket)) }
        }
        bestEffort { rpc.filePeer(JSONObject().put("action", "close").put("connection", connection)) }
    }

    private suspend fun bestEffort(block: suspend () -> Unit) {
        try { withTimeoutOrNull(1_000L) { block() } } catch (_: Exception) { }
    }
}
