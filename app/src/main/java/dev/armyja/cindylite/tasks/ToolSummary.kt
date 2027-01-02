package dev.armyja.cindylite.tasks

import org.json.JSONObject

private const val MAX_SUMMARY_RAW_CHARS = 512
internal const val MAX_SUMMARY_NAME_CHARS = 128
private const val MAX_SUMMARY_JSON_CHARS = 65_536
private const val MAX_SUMMARY_JSON_DEPTH = 16
private const val MAX_SUMMARY_JSON_ITEMS = 2_048
private const val MAX_ENVELOPE_DEPTH = 3
private const val MAX_ENVELOPE_VISITS = 8
private const val MAX_STRING_PARSES = 3

private val summaryKeys = arrayOf("toolSummary", "tool_summary")
private val envelopeKeys = arrayOf("args", "arguments", "input")

private val extraSensitive = Regex(
    """-----BEGIN|private\s+key|api\s+key|secret\s+key|access\s+key|client[_-]?secret|""" +
        """\bxox[baprs]-|\bAIza[0-9A-Za-z_-]{10,}|\bya29\.""",
    RegexOption.IGNORE_CASE
)
private val urlPattern = Regex(
    """://|\bwww\.|\b(?:javascript|data|mailto|file|vbscript):""",
    RegexOption.IGNORE_CASE
)
private val htmlPattern = Regex(
    """</?[a-zA-Z][a-zA-Z0-9:-]*(?:\s|/?>|$)|<!--|-->|<!\[CDATA\["""
)
private val embeddedJsonPattern = Regex("""\{[^}]{0,256}"[^"]{1,64}"\s*:""")

private fun isDisallowedSummaryChar(cp: Int): Boolean {
    if (cp == 0x09 || cp == 0x0A || cp == 0x0D) return false
    if (cp in 0x200B..0x200F || cp in 0x2028..0x202F || cp in 0x2060..0x206F ||
        cp == 0x061C || cp == 0x034F || cp == 0x180E || cp == 0xFEFF ||
        cp == 0x115F || cp == 0x1160 || cp == 0x3164 || cp == 0xFFA0
    ) return true
    return when (Character.getType(cp).toByte()) {
        Character.CONTROL,
        Character.FORMAT,
        Character.PRIVATE_USE,
        Character.SURROGATE,
        Character.UNASSIGNED,
        Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR -> true
        else -> false
    }
}

private fun isSummaryWhitespace(cp: Int): Boolean =
    cp == 0x20 || cp == 0x09 || cp == 0x0A || cp == 0x0D ||
        Character.isWhitespace(cp) || Character.isSpaceChar(cp)

/**
 * Unified remote truncation/projection check shared by history (`ToolCall`) and live (`TaskPush`)
 * decoding across wrapper, event, and content/data objects.
 */
internal fun isRemoteInputPartial(vararg containers: JSONObject?): Boolean =
    containers.any { obj ->
        obj != null && (
            obj.optBoolean("__deviceLinkTruncated") ||
                obj.optJSONObject("agentMeta")?.optBoolean("remoteContentTruncated") == true ||
                obj.optBoolean("mobilePayloadProjected") ||
                obj.optJSONObject("mobileToolInputProjection")?.optBoolean("projected") == true
            )
    }

/**
 * Recognizes plugin/MCP/dynamic/collab tool names whose namespaced prefix takes precedence
 * over any trailing segment (for example `mcp__docs__read` or `cindy_mcp_call_tool`).
 */
internal fun isSummaryEnvelope(name: String): Boolean {
    if (name.length > MAX_SUMMARY_NAME_CHARS) return false
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return false
    val lower = trimmed.lowercase()
    if (lower.startsWith("mcp:") || lower.startsWith("mcp__") ||
        lower.startsWith("dynamic:") || lower.startsWith("collab:")
    ) return true
    return when (toolKeyOf(lower)) {
        "ghostcall", "calltool", "cindymcpcalltool" -> true
        else -> false
    }
}

/**
 * Validates and normalizes an untrusted display-only `toolSummary` string.
 * Runs all safety checks on the full bounded text before capping to 30 Unicode code points.
 * Idempotent so re-checking a capped summary ending with `…` preserves it.
 */
internal fun cleanToolSummary(raw: Any?): String? {
    val text = raw as? String ?: return null
    if (text.isEmpty() || text.length > MAX_SUMMARY_RAW_CHARS) return null
    val out = StringBuilder(minOf(text.length, 64))
    var pendingSpace = false
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        val cp = text.codePointAt(i)
        if ((Character.isHighSurrogate(ch) && Character.charCount(cp) == 1) ||
            Character.isLowSurrogate(ch)
        ) return null
        if (isDisallowedSummaryChar(cp)) return null
        if (isSummaryWhitespace(cp)) {
            if (out.isNotEmpty()) pendingSpace = true
        } else {
            if (pendingSpace) {
                out.append(' ')
                pendingSpace = false
            }
            out.appendCodePoint(cp)
        }
        i += Character.charCount(cp)
    }
    val normalized = out.toString()
    if (normalized.isEmpty()) return null
    if (normalized[0] == '{' || normalized[0] == '[') return null
    if (embeddedJsonPattern.containsMatchIn(normalized)) return null
    if (urlPattern.containsMatchIn(normalized)) return null
    if (htmlPattern.containsMatchIn(normalized)) return null
    if (isSensitiveSummaryText(normalized) || extraSensitive.containsMatchIn(normalized)) return null
    return capSummary(normalized)
}

/**
 * Extracts and cleans an explicit `toolSummary` / `tool_summary` from a complete tool input
 * within strict depth, visit, name-length, and JSON-parse budgets. Never walks arbitrary subtrees.
 */
internal fun extractToolSummary(name: String, input: Any?): String? {
    if (input == null || input === JSONObject.NULL) return null
    var visits = 0
    var parses = 0

    fun parseObject(value: Any?): JSONObject? {
        if (value == null || value === JSONObject.NULL) return null
        if (value is JSONObject) return value
        val text = value as? String ?: return null
        if (parses >= MAX_STRING_PARSES || text.length !in 2..MAX_SUMMARY_JSON_CHARS) return null
        parses++
        // Most strings are commands or ordinary arguments. Escaped JSON keys still need decoding.
        if (summaryKeys.none { it in text } && "\\u" !in text) return null
        return try {
            BoundedJson(text, maxDepth = MAX_SUMMARY_JSON_DEPTH, maxItems = MAX_SUMMARY_JSON_ITEMS,
                maxString = MAX_SUMMARY_JSON_CHARS).readObject()
        } catch (_: Exception) {
            null
        }
    }

    fun inspect(toolName: String, value: Any?, depth: Int): String? {
        if (depth > MAX_ENVELOPE_DEPTH || visits >= MAX_ENVELOPE_VISITS) return null
        visits++
        val obj = parseObject(value) ?: return null
        for (key in summaryKeys) {
            if (obj.has(key) && !obj.isNull(key)) {
                return cleanToolSummary(obj.opt(key))
            }
        }
        if (depth >= MAX_ENVELOPE_DEPTH || !isSummaryEnvelope(toolName)) return null
        val candidateName = obj.string("tool") ?: obj.string("name")
        val nestedName = when {
            candidateName == null -> toolName
            candidateName.length <= MAX_SUMMARY_NAME_CHARS -> candidateName
            else -> ""
        }
        for (key in envelopeKeys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val candidate = obj.opt(key)
            if (candidate is JSONObject || candidate is String) {
                inspect(nestedName, candidate, depth + 1)?.let { return it }
            }
        }
        return null
    }

    return inspect(name, input, 0)
}
