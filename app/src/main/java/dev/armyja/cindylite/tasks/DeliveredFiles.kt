package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLDecoder
import java.net.URLEncoder

/** The title is display text. Always take the actual filename from the host's reference. */
data class DeliveredFile(val url: String, val name: String, val size: Long, val title: String? = null) {
    override fun toString() = "DeliveredFile(redacted)"
}

private const val OPEN = "xdt-file://open?"
private const val FILES = "xdt_delivered_files"
private val drive = Regex("^[a-zA-Z]:[/\\\\]")
private val encodedAgain = Regex("%[0-9a-fA-F]{2}")
private val reservedDevice = Regex("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?")
private val sensitive = setOf(".ssh", ".aws", ".gnupg", ".kube", ".docker", ".azure", ".npmrc",
    ".netrc", ".git-credentials", ".pypirc", "keychains", "id_rsa", "id_ed25519")
private val protectedPaths = listOf("/etc", "/private/etc", "/proc", "/sys", "/dev", "/root", "/var/log",
    "/var/root", "/var/db", "/private/var/root", "/private/var/db")
private val protectedParts = listOf(
    listOf(".config", "gcloud"), listOf(".config", "gh"), listOf(".local", "share", "keyrings"),
    listOf(".gnome2", "keyrings"), listOf(".mozilla")
)

private fun List<String>.containsParts(parts: List<String>): Boolean =
    size >= parts.size && (0..size - parts.size).any { subList(it, it + parts.size) == parts }

private fun String.safeFileText() = isNotBlank() && trim() == this && none {
    it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069' || it == '\ufffd'
}

private fun decodePart(raw: String): String? = try {
    URLDecoder.decode(raw, "UTF-8").takeIf { it.safeFileText() && !encodedAgain.containsMatchIn(it) }
} catch (_: IllegalArgumentException) {
    null
}

internal fun String.allowedPath(): Boolean {
    if (length !in 2..4096 || !safeFileText()) return false
    val windows = drive.containsMatchIn(this)
    if (!windows && (!startsWith('/') || '\\' in this)) return false
    val path = replace('\\', '/').lowercase()
    if (protectedPaths.any { path == it || path.startsWith("$it/") } ||
        path.endsWith("/.cargo/credentials.toml") || path.endsWith("/.cargo/credentials") ||
        path.endsWith("/.m2/settings.xml") || path.endsWith("/.m2/settings-security.xml") ||
        path.endsWith("/.config/containers/auth.json")) return false
    val parts = path.drop(if (windows) 3 else 1).split('/')
    if (protectedParts.any(parts::containsParts)) return false
    if (windows && parts.first() in setOf("windows", "program files", "program files (x86)", "programdata"))
        return false
    return parts.none {
        it.isBlank() || it == "." || it == ".." || it == ".env" || it.startsWith(".env.") ||
            it in sensitive || (windows && (':' in it || it.endsWith('.') || it.endsWith(' ') || reservedDevice.matches(it)))
    }
}

private class Reference(val url: String, val path: String, val session: String?) {
    val name = path.substringAfterLast('/').substringAfterLast('\\')
}

/** Reject ambiguous decoding. The desktop independently binds SSH origins to its session record. */
private fun reference(url: String): Reference? {
    if (url.length !in 1..8192 || !url.safeFileText() || '#' in url) return null
    if (url.startsWith("xdt-file:///")) {
        if ('?' in url) return null
        val path = decodePart(url.removePrefix("xdt-file://").replace("+", "%2B")) ?: return null
        if (!path.allowedPath()) return null
        val normalized = OPEN + "path=" + URLEncoder.encode(path, "UTF-8").replace("+", "%20")
        return Reference(normalized, path, null).takeIf { normalized.length <= 8192 }
    }
    if (!url.startsWith(OPEN)) return null
    val fields = hashMapOf<String, String>()
    for (part in url.removePrefix(OPEN).split('&', limit = 5)) {
        val key = part.substringBefore('=')
        if (key !in setOf("path", "sessionId", "remoteHostId", "workdir") || key in fields) return null
        fields[key] = decodePart(part.substringAfter('=', "")) ?: return null
    }
    val path = fields["path"]?.takeIf { it.allowedPath() } ?: return null
    if (fields.size == 1) return Reference(url, path, null)
    val session = fields["sessionId"]?.takeIf { it.length <= 512 } ?: return null
    val host = fields["remoteHostId"]?.takeIf { it.length <= 512 } ?: return null
    val dir = fields["workdir"] ?: return null
    if (host.any { it.isWhitespace() || it in "/\\?#" } || !dir.startsWith('/') ||
        dir != "/" && !dir.allowedPath() || !path.startsWith(dir.trimEnd('/') + "/")) return null
    return Reference(url, path, session)
}

internal fun deliveredFilePath(url: String): String? = reference(url)?.path

internal fun DeliveredFile.validForSession(sessionId: String): Boolean {
    if (sessionId.length !in 1..512 || !sessionId.safeFileText() || size !in 1L..MAX_DELIVERED_FILE_BYTES)
        return false
    val ref = reference(url) ?: return false
    return ref.name == name && ref.url == url && (ref.session == null || ref.session == sessionId)
}

private fun String.jsonValue(): Any? {
    if (length > 512 * 1024 || '\u0000' in this) return null
    val first = firstOrNull { !it.isWhitespace() }
    if (first != '{' && first != '[') return null
    return try {
        val parser = JSONTokener(this)
        parser.nextValue().takeIf { parser.nextClean() == '\u0000' }
    } catch (_: JSONException) {
        null
    }
}

private val deliveryName = Regex("(?:(?:mcp[:.]|mcp__)?cindy(?:__|:|\\.))?deliver_files")
private val wrappers = setOf("mcp:cindy:call_tool", "mcp__cindy__call_tool", "mcp.cindy.call_tool")

/** Resolve the machine name or the one supported Cindy gateway, never a label or command substring. */
internal fun JSONObject.deliveryTool(): Boolean {
    if (string("role") != "tool_use") return false
    val content = optJSONObject("content") ?: return false
    val name = content.string("mcpToolName") ?: content.string("toolName") ?: return false
    if (deliveryName.matches(name)) return true
    if (name !in wrappers && name != "cindy_mcp_call_tool") return false
    val input = content.optJSONObject("input") ?: content.string("input")?.jsonValue() as? JSONObject ?: return false
    val envelope = if (name == "cindy_mcp_call_tool") {
        if (input.opt("server") != "cindy" || input.has("args") && input.optJSONObject("args") == null)
            return false
        when (input.opt("tool")) {
            "deliver_files" -> return true
            "call_tool" -> input.optJSONObject("args") ?: return false
            else -> return false
        }
    } else input
    return envelope.opt("name") == "deliver_files" && envelope.keys().asSequence().all { it == "name" || it == "args" } &&
        (!envelope.has("args") || envelope.optJSONObject("args") != null)
}

private fun JSONObject.failedDelivery() = has("ok") && opt("ok") != true ||
    has("isError") && opt("isError") != false || has("success") && opt("success") != true ||
    !isNull("error") || opt("type") == "tool_result_compacted"

// Only a complete top-level JSON receipt counts. MCP text blocks may wrap the receipt,
// but a nested result, diagnostics, sample code or a path in the request is not a delivery.
private fun receipt(content: Any?, depth: Int = 0): JSONObject? {
    if (depth > 4) return null
    return when (content) {
        is String -> if (FILES in content) receipt(content.jsonValue(), depth + 1) else null
        is JSONArray -> if (content.length() == 1) receipt(content.opt(0), depth + 1) else null
        is JSONObject -> when {
            content.failedDelivery() -> null
            content.has(FILES) -> content.takeIf { it.opt("ok") == true }
            !content.isNull("result") || !content.isNull("diagnostics") -> null
            content.opt("type") == "text" || content.isNull("type") ->
                receipt(content.opt("text") ?: content.opt("content"), depth + 1)
            else -> null
        }
        else -> null
    }
}

internal fun deliveredFiles(request: JSONObject, output: JSONObject): List<DeliveredFile> {
    if (!request.deliveryTool() || output.string("role") != "tool_result" ||
        request.string("sessionId") != output.string("sessionId") || output.optBoolean("isStreaming") ||
        request.deliveryId() != output.deliveryId()) return emptyList()
    for (row in listOf(request, output)) {
        val id = row.deliveryId()
        if (row.optJSONObject("agentMeta")?.string("parentUuid") != null ||
            !row.isNull("toolUseId") && row.opt("toolUseId") != id ||
            row.optJSONObject("content")?.let { !it.isNull("toolUseId") && it.opt("toolUseId") != id } == true)
            return emptyList()
    }
    val meta = output.optJSONObject("agentMeta")
    if (meta != null && meta.has("toolResultIsError") && meta.opt("toolResultIsError") != false) return emptyList()
    val entries = receipt(output.opt("content"))?.optJSONArray(FILES) ?: return emptyList()
    if (entries.length() !in 1..20) return emptyList()
    val unique = hashSetOf<String>()
    return entries.objects().mapNotNull { entry ->
        val ref = reference(entry.string("url") ?: return@mapNotNull null) ?: return@mapNotNull null
        if (ref.session != null && ref.session != request.string("sessionId")) return@mapNotNull null
        val size = entry.opt("size") as? Number ?: return@mapNotNull null
        val bytes = size.toLong()
        if (bytes !in 1L..MAX_DELIVERED_FILE_BYTES || size.toDouble() != bytes.toDouble() ||
            !unique.add(ref.path)) return@mapNotNull null
        val title = entry.string("title")?.trim()?.takeIf { it.length <= 256 && it.safeFileText() }
        DeliveredFile(ref.url, ref.name, bytes, title)
    }.toList()
}

private fun JSONObject.deliveryId() = string("toolUseId") ?: optJSONObject("content")?.string("toolUseId")

/** The mobile projection preserves mcpToolName when the human toolName is localized. */
private fun JSONObject.deliveryMachineName(): String? =
    optJSONObject("content")?.let { it.string("mcpToolName") ?: it.string("toolName") }

/** The mobile projection normally carries all references. Only recover a clipped delivery
 * or a result beyond a history boundary, with bounded reads and no file transfer here. */
internal suspend fun TaskRpc.restoreDeliveries(
    session: String, rows: List<JSONObject>, messages: List<Message>, paged: Boolean
): List<Message> {
    var remaining = 2
    return messages.map { message ->
        val call = message.tool ?: return@map message
        val id = call.useId ?: return@map message
        val result = call.result
        if (remaining == 0 || message.deliveredFiles.isNotEmpty() || result?.failed == true ||
            result == null && !paged || result != null && !result.partial && !call.inputPartial) return@map message
        val request = rows.singleOrNull { it.string("id") == call.rowId } ?: return@map message
        val machine = request.deliveryMachineName()
        val projectedGateway = call.inputPartial && machine != null &&
            (machine in wrappers || machine == "cindy_mcp_call_tool") &&
            (result == null || result.partial || result.text?.contains(FILES) == true)
        if (!projectedGateway && !request.deliveryTool()) return@map message
        val pair = rows.filter { it.deliveryId() == id && it.optJSONObject("agentMeta")?.string("parentUuid") == null }
        if (pair.count { it.string("role") == "tool_use" } != 1 ||
            pair.count { it.string("role") == "tool_result" } > 1) return@map message
        remaining--
        val lookupUse = projectedGateway || result == null
        val rowId = if (lookupUse) call.rowId else requireNotNull(result).rowId
        val radius = if (lookupUse) 16 else 0
        val args = JSONArray().put(session).put(rowId).put(JSONObject().put("radius", radius))
        val raw = try {
            withTimeoutOrNull(2_000L) { invoke("local-db:messages:around", args) as? JSONArray }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        } ?: return@map message
        if (raw.length() > radius * 2 + 1) return@map message
        val found = raw.objects().filter { it.string("sessionId") == session && it.deliveryId() == id &&
            it.optJSONObject("agentMeta")?.string("parentUuid") == null }.toList()
        val use = if (!lookupUse) request else found.singleOrNull { it.string("role") == "tool_use" } ?: return@map message
        val output = found.singleOrNull { it.string("role") == "tool_result" } ?: return@map message
        if (use.string("id") != call.rowId || use.toolCall()?.name != call.name ||
            lookupUse && found.indexOf(use) >= found.indexOf(output) ||
            output.string("id") == null || result != null && output.string("id") != result.rowId) return@map message
        val files = deliveredFiles(use, output)
        if (files.isEmpty()) message else message.copy(deliveredFiles = files)
    }
}
