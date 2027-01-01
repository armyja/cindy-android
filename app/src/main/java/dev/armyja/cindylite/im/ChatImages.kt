package dev.armyja.cindylite.im

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tasks.pictureSize
import dev.armyja.cindylite.tasks.readPictureBounds
import dev.armyja.cindylite.tasks.validateAttachments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Signed object-storage requests never share the chat client's headers, cookies or interceptors. */
internal val imageUploads by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .writeTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = Dns.SYSTEM.lookup(hostname).filterNot { ip ->
                    ip.isAnyLocalAddress || ip.isSiteLocalAddress || ip.isLoopbackAddress ||
                        ip.isLinkLocalAddress || ip.isMulticastAddress ||
                        (ip.address.size == 16 && (ip.address[0].toInt() and 0xfe) == 0xfc)
                }
                if (addresses.isEmpty()) throw UnknownHostException()
                return addresses
            }
        })
        .build()
}

suspend fun ChatApi.sendImage(
    roomId: String, image: TaskAttachment, text: String, mentions: List<String> = emptyList(),
    replyToId: String? = null, threadRootId: String? = null, title: String? = null
): ChatLine = sendImageVia(roomId, image, text, imageUploads, mentions, replyToId, threadRootId, title)

internal suspend fun ChatApi.sendImageVia(
    roomId: String, image: TaskAttachment, text: String, uploadClient: OkHttpClient,
    mentions: List<String> = emptyList(), replyToId: String? = null, threadRootId: String? = null, title: String? = null
): ChatLine = sendMediaVia(roomId, image, image.name.trim(), image.checkedImageType(), text, uploadClient,
    mentions, replyToId, threadRootId, title)

private suspend fun ChatApi.sendMediaVia(
    roomId: String, file: TaskAttachment, name: String, type: String, text: String, uploadClient: OkHttpClient,
    mentions: List<String>, replyToId: String?, threadRootId: String?, title: String?
): ChatLine {
    val owner = owner()
    val base = "/conversations/$roomId"
    val operation = UUID.randomUUID().toString()
    val pending = prepareMessage(owner, roomId, operation, text, mentions, replyToId, threadRootId, title)
    val prepare = JSONObject().put("operationId", "media:$operation")
        .put("name", name).put("type", type).put("size", file.bytes.size)
    val signed = request(owner, "$base/media", prepare) as? JSONObject ?: invalidResponse()
    val media = signed.chatId("id")
    val target = uploadTarget(signed.opt("uploadUrl") as? String ?: invalidResponse())
    checkOwner(owner)
    uploadClient.upload(target, type, file.bytes)
    checkOwner(owner)
    val seal = request(owner, "$base/media/$media/complete", JSONObject().put("operationId", "seal:$media"))
    if (seal !== JSONObject.NULL && (seal !is JSONObject || seal.opt("ok") == false ||
            seal.has("id") && seal.opt("id") != media)) invalidResponse()
    return pending.deliver(this, media, name)
}

internal class ImageReadIssue(message: String) : IOException(message)

/** A non-image chat file is represented by its authenticated name until the user explicitly saves it. */
internal const val CHAT_FILE_STUB = "application/x-cindylite-chat-file"

private val chatMime = Regex("[a-z0-9][a-z0-9.+_-]{0,63}/[a-z0-9][a-z0-9.+_-]{0,127}")

private fun TaskAttachment.checkedUploadType(): String {
    try {
        validateAttachments(listOf(this))
    } catch (e: IllegalArgumentException) {
        throw IOException(e.message)
    }
    val raw = mime.substringBefore(';').trim().lowercase().let { if (it == "image/jpg") "image/jpeg" else it }
    if (raw in imageTypes) return checkedImageType()
    val type = raw.takeIf { chatMime.matches(it) } ?: "application/octet-stream"
    // Formats outside the preview allowlist are transferred as ordinary files, never rendered.
    return if (type.startsWith("image/")) "application/octet-stream" else type
}

suspend fun ChatApi.sendAttachment(
    roomId: String, file: TaskAttachment, text: String, mentions: List<String> = emptyList(),
    replyToId: String? = null, threadRootId: String? = null, title: String? = null
): ChatLine = sendAttachmentVia(roomId, file, text, imageUploads, mentions, replyToId, threadRootId, title)

internal suspend fun ChatApi.sendAttachmentVia(
    roomId: String, file: TaskAttachment, text: String, uploadClient: OkHttpClient,
    mentions: List<String> = emptyList(), replyToId: String? = null, threadRootId: String? = null, title: String? = null
): ChatLine = sendMediaVia(roomId, file, file.name.trim(), file.checkedUploadType(), text, uploadClient,
    mentions, replyToId, threadRootId, title)

// Only the authenticated media endpoint supplies these URLs. Chat messages never
// choose download targets. A signed object can live outside the API's own domain.
private fun mediaTarget(value: String): HttpUrl {
    val url = uploadTarget(value)
    val host = url.host
    val serviceHost = host == "cindy.app" || host.endsWith(".cindy.app")
    if (!serviceHost && url.encodedQuery.isNullOrBlank()) throw ChatError(0, "INVALID_MEDIA_URL")
    return url
}
private val imageTypes = setOf("image/jpeg", "image/png", "image/gif", "image/webp",
    "image/bmp", "image/avif", "image/heic", "image/heif")

/** Markdown thumbnails contain only a display name. Read the file on explicit open. */
suspend fun ChatApi.readImage(roomId: String, mediaId: String, thumbnail: Boolean = true): TaskAttachment =
    readImageVia(roomId, mediaId, imageUploads, thumbnail)

/** Images and Markdown keep their dedicated preview/read rules; other files only return a name stub
 * for thumbnails and download bytes on an explicit open/save request. */
suspend fun ChatApi.readChatMedia(
    roomId: String, mediaId: String, thumbnail: Boolean = true, onSize: (PictureSize) -> Unit = {}
): TaskAttachment = readChatMediaVia(roomId, mediaId, imageUploads, thumbnail, onSize)

internal suspend fun ChatApi.readChatMediaVia(
    roomId: String, mediaId: String, storage: OkHttpClient, thumbnail: Boolean = false,
    onSize: (PictureSize) -> Unit = {}
): TaskAttachment = readMediaVia(roomId, mediaId, storage, thumbnail, allowFiles = true, onSize)

internal suspend fun ChatApi.readImageVia(
    roomId: String, mediaId: String, storage: OkHttpClient, thumbnail: Boolean = false
): TaskAttachment = readMediaVia(roomId, mediaId, storage, thumbnail, allowFiles = false)

/** One metadata GET feeds image, Markdown and file decisions. The thumbnail variant keeps its
 * explicit fallback to the original metadata; no branch re-requests an accepted response. */
private suspend fun ChatApi.readMediaVia(
    roomId: String, mediaId: String, storage: OkHttpClient, thumbnail: Boolean, allowFiles: Boolean,
    onSize: (PictureSize) -> Unit = {}
): TaskAttachment {
    val owner = owner()
    if (!chatUuid.matches(roomId) || !chatUuid.matches(mediaId)) throw ChatError(0, "INVALID_CHAT_REQUEST")
    val path = "/conversations/$roomId/media/$mediaId"
    if (thumbnail) {
        val preview = try {
            request(owner, "$path?variant=thumbnail") as? JSONObject ?: invalidResponse()
        } catch (error: ChatError) {
            // Older servers may not implement the thumbnail variant. Never bypass
            // a refusal, rate limit or an owner change by doing a second request.
            if (error.status !in setOf(400, 404, 406, 422, 501)) throw error
            null
        }
        if (preview != null) {
            try {
                return resolveMedia(owner, roomId, mediaId, preview, storage, thumbnail = true, allowFiles, onSize)
            } catch (error: IOException) {
                // Without this explicit marker we already received the original.
                if (error is ChatError || preview.opt("variant") != "thumbnail") throw error
                checkOwner(owner)
            }
        }
    }
    val media = request(owner, path) as? JSONObject ?: invalidResponse()
    return resolveMedia(owner, roomId, mediaId, media, storage, thumbnail, allowFiles, onSize)
}

private suspend fun ChatApi.resolveMedia(
    owner: String, roomId: String, mediaId: String, media: JSONObject, storage: OkHttpClient,
    thumbnail: Boolean, allowFiles: Boolean, onSize: (PictureSize) -> Unit
): TaskAttachment {
    media.checkRoom(roomId)
    if (media.has("id") && media.opt("id") != mediaId ||
        media.has("mediaId") && media.opt("mediaId") != mediaId) invalidResponse()
    val size = when (val value = media.opt("size")) {
        is Number -> value.toDouble().takeIf { it.isFinite() && it % 1.0 == 0.0 }?.toLong()
        is String -> value.toLongOrNull()
        else -> null
    } ?: invalidResponse()
    if (size <= 0) invalidResponse()
    val label = (media.opt("name") as? String)?.trim().orEmpty()
    if ('/' in label || '\\' in label) invalidResponse()
    if (label.any { it.isISOControl() || it.category == CharCategory.FORMAT ||
            it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) invalidResponse()
    val raw = media.opt("type") as? String
    if (raw == null && !media.isNull("type")) invalidResponse()
    if (isChatMarkdown(label, raw)) {
        if (size > MAX_CHAT_MARKDOWN) throw ImageReadIssue(tr(R.string.chat_markdown_large))
        checkOwner(owner)
        if (thumbnail) return TaskAttachment(label, CHAT_MARKDOWN, byteArrayOf())
        if (media.opt("variant") == "thumbnail") invalidResponse()
        val url = mediaTarget(media.opt("url") as? String ?: invalidResponse())
        val file = TaskAttachment(label, CHAT_MARKDOWN, storage.download(url, CHAT_MARKDOWN, size.toInt()))
        if (withContext(Dispatchers.Default) { file.markdownText() == null })
            throw ImageReadIssue(tr(R.string.chat_markdown_unreadable))
        checkOwner(owner)
        return file
    }
    val normalized = raw?.imageMime()
    if (normalized in imageTypes) {
        if (size > TaskAttachment.MAX_BYTES) throw ImageReadIssue(tr(R.string.lite_image_size))
        val type = normalized ?: invalidResponse()
        // The display name is never a destination path. Do not discard a valid photo
        // merely because another platform permits colons or longer file names.
        val name = label.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
            .replace(':', '_').takeIf { it.isNotBlank() && it != "." && it != ".." &&
                it.toByteArray().size <= TaskAttachment.MAX_NAME_BYTES }
            ?: "image." + type.substringAfter('/')
        val url = mediaTarget(media.opt("url") as? String ?: invalidResponse())
        checkOwner(owner)
        // Use the authenticated response before waiting for storage. Older servers only
        // return a media ID and a URL, so inspect the same downloaded bytes on a worker.
        val dimensions = media.pictureSize()
        if (thumbnail && dimensions != null) onSize(dimensions)
        val bytes = storage.download(url, type, size.toInt())
        checkOwner(owner)
        val image = TaskAttachment(name, type, bytes)
        image.checkedImageType()
        image.receivedOriginal = media.opt("variant") != "thumbnail"
        image.pictureSize = dimensions ?: withContext(Dispatchers.Default) { readPictureBounds(bytes) }
        checkOwner(owner)
        if (thumbnail && dimensions == null) image.pictureSize?.let(onSize)
        return image
    }
    if (!allowFiles) {
        if (size > TaskAttachment.MAX_BYTES) throw ImageReadIssue(tr(R.string.lite_image_size))
        val type = raw?.imageMime() ?: invalidResponse()
        if (type !in imageTypes) throw ImageReadIssue(tr(R.string.lite_image_unsupported))
        invalidResponse()
    }
    if (size > TaskAttachment.MAX_BYTES) throw ImageReadIssue(tr(R.string.chat_file_too_large))
    if ((raw?.length ?: 0) > 512 || raw?.any { it.isISOControl() } == true) invalidResponse()
    val type = raw?.substringBefore(';')?.trim()?.lowercase()
        ?.takeIf { chatMime.matches(it) }?.takeIf { !it.startsWith("image/") } ?: "application/octet-stream"
    val name = label.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        .replace(':', '_').takeIf {
            it.isNotBlank() && it != "." && it != ".." && it.toByteArray().size <= TaskAttachment.MAX_NAME_BYTES
        } ?: "file.bin"
    if (thumbnail) return TaskAttachment(name, CHAT_FILE_STUB, byteArrayOf())
    if (media.opt("variant") == "thumbnail") invalidResponse()
    val url = mediaTarget(media.opt("url") as? String ?: invalidResponse())
    checkOwner(owner)
    val bytes = storage.download(url, type, size.toInt())
    checkOwner(owner)
    return TaskAttachment(name, type, bytes)
}

private fun String.imageMime(): String = when (val mime = substringBefore(';').trim().lowercase()) {
    "image/jpg" -> "image/jpeg"
    else -> mime
}

private suspend fun OkHttpClient.download(url: HttpUrl, type: String, size: Int): ByteArray =
    suspendCancellableCoroutine { pending ->
        val request = Request.Builder().url(url).get()
            .header("Accept-Encoding", "identity").header("Cache-Control", "no-store").build()
        val call = newCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                pending.resumeWithException(ImageReadIssue(tr(R.string.lite_image_read_error)))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val bytes = response.use {
                        if (it.code != 200) throw ImageReadIssue(tr(R.string.lite_image_http, it.code))
                        val body = it.body ?: invalidResponse()
                        if (type == CHAT_MARKDOWN) {
                            if (!markdownStorageType(it.header("Content-Type") ?: body.contentType()?.toString()) ||
                                it.header("Content-Encoding")?.equals("identity", ignoreCase = true) == false) invalidResponse()
                        } else {
                            val mime = body.contentType()?.let { value -> "${value.type}/${value.subtype}".imageMime() }
                            if (mime != null && mime != type && mime != "application/octet-stream") invalidResponse()
                        }
                        if (body.contentLength() !in listOf(-1L, size.toLong())) invalidResponse()
                        val source = body.source()
                        val data = ByteArray(size)
                        source.readFully(data)
                        if (!source.exhausted()) invalidResponse()
                        data
                    }
                    pending.resume(bytes)
                } catch (e: IOException) {
                    // Never expose a signed URL or query string from the storage SDK.
                    pending.resumeWithException(e as? ImageReadIssue ?: ImageReadIssue(tr(R.string.lite_image_read_retry)))
                }
            }
        })
    }

internal fun uploadTarget(value: String): HttpUrl {
    val url = value.toHttpUrlOrNull() ?: invalidResponse()
    if (!value.startsWith("https://", ignoreCase = true) || !url.isHttps || url.port != 443 ||
        url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.fragment != null || '.' !in url.host || url.host.endsWith(".local") ||
        url.host.endsWith(".localhost") || url.host.endsWith(".internal") || url.host.endsWith('.') ||
        url.host.all { it.isDigit() || it == '.' } ||
        value.any { it.isISOControl() || it == '\\' }) invalidResponse()
    return url
}

private suspend fun OkHttpClient.upload(url: HttpUrl, type: String, bytes: ByteArray) {
    val body = object : RequestBody() {
        override fun contentType() = type.toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        override fun isOneShot() = true
    }
    val request = Request.Builder().url(url).put(body).header("Content-Type", type).build()
    suspendCancellableCoroutine<Unit> { pending ->
        val call = newCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // IOException from object storage may contain the signed URL.
                pending.resumeWithException(IOException(tr(R.string.lite_image_upload_error)))
            }

            override fun onResponse(call: Call, response: Response) {
                if (response.use { it.isSuccessful }) pending.resume(Unit)
                else pending.resumeWithException(IOException(tr(R.string.lite_image_upload_retry)))
            }
        })
    }
}

private fun TaskAttachment.checkedImageType(): String {
    try {
        validateAttachments(listOf(this))
    } catch (e: IllegalArgumentException) {
        throw IOException(e.message)
    }
    // Some Android document providers derive MIME solely from the file extension.
    fun signature(tag: String, at: Int = 0): Boolean = bytes.size >= at + tag.length &&
        tag.indices.all { (bytes[at + it].toInt() and 0xff) == tag[it].code }
    val type = mime.lowercase().trim()
    val matches = when (type) {
        "image/jpeg" -> signature("\u00ff\u00d8\u00ff")
        "image/png" -> signature("\u0089PNG\r\n\u001a\n")
        "image/gif" -> signature("GIF89a") || signature("GIF87a")
        "image/webp" -> signature("RIFF") && signature("WEBP", 8)
        "image/bmp" -> signature("BM")
        "image/avif" -> signature("ftypavif", 4) || signature("ftypavis", 4)
        "image/heic", "image/heif" -> listOf("heic", "heix", "mif1", "msf1", "hevc", "hevx")
            .any { signature("ftyp$it", 4) }
        else -> false
    }
    if (!matches) throw ImageReadIssue(tr(R.string.lite_image_format))
    return type
}
