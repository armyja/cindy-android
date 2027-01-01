package dev.armyja.cindylite.ui

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Locale

internal const val PLUGIN_PAGE_MAX_MESSAGE_CHARS = 65_536
internal const val PLUGIN_PAGE_MAX_BODY_BYTES = 48 * 1024
// One 256 KiB host poll and the small native message envelope.
internal const val PLUGIN_PAGE_MAX_OUTGOING_CHARS = 272 * 1024
internal const val PLUGIN_PAGE_MAX_JSON_DEPTH = 32
internal const val PLUGIN_PAGE_MAX_JSON_NODES = 20_000
internal const val PLUGIN_PAGE_MAX_EVENTS = 256
internal const val PLUGIN_PAGE_MAX_CONFIRMS = 16
internal const val PLUGIN_PAGE_MAX_NOTIFICATIONS = 16
internal const val PLUGIN_PAGE_MAX_INTENTS = 8
internal const val PLUGIN_PAGE_MAX_FETCH_IN_FLIGHT = 4
internal const val PLUGIN_PAGE_MAX_POST_IN_FLIGHT = 4
internal const val PLUGIN_PAGE_MAX_OPERATIONS = 12
internal const val PLUGIN_PAGE_ACTIVE_POLL_MS = 1_000L
internal const val PLUGIN_PAGE_IDLE_POLL_MAX_MS = 5_000L
internal const val PLUGIN_PAGE_MAX_POLL_FAILURES = 3
internal const val PLUGIN_PAGE_MAX_FAILURE_BACKOFF_MS = 8_000L
internal const val PLUGIN_PAGE_MAX_FETCH_PATH_CHARS = 2_048
internal const val PLUGIN_PAGE_MAX_LINK_CHARS = 4_096
internal const val PLUGIN_PAGE_MAX_DRAFT_ENTRIES = 64
internal const val PLUGIN_PAGE_MAX_DRAFT_TOTAL_CHARS = 256 * 1024
internal const val PLUGIN_PAGE_MAX_REVISION_CHARS = 128
internal const val PLUGIN_PAGE_MESSAGE_ID_MAX = 64

internal val pluginDraftKeyPattern = Regex("[a-zA-Z0-9._-]{1,64}")
private val pluginTaskIdPattern = Regex("[A-Za-z0-9._:-]{1,128}")
private val pluginSafeIdPattern = Regex("[^\\u0000-\\u001f\\u007f]{1,64}")
private val pluginTokenPattern = Regex("[A-Za-z0-9_.:-]{1,128}")
private val pluginBase64Pattern = Regex("[A-Za-z0-9+/]*={0,2}")
private val pluginFetchMethods = setOf("GET", "PUT", "POST")
private val pluginPathSegmentPattern = Regex("[A-Za-z0-9._~!$&'()*+,;=:@%-]+")
private val pluginQueryPattern = Regex("[A-Za-z0-9._~!$&'()*+,;=:@/?%-]*")
private const val SAFE_INTEGER_MAX = 9_007_199_254_740_991L

/** Bounded, main-instance draft storage; Lead isolates one instance per account/computer/plugin/surface. */
internal class PluginDrafts {
    private val entries = object : LinkedHashMap<String, String>(16, 0.75f, true) {}
    private var totalChars = 0

    @Synchronized
    fun get(key: String): String? {
        if (!pluginDraftKeyPattern.matches(key)) return null
        return entries[key]
    }

    @Synchronized
    fun put(key: String, value: String): Boolean {
        if (!pluginDraftKeyPattern.matches(key)) return false
        if (value.toByteArray(Charsets.UTF_8).size > PLUGIN_PAGE_MAX_BODY_BYTES) return false
        entries.remove(key)?.let { totalChars -= it.length }
        entries[key] = value
        totalChars += value.length
        while (entries.isNotEmpty() && (entries.size > PLUGIN_PAGE_MAX_DRAFT_ENTRIES ||
                totalChars > PLUGIN_PAGE_MAX_DRAFT_TOTAL_CHARS)) {
            val oldestKey = entries.keys.first()
            val removed = entries.remove(oldestKey) ?: break
            totalChars -= removed.length
        }
        return true
    }

    @Synchronized
    fun remove(key: String) {
        entries.remove(key)?.let { totalChars -= it.length }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        totalChars = 0
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun totalChars(): Int = totalChars
}

internal class PluginBoundedIdSet(private val limit: Int = 128) {
    private val ids = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {}

    fun contains(id: String): Boolean = ids.containsKey(id)

    /** Returns true only the first time this id is remembered. */
    fun remember(id: String): Boolean {
        if (ids.containsKey(id)) return false
        ids[id] = true
        while (ids.size > limit.coerceAtLeast(1)) {
            val oldest = ids.keys.first()
            ids.remove(oldest)
        }
        return true
    }
}

internal fun pluginSafeLong(value: Any?): Long? = when (value) {
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Long -> value.takeIf { it in -SAFE_INTEGER_MAX..SAFE_INTEGER_MAX }
    is Float -> if (value.isFinite() && value == value.toLong().toFloat() &&
        value.toLong() in -SAFE_INTEGER_MAX..SAFE_INTEGER_MAX) value.toLong() else null
    is Double -> if (value.isFinite() && value == kotlin.math.floor(value) &&
        value >= -SAFE_INTEGER_MAX.toDouble() && value <= SAFE_INTEGER_MAX.toDouble()) value.toLong() else null
    else -> null
}

internal fun pluginMessageDepthValid(raw: String, maxDepth: Int = PLUGIN_PAGE_MAX_JSON_DEPTH): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (char in raw) {
        if (inString) {
            if (escaped) escaped = false
            else if (char == '\\') escaped = true
            else if (char == '"') inString = false
            continue
        }
        when (char) {
            '"' -> inString = true
            '{', '[' -> {
                depth++
                if (depth > maxDepth) return false
            }
            '}', ']' -> if (depth > 0) depth--
        }
    }
    return depth == 0 && !inString
}

internal fun pluginJsonSerialize(value: Any?): String? = try {
    when (value) {
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(value)
        is Boolean -> value.toString()
        is Byte, is Short, is Int, is Long -> value.toString()
        is Float -> if (value.isFinite()) value.toString() else null
        is Double -> if (value.isFinite()) value.toString() else null
        is JSONObject, is JSONArray -> value.toString()
        else -> null
    }
} catch (_: Exception) {
    null
}

internal fun pluginJsonValueValid(
    value: Any?,
    maxDepth: Int = PLUGIN_PAGE_MAX_JSON_DEPTH,
    maxNodes: Int = PLUGIN_PAGE_MAX_JSON_NODES,
    maxBytes: Int = PLUGIN_PAGE_MAX_BODY_BYTES
): Boolean {
    var nodes = 0
    fun walk(item: Any?, depth: Int): Boolean {
        if (depth > maxDepth) return false
        nodes++
        if (nodes > maxNodes) return false
        return when (item) {
            null, JSONObject.NULL, is String, is Boolean -> true
            is Byte, is Short, is Int, is Long -> true
            is Float -> item.isFinite()
            is Double -> item.isFinite()
            is JSONObject -> {
                val keys = item.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!walk(item.opt(key), depth + 1)) return false
                }
                true
            }
            is JSONArray -> {
                for (index in 0 until item.length()) {
                    if (!walk(item.opt(index), depth + 1)) return false
                }
                true
            }
            else -> false
        }
    }
    if (!walk(value, 0)) return false
    val serialized = pluginJsonSerialize(value) ?: return false
    return serialized.toByteArray(Charsets.UTF_8).size <= maxBytes
}

internal fun pluginMessageIdValid(id: String): Boolean =
    id.length in 1..PLUGIN_PAGE_MESSAGE_ID_MAX && pluginSafeIdPattern.matches(id)

internal fun pluginTaskIdValid(id: String): Boolean =
    pluginTaskIdPattern.matches(id) && id != "." && id != ".."

internal fun pluginTokenValid(id: String): Boolean = pluginTokenPattern.matches(id)

private fun pluginHex(char: Char): Int = when (char) {
    in '0'..'9' -> char - '0'
    in 'a'..'f' -> char - 'a' + 10
    in 'A'..'F' -> char - 'A' + 10
    else -> -1
}

private fun pluginPercentEncodingValid(raw: String): Boolean {
    var index = 0
    while (index < raw.length) {
        if (raw[index] == '%') {
            if (index + 2 >= raw.length || pluginHex(raw[index + 1]) < 0 || pluginHex(raw[index + 2]) < 0) {
                return false
            }
            index += 3
        } else {
            index++
        }
    }
    return true
}

private fun pluginDecodePercent(raw: String): String? {
    val bytes = ByteArrayOutputStream(raw.length)
    var index = 0
    while (index < raw.length) {
        val char = raw[index]
        if (char == '%') {
            if (index + 2 >= raw.length) return null
            val high = pluginHex(raw[index + 1])
            val low = pluginHex(raw[index + 2])
            if (high < 0 || low < 0) return null
            bytes.write((high shl 4) or low)
            index += 3
        } else {
            if (char.code !in 0x21..0x7e) return null
            bytes.write(char.code)
            index++
        }
    }
    val data = bytes.toByteArray()
    if (data.any { value ->
            val byte = value.toInt()
            byte == 0 || byte == 47 || byte == 92 || byte in 1..31 || byte == 127
        }) return null
    val decoded = String(data, Charsets.UTF_8)
    if ('\uFFFD' in decoded) return null
    return decoded
}

private fun pluginDecodeSegment(raw: String): String? {
    var segment = raw
    repeat(3) {
        val decoded = pluginDecodePercent(segment) ?: return null
        if (decoded.isEmpty() || decoded == "." || decoded == "..") return null
        if (decoded.any { it.isISOControl() || it == '/' || it == '\\' || it == '\uFFFD' }) return null
        if ('%' !in decoded) return decoded
        segment = decoded
    }
    return null
}

internal fun pluginFetchPathAllowed(path: String): Boolean {
    if (path.length !in 1..PLUGIN_PAGE_MAX_FETCH_PATH_CHARS) return false
    if (path[0] != '/' || path.startsWith("//")) return false
    if (path.any { it.code !in 0x21..0x7e || it == '\\' || it == '#' }) return false
    val queryIndex = path.indexOf('?')
    val rawPath = if (queryIndex >= 0) path.substring(0, queryIndex) else path
    val rawQuery = if (queryIndex >= 0) path.substring(queryIndex + 1) else null
    if (rawPath != "/") {
        val segments = rawPath.substring(1).split('/')
        if (segments.any { it.isEmpty() || !pluginPathSegmentPattern.matches(it) }) return false
        for (segment in segments) {
            if (pluginDecodeSegment(segment) == null) return false
        }
    }
    if (rawQuery != null) {
        if (!pluginQueryPattern.matches(rawQuery) || !pluginPercentEncodingValid(rawQuery)) return false
    }
    return true
}

internal fun pluginFetchMethodAllowed(method: String): String? {
    if (method.isEmpty() || method.length > 16) return null
    val normalized = method.uppercase(Locale.ROOT)
    return normalized.takeIf { it in pluginFetchMethods }
}

internal fun pluginRevisionValid(revision: String): Boolean =
    revision.length in 1..PLUGIN_PAGE_MAX_REVISION_CHARS && revision.none { it.isISOControl() }

/** Only valid HTTPS or same-app task links become user confirmation destinations. */
internal fun parsePluginDestination(raw: String): PluginDestination? {
    if (raw.isEmpty() || raw.length > PLUGIN_PAGE_MAX_LINK_CHARS) return null
    if (raw.any { it.isISOControl() || it == '\\' || it.isWhitespace() }) return null
    val uri = try {
        URI(raw)
    } catch (_: Exception) {
        return null
    }
    if (!uri.isAbsolute || uri.isOpaque) return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    return when (scheme) {
        "https" -> {
            val host = uri.host
            if (host.isNullOrBlank() || uri.userInfo != null || uri.port !in -1..65535) return null
            val normalized = uri.toASCIIString()
            if (normalized.length > PLUGIN_PAGE_MAX_LINK_CHARS) return null
            PluginDestination.External(normalized)
        }
        "cindy" -> {
            if (!"sessions".equals(uri.host, ignoreCase = true) || uri.userInfo != null ||
                uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null) return null
            val rawPath = uri.rawPath ?: return null
            if (!rawPath.startsWith("/") || rawPath.length < 2 || rawPath.indexOf('/', 1) >= 0) return null
            val decoded = pluginDecodeSegment(rawPath.substring(1)) ?: return null
            if (!pluginTaskIdValid(decoded)) return null
            PluginDestination.Task(decoded, null)
        }
        else -> null
    }
}

private fun pluginString(raw: JSONObject, key: String, maxChars: Int, allowEmpty: Boolean = false): String? {
    val value = raw.opt(key) as? String ?: return null
    if (value.length > maxChars || (!allowEmpty && value.isEmpty())) return null
    return value
}

internal fun pluginFetchResultJson(raw: JSONObject?): JSONObject? {
    if (raw == null) return null
    val mime = pluginString(raw, "mime", 128) ?: return null
    if ('/' !in mime || mime.any { it.isISOControl() }) return null
    val base64 = pluginString(raw, "base64", PLUGIN_PAGE_MAX_OUTGOING_CHARS, allowEmpty = true) ?: return null
    if (base64.length % 4 != 0 || !pluginBase64Pattern.matches(base64)) return null
    val status = pluginSafeLong(raw.opt("status")) ?: return null
    if (status !in 200L..599L) return null
    val nextOffset = if (raw.has("nextOffset") && !raw.isNull("nextOffset")) {
        pluginSafeLong(raw.opt("nextOffset"))?.takeIf { it >= 0 } ?: return null
    } else null
    val revision = if (raw.has("revision") && !raw.isNull("revision")) {
        pluginString(raw, "revision", 128)
            ?.takeIf { pluginRevisionValid(it) } ?: return null
    } else null
    return JSONObject()
        .put("base64", base64)
        .put("mime", mime)
        .put("status", status.toInt())
        .apply {
            if (nextOffset != null) put("nextOffset", nextOffset)
            if (revision != null) put("revision", revision)
        }
}

internal fun pluginParseStoredJson(raw: String): Any? = try {
    val tokener = JSONTokener(raw)
    val value = tokener.nextValue()
    if (tokener.nextClean() != '\u0000') null else value
} catch (_: Exception) {
    null
}
