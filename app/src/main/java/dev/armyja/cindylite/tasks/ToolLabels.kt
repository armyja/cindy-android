package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONObject

internal enum class ToolKind { COMMAND, READ, EDIT, DIRECTORY, SEARCH, WEB, PLAN, TEAM, WAIT, PLUGIN, OTHER }

internal data class ToolLabel(val kind: ToolKind, val action: String) {
    fun title(active: Boolean) = if (active) tr(R.string.tool_active, action) else action
    override fun toString() = "ToolLabel(kind=$kind)"
}

private val fileName = Regex("""[\p{L}\p{N}_][\p{L}\p{N}._+ -]{0,47}\.[a-zA-Z0-9]{1,10}""")
private val sensitiveFile = Regex(
    """secret|password|credential|token|api[_-]?key|private[_-]?key|id_rsa|id_ed25519|id_dsa|id_ecdsa|(?:^|[._-])sk-|gh[pousr]_|github_pat_|\.env\b|\.(pem|key|p12|pfx|jks|keystore)$""",
    RegexOption.IGNORE_CASE
)
private val sensitivePathSegment = Regex(
    """(?:^|[/\\])\.(?:ssh|aws|gnupg|netrc)(?:[/\\]|$)|(?:^|[/\\])\.env\b""",
    RegexOption.IGNORE_CASE
)
private val simpleGlob = Regex("""[*.\p{L}\p{N}_-]{1,24}""")
internal val writeToolKeys = setOf("write", "writefile", "writetofile", "写入文件")

internal fun safeFileName(name: String): String? {
    if (name.isBlank() || isTruncatedSummaryText(name) || name.any { it.isISOControl() || it in "/\\?#@=" }) return null
    if (name == "Makefile" || name == "Dockerfile" || name == "README") return name
    return name.takeIf {
        fileName.matches(it) && !sensitiveFile.containsMatchIn(it) && !isSensitiveSummaryText(it)
    }
}

internal fun safeFilePath(path: String): String? {
    if (path.isBlank() || path.length > 512 || isTruncatedSummaryText(path)) return null
    if ("://" in path || path.any { it.isISOControl() || it in "?#@=" }) return null
    if (sensitivePathSegment.containsMatchIn(path)) return null
    return safeFileName(path.substringAfterLast('/').substringAfterLast('\\'))
}

internal fun safeSearchLocation(path: String?): String? {
    if (path.isNullOrBlank()) return null
    if (path.length > 512 || isTruncatedSummaryText(path)) return null
    if ("://" in path || path.any { it.isISOControl() || it in "?#@=$" }) return null
    if (sensitivePathSegment.containsMatchIn(path)) return null
    val normalized = path.trim().replace('\\', '/')
    if (normalized == ".") return null
    val isDir = normalized.endsWith('/') || !normalized.substringAfterLast('/').contains('.')
    val base = commandLeaf(normalized) ?: return null
    if (sensitiveFile.containsMatchIn(base) || isSensitiveSummaryText(base)) return null
    return if (isDir) "$base/" else base
}

internal fun safeSearchLabel(
    pattern: String?,
    path: String? = null,
    glob: String? = null,
    mode: String = "grep"
): String? {
    if (pattern.isNullOrBlank() || pattern.length > 128 || isTruncatedSummaryText(pattern)) return null
    if (pattern.any(Char::isISOControl) || "://" in pattern || '@' in pattern || '=' in pattern) return null
    if (sensitiveFile.containsMatchIn(pattern) || isSensitiveSummaryText(pattern)) return null
    if (!glob.isNullOrBlank()) {
        if (glob.length > 64 || isTruncatedSummaryText(glob) || glob.any(Char::isISOControl) ||
            "://" in glob || '@' in glob || '=' in glob ||
            sensitiveFile.containsMatchIn(glob) || isSensitiveSummaryText(glob)
        ) return null
    }
    val location = if (path.isNullOrBlank() || path == "." || path == "./") null else (safeSearchLocation(path) ?: return null)
    val terms = if (mode == "glob") {
        val candidate = pattern.trim().replace('\\', '/').substringAfterLast('/')
        if (".." !in pattern && simpleGlob.matches(candidate) && candidate.any(Char::isLetterOrDigit)) {
            candidate
        } else {
            val tags = searchTags(pattern)
            if (tags.isEmpty()) return null
            tags.take(3).joinToString("|") + if (tags.size > 3) "|…" else ""
        }
    } else {
        val tags = searchTags(pattern)
        if (tags.isEmpty()) return null
        tags.take(3).joinToString("|") + if (tags.size > 3) "|…" else ""
    }
    val label = if (location != null) {
        tr(R.string.command_search, location) + " · $terms"
    } else {
        tr(R.string.command_search, terms)
    }
    return capSummary(label)
}

internal fun fileChangeNamedRes(action: String?): Int? = when (action) {
    "add" -> R.string.tool_create_name
    "delete" -> R.string.tool_delete_name
    "update", "move" -> R.string.tool_edit_name
    else -> null
}

internal fun fileChangeGenericRes(action: String?): Int? = when (action) {
    "add" -> R.string.tool_create
    "delete" -> R.string.tool_delete
    "update", "move" -> R.string.tool_edit
    else -> null
}

// File tools expose only a vetted basename. Ignore descriptions, URLs and patch bodies.
private fun JSONObject?.safeFile(): String? {
    if (this == null) return null
    val path = string("file_path") ?: string("path") ?: string("filePath") ?: string("TargetFile")
        ?: string("AbsolutePath") ?: string("notebook_path") ?: return null
    return safeFilePath(path)
}

internal fun toolKeyOf(name: String): String =
    name.lowercase().substringAfterLast("__").substringAfterLast(':').substringAfterLast('.')
        .replace("_", "").replace("-", "")

internal val ToolCall.toolKey: String
    get() = toolKeyOf(name)

// An oversized or partial identity must not select local inference from a suffix.
private fun displayKey(name: String) = if (name.length <= MAX_SUMMARY_NAME_CHARS) toolKeyOf(name) else ""

internal fun genericToolLabel(name: String): ToolLabel =
    genericToolLabel(name, displayKey(name), isSummaryEnvelope(name))

private fun genericToolLabel(name: String, key: String, envelope: Boolean): ToolLabel {
    // Namespace precedes leaf tool name for display so mcp__x__read or dynamic:read
    // never masquerade as local file/command/search tools.
    if (envelope) {
        val lower = name.trim().lowercase()
        return when {
            key == "ghostcall" || key == "calltool" || key == "cindymcpcalltool" ->
                ToolLabel(ToolKind.PLUGIN, tr(R.string.tool_plugin))
            lower.startsWith("mcp:") || lower.startsWith("mcp__") ->
                ToolLabel(ToolKind.PLUGIN, tr(R.string.tool_external))
            lower.startsWith("collab:") -> when (key) {
                "waitagent", "wait" -> ToolLabel(ToolKind.WAIT, tr(R.string.tool_result))
                else -> ToolLabel(ToolKind.TEAM, tr(R.string.tool_collab))
            }
            else -> ToolLabel(ToolKind.PLUGIN, tr(R.string.tool_plugin))
        }
    }
    return when (key) {
        in commandKeys -> ToolLabel(ToolKind.COMMAND, tr(R.string.tool_command))
        "writestdin", "commandstatus" -> ToolLabel(ToolKind.COMMAND, tr(R.string.tool_output))
        "read", "readfile", "viewfile", "openfile", "notebookread", "读取文件" -> ToolLabel(ToolKind.READ, tr(R.string.tool_read))
        "edit", "multiedit", "editfile", "notebookedit", "replace", "replacefilecontent",
        "multireplacefilecontent", "applypatch", "编辑文件" -> ToolLabel(ToolKind.EDIT, tr(R.string.tool_edit))
        in writeToolKeys -> ToolLabel(ToolKind.EDIT, tr(R.string.tool_write))
        "createfile" -> ToolLabel(ToolKind.EDIT, tr(R.string.tool_create))
        "deletefile" -> ToolLabel(ToolKind.EDIT, tr(R.string.tool_delete))
        "filechange" -> ToolLabel(ToolKind.EDIT, tr(R.string.tool_edit))
        "ls", "listdir", "listdirectory", "listfiles" -> ToolLabel(ToolKind.DIRECTORY, tr(R.string.tool_dir))
        "glob", "find", "findfiles", "findbyname" -> ToolLabel(ToolKind.SEARCH, tr(R.string.tool_find))
        "grep", "grepsearch", "searchfilecontent", "searchfiles", "codesearch" ->
            ToolLabel(ToolKind.SEARCH, tr(R.string.tool_search))
        "websearch", "searchweb", "googlesearch" -> ToolLabel(ToolKind.WEB, tr(R.string.tool_web_search))
        "webfetch", "fetchurl", "readurlcontent", "openurl" -> ToolLabel(ToolKind.WEB, tr(R.string.tool_web_open))
        "todowrite", "writetodos", "updateplan" -> ToolLabel(ToolKind.PLAN, tr(R.string.tool_plan))
        "askuser", "askuserquestion", "requestuserinput" -> ToolLabel(ToolKind.TEAM, tr(R.string.tool_ask))
        "task", "agent", "spawnagent", "createworker", "createworkers" -> ToolLabel(ToolKind.TEAM, tr(R.string.tool_delegate))
        "sendmessage", "sendtoworker" -> ToolLabel(ToolKind.TEAM, tr(R.string.tool_send))
        "waitagent", "wait" -> ToolLabel(ToolKind.WAIT, tr(R.string.tool_result))
        "sleep" -> ToolLabel(ToolKind.WAIT, tr(R.string.tool_wait))
        "skill" -> ToolLabel(ToolKind.PLUGIN, tr(R.string.tool_skill))
        "listtools", "toolsearch" -> ToolLabel(ToolKind.SEARCH, tr(R.string.tool_lookup))
        else -> ToolLabel(ToolKind.OTHER, tr(R.string.tool_other))
    }
}

internal fun ToolCall.label(): ToolLabel {
    val key = displayKey(name)
    val envelope = isSummaryEnvelope(name)
    val fallback = genericToolLabel(name, key, envelope)
    val summary = cleanToolSummary(toolSummary)
    // Summary envelopes stay under their namespace/plugin kind and never fall into
    // local file/command inference or re-parse input JSON during rendering.
    if (envelope || inputPartial) {
        return when {
            summary != null -> ToolLabel(fallback.kind, summary)
            !envelope && fallback.kind == ToolKind.OTHER ->
                namedGenericToolLabel(name)?.let { ToolLabel(ToolKind.OTHER, it) } ?: fallback
            else -> fallback
        }
    }
    fun fields(): JSONObject? {
        val raw = input?.takeIf { it.length <= 4096 && it.trimStart().startsWith('{') } ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }
    fun file(named: Int, source: JSONObject? = fields()): ToolLabel {
        val file = source.safeFile() ?: return fallback
        return ToolLabel(fallback.kind, capSummary(tr(named, file)))
    }
    val inferred = when (key) {
        in commandKeys -> commandSummary()?.let { ToolLabel(ToolKind.COMMAND, it) } ?: fallback
        "read", "readfile", "viewfile", "openfile", "notebookread", "读取文件" -> file(R.string.tool_read_name)
        "edit", "multiedit", "editfile", "notebookedit", "replace", "replacefilecontent",
        "multireplacefilecontent", "applypatch", "编辑文件" -> file(R.string.tool_edit_name)
        in writeToolKeys -> file(R.string.tool_write_name)
        "createfile" -> file(R.string.tool_create_name)
        "deletefile" -> file(R.string.tool_delete_name)
        "filechange" -> {
            val changes = fields()?.optJSONArray("changes")
            val change = changes?.takeIf { it.length() == 1 }?.optJSONObject(0)
            val kindObj = change?.optJSONObject("kind")
            val action = kindObj?.string("type")
            val movePath = kindObj?.string("move_path") ?: kindObj?.string("movePath")
                ?: change?.string("move_path") ?: change?.string("movePath")
            val safeMoveOk = movePath == null || safeFilePath(movePath) != null
            val safeFile = if (safeMoveOk) change.safeFile() else null
            val generic = fileChangeGenericRes(action) ?: R.string.tool_edit
            val named = fileChangeNamedRes(action) ?: R.string.tool_edit_name
            ToolLabel(ToolKind.EDIT, if (safeFile == null) tr(generic) else capSummary(tr(named, safeFile)))
        }
        "glob", "find", "findfiles", "findbyname" -> {
            val obj = fields()
            safeSearchLabel(obj?.string("pattern"), obj?.string("path"), obj?.string("glob"), mode = "glob")
                ?.let { ToolLabel(ToolKind.SEARCH, it) } ?: fallback
        }
        "grep", "grepsearch", "searchfilecontent", "searchfiles", "codesearch" -> {
            val obj = fields()
            safeSearchLabel(
                pattern = obj?.string("pattern") ?: obj?.string("query") ?: obj?.string("Query"),
                path = obj?.string("path"),
                glob = obj?.string("glob"),
                mode = "grep"
            )?.let { ToolLabel(ToolKind.SEARCH, it) } ?: fallback
        }
        else -> fallback
    }
    return when {
        inferred != fallback -> inferred
        summary != null -> ToolLabel(fallback.kind, summary)
        fallback.kind == ToolKind.OTHER ->
            namedGenericToolLabel(name)?.let { ToolLabel(ToolKind.OTHER, it) } ?: fallback
        else -> fallback
    }
}
