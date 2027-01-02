package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONObject

private const val MAX_WORK_TOOL_NAME_CHARS = MAX_SUMMARY_NAME_CHARS
private const val MAX_WORK_PATH_CHARS = 512
private const val MAX_WORK_NAME_CHARS = 128
private const val MAX_WORK_PATTERN_CHARS = 128
private const val MAX_WORK_GLOB_CHARS = 64
private const val MAX_WORK_COMMAND_CHARS = 4096
private const val MAX_WORK_INTENT_ACTION_CHARS = 64
private const val MAX_WORK_INTENT_TARGET_CHARS = 256
private const val MAX_WORK_DETAIL_CHARS = 256
private val wrapperEnvelopeKeys = setOf("ghostcall", "calltool", "cindymcpcalltool")
private val summaryWhitespace = Regex("\\s+")

private data class WorkToolIdentity(val family: String, val server: String?, val tool: String)

private fun normalizeScopedSegment(value: String): String =
    value.trim().lowercase().replace("_", "").replace("-", "")

private fun parseWorkToolIdentity(name: String): WorkToolIdentity {
    val trimmed = name.trim()
    val lower = trimmed.lowercase()
    return when {
        lower == "mcp__cindy__call_tool" ||
            (toolKeyOf(lower) in wrapperEnvelopeKeys &&
                !lower.startsWith("mcp__") && !lower.startsWith("mcp:") &&
                !lower.startsWith("dynamic:") && !lower.startsWith("collab:")) ->
            WorkToolIdentity("wrapper", null, toolKeyOf(lower))
        lower.startsWith("mcp__") -> {
            val rest = lower.removePrefix("mcp__")
            val sep = rest.indexOf("__")
            if (sep > 0) WorkToolIdentity("mcp", rest.substring(0, sep), rest.substring(sep + 2))
            else WorkToolIdentity("mcp", null, rest)
        }
        lower.startsWith("mcp:") -> {
            val rest = lower.removePrefix("mcp:")
            val sep = rest.indexOf(':')
            if (sep > 0) WorkToolIdentity("mcp", rest.substring(0, sep), rest.substring(sep + 1))
            else WorkToolIdentity("mcp", null, rest)
        }
        lower.startsWith("dynamic:") -> WorkToolIdentity("dynamic", null, lower.removePrefix("dynamic:"))
        lower.startsWith("collab:") -> WorkToolIdentity("collab", null, lower.removePrefix("collab:"))
        else -> WorkToolIdentity("local", null, toolKeyOf(lower))
    }
}

private fun isSameToolIdentity(toolName: String, descriptorTool: String): Boolean {
    if (descriptorTool == toolName) return true
    val expected = parseWorkToolIdentity(toolName)
    val actual = parseWorkToolIdentity(descriptorTool)
    if (expected.family != actual.family) return false
    if (expected.server != actual.server) return false
    return normalizeScopedSegment(expected.tool) == normalizeScopedSegment(actual.tool)
}

private val gitIntentSubcommands = mapOf(
    "gitStatus" to "status",
    "gitDiff" to "diff",
    "gitLog" to "log",
    "gitShow" to "show",
    "gitAdd" to "add",
    "gitCommit" to "commit",
    "gitFetch" to "fetch",
    "gitPull" to "pull",
    "gitPush" to "push",
    "gitRebase" to "rebase",
    "gitMerge" to "merge",
    "gitCherryPick" to "cherry-pick",
    "gitStash" to "stash",
    "gitRestore" to "restore",
    "gitSubmodule" to "submodule",
    "gitRemote" to "remote",
    "gitRevParse" to "rev-parse",
    "gitBranch" to "branch",
    "gitGrep" to "grep",
    "gitMergeBase" to "merge-base",
    "gitLsFiles" to "ls-files",
    "gitRevList" to "rev-list",
    "gitLsRemote" to "ls-remote",
    "gitWorktreeList" to "worktree",
    "gitWorktreeAdd" to "worktree",
    "gitWorktreeRemove" to "worktree",
    "gitWorktreeMove" to "worktree",
    "gitWorktreePrune" to "worktree"
)

private val ghIntentGroups = mapOf(
    "ghPrList" to "pr", "ghPrView" to "pr", "ghPrChecks" to "pr", "ghPrStatus" to "pr",
    "ghPrDiff" to "pr", "ghPrCreate" to "pr", "ghPrEdit" to "pr", "ghPrComment" to "pr",
    "ghPrReview" to "pr", "ghPrMerge" to "pr", "ghPrClose" to "pr", "ghPrReopen" to "pr",
    "ghPrCheckout" to "pr",
    "ghIssueList" to "issue", "ghIssueView" to "issue", "ghIssueStatus" to "issue",
    "ghIssueCreate" to "issue", "ghIssueEdit" to "issue", "ghIssueComment" to "issue",
    "ghIssueClose" to "issue", "ghIssueReopen" to "issue",
    "ghRepoList" to "repo", "ghRepoView" to "repo"
)

private val harmlessReadPipeFilters = setOf(
    "head", "tail", "wc", "sort", "uniq", "less", "more", "cat", "column", "nl", "cut", "tr"
)

private fun JSONObject.validOptionalString(key: String, maxLen: Int): Boolean {
    val raw = opt(key)
    return raw == null || raw === JSONObject.NULL || (raw is String && raw.length <= maxLen)
}

private val genericToolNamePattern = Regex("""[\p{L}\p{N}_][\p{L}\p{N}_.-]{0,63}""")
private val sensitiveGenericSegment = Regex(
    """(?:^|[._-])(?:private|hidden|confidential|internal|secret|token|password|credential)(?:$|[._-])""",
    RegexOption.IGNORE_CASE
)

internal fun safeGenericToolName(name: String): String? {
    val trimmed = name.trim()
    if (trimmed.isEmpty() || trimmed.length > 64 || trimmed != name) return null
    if (!genericToolNamePattern.matches(trimmed) || ".." in trimmed || isTruncatedSummaryText(trimmed)) return null
    if (sensitiveGenericSegment.containsMatchIn(trimmed) || isSensitiveSummaryText(trimmed)) return null
    return trimmed
}

internal fun namedGenericToolLabel(name: String): String? {
    if (name.length > MAX_WORK_TOOL_NAME_CHARS || isSummaryEnvelope(name)) return null
    val fallback = genericToolLabel(name)
    if (fallback.kind != ToolKind.OTHER) return null
    return safeGenericToolName(name)?.let { capSummary(tr(R.string.tool_use_named, it)) }
}

/**
 * Resolves a vetted, specific, single-line label for an official HistoryWorkLine descriptor.
 * Returns null whenever the descriptor is untrusted, malformed, truncated, mismatched, or sensitive.
 */
internal fun workToolLabel(toolName: String, descriptor: JSONObject?): String? =
    if (descriptor == null) null else workLineLabel(toolName, descriptor, rowToolSummary = null)

/** Single-pass resolver shared by HistoryView summaries and WorkLabels callers. */
internal fun workLineLabel(
    toolName: String,
    rawDescriptor: Any?,
    rowToolSummary: Any? = null
): String? {
    if (toolName.isBlank() || toolName.length > MAX_WORK_TOOL_NAME_CHARS ||
        toolName.any(Char::isISOControl) || isTruncatedSummaryText(toolName)
    ) return null
    val fallback = genericToolLabel(toolName)
    val descriptorMissing = rawDescriptor == null || rawDescriptor === JSONObject.NULL
    fun rowSummary(): String? = cleanToolSummary(rowToolSummary)?.takeUnless { it == fallback.action }
    if (descriptorMissing) {
        return when {
            isSummaryEnvelope(toolName) || fallback.kind == ToolKind.PLUGIN -> rowSummary()
            fallback.kind == ToolKind.OTHER -> rowSummary() ?: namedGenericToolLabel(toolName)
            else -> null
        }
    }
    val descriptor = rawDescriptor as? JSONObject ?: return null
    if (!descriptor.validOptionalString("toolName", MAX_WORK_TOOL_NAME_CHARS)) return null
    val descriptorTool = descriptor.string("toolName")
    val key = toolKeyOf(toolName)
    if (descriptorTool != null) {
        if (descriptorTool.any(Char::isISOControl) || isTruncatedSummaryText(descriptorTool)) return null
        if (!isSameToolIdentity(toolName, descriptorTool)) return null
    }
    val kind = descriptor.opt("kind") as? String ?: return null
    val identity = parseWorkToolIdentity(toolName)
    val pluginTool = identity.family != "local" || fallback.kind == ToolKind.PLUGIN
    val label = when (kind) {
        "file" -> if (pluginTool) null else workFileLabel(key, fallback, descriptor)
        "fileChange" -> if (pluginTool) null else workFileChangeLabel(fallback, descriptor)
        "search" -> if (pluginTool) null else workSearchLabel(fallback, descriptor)
        "command" -> if (pluginTool) null else workCommandLabel(fallback, descriptor)
        "generic" -> workGenericLabel(toolName, identity, fallback, descriptor, ::rowSummary)
        "mcp", "dynamic", "collab" ->
            workPluginLabel(toolName, identity, fallback, descriptor, kind)
        else -> null
    } ?: return null
    if (label.isBlank() || label == fallback.action || label.any(Char::isISOControl)) return null
    return capSummary(label)
}

private fun vettedPluginDescriptorText(raw: Any?, toolName: String, maxLen: Int): String? {
    if (raw !is String || raw.length > maxLen || raw.any(Char::isISOControl) || isTruncatedSummaryText(raw)) {
        return null
    }
    // Check paths, URLs, raw JSON, namespaces, and sensitive markers on the full bounded text
    // before cleanToolSummary truncates to 30 Unicode code points.
    val normalized = raw.trim().replace(summaryWhitespace, " ")
    if (normalized.isEmpty()) return null
    val lower = normalized.lowercase()
    if (normalized == toolName || "__" in normalized || '/' in normalized || '\\' in normalized ||
        "://" in normalized || normalized[0] == '{' || normalized[0] == '[' ||
        isSensitiveSummaryText(normalized) ||
        lower.startsWith("mcp:") || lower.startsWith("dynamic:") || lower.startsWith("collab:")
    ) return null
    return cleanToolSummary(raw)
}

private fun validatePluginDescriptor(
    identity: WorkToolIdentity,
    fallback: ToolLabel,
    descriptor: JSONObject,
    expectedKind: String
): Boolean {
    val allowed = when (expectedKind) {
        "mcp" -> identity.family == "mcp" || identity.family == "wrapper"
        "dynamic" -> identity.family == "dynamic" || identity.family == "wrapper"
        "collab" -> identity.family == "collab" ||
            (identity.family == "local" && (fallback.kind == ToolKind.TEAM || fallback.kind == ToolKind.WAIT))
        "generic" -> identity.family != "local" ||
            fallback.kind == ToolKind.PLUGIN || fallback.kind == ToolKind.OTHER
        else -> false
    }
    if (!allowed) return false
    if (!descriptor.validOptionalString("server", MAX_WORK_TOOL_NAME_CHARS) ||
        !descriptor.validOptionalString("tool", MAX_WORK_TOOL_NAME_CHARS)
    ) return false
    val server = descriptor.string("server")
    if (server != null) {
        if (server.any(Char::isISOControl) || isTruncatedSummaryText(server)) return false
        if (identity.family == "mcp" && identity.server != null &&
            server.trim().lowercase() != identity.server
        ) return false
    }
    val innerTool = descriptor.string("tool")
    if (innerTool != null) {
        if (innerTool.any(Char::isISOControl) || isTruncatedSummaryText(innerTool)) return false
        if (identity.family in setOf("mcp", "dynamic", "collab") &&
            normalizeScopedSegment(innerTool) != normalizeScopedSegment(identity.tool)
        ) return false
    }
    return true
}

private fun workPluginExplicitLabel(toolName: String, descriptor: JSONObject): String? {
    extractToolSummary(toolName, descriptor)?.let { return it }
    vettedPluginDescriptorText(descriptor.opt("detail"), toolName, MAX_WORK_DETAIL_CHARS)?.let { return it }
    return vettedPluginDescriptorText(descriptor.opt("toolLabel"), toolName, MAX_WORK_TOOL_NAME_CHARS)
}

private fun workGenericLabel(
    toolName: String,
    identity: WorkToolIdentity,
    fallback: ToolLabel,
    descriptor: JSONObject,
    rowSummary: () -> String?
): String? {
    if (!validatePluginDescriptor(identity, fallback, descriptor, "generic")) return null
    workPluginExplicitLabel(toolName, descriptor)?.takeUnless { it == fallback.action }?.let { return it }
    rowSummary()?.let { return it }
    return if (identity.family == "local" && fallback.kind == ToolKind.OTHER) {
        namedGenericToolLabel(toolName)
    } else null
}

private fun workPluginLabel(
    toolName: String,
    identity: WorkToolIdentity,
    fallback: ToolLabel,
    descriptor: JSONObject,
    expectedKind: String
): String? {
    if (!validatePluginDescriptor(identity, fallback, descriptor, expectedKind)) return null
    return workPluginExplicitLabel(toolName, descriptor)
}

private fun vettedPair(
    obj: JSONObject,
    pathKey: String,
    nameKey: String
): String? {
    if (!obj.validOptionalString(pathKey, MAX_WORK_PATH_CHARS) ||
        !obj.validOptionalString(nameKey, MAX_WORK_NAME_CHARS)
    ) return null
    val rawPath = obj.string(pathKey)
    val rawName = obj.string(nameKey)
    if (rawPath == null && rawName == null) return null
    val fromPath = if (rawPath != null) safeFilePath(rawPath) ?: return null else null
    val fromName = if (rawName != null) safeFileName(rawName) ?: return null else null
    if (fromPath != null && fromName != null && fromPath != fromName) return null
    return fromPath ?: fromName
}

private fun workFileLabel(key: String, fallback: ToolLabel, descriptor: JSONObject): String? {
    if (key == "ls") return null
    if (fallback.kind !in setOf(ToolKind.READ, ToolKind.EDIT, ToolKind.DIRECTORY, ToolKind.OTHER)) return null
    val action = descriptor.opt("action") as? String ?: return null
    if (fallback.kind == ToolKind.READ && action != "read" ||
        fallback.kind == ToolKind.EDIT && action == "read") return null
    val file = vettedPair(descriptor, "filePath", "fileName") ?: return null
    return when (action) {
        "read" -> tr(R.string.tool_read_name, file)
        "edit" -> tr(R.string.tool_edit_name, file)
        "create" -> tr(if (key in writeToolKeys) R.string.tool_write_name else R.string.tool_create_name, file)
        else -> null
    }
}

private fun workFileChangeLabel(fallback: ToolLabel, descriptor: JSONObject): String? {
    if (fallback.kind != ToolKind.EDIT && fallback.kind != ToolKind.OTHER) return null
    val changes = descriptor.optJSONArray("changes") ?: return null
    if (changes.length() != 1) return null
    val change = changes.optJSONObject(0) ?: return null
    val action = change.opt("action") as? String ?: return null
    val named = fileChangeNamedRes(action) ?: return null
    val file = vettedPair(change, "path", "fileName") ?: return null
    if (!change.validOptionalString("movePath", MAX_WORK_PATH_CHARS) ||
        !change.validOptionalString("moveFileName", MAX_WORK_NAME_CHARS)
    ) return null
    if (change.string("movePath") != null || change.string("moveFileName") != null) {
        vettedPair(change, "movePath", "moveFileName") ?: return null
    }
    return tr(named, file)
}

private fun workSearchLabel(fallback: ToolLabel, descriptor: JSONObject): String? {
    if (fallback.kind !in setOf(ToolKind.SEARCH, ToolKind.DIRECTORY, ToolKind.OTHER)) return null
    val mode = descriptor.opt("mode") as? String ?: return null
    if (mode != "grep" && mode != "glob") return null
    if (!descriptor.validOptionalString("pattern", MAX_WORK_PATTERN_CHARS) ||
        !descriptor.validOptionalString("path", MAX_WORK_PATH_CHARS) ||
        !descriptor.validOptionalString("glob", MAX_WORK_GLOB_CHARS)
    ) return null
    return safeSearchLabel(
        pattern = descriptor.string("pattern"),
        path = descriptor.string("path"),
        glob = descriptor.string("glob"),
        mode = mode
    )
}

private sealed class IntentOutcome {
    data class Label(val text: String) : IntentOutcome()
    data object Unsupported : IntentOutcome()
    data object Rejected : IntentOutcome()
}

private fun workCommandLabel(fallback: ToolLabel, descriptor: JSONObject): String? {
    if (fallback.kind != ToolKind.COMMAND && fallback.kind != ToolKind.OTHER) return null
    if (!descriptor.validOptionalString("command", MAX_WORK_COMMAND_CHARS)) return null
    val rawCommand = descriptor.string("command")
    if (rawCommand != null) {
        val trimmed = rawCommand.trim()
        if (trimmed.first() in "{[" || isTruncatedSummaryText(trimmed) ||
            '\u0000' in rawCommand || isSensitiveSummaryText(rawCommand)
        ) return null
    }
    val parsed = rawCommand?.let(::commandSummaryFromCommand)
    val rawIntent = descriptor.opt("intent")
    if (rawIntent != null && rawIntent !== JSONObject.NULL) {
        val intent = rawIntent as? JSONObject ?: return null
        val parts = rawCommand?.let { commandParts(it) ?: return null }
        when (val outcome = evaluateIntent(intent, parts, parsed)) {
            is IntentOutcome.Label -> return outcome.text
            IntentOutcome.Rejected -> return null
            IntentOutcome.Unsupported -> Unit
        }
    }
    return parsed
}

private fun evaluateIntent(
    intent: JSONObject,
    parts: List<List<String>>?,
    parsed: String?
): IntentOutcome {
    if (!intent.validOptionalString("action", MAX_WORK_INTENT_ACTION_CHARS) ||
        !intent.validOptionalString("target", MAX_WORK_INTENT_TARGET_CHARS) ||
        !intent.validOptionalString("path", MAX_WORK_PATH_CHARS)
    ) return IntentOutcome.Rejected
    val action = intent.string("action") ?: return IntentOutcome.Rejected
    val target = intent.string("target")
    val path = intent.string("path")
    if (action.any(Char::isISOControl) || isTruncatedSummaryText(action)) return IntentOutcome.Rejected
    if (target != null && (target.any(Char::isISOControl) || isTruncatedSummaryText(target))) {
        return IntentOutcome.Rejected
    }
    if (path != null && (path.any(Char::isISOControl) || isTruncatedSummaryText(path))) {
        return IntentOutcome.Rejected
    }
    val meaningful = parts?.filter { it.isNotEmpty() && !isSkipCommand(executable(it.first())) }

    gitIntentSubcommands[action]?.let { sub ->
        val expectedLabel = if (sub == "worktree") "git worktree" else "git $sub"
        if (meaningful != null) {
            val matches = meaningful.isNotEmpty() && meaningful.all {
                executable(it.first()) == "git" && gitSubcommand(it.drop(1)) == sub
            }
            if (!matches || (parsed != null && parsed != expectedLabel && parsed != "git")) {
                return IntentOutcome.Rejected
            }
        }
        return IntentOutcome.Label(expectedLabel)
    }

    ghIntentGroups[action]?.let { group ->
        if (meaningful != null) {
            val matches = meaningful.isNotEmpty() && meaningful.all {
                executable(it.first()) == "gh" && it.drop(1).firstOrNull { arg -> !arg.startsWith('-') } == group
            }
            if (!matches) return IntentOutcome.Rejected
        }
        return IntentOutcome.Label("gh $group")
    }

    return when (action) {
        "read" -> {
            if (target == null && path == null) return IntentOutcome.Rejected
            val fromPath = if (path != null) safeFilePath(path) ?: return IntentOutcome.Rejected else null
            val fromTarget = if (target != null) safeFileName(target) ?: return IntentOutcome.Rejected else null
            if (fromPath != null && fromTarget != null && fromPath != fromTarget) return IntentOutcome.Rejected
            val file = fromPath ?: fromTarget ?: return IntentOutcome.Rejected
            val label = tr(R.string.command_view, file)
            if (meaningful != null) {
                val hasRead = meaningful.any {
                    val head = executable(it.first())
                    isReadCommand(head) || head == "nl"
                }
                val allSafe = meaningful.all {
                    val head = executable(it.first())
                    isReadCommand(head) || head in harmlessReadPipeFilters
                }
                if (!hasRead || !allSafe || (parsed != null && parsed != label)) return IntentOutcome.Rejected
            }
            IntentOutcome.Label(label)
        }
        "search" -> {
            if (target == null && path == null) return IntentOutcome.Unsupported
            val label = if (path == null && target != null && ('/' in target || '\\' in target)) {
                val loc = safeSearchLocation(target) ?: return IntentOutcome.Rejected
                capSummary(tr(R.string.command_search, loc))
            } else {
                safeSearchLabel(target, path, mode = "grep") ?: return IntentOutcome.Rejected
            }
            if (meaningful != null) {
                val hasSearch = meaningful.any {
                    val head = executable(it.first())
                    isSearchCommand(head) || head == "find" || head == "fd" || head == "ag" ||
                        (head == "git" && gitSubcommand(it.drop(1)) == "grep")
                }
                if (!hasSearch) return IntentOutcome.Rejected
                val searchPrefix = tr(R.string.command_search, "").trimEnd()
                if (parsed != null && searchPrefix !in parsed) return IntentOutcome.Rejected
            }
            IntentOutcome.Label(label)
        }
        "list" -> {
            val requested = path ?: target ?: return IntentOutcome.Unsupported
            if (path != null && target != null && path != target) return IntentOutcome.Rejected
            val location = safeSearchLocation(requested) ?: return IntentOutcome.Rejected
            if (meaningful != null && (meaningful.isEmpty() || !meaningful.all {
                    executable(it.first()) in listCommands && requested in it.drop(1)
                })) return IntentOutcome.Rejected
            IntentOutcome.Label(tr(R.string.tool_dir) + " " + location)
        }
        "fetch" -> {
            if (target != null && (isSensitiveSummaryText(target) || target.any { it in "?@#" })) {
                return IntentOutcome.Rejected
            }
            if (path != null && (isSensitiveSummaryText(path) || path.any { it in "?@#" })) {
                return IntentOutcome.Rejected
            }
            IntentOutcome.Unsupported
        }
        else -> {
            if (target != null && isSensitiveSummaryText(target)) return IntentOutcome.Rejected
            if (path != null && isSensitiveSummaryText(path)) return IntentOutcome.Rejected
            IntentOutcome.Unsupported
        }
    }
}

private val listCommands = setOf("ls", "dir", "get-childitem")
