package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

// References, never file paths or network URLs. The current task's host still authorizes the read.
private const val IMAGE_BLOB = """cindy-media://blobs/[0-9a-f]{64}\.(?:png|jpe?g|webp)"""
private val imageBlob = Regex(IMAGE_BLOB)
internal fun isManagedImageUrl(url: String): Boolean = imageBlob.matches(url)

private fun MutableSet<String>.addImage(value: Any?) {
    if (value is String && isManagedImageUrl(value)) add(value)
}

private fun resultPayload(content: Any?): JSONObject? {
    if (content is JSONObject) return content
    if (content !is String || content.length > 512 * 1024 ||
        ("xdt_" !in content && "cindy_process_media" !in content)) return null
    return try {
        val parser = JSONTokener(content)
        (parser.nextValue() as? JSONObject)?.takeIf { parser.nextClean() == '\u0000' }
    } catch (_: JSONException) {
        null
    }
}

internal fun generatedVideos(content: Any?): List<MessageAttachment> {
    if (content is String && "xdt_video_url" !in content) return emptyList()
    val outer = resultPayload(content) ?: return emptyList()
    val inner = if (outer.opt("ok") == true) outer.optJSONObject("result") else null
    if (outer.hidesImages() || inner?.hidesImages() == true) return emptyList()
    fun field(key: String): Any? = if (outer.has(key)) outer.opt(key) else inner?.opt(key)
    val refs = linkedSetOf<String>()
    fun add(value: Any?) {
        if (value is String && value.isNotBlank() && value.length <= 4096) refs.add(value)
    }
    add(field("xdt_video_url"))
    val list = field("xdt_video_urls") as? JSONArray
    if (list != null) for (i in 0 until minOf(list.length(), 4)) add(list.opt(i))
    return refs.take(4).mapIndexed { i, url ->
        val ext = url.substringAfterLast('.', "").takeIf { it in setOf("mp4", "mov", "webm") }
        MessageAttachment("video-${i + 1}" + (ext?.let { ".$it" } ?: ""), "video/" +
            (if (ext == "mov") "quicktime" else ext ?: "unknown"),
            ref = url.takeIf { it.startsWith("cindy-media://blobs/") && it.length <= 96 })
    }
}

private fun JSONObject.hidesImages(): Boolean = opt("_xdt_render_image") == false ||
    opt("ok") == false || opt("isError") == true || opt("type") == "tool_result_compacted" ||
    (has("native_image_delivery") && optJSONObject("native_image_delivery")?.opt("state") != "stored")

/** Only the tool's explicit display fields count. Its arguments, diagnostics and arbitrary
 * nested output can contain private references unrelated to what the user was shown. */
internal fun generatedImages(toolName: String, content: Any?): List<String> {
    val outer = resultPayload(content) ?: return emptyList()
    val inner = if (outer.opt("ok") == true) outer.optJSONObject("result") else null
    if (outer.hidesImages() || inner?.hidesImages() == true) return emptyList()
    fun field(key: String): Any? = if (outer.has(key)) outer.opt(key) else inner?.opt(key)
    val urls = linkedSetOf<String>()
    // Native imagegen publishes xdt_image_url after the desktop commits its blob. A
    // wrapped inline result may reserve that URL for a later, separate assistant message.
    if (outer.has("xdt_image_url") || inner?.opt("xdt_media_inline") != true) {
        urls.addImage(field("xdt_image_url"))
    }
    for (key in listOf("xdt_image_urls", "xdt_media_produced")) {
        val array = field(key) as? JSONArray ?: continue
        for (i in 0 until array.length()) urls.addImage(array.opt(i))
    }
    // Only this tool publishes its final output via process media. Other steps may
    // carry input screenshots here, which must stay inside the tool details.
    if (urls.isEmpty() && toolName == "generate_image" &&
        field("xdt_image_url") !is String && field("xdt_video_url") !is String &&
        listOf("xdt_image_urls", "xdt_media_produced", "xdt_video_urls", "xdt_audio_urls",
            "xdt_audio_tracks", "_xdt_audio_tracks").none { ((field(it) as? JSONArray)?.length() ?: 0) > 0 }) {
        outer.optJSONArray("cindy_process_media")?.objects()?.forEach { item ->
            if (item.opt("kind") == "image") urls.addImage(item.opt("url"))
        }
    }
    return urls.toList()
}

/** Follow visible text and image blocks only. Never search a serialized message tree. */
internal fun assistantImages(content: Any?): List<String> {
    if (content is String && ("![" !in content || "cindy-media://blobs/" !in content)) return emptyList()
    val urls = linkedSetOf<String>()
    fun block(value: Any?, depth: Int) {
        if (depth > 4) return
        when (value) {
            is String -> value.forEachImage { _, _, url -> urls.add(url) }
            is JSONArray -> for (i in 0 until value.length()) block(value.opt(i), depth + 1)
            is JSONObject -> when (value.opt("type")) {
                null, "message", "text", "input_text", "output_text" -> {
                    block(value.opt("text") as? String ?: value.opt("message") as? String
                        ?: value.opt("content"), depth + 1)
                    value.optJSONArray("images")?.objects()?.forEach { urls.addImage(it.opt("url")) }
                }
                "image", "inputImage", "input_image", "output_image", "image_url" -> {
                    urls.addImage(value.optJSONObject("source")?.opt("url") ?: value.opt("url")
                        ?: value.opt("imageUrl") ?: value.optJSONObject("image_url")?.opt("url")
                        ?: value.opt("image_url") ?: value.optJSONObject("resource")?.opt("uri") ?: value.opt("uri"))
                }
                "media" -> if (value.opt("kind") == "image") urls.addImage(value.opt("url"))
            }
        }
    }
    block(content, 0)
    return urls.toList()
}

internal fun removeAssistantImageMarkup(text: String, images: List<String>): String {
    if (images.isEmpty() || "![" !in text) return text
    val shown = images.toHashSet()
    val out = StringBuilder()
    var copied = 0
    text.forEachImage { start, end, url ->
        if (url in shown) {
            out.append(text, copied, start)
            copied = end
        }
    }
    return if (copied == 0) text else out.append(text, copied, text.length).toString()
}

private val imageMarkup = Regex(
    """!\[[^\[\]\r\n]*\]\([ \t]*(<)?($IMAGE_BLOB)(>)?(?:[ \t]+(?:"[^"\r\n]*"|'[^'\r\n]*'))?[ \t]*\)"""
)

// Share the scanner so stripping an already displayed image never removes an identical
// example inside code. Work on offsets to keep line endings and surrounding prose intact.
private inline fun String.forEachImage(accept: (Int, Int, String) -> Unit) {
    if ("![" !in this || "cindy-media://blobs/" !in this) return
    var line = 0
    var fence = '\u0000'
    var width = 0
    var ticks = 0
    var comment = false
    while (line < length) {
        val end = indexOf('\n', line).let { if (it < 0) length else it }
        var at = line
        line = end + 1
        if (width == 0 && !comment && (startsWith("    ", at) || this[at] == '\t')) continue
        while (at < end && (this[at] == ' ' || this[at] == '\t' || this[at] == '>')) at++
        if (at == end) {
            ticks = 0
            continue
        }
        if (!comment && (this[at] == '`' || this[at] == '~')) {
            var next = at + 1
            while (next < end && this[next] == this[at]) next++
            if (next - at >= 3) {
                if (width == 0) {
                    fence = this[at]
                    width = next - at
                    ticks = 0
                } else if (fence == this[at] && next - at >= width && (next until end).all { this[it].isWhitespace() }) {
                    width = 0
                }
                continue
            }
        }
        if (width != 0) continue
        while (at < end) {
            when {
                comment -> if (startsWith("-->", at)) { comment = false; at += 3 } else at++
                this[at] == '`' -> {
                    var next = at + 1
                    while (next < end && this[next] == '`') next++
                    val count = next - at
                    if (ticks == 0) ticks = count else if (ticks == count) ticks = 0
                    at = next
                }
                ticks != 0 -> at++
                this[at] == '\\' -> at += 2
                startsWith("<!--", at) -> { comment = true; at += 4 }
                this[at] == '!' -> {
                    val image = imageMarkup.matchAt(this, at)
                    if (image != null && (image.groups[1] == null) == (image.groups[3] == null)) {
                        val next = image.range.last + 1
                        accept(at, next, image.groupValues[2])
                        at = next
                    } else at++
                }
                else -> at++
            }
        }
    }
}

/** Only a layout hint for already authorized image references. Never used to allocate pixels. */
@ConsistentCopyVisibility
data class PictureSize private constructor(val width: Int, val height: Int) {
    companion object {
        fun of(width: Number?, height: Number?): PictureSize? {
            fun pixel(value: Number?): Int? {
                val n = value?.toDouble() ?: return null
                return n.toInt().takeIf { it in 1..32768 && it.toDouble() == n }
            }
            val w = pixel(width) ?: return null
            val h = pixel(height) ?: return null
            return if (w.toLong() * h <= 64_000_000L) PictureSize(w, h) else null
        }
    }
}

internal fun JSONObject.pictureSize(): PictureSize? {
    fun JSONObject.pixel(key: String): Number? = when (val raw = opt(key)) {
        is Number -> raw
        is String -> raw.takeIf { it.length in 1..5 && it.all { c -> c in '0'..'9' } }?.toIntOrNull()
        else -> null
    }
    fun read(row: JSONObject) = PictureSize.of(row.pixel("width"), row.pixel("height"))
    return read(this) ?: optJSONObject("dimensions")?.let(::read) ?: optJSONObject("metadata")?.let(::read)
}

internal fun pictureSizes(content: Any?, visible: List<String>, tool: Boolean = false): Map<String, PictureSize> {
    if (visible.isEmpty() || content is String && !tool) return emptyMap()
    val sizes = mutableMapOf<String, PictureSize>()
    val allowed = visible.toHashSet()
    fun visit(item: Any?, depth: Int) {
        if (depth > 5 || sizes.size == allowed.size) return
        when (item) {
            is JSONArray -> item.objects().take(128).forEach { visit(it, depth + 1) }
            is JSONObject -> {
                val id = item.string("url") ?: item.string("imageUrl") ?: item.string("xdt_image_url")
                    ?: item.optJSONObject("source")?.string("url") ?: item.optJSONObject("image_url")?.string("url")
                if (id != null && id in allowed) item.pictureSize()?.let { sizes.putIfAbsent(id, it) }
                visit(item.opt("images"), depth + 1)
                if (tool) {
                    visit(item.opt("cindy_process_media"), depth + 1)
                    visit(item.opt("result"), depth + 1)
                } else visit(item.opt("content"), depth + 1)
            }
        }
    }
    visit(if (tool) resultPayload(content) else content, 0)
    return sizes
}
