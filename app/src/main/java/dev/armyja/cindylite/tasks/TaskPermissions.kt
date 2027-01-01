package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal class PermissionIssue(message: String) : IOException(message)

internal data class TaskPermission(
    val sessionId: String,
    val requestId: String,
    val toolName: String,
    val description: String?,
    val input: String,
    val risk: String?,
    val expiresAt: Long?,
    val highRisk: Boolean,
    internal val origin: Any = Any()
) {
    override fun toString() = "TaskPermission(redacted)"
}

private class PermissionEntry(val card: TaskPermission, val wire: String)
private fun stalePermission(): Nothing = throw PermissionIssue(tr(R.string.permission_api_stale))

/**
 * Bound to one desktop connection and one open task. Only snapshots from that connection
 * can create an actionable card. Push events can invalidate cards but never authorize them.
 */
internal class TaskPermissions(
    private val rpc: TaskRpc,
    private val deviceId: String? = null,
    private val current: () -> Boolean
) {
    private var session: String? = null
    private val writing = Mutex()
    private var pending = emptyMap<String, PermissionEntry>()
    private val consumed = mutableSetOf<String>()
    private val unconfirmed = mutableSetOf<String>()
    var hasUnsupported: Boolean = false
        private set

    @Synchronized
    fun invalidate(requestId: String? = null) {
        hasUnsupported = false
        if (requestId.isNullOrBlank()) pending = emptyMap()
        else {
            consumed.add(requestId)
            unconfirmed.remove(requestId)
            pending = pending - requestId
        }
    }

    @Synchronized
    fun snapshot(sessionId: String, items: JSONArray): List<TaskPermission> {
        if (!current() || !sessionId.validPermissionId() || session != null && session != sessionId ||
            deviceId != null && (!deviceId.validPermissionId() || deviceId.length > 128 ||
                deviceId.startsWith("share:") || deviceId.startsWith("["))) {
            invalidate()
            return emptyList()
        }
        session = sessionId
        val next = linkedMapOf<String, PermissionEntry>()
        val seen = hashSetOf<String>()
        hasUnsupported = false
        val now = System.currentTimeMillis()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val request = item.optJSONObject("request") ?: continue
            val id = request.string("requestId") ?: continue
            if (!seen.add(id)) {
                if (next.remove(id) != null || request.string("kind") == "permission") hasUnsupported = true
                continue
            }
            if (request.string("kind") != "permission") continue
            if (!item.matchesScope(sessionId, deviceId, id) || !request.matchesScope(sessionId, deviceId, id)) continue
            val metadata = request.optJSONObject("metadata")
            if (metadata != null && !metadata.matchesScope(sessionId, deviceId, id)) continue
            val expires = listOfNotNull(item, request, metadata).mapNotNull { it.permissionDeadline() }.minOrNull()
            if (expires != null && expires <= now) continue
            if (id in consumed) {
                if (id in unconfirmed) hasUnsupported = true
                continue
            }
            val candidate = item.permissionEntry(request, sessionId, id, expires, deviceId)
            if (candidate == null) {
                hasUnsupported = true
                continue
            }
            // An identical refresh keeps the selected card. Disappearance or any change
            // to the host's request, even outside the displayed text, revokes its identity.
            next[id] = pending[id]?.takeIf { it.wire == candidate.wire } ?: candidate
        }
        pending = next
        return next.values.map { it.card }
    }

    @Synchronized
    private fun checked(card: TaskPermission): PermissionEntry {
        if (session != card.sessionId || !current() ||
            card.expiresAt?.let { it <= System.currentTimeMillis() } == true) stalePermission()
        return pending[card.requestId]?.takeIf { it.card === card } ?: stalePermission()
    }

    /** Called solely by the user's allow-once or deny gesture. No input edits or rule updates. */
    suspend fun decide(request: TaskPermission, allow: Boolean): Unit = writing.withLock {
        currentCoroutineContext().ensureActive()
        val entry = checked(request)
        val sessionId = request.sessionId
        val id = request.requestId
        val live = rpc.invoke("maker:get-pending-interactions", JSONArray().put(sessionId))
        currentCoroutineContext().ensureActive()
        val decision = JSONObject().put("kind", "permission").put("behavior", if (allow) "allow" else "deny")
        if (!allow) decision.put("reason", "User denied")
        synchronized(this) {
            checked(request)
            val matching = (live as? JSONArray)?.objects()?.filter {
                it.optJSONObject("request")?.string("requestId") == id
            }?.singleOrNull()
            val verified = matching?.let { row ->
                val raw = row.optJSONObject("request") ?: return@let null
                row.permissionEntry(raw, sessionId, id, request.expiresAt, deviceId)
            }
            if (verified?.wire != entry.wire) {
                pending = pending - id
                stalePermission()
            }
            checked(request)
            // Even an ambiguous receipt must not replay the approval or reuse a previous tap.
            consumed.add(id)
            unconfirmed.add(id)
            pending = pending - id
        }
        currentCoroutineContext().ensureActive()
        if (!current()) stalePermission()
        val receipt = rpc.invoke("maker:resolve-interaction", JSONArray().put(id).put(decision)) as? JSONObject
        currentCoroutineContext().ensureActive()
        if (!current()) stalePermission()
        if (receipt?.opt("accepted") == false) throw PermissionIssue(tr(R.string.permission_api_rejected))
        if (receipt == null || receipt.opt("accepted") != true || receipt.has("ok") && receipt.opt("ok") != true ||
            !receipt.isNull("error") || !receipt.matchesScope(sessionId, deviceId, id, response = true)) {
            throw PermissionIssue(tr(R.string.permission_api_unconfirmed))
        }
        synchronized(this) { unconfirmed.remove(id) }
        Unit
    }
}

private val endedFields = listOf("expired", "dismissed", "withdrawn", "resolved", "retainedDraft", "migrated",
    "cancelled", "canceled", "handled", "terminal", "disabled")
private val deadlineFields = listOf("expiresAt", "expiresAtMs", "deadlineAt", "deadlineAtMs", "timeoutDeadlineAt")

private fun JSONObject.permissionDeadline(): Long? =
    deadlineFields.filterNot { isNull(it) }.minOfOrNull { millis(it) ?: 0L }

private fun JSONObject.matchesScope(session: String, device: String?, id: String, response: Boolean = false): Boolean {
    if (has("sessionId") && opt("sessionId") != session || has("requestId") && opt("requestId") != id) return false
    for (key in listOf("deviceId", "agentDeviceId", "targetDeviceId", "sourceDeviceId", "controllerDeviceId")) {
        if (!isNull(key) && (device == null || opt(key) != device)) return false
    }
    if (response) return true
    return endedFields.none { !isNull(it) && opt(it) != false } && isNull("withdrawalReason") &&
        isNull("decision") && isNull("resolvedAt") && isNull("dismissedAt") &&
        (!has("status") || opt("status") == "pending")
}

// Still pending on this desktop, but available for review there only.
private fun JSONObject.supportsDecision() =
    listOf("readOnly", "desktopOnly", "localOnly").none { !isNull(it) && opt(it) != false } &&
        listOf("remoteConfirmSupported", "canResolve", "canApprove", "allowOnce", "remoteApprovalSupported")
            .none { has(it) && opt(it) != true }

private val commandTools = setOf("exec", "bash", "shell", "powershell", "local_shell", "run_command")
private val readTools = setOf("read", "find", "glob", "grep", "ls")
private val patchTools = setOf("file_change", "apply_patch", "patch")
private val writeTools = patchTools + setOf("edit", "write", "multiedit", "notebookedit")
private val readOnlyMcp = setOf("list_tools", "get_capabilities", "ghost_list", "ghost_info", "ghost_manual",
    "read_file", "list_directory", "search_files")
private val directMcpName = Regex("""mcp(?::[a-z0-9.-]+:|__[a-z0-9.-]+__)([a-z0-9_]+)""")

// An ACP label is for display. Check its independent operation category and the
// options actually offered by the engine before promising a one-time decision.
private fun JSONObject.supportsAcpAction(tool: String): Boolean {
    if (!has("acpOptions") && !has("acpToolKind")) return true
    val options = optJSONArray("acpOptions") ?: return false
    val kinds = options.objects().mapNotNull { it.string("kind") }.toSet()
    if ("allow_once" !in kinds || "reject_once" !in kinds) return false
    return when (string("acpToolKind")) {
        "read", "search" -> tool in readTools
        "edit" -> tool in writeTools
        "execute" -> tool in commandTools
        else -> false
    }
}

private fun JSONObject.editPair() =
    opt("oldText") is String && opt("newText") is String ||
        opt("old_string") is String && opt("new_string") is String

private class FileChange(val path: String, val operation: String, val destination: String?)

private val changeFields = setOf("path", "kind", "type", "diff", "unified_diff", "content", "move_path", "movePath")
private val kindFields = setOf("type", "move_path", "movePath")

// The host may index changes by path or send an array. Never drop an entry or infer
// a file operation from a name, a summary, or a diff without the corresponding kind.
private fun JSONObject.reviewedChange(indexPath: String?): FileChange? {
    if (keys().asSequence().any { it !in changeFields }) return null
    val path = indexPath ?: string("path") ?: return null
    if (has("path") && opt("path") != path || path.isBlank()) return null
    val kind = optJSONObject("kind")
    if (has("kind") == has("type") || kind?.keys()?.asSequence()?.any { it !in kindFields } == true) return null
    val operation = kind?.string("type") ?: string("kind") ?: string("type") ?: return null
    if (operation !in setOf("add", "update", "delete")) return null
    var destination: String? = null
    for (source in listOfNotNull(this, kind)) {
        for (field in listOf("move_path", "movePath")) {
            if (source.isNull(field)) continue
            if (operation != "update" || destination != null) return null
            destination = source.string(field) ?: return null
        }
    }
    val field = listOf("diff", "unified_diff", "content").singleOrNull { has(it) } ?: return null
    val body = opt(field) as? String ?: return null
    if (field == "content" && operation != "add") return null
    if (body.isBlank() && operation == "update" && destination == null) return null
    return FileChange(path, operation, destination)
}

private fun JSONObject.reviewedChanges(): List<FileChange>? {
    val changes = when (val entries = opt("changes")) {
        is JSONArray -> (0 until entries.length()).map {
            entries.optJSONObject(it)?.reviewedChange(null) ?: return null
        }
        is JSONObject -> entries.keys().asSequence().toList().map { path ->
            entries.optJSONObject(path)?.reviewedChange(path) ?: return null
        }
        else -> return null
    }
    return changes.takeIf { it.isNotEmpty() && it.distinctBy { change -> change.path }.size == it.size }
}

internal class PermissionSummary(val action: String, val subject: String?, val directory: String?)

private fun String.singleLineValue(): String =
    if (trim() != this || '\n' in this || '\t' in this) JSONObject.quote(this) else this

// This is a reading aid only. It never supplies the payload of an approval.
// Use the actual command, not a provider's displayCommand, and preserve argv boundaries.
internal fun TaskPermission.reviewSummary(): PermissionSummary {
    val params = JSONObject(input)
    val tool = toolName.lowercase()
    val action = tr(when (tool) {
        in commandTools -> R.string.tool_command
        "read" -> R.string.tool_read
        "ls" -> R.string.tool_dir
        "grep" -> R.string.tool_search
        "find", "glob" -> R.string.tool_find
        "write" -> R.string.tool_write
        "edit", "multiedit", "notebookedit" -> R.string.tool_edit
        in patchTools -> R.string.permission_change
        else -> R.string.tool_external
    })
    fun lines(vararg names: String) = names.mapNotNull { params.string(it) }.distinct()
        .joinToString("\n") { it.singleLineValue() }.ifEmpty { null }
    val subject = when {
        tool in commandTools -> (params.opt("command") ?: params.opt("cmd"))?.toString()
        tool !in readTools && tool !in writeTools -> null
        params.has("changes") && tool in patchTools -> params.reviewedChanges()?.joinToString("\n") { change ->
            val label = when (change.operation) {
                "add" -> R.string.tool_create_name
                "delete" -> R.string.tool_delete_name
                else -> R.string.tool_edit_name
            }
            tr(label, change.path.singleLineValue()) + change.destination?.let { " → " + it.singleLineValue() }.orEmpty()
        }
        else -> {
            val paths = lines("file_path", "path", "notebook_path")
            val query = if (tool in setOf("find", "glob", "grep")) lines("pattern", "query") else null
            listOfNotNull(query, paths).joinToString(" → ").ifEmpty { null }
        }
    }
    // Avoid duplicating a long argument as a partial preview. The full JSON always follows.
    return PermissionSummary(action, subject?.takeIf { it.length <= 1600 }, lines("cwd", "workdir"))
}

private fun JSONObject.hasAction(tool: String): Boolean {
    val path = string("path") ?: string("file_path") ?: string("notebook_path")
    return when (tool) {
        in commandTools -> {
            val field = if (has("command")) "command" else "cmd"
            val parts = optJSONArray(field)
            (!has("command") || !has("cmd")) && (string(field) != null ||
                parts != null && parts.length() > 0 && (0 until parts.length()).all { parts.opt(it) is String }
                && parts.optString(0).isNotBlank()) &&
                (isNull("approvalKind") || string("approvalKind") in setOf("command", "humanCommand"))
        }
        "read", "ls" -> path != null
        "glob", "find", "grep" -> if (has("pattern")) string("pattern") != null else string("query") != null
        "write" -> path != null && opt("content") is String
        "edit", "multiedit" -> {
            if (path == null) return false
            if (!has("edits")) return editPair()
            val edits = optJSONArray("edits") ?: return false
            edits.length() > 0 && (0 until edits.length()).all { edits.optJSONObject(it)?.editPair() == true }
        }
        "notebookedit" -> path != null && opt("new_source") is String
        in patchTools -> if (has("changes")) {
            keys().asSequence().all { it in setOf("changes", "grantRoot", "cwd", "workdir") } &&
                isNull("grantRoot") && reviewedChanges() != null
        } else tool != "file_change" && (string("patch") != null || string("input") != null)
        else -> length() > 0 && directMcpName.matchEntire(tool)?.groupValues?.get(1) in readOnlyMcp
    }
}

private val invalidText = Regex("""[\x00-\x08\x0B-\x1F\x7F-\x9F\u200B-\u200F\u2028-\u202E\u2060-\u206F\uFEFF\uFFFD]""")
private val privateText = Regex(
    """(?i)\[(?:redacted|truncated|omitted)]|\b(?:sudo|pkexec|runas|login|oauth|password|passphrase|credentials?|keychain|bearer)\b|(?:token|api[_ -]?key|secret|authorization)\s*[:=]|(?:(?<![a-z0-9])sk-|ghp_|github_pat_)[a-z0-9_-]{10,}|-----BEGIN [A-Z ]*PRIVATE KEY-----|密码|凭证|密钥|登录|提权"""
)
private val privatePath = Regex(
    """(?i)\.(?:env|ssh|gnupg|aws|npmrc|netrc|git-credentials|pypirc|pgpass|pem|p12|pfx)\b|\b(?:auth\.json|id_(?:rsa|ecdsa|ed25519|dsa)|application_default_credentials)\b|\.(?:kube|docker)[\\/]config\b"""
)
private fun String.safePermissionText() = !contains("[Content omitted:", ignoreCase = true) &&
    !invalidText.containsMatchIn(this) && !privateText.containsMatchIn(this) && !privatePath.containsMatchIn(this)

private fun String.validPermissionId() = isNotBlank() && length <= 512 &&
    !invalidText.containsMatchIn(this) && none { it.isWhitespace() } && this !in setOf("constructor", "prototype", "__proto__")

private val forbidden = setOf(
    "hostownedconfirmation", "userinputkind", "password", "secret", "issecret", "sensitive", "issensitive",
    "credential", "credentials", "credentialpaths", "resolvedcredentialpaths", "writeonly", "apikey",
    "token", "accesstoken", "authorization", "cookie", "permissions", "permissionupdates", "updatedinput",
    "additionalpermissions", "grantroot", "networkapprovalcontext", "sandboxpermissions", "privileged",
    "escalation", "requiresescalation", "dangerouslydisablesandbox", "controlplanewrite", "remotesecret",
    "elevated", "elevate", "requiresadmin", "requiresprivileges", "requireselevation", "isprivileged",
    "requireslogin", "requiresauth", "refreshtoken", "privatekey", "credentialrequest",
    "sharedtaskid", "issharedtask", "remotehostid", "environmentid", "authurl", "loginurl", "persist",
    "alwaysallow", "remember", "inputincomplete", "truncated", "inputtruncated", "omitted", "partial",
    "redacted", "inputomitted", "ispartial", "isredacted", "questions", "question", "updatedpermissions"
)

/** Bound every nested parameter before rendering, including wrapper metadata and suggestions. */
private fun JSONObject.completePermission(session: String, device: String?): Boolean {
    var nodes = 2048
    var chars = 48000
    fun safe(value: Any?, depth: Int, indexedChanges: Boolean = false): Boolean {
        if (--nodes < 0 || depth > 14) return false
        return when (value) {
            is String -> {
                chars -= value.length
                // Pi subagents can shorten individual edits or omit the tail of an array
                // without setting inputIncomplete on the permission shown by the desktop.
                chars >= 0 && value.safePermissionText()
            }
            is JSONObject -> value.keys().asSequence().all { key ->
                chars -= key.length
                if (chars < 0 || key.isBlank() || key.length > 256 || invalidText.containsMatchIn(key) ||
                    key in setOf("__proto__", "prototype", "constructor")) return@all false
                // File paths in a keyed change set are evidence too, even though they are object keys.
                if (indexedChanges && !key.safePermissionText()) return@all false
                val field = key.lowercase().replace("_", "").replace("-", "")
                val item = value.opt(key)
                if (!value.isNull(key)) {
                    if (field in forbidden && item != false) return@all false
                    if (field.endsWith("sessionid") && item != session) return@all false
                    if (field.endsWith("deviceid") && (device == null || item != device)) return@all false
                    if (field in setOf("scope", "permissionscope", "approvalscope") && item != "once") return@all false
                    if (field in setOf("format", "type", "inputtype") &&
                        (item as? String)?.lowercase() in setOf("secret", "credential", "password", "login")) return@all false
                }
                safe(item, depth + 1, indexedChanges = field == "changes")
            }
            is JSONArray -> (0 until value.length()).all { safe(value.opt(it), depth + 1) }
            is Number -> value.toDouble().isFinite()
            else -> value is Boolean || value === JSONObject.NULL
        }
    }
    return safe(this, 0)
}

private fun JSONObject.permissionEntry(
    request: JSONObject, session: String, id: String, expires: Long?, device: String?
): PermissionEntry? {
    if (!id.validPermissionId() || request.string("kind") != "permission" || request.string("requestId") != id ||
        !completePermission(session, device)) return null
    val name = request.string("toolName") ?: return null
    val tool = name.lowercase()
    val input = request.optJSONObject("input") ?: return null
    if (!input.hasAction(tool)) return null
    val meta = request.optJSONObject("metadata")
    if (!request.isNull("metadata") && meta == null) return null
    if (!supportsDecision() || !request.supportsDecision() || meta?.supportsDecision() == false) return null
    if (meta?.supportsAcpAction(tool) == false) return null
    if (!request.isNull("suggestions")) {
        val suggestions = request.optJSONArray("suggestions") ?: return null
        for (i in 0 until suggestions.length()) {
            val entry = suggestions.optJSONObject(i) ?: return null
            if (entry.string("destination") != "session" ||
                entry.string("type") !in setOf("codexSessionApproval", "addRules", "addDirectories")) return null
        }
    }
    val params = input.toString(2).takeIf { it.length <= 20000 } ?: return null
    val description = listOfNotNull(meta?.string("imSourceDescription"), request.string("description"),
        meta?.string("reason"), meta?.string("decisionReason"), meta?.string("blockedPath"),
        meta?.string("autoReviewReason"), meta?.optJSONArray("acpLocations")?.toString(2))
        .distinct().joinToString("\n").ifEmpty { null }
    if (description != null && description.length > 4000) return null
    val risk = when {
        tool in commandTools -> tr(R.string.permission_api_command)
        tool in writeTools -> tr(R.string.permission_api_files)
        tool !in readTools -> tr(R.string.permission_api_mcp)
        meta?.opt("autoReviewUnavailable") == true || meta?.string("autoReviewReason") != null ||
            request.opt("highRisk") == true || request.string("riskLevel") == "high" -> tr(R.string.permission_api_review)
        else -> null
    }
    return PermissionEntry(TaskPermission(session, id, name, description, params, risk, expires, risk != null), toString())
}
