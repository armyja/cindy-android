package dev.armyja.cindylite.tasks

import org.json.JSONObject
import org.json.JSONTokener

/** Metadata only. A filename, message text, or pasted link alone never authorizes a read. */
@ConsistentCopyVisibility
data class MessageAttachment internal constructor(
    val name: String,
    val mime: String,
    val size: Long? = null,
    internal val ref: String? = null,
    internal val digest: String? = null,
    val image: Boolean = false
) {
    val video get() = isVideoFile(name, mime)
    override fun toString() = "MessageAttachment(redacted)"
}

private val hash = Regex("[a-f0-9]{64}")
private val cacheLeaf = Regex("[a-zA-Z0-9_-]{1,180}\\.[a-zA-Z0-9]{1,12}")
private val safeSession = Regex("[a-zA-Z0-9_-]{1,256}")
private val blobVideo = Regex("cindy-media://blobs/[a-f0-9]{64}\\.(mp4|webm|mov)")
private val videoExtensions = setOf("mp4", "m4v", "mov", "webm", "mkv", "3gp", "avi", "wmv", "flv", "mpeg", "mpg")
internal fun isVideoFile(name: String, mime: String = "") =
    mime.startsWith("video/", true) || name.substringAfterLast('.', "").lowercase() in videoExtensions

internal fun TaskAttachment.pendingFile() = MessageAttachment(name, mime, bytes.size.toLong(),
    image = mime.startsWith("image/"))

/** The peer materializes mobile uploads under cc-agent/images/<session>/<generated leaf>,
 * even for MP4s. Convert to a scoped cache handle. Never send a local path to file-peer. */
private fun cachedFile(raw: String, session: String): String? {
    if (!safeSession.matches(session) || raw.length !in 1..4096 || raw.any { it.isISOControl() }) return null
    val prefix = "xdt-image://$session/"
    val leaf = if (raw.startsWith(prefix)) raw.removePrefix(prefix) else {
        val path = raw.replace('\\', '/')
        if (!(path.startsWith('/') || path.getOrNull(1) == ':' && path.getOrNull(2) == '/') ||
            path.contains("//") || path.contains("/../") || path.contains("/./") || '%' in path) return null
        if (!path.substringBeforeLast('/').endsWith("/cc-agent/images/$session")) return null
        path.substringAfterLast('/')
    }
    return leaf.takeIf(cacheLeaf::matches)?.let { prefix + it }
}

internal fun MessageAttachment.videoReference(session: String): String? {
    val value = ref ?: return null
    if (!video || !safeSession.matches(session)) return null
    return value.takeIf { blobVideo.matches(it) || it.startsWith("xdt-image://") && cachedFile(it, session) == it }
}

internal fun attachmentObject(value: Any?): JSONObject? {
    if (value is JSONObject) return value
    if (value !is String || value.length !in 2..524288 || value.firstOrNull { !it.isWhitespace() } != '{' ||
        ("\"files\"" !in value && "\"images\"" !in value)) return null
    return try {
        val parser = JSONTokener(value)
        (parser.nextValue() as? JSONObject)?.takeIf {
            parser.nextClean() == '\u0000' && (it.optJSONArray("files") != null || it.optJSONArray("images") != null)
        }
    } catch (_: org.json.JSONException) {
        null
    } catch (_: StackOverflowError) {
        // Older Android JSONTokener versions do not limit nesting.
        null
    }
}

internal fun JSONObject.userFiles(session: String): List<MessageAttachment> = buildList {
    for (key in listOf("images", "files")) {
        val entries = optJSONArray(key) ?: continue
        for (i in 0 until minOf(32, entries.length())) {
            val file = entries.optJSONObject(i) ?: continue
            val urls = listOfNotNull(file.string("url"), file.string("path")).filter { it.length <= 4096 }
            val mime = (file.string("mimeType") ?: file.string("type")).orEmpty()
                .take(127).substringBefore(';').trim().lowercase()
            val name = (if (key == "images") file.string("originalName") else file.string("name"))
                ?: file.string("originalName") ?: file.string("name")
                ?: urls.lastOrNull()?.takeUnless { "?" in it || "://" in it && !it.startsWith("cindy-media://blobs/") }
                ?: continue
            val leaf = name.substringAfterLast('/').substringAfterLast('\\').trim()
            if (leaf.length !in 1..256 || leaf.any { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }) continue
            val picture = urls.firstOrNull(::isManagedImageUrl)
            val image = picture != null || key == "images" || mime.startsWith("image/")
            val ref = picture ?: urls.firstOrNull(blobVideo::matches)
                ?: urls.firstNotNullOfOrNull { cachedFile(it, session) }
            val digest = file.string("sha256")?.lowercase()
            val size = if (file.isNull("size")) null else file.contextNumber("size") ?: -1L
            add(MessageAttachment(leaf, mime, size, ref?.takeIf { digest == null || hash.matches(digest) },
                digest?.takeIf(hash::matches), image))
        }
    }
}.distinct()
