package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Base64

internal const val PERMISSION_TOOL_MCP_URL = "mcp_url"
internal const val PERMISSION_TOOL_PLUGIN_INSTALL = "cindy.plugin.install"
internal const val PERMISSION_TOOL_GROUP_AVATAR = "cindy.group.avatar"

private const val MAX_REVIEW_URL = 2048
internal const val MAX_AVATAR_BYTES = 160 * 1024
private const val MAX_AVATAR_BASE64 = 220_000
private const val AVATAR_PREFIX = "data:image/jpeg;base64,"
private val permissionBase64 = Regex("[A-Za-z0-9+/]+={0,2}")
private val permissionSourceId = Regex("[A-Za-z0-9_-]{22}")
private val permissionSourceRepository = Regex(
    "^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*(?:/[A-Za-z0-9_][A-Za-z0-9._-]{0,99}){2,4}$"
)
private val permissionSourceRef = Regex("^(?!-)[A-Za-z0-9][A-Za-z0-9._/-]{0,127}$")
private val permissionToolPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")
private val permissionMcpPattern = Regex("^mcp(?::[a-z0-9._-]+:|__[a-z0-9._-]+__)[a-z0-9_.-]{1,128}$")
private val permissionPluginId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,255}")
private val permissionVersion = Regex("[A-Za-z0-9][A-Za-z0-9._+:-]{0,127}")
private val permissionGroupId = Regex("[A-Za-z0-9._:-]{1,128}")
private val permissionInvalidText = Regex(
    """[\x00-\x08\x0B-\x1F\x7F-\x9F\u200B-\u200F\u2028-\u202E\u2060-\u206F\uFEFF\uFFFD]"""
)
private val permissionSpecialSecret = Regex(
    """(?i)\[(?:redacted|truncated|omitted)]|(?:token|api[_ -]?key|credentials?|secret|authorization|password|passphrase)\s*[:=]|bearer\s+[a-z0-9._~-]{8,}|(?:sk-|ghp_|github_pat_)[a-z0-9_-]{10,}|-----BEGIN [A-Z ]*PRIVATE KEY-----|://[^/\s:@]+:[^/\s@]+@|(?:密码|密钥|凭证)\s*[:：=]"""
)
private val sensitiveToolName = Regex(
    """(?i)(^|[._:-]+)(login|logout|auth|oauth|password|passwd|secret|token|credential|credentials|permission|permissions)($|[._:-]+)"""
)
private val blockedTools = setOf(
    "write_stdin", "permissions", "request_user_input", "mcp_url",
    "cindy.plugin.install", "cindy.group.avatar",
    "mcp:cindy:call_tool", "mcp__cindy__call_tool",
    "mcp:cindy_orca:call_tool", "mcp__cindy_orca__call_tool"
)
private val fileEditTools = setOf("Write", "Edit", "MultiEdit", "NotebookEdit")
private val allowedSuggestionTypes = setOf(
    "codexSessionApproval", "acpSessionApproval", "addRules", "addDirectories"
)

internal sealed interface PermissionSpecialEvidence {
    data class Valid(
        val input: String,
        val reviewUrl: String? = null,
        val avatarJpeg: String? = null,
        val installSummary: String? = null,
        val allowedHostOwnedConfirmation: String? = null,
        val allowForgeSuggestion: Boolean = false
    ) : PermissionSpecialEvidence

    data object Unsupported : PermissionSpecialEvidence
}

internal data class PermissionSuggestionEvidence(
    val sessionUpdates: JSONArray? = null,
    val sessionScope: List<String> = emptyList(),
    val unsupported: Boolean = false
)

internal fun normalizedPermissionToolName(value: String?): String? {
    if (value.isNullOrEmpty() || value.length > 256 || value.any { it == '\u0000' || it.isISOControl() }) {
        return null
    }
    return value.lowercase()
}

internal fun isKnownSpecialPermission(tool: String): Boolean = tool in setOf(
    PERMISSION_TOOL_MCP_URL, PERMISSION_TOOL_PLUGIN_INSTALL, PERMISSION_TOOL_GROUP_AVATAR
)

internal fun isGenericPermissionToolAllowed(tool: String): Boolean {
    if (tool in blockedTools) return false
    if (sensitiveToolName.containsMatchIn(tool)) return false
    if (tool.startsWith("mcp:") || tool.startsWith("mcp__")) {
        return permissionMcpPattern.matches(tool)
    }
    if (!permissionToolPattern.matches(tool)) return false
    return true
}

internal fun parseSpecialPermission(
    tool: String,
    request: JSONObject,
    requestId: String
): PermissionSpecialEvidence? {
    val input = request.optJSONObject("input") ?: return PermissionSpecialEvidence.Unsupported
    val meta = if (request.isNull("metadata")) null else request.optJSONObject("metadata")
    if (!request.isNull("metadata") && meta == null) return PermissionSpecialEvidence.Unsupported
    return when (tool) {
        PERMISSION_TOOL_MCP_URL -> parseMcpUrlEvidence(input, meta)
        PERMISSION_TOOL_PLUGIN_INSTALL -> parsePluginInstallEvidence(input, meta)
        PERMISSION_TOOL_GROUP_AVATAR -> parseGroupAvatarEvidence(input, meta, requestId)
        else -> null
    }
}

internal fun validSpecialDescription(value: String?): Boolean {
    if (value == null) return true
    if (value.length > 4000) return false
    if (permissionInvalidText.containsMatchIn(value)) return false
    if (value.contains("[Content omitted:", ignoreCase = true)) return false
    if (permissionSpecialSecret.containsMatchIn(value)) return false
    return true
}

private fun parseMcpUrlEvidence(input: JSONObject, meta: JSONObject?): PermissionSpecialEvidence {
    if (meta != null) return PermissionSpecialEvidence.Unsupported
    var url: String? = null
    var serverName: String? = null
    val keys = input.keys()
    while (keys.hasNext()) {
        when (val key = keys.next()) {
            "url" -> url = input.opt(key) as? String ?: return PermissionSpecialEvidence.Unsupported
            "serverName" -> {
                serverName = input.opt(key) as? String ?: return PermissionSpecialEvidence.Unsupported
            }
            else -> return PermissionSpecialEvidence.Unsupported
        }
    }
    val reviewUrl = validatedPermissionReviewUrl(url ?: return PermissionSpecialEvidence.Unsupported)
        ?: return PermissionSpecialEvidence.Unsupported
    if (serverName != null) {
        if (serverName.isBlank() || serverName.length > 256 || permissionInvalidText.containsMatchIn(serverName) ||
            permissionSpecialSecret.containsMatchIn(serverName)
        ) return PermissionSpecialEvidence.Unsupported
    }
    val sanitized = JSONObject().put("url", reviewUrl)
    if (serverName != null) sanitized.put("serverName", serverName)
    return PermissionSpecialEvidence.Valid(input = sanitized.toString(2), reviewUrl = reviewUrl)
}

private fun parseGroupAvatarEvidence(
    input: JSONObject,
    meta: JSONObject?,
    requestId: String
): PermissionSpecialEvidence {
    if (!validSpecialMetadata(meta, "group_avatar")) return PermissionSpecialEvidence.Unsupported
    if (requestId.length !in 1..128 || requestId.any { it.isISOControl() }) return PermissionSpecialEvidence.Unsupported
    var groupId: String? = null
    var preview: String? = null
    val keys = input.keys()
    while (keys.hasNext()) {
        when (val key = keys.next()) {
            "groupId" -> groupId = input.opt(key) as? String ?: return PermissionSpecialEvidence.Unsupported
            "preview" -> preview = input.opt(key) as? String ?: return PermissionSpecialEvidence.Unsupported
            else -> return PermissionSpecialEvidence.Unsupported
        }
    }
    val encoded = preview?.let(::avatarPayloadFromPreview) ?: return PermissionSpecialEvidence.Unsupported
    val sanitized = JSONObject()
    if (groupId != null) {
        if (!permissionGroupId.matches(groupId) || permissionSpecialSecret.containsMatchIn(groupId)) {
            return PermissionSpecialEvidence.Unsupported
        }
        sanitized.put("groupId", groupId)
    }
    return PermissionSpecialEvidence.Valid(
        input = sanitized.toString(2),
        avatarJpeg = encoded,
        allowedHostOwnedConfirmation = "group_avatar"
    )
}

private fun parsePluginInstallEvidence(input: JSONObject, meta: JSONObject?): PermissionSpecialEvidence {
    if (!validSpecialMetadata(meta, "plugin_install")) return PermissionSpecialEvidence.Unsupported
    var ghostId: String? = null
    var version: String? = null
    var operation: String? = null
    var origin: String? = null
    var source: MarketSource? = null
    var sourcePresent = false
    var sourceChanged = false
    val keys = input.keys()
    while (keys.hasNext()) {
        when (val key = keys.next()) {
            "ghost_id" -> ghostId = input.opt(key) as? String ?: return PermissionSpecialEvidence.Unsupported
            "version" -> version = input.opt(key) as? String ?: return PermissionSpecialEvidence.Unsupported
            "operation" -> operation = input.opt(key) as? String ?: return PermissionSpecialEvidence.Unsupported
            "origin" -> origin = input.opt(key) as? String ?: return PermissionSpecialEvidence.Unsupported
            "source" -> {
                sourcePresent = true
                if (input.isNull(key)) return PermissionSpecialEvidence.Unsupported
                source = parseMarketSource(input.optJSONObject(key) ?: return PermissionSpecialEvidence.Unsupported)
                    ?: return PermissionSpecialEvidence.Unsupported
            }
            "originSourceChanged" -> {
                if (input.isNull(key)) return PermissionSpecialEvidence.Unsupported
                sourceChanged = input.opt(key) as? Boolean ?: return PermissionSpecialEvidence.Unsupported
            }
            else -> return PermissionSpecialEvidence.Unsupported
        }
    }
    val id = ghostId ?: return PermissionSpecialEvidence.Unsupported
    val ver = version ?: return PermissionSpecialEvidence.Unsupported
    val op = operation ?: return PermissionSpecialEvidence.Unsupported
    val from = origin ?: return PermissionSpecialEvidence.Unsupported
    if (!permissionPluginId.matches(id) || permissionSpecialSecret.containsMatchIn(id)) {
        return PermissionSpecialEvidence.Unsupported
    }
    if (!permissionVersion.matches(ver) || permissionSpecialSecret.containsMatchIn(ver)) {
        return PermissionSpecialEvidence.Unsupported
    }
    if (op != "install" && op != "update") return PermissionSpecialEvidence.Unsupported
    if (from !in setOf("market", "custom-market", "local-file", "forge")) {
        return PermissionSpecialEvidence.Unsupported
    }
    if (from == "custom-market") {
        if (!sourcePresent || source == null) return PermissionSpecialEvidence.Unsupported
    } else if (sourcePresent) {
        return PermissionSpecialEvidence.Unsupported
    }
    if (sourceChanged && from !in setOf("market", "custom-market")) {
        return PermissionSpecialEvidence.Unsupported
    }
    val originLabel = tr(when (from) {
        "market" -> R.string.permission_evidence_origin_market
        "custom-market" -> R.string.permission_evidence_origin_custom_market
        "local-file" -> R.string.permission_evidence_origin_local_file
        else -> R.string.permission_evidence_origin_forge
    })
    val base = tr(
        if (op == "install") R.string.permission_evidence_install_summary_install
        else R.string.permission_evidence_install_summary_update,
        id, ver, originLabel
    )
    val summary = buildString {
        append(base)
        val currentSource = source
        if (currentSource?.kind == "git") {
            append(" · ")
            append(tr(
                R.string.permission_evidence_install_summary_repository,
                currentSource.repository + (currentSource.ref?.let { "@$it" } ?: "")
            ))
        } else if (currentSource?.kind == "local") {
            append(" · ")
            append(tr(R.string.permission_evidence_install_summary_local))
        }
        if (sourceChanged) {
            append(" · ")
            append(tr(R.string.permission_evidence_install_summary_source_changed))
        }
    }
    if (summary.length > 2048 || permissionInvalidText.containsMatchIn(summary)) {
        return PermissionSpecialEvidence.Unsupported
    }
    return PermissionSpecialEvidence.Valid(
        input = input.toString(2),
        installSummary = summary,
        allowedHostOwnedConfirmation = "plugin_install",
        allowForgeSuggestion = from == "forge"
    )
}

private data class MarketSource(val kind: String, val repository: String?, val ref: String?)

private fun parseMarketSource(raw: JSONObject): MarketSource? {
    val kind = raw.opt("kind") as? String ?: return null
    val sourceId = raw.opt("sourceId") as? String ?: return null
    if (!permissionSourceId.matches(sourceId)) return null
    return when (kind) {
        "local" -> {
            if (raw.keys().asSequence().any { it != "kind" && it != "sourceId" }) return null
            MarketSource("local", null, null)
        }
        "git" -> {
            if (raw.keys().asSequence().any { it !in setOf("kind", "repository", "ref", "sourceId") }) {
                return null
            }
            val repository = raw.opt("repository") as? String ?: return null
            if (repository.length > 256 || !permissionSourceRepository.matches(repository)) return null
            val ref = if (raw.has("ref")) {
                if (raw.isNull("ref")) return null
                val value = raw.opt("ref") as? String ?: return null
                if (!permissionSourceRef.matches(value)) return null
                value
            } else null
            MarketSource("git", repository, ref)
        }
        else -> null
    }
}

private fun validSpecialMetadata(meta: JSONObject?, expected: String): Boolean {
    if (meta == null) return true
    val keys = meta.keys().asSequence().toList()
    return keys == listOf("hostOwnedConfirmation") && meta.opt("hostOwnedConfirmation") == expected
}

internal fun validatedAvatarBytes(encoded: String?): ByteArray? {
    if (encoded == null || encoded.length !in 4..MAX_AVATAR_BASE64 || encoded.length % 4 != 0 ||
        !permissionBase64.matches(encoded)
    ) return null
    val bytes = try {
        Base64.getDecoder().decode(encoded)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (bytes.size !in 4..MAX_AVATAR_BYTES || Base64.getEncoder().encodeToString(bytes) != encoded) return null
    if (bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte() || bytes[2] != 0xFF.toByte() ||
        bytes[bytes.size - 2] != 0xFF.toByte() || bytes[bytes.size - 1] != 0xD9.toByte()
    ) return null
    return bytes
}

internal fun avatarPayloadFromPreview(preview: String?): String? {
    if (preview == null || !preview.startsWith(AVATAR_PREFIX)) return null
    return preview.substring(AVATAR_PREFIX.length).takeIf { validatedAvatarBytes(it) != null }
}

internal fun validatedPermissionReviewUrl(value: String?): String? {
    if (value.isNullOrEmpty() || value.length > MAX_REVIEW_URL) return null
    if (value.any {
            it.isWhitespace() || it.isISOControl() || it == '\\' || it == '\u2028' || it == '\u2029'
        }
    ) return null
    if (value.any {
            it.code in 0x200E..0x200F || it.code == 0x061C || it.code in 0x202A..0x202E ||
                it.code in 0x2066..0x2069
        }
    ) return null
    if (!validPercentEncoding(value)) return null
    val decoded = decodePercentText(value) ?: return null
    if (decoded.any { it.isISOControl() } || decoded.contains('\uFFFD') ||
        decoded.any {
            it.code in 0x200B..0x200F || it.code == 0x061C || it.code in 0x2028..0x202E ||
                it.code in 0x2060..0x2069 || it.code == 0xFEFF
        }
    ) return null
    val uri = try {
        URI(value)
    } catch (_: Exception) {
        return null
    }
    if (!uri.isAbsolute || !uri.scheme.equals("https", ignoreCase = true)) return null
    if (uri.rawUserInfo != null) return null
    if ('@' in uri.rawAuthority.orEmpty()) return null
    if (uri.host.isNullOrBlank()) return null
    if (uri.port != -1 && uri.port !in 1..65535) return null
    if (hasCredentialParameter(uri.rawQuery) || hasCredentialParameter(uri.rawFragment)) return null
    return value
}

private val credentialParameter = Regex(
    """(?i)^(?:access[_-]?token|refresh[_-]?token|id[_-]?token|token|api[_-]?key|apikey|key|secret|client[_-]?secret|password|passwd|passphrase|pwd|auth|authorization|credential|credentials|signature|sig|session|sessionid|jwt|code)$"""
)

private fun hasCredentialParameter(raw: String?): Boolean {
    if (raw.isNullOrEmpty()) return false
    var value: String = raw
    repeat(3) {
        val decoded = decodePercentText(value) ?: return true
        for (part in decoded.split('&', ';')) {
            val name = part.substringBefore('=').trim()
            if (name.isNotEmpty() && credentialParameter.matches(name)) return true
        }
        if (decoded == value) return false
        value = decoded
    }
    return false
}

private fun validPercentEncoding(value: String): Boolean {
    var index = 0
    while (index < value.length) {
        if (value[index] == '%') {
            if (index + 2 >= value.length || hex(value[index + 1]) < 0 || hex(value[index + 2]) < 0) return false
            index += 3
        } else {
            index++
        }
    }
    return true
}

private fun decodePercentText(value: String): String? {
    if (!validPercentEncoding(value)) return null
    val out = java.io.ByteArrayOutputStream(value.length)
    var index = 0
    while (index < value.length) {
        val char = value[index]
        if (char == '%') {
            val high = hex(value[index + 1])
            val low = hex(value[index + 2])
            if (high < 0 || low < 0) return null
            out.write((high shl 4) or low)
            index += 3
        } else {
            val code = char.code
            if (code in 0..0x7F) out.write(code)
            else out.write(char.toString().toByteArray(Charsets.UTF_8))
            index++
        }
    }
    return try {
        out.toByteArray().toString(Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }
}

private fun hex(char: Char): Int = when (char) {
    in '0'..'9' -> char - '0'
    in 'a'..'f' -> char - 'a' + 10
    in 'A'..'F' -> char - 'A' + 10
    else -> -1
}

internal fun parsePermissionSuggestions(
    raw: Any?,
    present: Boolean,
    toolName: String,
    special: PermissionSpecialEvidence.Valid?
): PermissionSuggestionEvidence {
    if (!present || raw == null || raw == JSONObject.NULL) return PermissionSuggestionEvidence()
    if (special != null) {
        if (raw !is JSONArray) return PermissionSuggestionEvidence(unsupported = true)
        if (raw.length() == 0) return PermissionSuggestionEvidence()
        if (special.allowForgeSuggestion && raw.length() == 1) {
            val item = raw.optJSONObject(0) ?: return PermissionSuggestionEvidence(unsupported = true)
            val keys = item.keys().asSequence().toSet()
            if (keys == setOf("type", "destination") &&
                item.opt("type") == "pluginInstallAlwaysAllowForge" &&
                item.opt("destination") == "localSettings"
            ) return PermissionSuggestionEvidence()
        }
        return PermissionSuggestionEvidence(unsupported = true)
    }
    if (raw !is JSONArray) return PermissionSuggestionEvidence(unsupported = true)
    if (raw.length() == 0) return PermissionSuggestionEvidence()
    val labels = linkedSetOf<String>()
    var allDescribed = true
    for (index in 0 until raw.length()) {
        val entry = raw.optJSONObject(index) ?: return PermissionSuggestionEvidence(unsupported = true)
        if (entry.opt("destination") != "session") return PermissionSuggestionEvidence(unsupported = true)
        val type = entry.opt("type") as? String ?: return PermissionSuggestionEvidence(unsupported = true)
        if (type !in allowedSuggestionTypes) return PermissionSuggestionEvidence(unsupported = true)
        when (type) {
            "codexSessionApproval", "acpSessionApproval" -> {
                val keys = entry.keys().asSequence().toSet()
                if (keys != setOf("type", "destination")) {
                    allDescribed = false
                } else {
                    val label = tr(R.string.permission_evidence_scope_session_approval, toolName)
                    if (!validScopeLabel(label)) allDescribed = false else labels += label
                }
            }
            "addDirectories" -> {
                val keys = entry.keys().asSequence().toSet()
                val directories = entry.optJSONArray("directories")
                if (keys.any { it != "type" && it != "destination" && it != "directories" } ||
                    directories == null || directories.length() == 0
                ) {
                    allDescribed = false
                } else {
                    for (i in 0 until directories.length()) {
                        val directory = directories.opt(i) as? String
                        if (directory == null || directory.isBlank() || directory.length > 1024 ||
                            directory.any { it == '\u0000' || it.isISOControl() } ||
                            permissionSpecialSecret.containsMatchIn(directory)
                        ) {
                            allDescribed = false
                            continue
                        }
                        val label = tr(R.string.permission_evidence_scope_access_folder, directory)
                        if (!validScopeLabel(label)) allDescribed = false else labels += label
                    }
                }
            }
            "addRules" -> {
                val keys = entry.keys().asSequence().toSet()
                val rules = entry.optJSONArray("rules")
                if (keys.any { it != "type" && it != "destination" && it != "behavior" && it != "rules" } ||
                    entry.opt("behavior") != "allow" || rules == null || rules.length() == 0
                ) {
                    allDescribed = false
                } else {
                    for (i in 0 until rules.length()) {
                        val rule = rules.optJSONObject(i)
                        val label = rule?.let { ruleScopeLabel(it, toolName) }
                        if (label == null) {
                            allDescribed = false
                            continue
                        }
                        if (!validScopeLabel(label)) allDescribed = false else labels += label
                    }
                }
            }
        }
    }
    if (!allDescribed || labels.isEmpty()) {
        return PermissionSuggestionEvidence()
    }
    return PermissionSuggestionEvidence(sessionUpdates = raw, sessionScope = labels.toList())
}

private fun validScopeLabel(value: String): Boolean =
    value.isNotBlank() && value.length <= 512 && !permissionInvalidText.containsMatchIn(value) &&
        !permissionSpecialSecret.containsMatchIn(value)

private fun ruleScopeLabel(rule: JSONObject, toolName: String): String? {
    val keys = rule.keys().asSequence().toSet()
    if (keys.any { it != "toolName" && it != "ruleContent" }) return null
    val ruleTool = rule.opt("toolName") as? String ?: return null
    if (ruleTool.isBlank() || ruleTool.length > 256 || ruleTool.any { it == '\u0000' || it.isISOControl() }) {
        return null
    }
    val content = if (rule.has("ruleContent")) {
        if (rule.isNull("ruleContent")) return null
        val value = rule.opt("ruleContent") as? String ?: return null
        if (value.length > 512 || value.any { it == '\u0000' || it.isISOControl() }) return null
        value.trim()
    } else ""
    val sameTool = ruleTool == toolName
    val editFolder = if (ruleTool == "Edit" && toolName in fileEditTools && content.isNotEmpty()) {
        editRuleFolder(content)
    } else null
    if (!sameTool && editFolder == null) return null
    if (editFolder != null && ruleTool == "Edit" && toolName in fileEditTools) {
        return tr(R.string.permission_evidence_scope_edit_folder, editFolder)
    }
    return if (content.isNotEmpty()) "$ruleTool($content)" else ruleTool
}

internal fun editRuleFolder(value: String): String? {
    if (!value.startsWith("//") || !value.endsWith("/**")) return null
    if (value.length <= 5) return null
    val raw = value.substring(2, value.length - 3)
    if (raw.isEmpty() || raw.startsWith("/")) return null
    val output = StringBuilder(raw.length)
    var index = 0
    while (index < raw.length) {
        val char = raw[index]
        if (char == '\\') {
            if (index + 1 >= raw.length) return null
            val next = raw[index + 1]
            if (next !in setOf('\\', '*', '[', ']')) return null
            output.append(next)
            index += 2
        } else {
            if (char == '*' || char == '?' || char == '[' || char == ']') return null
            output.append(char)
            index++
        }
    }
    return output.toString().takeIf { it.isNotEmpty() }?.let { "/$it" }
}
