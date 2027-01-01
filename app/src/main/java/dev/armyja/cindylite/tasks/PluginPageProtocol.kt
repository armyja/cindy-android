package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

private const val CHUNK = 48 * 1024
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
private const val MAX_BUNDLE_BYTES = 64L * 1024 * 1024
private const val MAX_FILE_BYTES = 64 * 1024 * 1024
private const val MAX_ENTRY_BYTES = 2 * 1024 * 1024
private const val MAX_BUNDLE_FILES = 512
private const val MAX_ASSET_FILE_BYTES = 8 * 1024 * 1024
private const val MAX_ASSET_TOTAL_BYTES = 16L * 1024 * 1024
private const val MAX_MESSAGE_BYTES = 48 * 1024
private const val MAX_FETCH_BODY_CHARS = 32_000
private const val MAX_FETCH_BYTES = 1024 * 1024
private const val MAX_FETCH_BASE64_CHARS = 4 * ((MAX_FETCH_BYTES + 2) / 3)
private const val MAX_POLL_BYTES = 256 * 1024
private const val MAX_EVENT_DATA_BYTES = 48 * 1024
private const val MAX_EVENTS = 256
private const val MAX_CONFIRMS = 16
private const val MAX_NOTICES = 16
private const val MAX_REQUESTS = 8
private const val MAX_JSON_DEPTH = 32
private const val MAX_JSON_NODES = 20_000

private val pageIdPattern = Regex("[a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12}")
private val channelPattern = Regex("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,127}")
private val tokenPattern = Regex("[A-Za-z0-9_.:-]{1,128}")
private val base64Pattern = Regex("[A-Za-z0-9+/]*={0,2}")
private val sha256Pattern = Regex("[a-f0-9]{64}")
private val pathSegmentPattern = Regex("[A-Za-z0-9._~!$&'()*+,;=:@%-]+")
private val queryPattern = Regex("[A-Za-z0-9._~!$&'()*+,;=:@/?%-]*")
private val slotPattern = Regex("[A-Za-z0-9._:-]{1,64}")
private val previewSessionPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val pathSegment = Regex("[a-zA-Z0-9_][a-zA-Z0-9._-]{0,63}")
private val reservedPath = Regex("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")

internal fun safePluginPath(value: String): Boolean = value.length in 1..256 &&
    value.split('/').all { pathSegment.matches(it) && !reservedPath.matches(it) }

internal val pluginMimeTypes = mapOf(
    "html" to "text/html", "css" to "text/css", "js" to "text/javascript", "mjs" to "text/javascript",
    "json" to "application/json", "txt" to "text/plain", "png" to "image/png", "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp", "svg" to "image/svg+xml",
    "ico" to "image/x-icon", "woff" to "font/woff", "woff2" to "font/woff2"
)

private data class PageFile(val path: String, val mime: String, val size: Int)

private data class OpenedPage(
    val entry: String,
    val channels: Set<String>,
    val unreadAt: Long?,
    val files: List<PageFile>
)

internal suspend fun TaskRpc.withPluginPage(
    pc: Computer,
    plugin: InstalledPlugin,
    page: PluginPage,
    surface: String,
    current: () -> Boolean,
    use: suspend (PluginPageSession) -> Unit
) {
    suspend fun check() {
        currentCoroutineContext().ensureActive()
        if (!current()) invalidPlugins()
    }

    check()
    checkPluginComputer(pc, plugin)
    if (!plugin.enabled || !plugin.approved || plugin.pageRestricted ||
        plugin.version != page.version || plugin.instanceKey != page.instanceKey ||
        page.computerId != pc.id || surface !in mobileSurfaces || surface !in page.surfaces
    ) invalidPlugins()
    val fresh = pluginPage(pc, plugin)
    check()
    if (fresh.revision != page.revision || fresh.version != page.version ||
        surface !in fresh.surfaces
    ) invalidPlugins()

    // Dispatch the open at most once. If the caller is cancelled while the host is
    // creating the page, collect the reply so a validated page can still be closed.
    val caller = currentCoroutineContext()
    val opened = withContext(NonCancellable) {
        caller.ensureActive()
        if (!current()) invalidPlugins()
        callPluginResult(plugin, "open:$surface", JSONObject().put("modelPickerRemoteSources", true)) {
            caller.ensureActive()
            if (!current()) invalidPlugins()
        }
    }
    val pageId = (opened.opt("pageId") as? String)?.takeIf(pageIdPattern::matches) ?: invalidPlugins()
    if (opened.opt("pluginId") != plugin.instanceKey) invalidPlugins()

    var session: NativePluginPageSession? = null
    try {
        check()
        val document = readOpenedPage(opened, plugin, surface)
        val bundle = readBundle(plugin, pageId, document, ::check)
        check()
        val native = NativePluginPageSession(
            rpc = this,
            plugin = plugin,
            pageId = pageId,
            surface = surface,
            channels = document.channels,
            unreadAt = document.unreadAt,
            bundle = bundle,
            current = current
        )
        session = native
        use(native)
    } finally {
        session?.invalidate()
        withContext(NonCancellable) {
            try {
                withTimeoutOrNull(2_000L) {
                    callPluginReceipt(plugin, "close", JSONObject().put("pageId", pageId))
                }
            } catch (_: Exception) {
                // Cleanup is bounded and only addresses the page ID validated above.
            }
        }
    }
}

private fun readOpenedPage(document: JSONObject, plugin: InstalledPlugin, surface: String): OpenedPage {
    val title = boundedText(document, "title", 1024, allowEmpty = false, allowNewlines = false)
    if (title.isEmpty() || document.opt("surface") != surface) invalidPlugins()
    val entry = (document.opt("entry") as? String) ?: invalidPlugins()
    val channelsArray = document.optJSONArray("channels") ?: invalidPlugins()
    if (channelsArray.length() > 16) invalidPlugins()
    val channels = linkedSetOf<String>()
    for (index in 0 until channelsArray.length()) {
        val name = channelsArray.opt(index) as? String ?: invalidPlugins()
        if (!channelPattern.matches(name) || !channels.add(name)) invalidPlugins()
    }
    val unreadAt = if (document.has("unreadAt") && !document.isNull("unreadAt")) {
        safeLong(document.opt("unreadAt"))?.takeIf { it in 0L..MAX_SAFE_INTEGER } ?: invalidPlugins()
    } else null
    val files = readManifestFiles(document, entry)
    return OpenedPage(entry, channels, unreadAt, files)
}

private fun readManifestFiles(document: JSONObject, entry: String): List<PageFile> {
    val array = document.optJSONArray("files") ?: invalidPlugins()
    if (array.length() > 10_000) invalidPlugins()
    val seen = hashSetOf<String>()
    var total = 0L
    val files = ArrayList<PageFile>(array.length())
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: invalidPlugins()
        val path = (row.opt("path") as? String) ?: invalidPlugins()
        if (!safePluginPath(path) || !seen.add(path)) invalidPlugins()
        val extension = path.substringAfterLast('.', "").lowercase()
        val expected = pluginMimeTypes[extension] ?: invalidPlugins()
        val mime = (row.opt("mime") as? String) ?: invalidPlugins()
        if (mime != expected && mime != "$expected; charset=utf-8") invalidPlugins()
        val size = safeLong(row.opt("size"))?.takeIf { it in 0L..MAX_FILE_BYTES.toLong() } ?: invalidPlugins()
        total += size
        if (total > MAX_BUNDLE_BYTES) invalidPlugins()
        files.add(PageFile(path, mime, size.toInt()))
    }
    if (!entry.endsWith(".html", ignoreCase = true)) invalidPlugins()
    val entryFile = files.firstOrNull { it.path == entry } ?: invalidPlugins()
    if (entryFile.size !in 1..MAX_ENTRY_BYTES) invalidPlugins()
    if (files.size > MAX_BUNDLE_FILES || files.any { it.size > MAX_ASSET_FILE_BYTES } ||
        files.sumOf { it.size.toLong() } > MAX_ASSET_TOTAL_BYTES
    ) invalidPlugins()
    return files
}

private suspend fun TaskRpc.readBundle(
    plugin: InstalledPlugin,
    pageId: String,
    page: OpenedPage,
    check: suspend () -> Unit
): PluginBundle {
    val files = linkedMapOf<String, PluginAsset>()
    for (batch in page.files.chunked(4)) {
        val assets = coroutineScope {
            batch.map { file -> async { readAsset(plugin, pageId, file, check) } }.awaitAll()
        }
        batch.forEachIndexed { index, file -> files[file.path] = assets[index] }
    }
    return PluginBundle(page.entry, files.toMap())
}

private suspend fun TaskRpc.readAsset(
    plugin: InstalledPlugin,
    pageId: String,
    file: PageFile,
    check: suspend () -> Unit
): PluginAsset {
    val bytes = ByteArray(file.size)
    for (offset in 0 until file.size step CHUNK) {
        check()
        val input = JSONObject().put("pageId", pageId).put("path", file.path).put("offset", offset)
        val chunk = callPluginResult(plugin, "asset", input, check)
        check()
        val count = minOf(CHUNK, file.size - offset)
        val encoded = (chunk.opt("base64") as? String) ?: invalidPlugins()
        if (chunk.opt("mime") != file.mime || encoded.length != 4 * ((count + 2) / 3) ||
            !base64Pattern.matches(encoded)
        ) invalidPlugins()
        withContext(Dispatchers.Default) {
            val data = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                invalidPlugins()
            }
            if (data.size != count || Base64.getEncoder().encodeToString(data) != encoded) invalidPlugins()
            data.copyInto(bytes, offset)
        }
    }
    return PluginAsset(file.mime, bytes)
}

private class NativePluginPageSession(
    private val rpc: TaskRpc,
    private val plugin: InstalledPlugin,
    override val pageId: String,
    override val surface: String,
    override val channels: Set<String>,
    override val unreadAt: Long?,
    override val bundle: PluginBundle,
    private val current: () -> Boolean
) : PluginPageSession {
    private val closed = AtomicBoolean(false)

    override val pluginId: String get() = plugin.instanceKey

    override fun toString() = "PluginPageSession(redacted)"

    fun invalidate() {
        closed.set(true)
    }

    private suspend fun checkOpen() {
        currentCoroutineContext().ensureActive()
        if (closed.get() || !current()) invalidPlugins()
    }

    private fun pin(): JSONObject = JSONObject().put("pageId", pageId)

    private suspend fun invokeAction(action: String, input: JSONObject): JSONObject {
        checkOpen()
        val reply = rpc.callPluginAction(plugin, action, input) { checkOpen() }
        checkOpen()
        return reply
    }

    private suspend fun result(action: String, input: JSONObject): JSONObject {
        val reply = invokeAction(action, input)
        return reply.optJSONObject("result") ?: invalidPlugins()
    }

    private suspend fun receipt(action: String, input: JSONObject) {
        invokeAction(action, input).checkedPluginReceipt()
    }

    override suspend fun fetch(
        path: String,
        method: String,
        body: String?,
        offset: Long?,
        revision: String?
    ): JSONObject {
        checkOpen()
        val safePath = validateFetchPath(path)
        val pathname = safePath.substringBefore('?')
        val verb = when (method) {
            "GET", "PUT", "POST" -> method
            else -> invalidPlugins()
        }
        val isFile = Regex("^/(?:library|media)/[^/]").containsMatchIn(pathname)
        if (verb != "GET" && !(pathname == "/kv" && (verb == "PUT" || verb == "POST"))) invalidPlugins()
        if (body != null) {
            if (body.length > MAX_FETCH_BODY_CHARS || body.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) {
                invalidPlugins()
            }
        }
        if (offset != null) {
            if (offset !in 0L..MAX_SAFE_INTEGER || !isFile || verb != "GET") invalidPlugins()
        }
        if (revision != null) {
            if (revision.length !in 1..128 || revision.any { it == '\u0000' || it.isISOControl() }) {
                invalidPlugins()
            }
        }
        if (pathname.startsWith("/library/") && offset != null && offset > 0 && revision == null) invalidPlugins()
        val input = pin().put("path", safePath).put("method", verb)
        if (body != null) input.put("body", body)
        if (offset != null) input.put("offset", offset)
        if (revision != null) input.put("revision", revision)
        return parseFetchResult(result("fetch", input), offset)
    }

    override suspend fun post(channel: String, data: Any?) {
        checkOpen()
        if (!channelPattern.matches(channel) || channel !in channels) invalidPlugins()
        val normalized = normalizeJsonValue(data, MAX_MESSAGE_BYTES)
        val input = pin().put("channel", channel).put("data", normalized)
        receipt("post", input)
    }

    override suspend fun poll(after: Long): JSONObject {
        checkOpen()
        if (after !in 0L..MAX_SAFE_INTEGER) invalidPlugins()
        val input = pin().put("after", after)
        return parsePollResult(result("poll", input), plugin, channels)
    }

    override suspend fun seen(seenAt: Long) {
        checkOpen()
        if (seenAt !in 0L..MAX_SAFE_INTEGER) invalidPlugins()
        receipt("seen", pin().put("seenAt", seenAt))
    }

    override suspend fun answer(confirmId: String, confirmed: Boolean) {
        checkOpen()
        val id = validateToken(confirmId)
        receipt("answer", pin().put("confirmId", id).put("confirmed", confirmed))
    }

    override suspend fun acknowledgeTask(intentId: String) {
        checkOpen()
        val id = validateToken(intentId)
        receipt("intent:ack", pin().put("intentId", id))
    }
}

private fun validateToken(value: String): String {
    if (!tokenPattern.matches(value)) invalidPlugins()
    return value
}

private fun validateFetchPath(path: String): String {
    if (path.length !in 1..2048 || path[0] != '/' || path.startsWith("//")) invalidPlugins()
    if (path.any { it.code !in 0x21..0x7e || it == '\\' || it == '#' }) invalidPlugins()
    val queryIndex = path.indexOf('?')
    val rawPath = if (queryIndex >= 0) path.substring(0, queryIndex) else path
    if (queryIndex >= 0) {
        val query = path.substring(queryIndex + 1)
        if (!queryPattern.matches(query)) invalidPlugins()
        validatePercentEncoding(query)
    }
    if (rawPath != "/") {
        val segments = rawPath.substring(1).split('/')
        if (segments.any { it.isEmpty() }) invalidPlugins()
        segments.forEach { segment ->
            if (!pathSegmentPattern.matches(segment)) invalidPlugins()
            validateDotSegment(segment)
        }
    }
    return path
}

private fun validatePercentEncoding(value: String) {
    var index = 0
    while (index < value.length) {
        if (value[index] == '%') {
            if (index + 2 >= value.length || hex(value[index + 1]) < 0 || hex(value[index + 2]) < 0) {
                invalidPlugins()
            }
            index += 3
        } else {
            index++
        }
    }
}

private fun validateDotSegment(raw: String) {
    var segment = raw
    repeat(3) {
        validatePercentEncoding(segment)
        val bytes = decodePercent(segment)
        if (bytes.isEmpty() || bytes.any { it.toInt() == 0 || it.toInt() == 47 || it.toInt() == 92 ||
                it.toInt() in 1..31 || it.toInt() == 127 }
        ) invalidPlugins()
        val decoded = try {
            bytes.toString(Charsets.UTF_8)
        } catch (_: Exception) {
            invalidPlugins()
        }
        if (decoded == "." || decoded == "..") invalidPlugins()
        if ('%' !in decoded) return
        segment = decoded
    }
    invalidPlugins()
}

private fun decodePercent(value: String): ByteArray {
    val out = ByteArrayOutputStream(value.length)
    var index = 0
    while (index < value.length) {
        val char = value[index]
        if (char == '%') {
            val high = hex(value[index + 1])
            val low = hex(value[index + 2])
            out.write((high shl 4) or low)
            index += 3
        } else {
            if (char.code !in 0x21..0x7e) invalidPlugins()
            out.write(char.code)
            index++
        }
    }
    return out.toByteArray()
}

private fun hex(char: Char): Int = when (char) {
    in '0'..'9' -> char - '0'
    in 'a'..'f' -> char - 'a' + 10
    in 'A'..'F' -> char - 'A' + 10
    else -> -1
}

private fun parseFetchResult(raw: JSONObject, requestOffset: Long?): JSONObject {
    val status = safeLong(raw.opt("status"))?.takeIf { it in 200..599 } ?: invalidPlugins()
    val mime = boundedText(raw, "mime", 128, allowEmpty = false, allowNewlines = false)
    if ('/' !in mime || mime.any { it.isISOControl() }) invalidPlugins()
    val encoded = (raw.opt("base64") as? String) ?: invalidPlugins()
    if (encoded.length > MAX_FETCH_BASE64_CHARS || encoded.length % 4 != 0 ||
        !base64Pattern.matches(encoded)
    ) invalidPlugins()
    val bytes = try {
        Base64.getDecoder().decode(encoded)
    } catch (_: IllegalArgumentException) {
        invalidPlugins()
    }
    if (bytes.size > MAX_FETCH_BYTES || Base64.getEncoder().encodeToString(bytes) != encoded) invalidPlugins()
    val result = JSONObject().put("status", status.toInt()).put("mime", mime).put("base64", encoded)
    if (raw.has("encoding") && !raw.isNull("encoding")) {
        if (raw.opt("encoding") != "gzip") invalidPlugins()
        result.put("encoding", "gzip")
    }
    if (raw.has("sha256") && !raw.isNull("sha256")) {
        val digest = raw.opt("sha256") as? String ?: invalidPlugins()
        if (!sha256Pattern.matches(digest)) invalidPlugins()
        result.put("sha256", digest)
    }
    if (raw.has("notModified") && !raw.isNull("notModified")) {
        val flag = raw.opt("notModified") as? Boolean ?: invalidPlugins()
        result.put("notModified", flag)
    }
    if (raw.has("transferSize") && !raw.isNull("transferSize")) {
        val size = safeLong(raw.opt("transferSize"))?.takeIf { it in 0L..64L * 1024 * 1024 }
            ?: invalidPlugins()
        result.put("transferSize", size)
    }
    if (raw.has("nextOffset") && !raw.isNull("nextOffset")) {
        val next = safeLong(raw.opt("nextOffset"))?.takeIf { it in 0L..MAX_SAFE_INTEGER } ?: invalidPlugins()
        val base = requestOffset ?: 0L
        if (next <= base || next != base + bytes.size.toLong()) invalidPlugins()
        result.put("nextOffset", next)
    }
    if (raw.has("revision") && !raw.isNull("revision")) {
        val revision = raw.opt("revision") as? String ?: invalidPlugins()
        if (revision.length !in 1..128 || revision.any { it == '\u0000' || it.isISOControl() }) invalidPlugins()
        result.put("revision", revision)
    }
    if (raw.has("redirectedUrl") && !raw.isNull("redirectedUrl")) {
        val url = raw.opt("redirectedUrl") as? String ?: invalidPlugins()
        validateHttpUrl(url)
        result.put("redirectedUrl", url)
    }
    return result
}

private fun validateHttpUrl(value: String): String {
    if (value.length !in 1..4096 || value.any { it.isISOControl() || it.isWhitespace() }) invalidPlugins()
    val uri = try {
        URI(value)
    } catch (_: Exception) {
        invalidPlugins()
    }
    if (!uri.isAbsolute || uri.scheme !in listOf("http", "https") ||
        uri.host.isNullOrEmpty() || uri.rawUserInfo != null
    ) invalidPlugins()
    return value
}

private fun parsePollResult(raw: JSONObject, plugin: InstalledPlugin, channels: Set<String>): JSONObject {
    val eventsArray = raw.optJSONArray("events") ?: invalidPlugins()
    val confirmsArray = raw.optJSONArray("confirms") ?: invalidPlugins()
    if (eventsArray.length() > MAX_EVENTS || confirmsArray.length() > MAX_CONFIRMS) invalidPlugins()
    val events = JSONArray()
    for (index in 0 until eventsArray.length()) {
        val event = eventsArray.optJSONObject(index) ?: invalidPlugins()
        val sequence = safeLong(event.opt("sequence"))?.takeIf { it in 1..MAX_SAFE_INTEGER } ?: invalidPlugins()
        val channel = (event.opt("channel") as? String) ?: invalidPlugins()
        if (!channelPattern.matches(channel) || channel !in channels) invalidPlugins()
        if (!event.has("data")) invalidPlugins()
        val data = normalizeJsonValue(event.opt("data"), MAX_EVENT_DATA_BYTES)
        events.put(
            JSONObject().put("sequence", sequence).put("channel", channel).put("data", data)
        )
    }
    val confirms = JSONArray()
    for (index in 0 until confirmsArray.length()) {
        val confirm = confirmsArray.optJSONObject(index) ?: invalidPlugins()
        confirms.put(parseConfirm(confirm, plugin))
    }
    val result = JSONObject().put("events", events).put("confirms", confirms)
    if (raw.has("notifications") && !raw.isNull("notifications")) {
        val noticesArray = raw.optJSONArray("notifications") ?: invalidPlugins()
        if (noticesArray.length() > MAX_NOTICES) invalidPlugins()
        val notices = JSONArray()
        for (index in 0 until noticesArray.length()) {
            val notice = noticesArray.optJSONObject(index) ?: invalidPlugins()
            val id = validateToken((notice.opt("id") as? String) ?: invalidPlugins())
            val text = boundedText(notice, "text", 2048, allowEmpty = false, allowNewlines = true)
            notices.put(JSONObject().put("id", id).put("text", text))
        }
        result.put("notifications", notices)
    } else {
        result.put("notifications", JSONArray())
    }
    if (raw.has("unreadAt") && !raw.isNull("unreadAt")) {
        val unreadAt = safeLong(raw.opt("unreadAt"))?.takeIf { it in 0L..MAX_SAFE_INTEGER } ?: invalidPlugins()
        result.put("unreadAt", unreadAt)
    }
    if (raw.has("directories") && !raw.isNull("directories")) {
        val directoriesArray = raw.optJSONArray("directories") ?: invalidPlugins()
        if (directoriesArray.length() > MAX_REQUESTS) invalidPlugins()
        val directories = JSONArray()
        for (index in 0 until directoriesArray.length()) {
            val directory = directoriesArray.optJSONObject(index) ?: invalidPlugins()
            directories.put(parseDirectory(directory, plugin))
        }
        result.put("directories", directories)
    }
    if (raw.has("modelPickers") && !raw.isNull("modelPickers")) {
        val pickersArray = raw.optJSONArray("modelPickers") ?: invalidPlugins()
        if (pickersArray.length() > MAX_REQUESTS) invalidPlugins()
        val pickers = JSONArray()
        for (index in 0 until pickersArray.length()) {
            val picker = pickersArray.optJSONObject(index) ?: invalidPlugins()
            pickers.put(parseModelPicker(picker, plugin))
        }
        result.put("modelPickers", pickers)
    }
    if (raw.has("intents") && !raw.isNull("intents")) {
        val intentsArray = raw.optJSONArray("intents") ?: invalidPlugins()
        if (intentsArray.length() > MAX_REQUESTS) invalidPlugins()
        val intents = JSONArray()
        for (index in 0 until intentsArray.length()) {
            val intent = intentsArray.optJSONObject(index) ?: invalidPlugins()
            intents.put(parseIntent(intent, plugin))
        }
        result.put("intents", intents)
    }
    if (result.toString().toByteArray(Charsets.UTF_8).size > MAX_POLL_BYTES) invalidPlugins()
    return result
}

private fun parseConfirm(raw: JSONObject, plugin: InstalledPlugin): JSONObject {
    val id = validateToken((raw.opt("id") as? String) ?: invalidPlugins())
    if (raw.opt("pluginId") != plugin.instanceKey) invalidPlugins()
    val title = boundedText(raw, "title", 1024, allowEmpty = false, allowNewlines = false)
    val body = boundedText(raw, "body", 4096, allowEmpty = true, allowNewlines = true)
    val confirmText = optionalBoundedText(raw, "confirmText", 256, allowEmpty = false, allowNewlines = false)
    val cancelText = optionalBoundedText(raw, "cancelText", 256, allowEmpty = false, allowNewlines = false)
    val danger = raw.opt("danger") as? Boolean ?: invalidPlugins()
    val expiresAt = safeLong(raw.opt("expiresAt"))?.takeIf { it in 1..MAX_SAFE_INTEGER } ?: invalidPlugins()
    return JSONObject().put("id", id).put("pluginId", plugin.instanceKey).put("title", title)
        .put("body", body).put("confirmText", confirmText ?: JSONObject.NULL)
        .put("cancelText", cancelText ?: JSONObject.NULL).put("danger", danger)
        .put("expiresAt", expiresAt)
}

private fun parseDirectory(raw: JSONObject, plugin: InstalledPlugin): JSONObject {
    val id = validateToken((raw.opt("id") as? String) ?: invalidPlugins())
    if (raw.opt("pluginId") != plugin.instanceKey) invalidPlugins()
    val ghostName = boundedText(raw, "ghostName", 1024, allowEmpty = false, allowNewlines = false)
    if (!raw.has("purpose")) invalidPlugins()
    val purpose = if (raw.isNull("purpose")) null else boundedText(raw, "purpose", 2048, true, true)
    val expiresAt = safeLong(raw.opt("expiresAt"))?.takeIf { it in 1..MAX_SAFE_INTEGER } ?: invalidPlugins()
    return JSONObject().put("id", id).put("pluginId", plugin.instanceKey).put("ghostName", ghostName)
        .put("purpose", purpose ?: JSONObject.NULL).put("expiresAt", expiresAt)
}

private fun parseModelPicker(raw: JSONObject, plugin: InstalledPlugin): JSONObject {
    val requestId = validateToken((raw.opt("requestId") as? String) ?: invalidPlugins())
    if (raw.opt("ghostId") != plugin.instanceKey) invalidPlugins()
    val ghostName = boundedText(raw, "ghostName", 1024, allowEmpty = false, allowNewlines = false)
    val expiresAt = safeLong(raw.opt("expiresAt"))?.takeIf { it in 1..MAX_SAFE_INTEGER } ?: invalidPlugins()
    val result = JSONObject().put("requestId", requestId).put("ghostId", plugin.instanceKey)
        .put("ghostName", ghostName).put("expiresAt", expiresAt)
    if (raw.has("allowRemote") && !raw.isNull("allowRemote")) {
        result.put("allowRemote", raw.opt("allowRemote") as? Boolean ?: invalidPlugins())
    }
    if (raw.has("initial") && !raw.isNull("initial")) {
        val initial = raw.optJSONObject("initial") ?: invalidPlugins()
        result.put("initial", parseSelection(initial))
    }
    return result
}

private fun parseSelection(raw: JSONObject): JSONObject {
    val allowed = setOf("agentDeviceId", "modelGroup", "agentKind", "providerId", "model", "effort", "fastMode")
    val keys = raw.keys()
    while (keys.hasNext()) {
        if (keys.next() !in allowed) invalidPlugins()
    }
    val agentKind = (raw.opt("agentKind") as? String)?.takeIf { it in setOf("cc", "codex", "pi", "acp") }
        ?: invalidPlugins()
    val providerId = trimmedText(raw, "providerId", 128)
    val model = trimmedText(raw, "model", 256)
    val effort = (raw.opt("effort") as? String)?.takeIf { it.length <= 32 && it.none { ch -> ch.isISOControl() } }
        ?: invalidPlugins()
    val fastRaw = raw.opt("fastMode")
    val fastMode: Any = when {
        fastRaw is Boolean -> fastRaw
        fastRaw == "ultrafast" -> "ultrafast"
        else -> invalidPlugins()
    }
    if (agentKind == "acp" && (!providerId.startsWith("acp-plugin:") || fastMode != false)) invalidPlugins()
    val result = JSONObject().put("agentKind", agentKind).put("providerId", providerId)
        .put("model", model).put("effort", effort).put("fastMode", fastMode)
    if (raw.has("agentDeviceId")) {
        result.put("agentDeviceId", trimmedText(raw, "agentDeviceId", 128))
    }
    if (raw.has("modelGroup")) {
        result.put("modelGroup", trimmedText(raw, "modelGroup", 128))
    }
    return result
}

private fun parseIntent(raw: JSONObject, plugin: InstalledPlugin): JSONObject {
    val id = validateToken((raw.opt("id") as? String) ?: invalidPlugins())
    if (raw.opt("pluginId") != plugin.instanceKey) invalidPlugins()
    val ghostName = boundedText(raw, "ghostName", 1024, allowEmpty = false, allowNewlines = false)
    val kind = (raw.opt("kind") as? String) ?: invalidPlugins()
    val result = JSONObject().put("id", id).put("pluginId", plugin.instanceKey)
        .put("ghostName", ghostName).put("kind", kind)
    when (kind) {
        "task" -> {
            val taskId = (raw.opt("taskId") as? String) ?: invalidPlugins()
            if (!Regex("[A-Za-z0-9._:-]{1,128}").matches(taskId) || taskId == "." || taskId == "..") {
                invalidPlugins()
            }
            result.put("taskId", taskId)
        }
        "preview" -> {
            val url = boundedText(raw, "url", 4096, allowEmpty = false, allowNewlines = false)
            if (url.any { it.isWhitespace() }) invalidPlugins()
            result.put("url", url)
            if (raw.has("computer") && !raw.isNull("computer")) {
                val computer = raw.optJSONObject("computer") ?: invalidPlugins()
                result.put("computer", parseComputerPreview(computer))
            }
        }
        "schedule" -> {
            result.put("name", boundedText(raw, "name", 512, allowEmpty = false, allowNewlines = false))
            result.put("prompt", boundedText(raw, "prompt", 32768, allowEmpty = false, allowNewlines = true))
            if (raw.has("intervalMs") && !raw.isNull("intervalMs")) {
                result.put("intervalMs", safeLong(raw.opt("intervalMs"))?.takeIf { it in 0L..MAX_SAFE_INTEGER }
                    ?: invalidPlugins())
            }
            if (raw.has("preRunPlugin") && !raw.isNull("preRunPlugin")) {
                val pre = raw.optJSONObject("preRunPlugin") ?: invalidPlugins()
                val pluginId = boundedText(pre, "pluginId", 256, allowEmpty = false, allowNewlines = false)
                if (pre.opt("onFailure") != "allow") invalidPlugins()
                result.put("preRunPlugin", JSONObject().put("pluginId", pluginId).put("onFailure", "allow"))
            }
        }
        "simulator" -> Unit
        "media" -> {
            val path = boundedText(raw, "path", 256, allowEmpty = false, allowNewlines = false)
            if (!path.startsWith("/media/") || path.contains("..") || path.contains('\\') ||
                path.any { it.isISOControl() }
            ) invalidPlugins()
            val mediaKind = raw.opt("mediaKind")
            if (mediaKind != "image" && mediaKind != "video") invalidPlugins()
            result.put("path", path).put("mediaKind", mediaKind)
        }
        else -> invalidPlugins()
    }
    return result
}

private fun parseComputerPreview(raw: JSONObject): JSONObject {
    val allowed = setOf("url", "slot", "reuseExisting", "reload", "pauseWhenHidden", "sessionId")
    val keys = raw.keys()
    while (keys.hasNext()) if (keys.next() !in allowed) invalidPlugins()
    val url = boundedText(raw, "url", 4096, allowEmpty = false, allowNewlines = false)
    validateHttpUrl(url)
    val result = JSONObject().put("url", url)
    if (raw.has("slot") && !raw.isNull("slot")) {
        val slot = raw.opt("slot") as? String ?: invalidPlugins()
        if (!slotPattern.matches(slot)) invalidPlugins()
        result.put("slot", slot)
    }
    for (flag in listOf("reuseExisting", "reload", "pauseWhenHidden")) {
        if (raw.has(flag) && !raw.isNull(flag)) {
            val value = raw.opt(flag) as? Boolean ?: invalidPlugins()
            if (value) result.put(flag, true)
        }
    }
    if (raw.has("sessionId") && !raw.isNull("sessionId")) {
        val sessionId = raw.opt("sessionId") as? String ?: invalidPlugins()
        if (!previewSessionPattern.matches(sessionId)) invalidPlugins()
        result.put("sessionId", sessionId)
    }
    return result
}

private fun boundedText(
    raw: JSONObject,
    field: String,
    max: Int,
    allowEmpty: Boolean,
    allowNewlines: Boolean
): String {
    val value = raw.opt(field) as? String ?: invalidPlugins()
    if (value.length > max || (!allowEmpty && value.isEmpty())) invalidPlugins()
    if (value.any { char ->
            char == '\u0000' || (!allowNewlines && (char == '\r' || char == '\n')) ||
                (char.isISOControl() && !(allowNewlines && char == '\n'))
        }
    ) invalidPlugins()
    return value
}

private fun optionalBoundedText(
    raw: JSONObject,
    field: String,
    max: Int,
    allowEmpty: Boolean,
    allowNewlines: Boolean
): String? {
    if (!raw.has(field) || raw.isNull(field)) return null
    return boundedText(raw, field, max, allowEmpty, allowNewlines)
}

private fun trimmedText(raw: JSONObject, field: String, max: Int): String {
    val value = raw.opt(field) as? String ?: invalidPlugins()
    if (value.length > max || value.isBlank() || value.any { it == '\u0000' || it.isISOControl() }) {
        invalidPlugins()
    }
    return value
}

private fun safeLong(value: Any?): Long? {
    if (value == null || value === JSONObject.NULL) return null
    return when (value) {
        is Byte -> value.toLong()
        is Short -> value.toLong()
        is Int -> value.toLong()
        is Long -> value.takeIf { it in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER }
        is Float -> finiteSafeLong(value.toDouble())
        is Double -> finiteSafeLong(value)
        is java.math.BigInteger -> value.takeIf {
            it.abs() <= java.math.BigInteger.valueOf(MAX_SAFE_INTEGER)
        }?.toLong()
        is java.math.BigDecimal -> try {
            value.longValueExact().takeIf { it in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER }
        } catch (_: ArithmeticException) {
            null
        }
        else -> null
    }
}

private fun finiteSafeLong(value: Double): Long? {
    if (!value.isFinite() || value != Math.floor(value) ||
        value < -MAX_SAFE_INTEGER.toDouble() || value > MAX_SAFE_INTEGER.toDouble()
    ) return null
    return value.toLong()
}

private class JsonBudget {
    var nodes = 0
    var chars = 0
}

private fun normalizeJsonValue(value: Any?, maxBytes: Int): Any {
    val normalized = normalizeJson(value, 0, JsonBudget(), maxBytes)
    val encoded = JSONArray().put(normalized).toString().toByteArray(Charsets.UTF_8)
    if (encoded.size < 2 || encoded.size - 2 > maxBytes) invalidPlugins()
    return normalized
}

private fun normalizeJson(value: Any?, depth: Int, budget: JsonBudget, maxBytes: Int): Any {
    if (depth > MAX_JSON_DEPTH || ++budget.nodes > MAX_JSON_NODES) invalidPlugins()
    return when (value) {
        null, JSONObject.NULL -> JSONObject.NULL
        is String -> {
            budget.chars += value.length
            if (value.length > maxBytes || budget.chars > maxBytes) invalidPlugins()
            value
        }
        is Boolean -> value
        is Byte, is Short, is Int, is Long -> value
        is Float -> {
            if (!value.isFinite()) invalidPlugins()
            value
        }
        is Double -> {
            if (!value.isFinite()) invalidPlugins()
            value
        }
        is java.math.BigInteger, is java.math.BigDecimal -> value
        is JSONObject -> {
            val result = JSONObject()
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                budget.chars += key.length
                if (key.length > maxBytes || budget.chars > maxBytes) invalidPlugins()
                result.put(key, normalizeJson(value.opt(key), depth + 1, budget, maxBytes))
            }
            result
        }
        is JSONArray -> {
            val result = JSONArray()
            for (index in 0 until value.length()) {
                result.put(normalizeJson(value.opt(index), depth + 1, budget, maxBytes))
            }
            result
        }
        else -> invalidPlugins()
    }
}
