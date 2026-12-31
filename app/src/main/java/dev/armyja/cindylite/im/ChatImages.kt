package dev.armyja.cindylite.im

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tasks.validateAttachments
import kotlinx.coroutines.suspendCancellableCoroutine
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
import org.json.JSONArray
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

suspend fun ChatApi.sendImage(roomId: String, image: TaskAttachment, text: String): ChatLine =
    sendImageVia(roomId, image, text, imageUploads)

internal suspend fun ChatApi.sendImageVia(
    roomId: String, image: TaskAttachment, text: String, uploadClient: OkHttpClient
): ChatLine {
    val owner = owner()
    if (!chatUuid.matches(roomId)) throw ChatError(0, "INVALID_CHAT_REQUEST")
    if (text.codePointCount(0, text.length) > 8_000) throw ChatError(0, "TOO_LONG")
    val name = image.name.trim()
    val type = image.checkedImageType()
    val self = me()
    val base = "/conversations/$roomId"
    val operation = UUID.randomUUID().toString()
    val prepare = JSONObject().put("operationId", "media:$operation")
        .put("name", name).put("type", type).put("size", image.bytes.size)
    val signed = request(owner, "$base/media", prepare) as? JSONObject ?: invalidResponse()
    val media = signed.chatId("id")
    val target = uploadTarget(signed.opt("uploadUrl") as? String ?: invalidResponse())
    checkOwner(owner)
    uploadClient.upload(target, type, image.bytes)
    checkOwner(owner)
    val seal = request(owner, "$base/media/$media/complete", JSONObject().put("operationId", "seal:$media"))
    if (seal !== JSONObject.NULL && (seal !is JSONObject || seal.opt("ok") == false ||
            seal.has("id") && seal.opt("id") != media)) invalidResponse()

    val content = JSONArray()
    if (text.isNotBlank()) content.put(JSONObject().put("type", "text").put("text", text))
    content.put(JSONObject().put("type", "media").put("mediaId", media).put("caption", name))
    val message = JSONObject().put("operationId", operation).put("content", content).put("mentions", JSONArray())
    val receipt = request(owner, "$base/messages", message) as? JSONObject
        ?: throw ChatError(0, "MESSAGE_UNCONFIRMED")
    return receipt.chatLine(self, roomId)?.takeIf { it.mine && media in it.imageIds }
        ?: throw ChatError(0, "MESSAGE_UNCONFIRMED")
}

internal class ImageReadIssue(message: String) : IOException(message)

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

/** Resolve each object through the authenticated conversation, never through message text. */
suspend fun ChatApi.readImage(roomId: String, mediaId: String, thumbnail: Boolean = true): TaskAttachment =
    readImageVia(roomId, mediaId, imageUploads, thumbnail)

internal suspend fun ChatApi.readImageVia(
    roomId: String, mediaId: String, storage: OkHttpClient, thumbnail: Boolean = false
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
                return downloadImage(owner, roomId, mediaId, preview, storage)
            } catch (error: IOException) {
                // Without this explicit marker we already received the original.
                if (error is ChatError || preview.opt("variant") != "thumbnail") throw error
                checkOwner(owner)
            }
        }
    }
    val media = request(owner, path) as? JSONObject ?: invalidResponse()
    return downloadImage(owner, roomId, mediaId, media, storage)
}

private suspend fun ChatApi.downloadImage(
    owner: String, roomId: String, mediaId: String, media: JSONObject, storage: OkHttpClient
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
    if (size > TaskAttachment.MAX_BYTES) throw ImageReadIssue(tr(R.string.lite_image_size))
    val type = (media.opt("type") as? String)?.imageMime() ?: invalidResponse()
    if (type !in imageTypes) throw ImageReadIssue(tr(R.string.lite_image_unsupported))
    // The display name is never a destination path. Do not discard a valid photo
    // merely because another platform permits colons or longer file names.
    val label = (media.opt("name") as? String)?.trim().orEmpty()
    if ('/' in label || '\\' in label) invalidResponse()
    val name = label.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        .replace(':', '_').takeIf { it.isNotBlank() && it != "." && it != ".." &&
            it.toByteArray().size <= TaskAttachment.MAX_NAME_BYTES }
        ?: "image." + type.substringAfter('/')
    val url = mediaTarget(media.opt("url") as? String ?: invalidResponse())
    checkOwner(owner)
    val bytes = storage.download(url, type, size.toInt())
    checkOwner(owner)
    val image = TaskAttachment(name, type, bytes)
    image.checkedImageType()
    return image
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
                        val mime = body.contentType()?.let { value -> "${value.type}/${value.subtype}".imageMime() }
                        if (mime != null && mime != type && mime != "application/octet-stream") invalidResponse()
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
