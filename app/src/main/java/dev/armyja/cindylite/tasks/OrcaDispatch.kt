package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** One visible Lead-to-Worker dispatch extracted from a tool call. */
internal data class WorkerDispatch(
    val recipient: String?,
    val body: String?,
    val failed: Boolean = false,
    val partial: Boolean = false
)

private const val MAX_DISPATCH_JSON_CHARS = 256 * 1024
private const val MAX_DISPATCH_JSON_DEPTH = 24
private const val MAX_DISPATCH_BATCH = 64
private const val MAX_DISPATCH_FIELD = 1024
private const val MAX_RECEIPT_DEPTH = 6

private enum class DispatchKind { SEND, CREATE, CREATE_BATCH }

private data class JsonValue(val value: Any? = null, val missing: Boolean = false, val problem: Boolean = false)
private data class ObjectValue(val value: JSONObject? = null, val problem: Boolean = false)
private data class ArrayValue(val value: JSONArray? = null, val problem: Boolean = false)

private fun exceedsJsonDepth(text: String, limit: Int): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (ch in text) {
        if (inString) {
            if (escaped) escaped = false
            else if (ch == '\\') escaped = true
            else if (ch == '"') inString = false
        } else when (ch) {
            '"' -> inString = true
            '{', '[' -> {
                depth++
                if (depth > limit) return true
            }
            '}', ']' -> if (depth > 0) depth--
        }
    }
    return false
}

private fun parseJsonRaw(text: String): JsonValue {
    if (text.length > MAX_DISPATCH_JSON_CHARS) return JsonValue(problem = true)
    if (exceedsJsonDepth(text, MAX_DISPATCH_JSON_DEPTH)) return JsonValue(problem = true)
    return try {
        val parser = JSONTokener(text)
        val value = parser.nextValue()
        if (parser.nextClean() != '\u0000') JsonValue(problem = true) else JsonValue(value)
    } catch (_: JSONException) {
        JsonValue(problem = true)
    } catch (_: RuntimeException) {
        JsonValue(problem = true)
    }
}

private fun parseObjectValue(value: Any?, encodedDepth: Int = 0): ObjectValue {
    var current = value
    var depth = encodedDepth
    while (true) {
        when (current) {
            null, JSONObject.NULL -> return ObjectValue()
            is JSONObject -> return ObjectValue(current)
            is String -> {
                val text = current.trim()
                if (text.isEmpty()) return ObjectValue()
                if (depth >= 4) return ObjectValue(problem = true)
                if (text.length > MAX_DISPATCH_JSON_CHARS || exceedsJsonDepth(text, MAX_DISPATCH_JSON_DEPTH)) {
                    return ObjectValue(problem = true)
                }
                if (text.first() != '{' && text.first() != '"') return ObjectValue(problem = true)
                val parsed = parseJsonRaw(text)
                if (parsed.problem || parsed.missing) return ObjectValue(problem = true)
                current = parsed.value
                depth++
            }
            else -> return ObjectValue(problem = true)
        }
    }
}

private fun parseArrayValue(value: Any?, encodedDepth: Int = 0): ArrayValue {
    var current = value
    var depth = encodedDepth
    while (true) {
        when (current) {
            null, JSONObject.NULL -> return ArrayValue()
            is JSONArray -> return ArrayValue(current)
            is String -> {
                val text = current.trim()
                if (text.isEmpty()) return ArrayValue()
                if (depth >= 4) return ArrayValue(problem = true)
                if (text.length > MAX_DISPATCH_JSON_CHARS || exceedsJsonDepth(text, MAX_DISPATCH_JSON_DEPTH)) {
                    return ArrayValue(problem = true)
                }
                if (text.first() != '[' && text.first() != '"') return ArrayValue(problem = true)
                val parsed = parseJsonRaw(text)
                if (parsed.problem || parsed.missing) return ArrayValue(problem = true)
                current = parsed.value
                depth++
            }
            else -> return ArrayValue(problem = true)
        }
    }
}

private fun readText(value: Any?): String? {
    if (value !is String) return null
    val text = value.trim()
    if (text.isEmpty() || text.length > MAX_DISPATCH_FIELD) return null
    if (text.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) return null
    return text
}

private fun readBody(value: Any?): String? {
    if (value !is String) return null
    val text = value.trim()
    if (text.isEmpty() || text.length > MAX_DISPATCH_JSON_CHARS) return null
    return text
}

private fun readIdentifier(value: Any?): String? {
    if (value !is String) return null
    val text = value.trim()
    if (text.isEmpty() || text.length > 512) return null
    if (text.any { it.isISOControl() }) return null
    return text
}

private fun JSONObject.onlyKeys(vararg allowed: String): Boolean {
    val set = allowed.toSet()
    val iterator = keys()
    while (iterator.hasNext()) if (iterator.next() !in set) return false
    return true
}

private data class UnwrappedCall(
    val kind: DispatchKind? = null,
    val args: JSONObject? = null,
    val problem: Boolean = false,
    val envelopeProblem: Boolean = false
)

private fun dispatchKind(identity: String): DispatchKind? {
    val name = when {
        identity.startsWith("mcp__cindy_orca__") -> identity.removePrefix("mcp__cindy_orca__")
        identity.startsWith("mcp:cindy_orca:") -> identity.removePrefix("mcp:cindy_orca:")
        identity == "send_to_worker" || identity == "create_worker" || identity == "create_workers" -> identity
        else -> return null
    }
    return when (name) {
        "send_to_worker" -> DispatchKind.SEND
        "create_worker" -> DispatchKind.CREATE
        "create_workers" -> DispatchKind.CREATE_BATCH
        else -> null
    }
}

private fun directKind(identity: String): DispatchKind? {
    val prefix = when {
        identity.startsWith("mcp__cindy_orca__") -> "mcp__cindy_orca__"
        identity.startsWith("mcp:cindy_orca:") -> "mcp:cindy_orca:"
        else -> null
    }
    if (prefix != null) {
        val rest = identity.removePrefix(prefix)
        if (rest == "call_tool") return null
        return dispatchKind(identity)
    }
    return if (identity == "send_to_worker" || identity == "create_worker" || identity == "create_workers") {
        dispatchKind(identity)
    } else null
}

private fun unwrapEnvelope(raw: Any?): UnwrappedCall {
    val objectResult = parseObjectValue(raw)
    if (objectResult.problem) return UnwrappedCall(envelopeProblem = true)
    val envelope = objectResult.value ?: return UnwrappedCall(envelopeProblem = true)
    if (!envelope.onlyKeys("name", "args")) return UnwrappedCall(envelopeProblem = true)
    val name = (envelope.opt("name") as? String) ?: return UnwrappedCall(envelopeProblem = true)
    if (name.isEmpty() || name.trim() != name || name == "call_tool" || name == "list_tools") {
        return UnwrappedCall(envelopeProblem = true)
    }
    val kind = when (name) {
        "send_to_worker" -> DispatchKind.SEND
        "create_worker" -> DispatchKind.CREATE
        "create_workers" -> DispatchKind.CREATE_BATCH
        else -> dispatchKind(name) ?: return UnwrappedCall() // another Orca tool: not a dispatch
    }
    val argsRaw = if (envelope.has("args")) envelope.opt("args") else null
    if (argsRaw != null && argsRaw !== JSONObject.NULL) {
        val args = parseObjectValue(argsRaw)
        if (args.problem) return UnwrappedCall(kind = kind, problem = true)
        return UnwrappedCall(kind = kind, args = args.value)
    }
    return UnwrappedCall(kind = kind, args = JSONObject())
}

private fun resolveCall(call: ToolCall): UnwrappedCall? {
    val identity = call.mcpToolName?.trim()?.takeIf { it.isNotEmpty() } ?: call.name.trim().takeIf { it.isNotEmpty() } ?: return null
    if (identity == "cindy_mcp_call_tool") {
        val gateway = parseObjectValue(call.input)
        if (gateway.problem) return null
        val record = gateway.value ?: return null
        if (readText(record.opt("server")) != "cindy_orca" || record.opt("tool") != "call_tool") return null
        val args = record.opt("args") ?: return null
        return unwrapEnvelope(args).takeIf { it.kind != null }
    }
    val kind = directKind(identity)
    if (kind != null) {
        val parsed = parseObjectValue(call.input)
        return UnwrappedCall(kind = kind, args = parsed.value, problem = parsed.problem)
    }
    val orcaPrefix = when {
        identity.startsWith("mcp__cindy_orca__") -> true
        identity.startsWith("mcp:cindy_orca:") -> true
        else -> false
    }
    if (!orcaPrefix || !identity.endsWith("call_tool") || identity.substringBeforeLast("call_tool") !in
        setOf("mcp__cindy_orca__", "mcp:cindy_orca:")) return null
    val unwrapped = unwrapEnvelope(call.input)
    if (unwrapped.kind == null) return null
    return unwrapped
}

private class ReceiptParse {
    var root: JSONObject? = null
    var explicitFailure = false
    var success = false
    var problem = false
}

private fun parseReceiptValue(value: Any?, depth: Int, inheritedError: Boolean, out: ReceiptParse) {
    if (depth > MAX_RECEIPT_DEPTH) {
        out.problem = true
        return
    }
    when (value) {
        null, JSONObject.NULL -> return
        is String -> {
            val text = value.trim()
            if (text.isEmpty()) return
            if (text.startsWith("<tool_use_error>") && text.endsWith("</tool_use_error>")) {
                out.explicitFailure = true
                val inner = text.substring("<tool_use_error>".length, text.length - "</tool_use_error>".length)
                val parsed = parseObjectValue(inner)
                if (parsed.problem) out.problem = true else parsed.value?.let {
                    parseReceiptValue(it, depth + 1, true, out)
                }
                return
            }
            if (text.first() != '{' && text.first() != '[' && text.first() != '"') return
            val parsed = parseJsonRaw(text)
            if (parsed.problem) {
                out.problem = true
                return
            }
            parseReceiptValue(parsed.value, depth + 1, inheritedError, out)
        }
        is JSONObject -> {
            val obj = value
            val isError = inheritedError || obj.opt("isError") == true
            if (isError) out.explicitFailure = true
            val ok = obj.opt("ok")
            if (ok == false || obj.opt("success") == false) out.explicitFailure = true
            if (ok == true && !isError) {
                out.success = true
                out.root = obj
                return
            }
            if (ok == false) {
                if (out.root == null) out.root = obj
                return
            }
            val type = obj.opt("type") as? String
            if (type == "text" && obj.opt("text") is String) {
                parseReceiptValue(obj.opt("text"), depth + 1, isError, out)
                return
            }
            if (obj.has("content") && obj.opt("content") !== JSONObject.NULL) {
                val before = out.root
                parseReceiptValue(obj.opt("content"), depth + 1, isError, out)
                if (out.root == null && before == null) out.root = obj
                return
            }
            if (out.root == null) out.root = obj
        }
        is JSONArray -> {
            val first = value.optJSONObject(0)
            if (value.length() == 1 && first?.opt("type") == "text") {
                parseReceiptValue(first.opt("text"), depth + 1,
                    inheritedError || first.opt("isError") == true, out)
            } else {
                out.problem = true
            }
        }
        else -> out.problem = true
    }
}

private data class Receipt(
    val root: JSONObject?,
    val failed: Boolean,
    val success: Boolean,
    val partial: Boolean,
    val present: Boolean
)

private fun parseReceipt(result: ToolResult?): Receipt {
    if (result == null) return Receipt(null, false, false, false, false)
    val out = ReceiptParse()
    parseReceiptValue(result.text, 0, result.failed == true, out)
    val failed = result.failed == true || out.explicitFailure
    val success = out.success && !failed
    return Receipt(out.root, failed, success, result.partial || out.problem, true)
}

private enum class MatchKind { NONE, UNIQUE, AMBIGUOUS }

private data class Match(val kind: MatchKind, val member: WorkerMember? = null)

private fun uniqueMatch(matches: List<WorkerMember>): Match = when (matches.size) {
    0 -> Match(MatchKind.NONE)
    1 -> Match(MatchKind.UNIQUE, matches[0])
    else -> Match(MatchKind.AMBIGUOUS)
}

private fun workerSessionAliases(member: WorkerMember): List<String> = buildList {
    member.sessionId.trim().takeIf { it.isNotEmpty() }?.let(::add)
    member.remoteSessionId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    val device = member.deviceId?.trim().orEmpty()
    val remote = member.remoteSessionId?.trim().orEmpty()
    if (device.isNotEmpty() && remote.isNotEmpty()) add("$device::$remote")
    when (val target = member.target) {
        is WorkerTarget.Local -> target.sessionId.trim().takeIf { it.isNotEmpty() }?.let(::add)
        is WorkerTarget.Remote -> {
            target.remoteSessionId.trim().takeIf { it.isNotEmpty() }?.let(::add)
            if (target.deviceId.trim().isNotEmpty() && target.remoteSessionId.trim().isNotEmpty()) {
                add("${target.deviceId.trim()}::${target.remoteSessionId.trim()}")
            }
        }
        is WorkerTarget.Unavailable -> Unit
    }
}.distinct()

private fun memberIds(member: WorkerMember): List<String> = buildList {
    addAll(listOfNotNull(member.id.trim().takeIf { it.isNotEmpty() }))
    addAll(listOfNotNull(member.sessionId.trim().takeIf { it.isNotEmpty() }))
    member.remoteSessionId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    val device = member.deviceId?.trim().orEmpty()
    val remote = member.remoteSessionId?.trim().orEmpty()
    if (device.isNotEmpty() && remote.isNotEmpty()) add("$device::$remote")
}.distinct()

private class Roster(workers: List<WorkerMember>) {
    private val bySession = mutableMapOf<String, MutableList<WorkerMember>>()
    private val byWorker = mutableMapOf<String, MutableList<WorkerMember>>()
    val allIds: Set<String> = buildSet {
        for (member in workers) {
            addAll(memberIds(member))
        }
    }

    init {
        for (member in workers) {
            for (id in workerSessionAliases(member)) bySession.getOrPut(id) { mutableListOf() }.add(member)
            val workerId = member.id.trim()
            if (workerId.isNotEmpty()) byWorker.getOrPut(workerId) { mutableListOf() }.add(member)
        }
    }

    fun session(id: String?): Match {
        val key = id?.trim()?.takeIf { it.isNotEmpty() } ?: return Match(MatchKind.NONE)
        return uniqueMatch(bySession[key].orEmpty().distinct())
    }

    fun worker(id: String?): Match {
        val key = id?.trim()?.takeIf { it.isNotEmpty() } ?: return Match(MatchKind.NONE)
        return uniqueMatch(byWorker[key].orEmpty().distinct())
    }
}

private val whitespace = Regex("""\s+""")
private val longRawId = Regex(
    """^(?:[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}|[0-9a-fA-F]{24,}|[0-9A-Za-z]{33,})$"""
)

private fun cleanDisplayName(value: String?, ids: Collection<String>): String? {
    val raw = value?.trim()?.replace(whitespace, " ") ?: return null
    if (raw.isEmpty() || raw.length > 100) return null
    if (raw.any { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return null
    val stripped = raw.replace(Regex("""^Worker\s*·\s*"""), "").trim()
    if (stripped.isEmpty() || stripped.length > 100) return null
    if (longRawId.matches(stripped)) return null
    if (ids.any { it.isNotBlank() && stripped.equals(it.trim(), ignoreCase = true) }) return null
    return stripped
}

private fun localizedRole(role: String): String = when (role.trim()) {
    "developer" -> tr(R.string.worker_role_developer)
    "reviewer" -> tr(R.string.worker_role_reviewer)
    "tester" -> tr(R.string.worker_role_tester)
    else -> role.trim()
}

private fun memberDisplayName(member: WorkerMember, roster: Roster): String? {
    val role = cleanDisplayName(member.role, roster.allIds + memberIds(member))
    val label = cleanDisplayName(member.label, roster.allIds + memberIds(member))
    val base = when {
        member.role.trim().isNotEmpty() -> localizedRole(member.role)
        label != null -> label
        else -> return null
    }
    val suffix = if (label != null && label != member.role.trim() && label != base) " #$label" else ""
    return cleanDisplayName(base + suffix, roster.allIds + memberIds(member))
}

private fun displayFromFields(label: String?, role: String?, title: String?, ids: Collection<String>): String? {
    cleanDisplayName(title, ids)?.let { return it }
    cleanDisplayName(label, ids)?.let { return it }
    return cleanDisplayName(role, ids)
}

private data class ResolvedRecipient(val name: String?, val conflict: Boolean)

private fun resolveRecipient(
    identities: List<Pair<String?, (String?) -> Match>>,
    roster: Roster,
    trustedTitle: String?,
    fallbackLabel: String?,
    fallbackRole: String?,
    ids: Collection<String>,
    consistentWith: WorkerMember? = null,
    consistencyLabel: String? = null,
    consistencyRole: String? = null
): ResolvedRecipient {
    val resolved = mutableListOf<WorkerMember>()
    var conflict = false
    for ((raw, lookup) in identities) {
        val id = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        val match = lookup(id)
        if (match.kind == MatchKind.AMBIGUOUS) conflict = true
        else if (match.kind == MatchKind.UNIQUE && match.member != null) resolved.add(match.member)
    }
    val uniqueMembers = resolved.distinctBy { it.id to it.sessionId }
    if (uniqueMembers.size > 1) conflict = true
    val member = uniqueMembers.singleOrNull()
    if (member != null && consistencyLabel != null && member.label.isNotBlank() &&
        consistencyLabel.isNotBlank() && !member.label.trim().equals(consistencyLabel.trim(), ignoreCase = true)) {
        conflict = true
    }
    if (member != null && consistencyRole != null && member.role.isNotBlank() &&
        consistencyRole.isNotBlank() && !member.role.trim().equals(consistencyRole.trim(), ignoreCase = true)) {
        conflict = true
    }
    if (member != null && consistentWith != null && member.id != consistentWith.id) conflict = true
    if (conflict) return ResolvedRecipient(null, true)
    if (member != null) {
        val name = memberDisplayName(member, roster)
        if (name != null) return ResolvedRecipient(name, false)
    }
    val allIds = ids + roster.allIds
    val fallback = displayFromFields(fallbackLabel, fallbackRole, trustedTitle, allIds)
    return ResolvedRecipient(fallback, false)
}

private data class BatchSpec(
    val body: String?,
    val label: String?,
    val role: String?,
    val problem: Boolean,
    val inputIds: List<Pair<String?, (String?) -> Match>> = emptyList()
)

private data class BatchResultItem(
    val obj: JSONObject?,
    val sessionId: String?,
    val workerId: String?,
    val label: String?,
    val role: String?,
    val title: String?,
    val status: String?,
    val taskState: String?,
    val failed: Boolean,
    val confirmed: Boolean,
    val problem: Boolean
)

private val failureStates = setOf("failed", "error", "rejected", "denied", "cancelled", "canceled", "timeout", "aborted")

private fun isFailureValue(value: String?): Boolean = value?.trim()?.lowercase() in failureStates

private fun batchResults(root: JSONObject?): ArrayValue? {
    if (root == null) return null
    root.optJSONArray("results")?.let { return ArrayValue(it) }
    val data = root.opt("data")
    if (data == null || data === JSONObject.NULL) return null
    val dir = parseObjectValue(data)
    if (dir.problem) return null
    val record = dir.value ?: return null
    val results = record.opt("results") ?: return null
    return parseArrayValue(results)
}

private fun batchItems(root: JSONObject?, roster: Roster): List<BatchResultItem> {
    val results = batchResults(root)?.value ?: return emptyList()
    val items = mutableListOf<BatchResultItem>()
    val limit = minOf(results.length(), MAX_DISPATCH_BATCH)
    for (i in 0 until limit) {
        val raw = results.opt(i)
        val parsed = parseObjectValue(raw)
        val obj = parsed.value
        if (obj == null) {
            items.add(BatchResultItem(null, null, null, null, null, null, null, null,
                failed = parsed.problem, confirmed = false, problem = true))
            continue
        }
        val sessionId = readIdentifier(obj.opt("worker_session_id"))
            ?: readIdentifier(obj.opt("target_session_id"))
        val workerId = readIdentifier(obj.opt("worker_id"))
        var label = readText(obj.opt("label"))
        var role = readText(obj.opt("role"))
        val title = readText(obj.opt("target_title")) ?: readText(obj.opt("title"))
        val status = readText(obj.opt("status"))
        val taskState = readText(obj.opt("initial_task_state"))
        val itemIds = listOfNotNull(sessionId, workerId)
        if (label == null || role == null) {
            val matches = mutableListOf<WorkerMember>()
            itemIds.forEach { id ->
                val sessionMatch = roster.session(id)
                val match = if (sessionMatch.kind != MatchKind.NONE) sessionMatch else roster.worker(id)
                if (match.kind == MatchKind.UNIQUE) match.member?.let { matches.add(it) }
            }
            val unique = matches.distinctBy { it.id to it.sessionId }.singleOrNull()
            if (unique != null) {
                if (label == null && unique.label.isNotBlank()) label = unique.label.trim()
                if (role == null && unique.role.isNotBlank()) role = unique.role.trim()
            }
        }
        val explicitFailure = parsed.problem || obj.opt("ok") == false || obj.opt("success") == false ||
            obj.opt("isError") == true || isFailureValue(status) || isFailureValue(taskState)
        val confirmed = status == "created" && (taskState == "delivered" || taskState == "queued")
        items.add(BatchResultItem(obj, sessionId, workerId, label, role, title, status, taskState,
            failed = explicitFailure, confirmed = confirmed, problem = parsed.problem))
    }
    return items
}

private fun matchesSpec(spec: BatchSpec, item: BatchResultItem): Boolean {
    if (item.obj == null) return false
    val specLabel = spec.label?.trim()?.takeIf { it.isNotEmpty() }
    val itemLabel = item.label?.trim()?.takeIf { it.isNotEmpty() }
    val specRole = spec.role?.trim()?.takeIf { it.isNotEmpty() }
    val itemRole = item.role?.trim()?.takeIf { it.isNotEmpty() }
    if (specLabel != null && itemLabel != null && !specLabel.equals(itemLabel, ignoreCase = true)) return false
    if (specRole != null && itemRole != null && !specRole.equals(itemRole, ignoreCase = true)) return false
    return specLabel != null && itemLabel != null || specRole != null && itemRole != null
}

private fun pairBatch(specs: List<BatchSpec>, items: List<BatchResultItem>): Map<Int, BatchResultItem> {
    val specCandidates = Array(specs.size) { mutableSetOf<Int>() }
    val itemCandidates = Array(items.size) { mutableSetOf<Int>() }
    for (i in specs.indices) {
        if (specs[i].problem) continue
        for (j in items.indices) {
            if (!matchesSpec(specs[i], items[j])) continue
            specCandidates[i].add(j)
            itemCandidates[j].add(i)
        }
    }
    val paired = mutableMapOf<Int, BatchResultItem>()
    var changed = true
    while (changed) {
        changed = false
        for (i in specs.indices) {
            if (i in paired || specCandidates[i].isEmpty()) continue
            val onlyItem = specCandidates[i].singleOrNull() ?: continue
            val onlySpec = itemCandidates[onlyItem].filter { it !in paired }.singleOrNull() ?: continue
            if (onlySpec != i) continue
            paired[i] = items[onlyItem]
            specCandidates[i].clear()
            itemCandidates[onlyItem].clear()
            changed = true
        }
    }
    return paired
}

private fun batchDisplayName(
    spec: BatchSpec, item: BatchResultItem?, roster: Roster, trustedTitle: String?,
    ids: Collection<String>
): ResolvedRecipient {
    if (item != null) {
        val identities = mutableListOf<Pair<String?, (String?) -> Match>>()
        item.sessionId?.let { id -> identities.add(id to { value: String? -> roster.session(value) }) }
        item.workerId?.let { id -> identities.add(id to { value: String? -> roster.worker(value) }) }
        val resolved = resolveRecipient(
            identities, roster, trustedTitle, item.label ?: spec.label, item.role ?: spec.role, ids,
            consistencyLabel = item.label ?: spec.label, consistencyRole = item.role ?: spec.role
        )
        if (resolved.name != null || resolved.conflict) return resolved
    }
    val identities = spec.inputIds.toMutableList()
    val resolved = resolveRecipient(
        identities, roster, trustedTitle, spec.label, spec.role, ids,
        consistencyLabel = spec.label, consistencyRole = spec.role
    )
    if (resolved.name != null || resolved.conflict) return resolved
    return ResolvedRecipient(displayFromFields(spec.label, spec.role, null, ids + roster.allIds), false)
}

private fun sendDispatches(call: ToolCall, parsed: UnwrappedCall, receipt: Receipt, roster: Roster): List<WorkerDispatch> {
    val args = parsed.args
    val body = readBody(args?.opt("message"))
    val inputSession = readIdentifier(args?.opt("target_session_id"))
    val inputWorker = readIdentifier(args?.opt("worker_id"))
    val resultSession = if (receipt.success) receipt.root?.let {
        readIdentifier(it.opt("target_session_id")) ?: readIdentifier(it.opt("worker_session_id"))
    } else null
    val resultWorker = if (receipt.success) receipt.root?.let { readIdentifier(it.opt("worker_id")) } else null
    val trustedTitle = if (receipt.success) receipt.root?.let {
        readText(it.opt("target_title")) ?: readText(it.opt("title"))
    } else null
    val ids = listOfNotNull(inputSession, inputWorker, resultSession, resultWorker)
    val identities = buildList {
        inputSession?.let { add(it to { value: String? -> roster.session(value) }) }
        inputWorker?.let { add(it to { value: String? -> roster.worker(value) }) }
        resultSession?.let { add(it to { value: String? -> roster.session(value) }) }
        resultWorker?.let { add(it to { value: String? -> roster.worker(value) }) }
    }
    val resolved = resolveRecipient(identities, roster, trustedTitle, null, null, ids)
    val unconfirmed = receipt.present && !receipt.failed && !receipt.success
    val partial = call.inputPartial || parsed.problem || receipt.partial || unconfirmed || resolved.conflict
    return listOf(WorkerDispatch(resolved.name, body, failed = receipt.failed, partial = partial))
}

private fun createDispatches(call: ToolCall, parsed: UnwrappedCall, receipt: Receipt, roster: Roster): List<WorkerDispatch> {
    val args = parsed.args
    val body = readBody(args?.opt("initial_task"))
    val label = readText(args?.opt("label"))
    val role = readText(args?.opt("role"))
    val root = receipt.root
    val resultSession = if (receipt.success) root?.let {
        readIdentifier(it.opt("worker_session_id")) ?: readIdentifier(it.opt("target_session_id"))
    } else null
    val resultWorker = if (receipt.success) root?.let { readIdentifier(it.opt("worker_id")) } else null
    val status = root?.let { readText(it.opt("status")) }
    val state = root?.let { readText(it.opt("initial_task_state")) }
    val trustedTitle = if (receipt.success) root?.let {
        readText(it.opt("target_title")) ?: readText(it.opt("title"))
    } else null
    val ids = listOfNotNull(resultSession, resultWorker)
    val identities = buildList {
        resultSession?.let { add(it to { value: String? -> roster.session(value) }) }
        resultWorker?.let { add(it to { value: String? -> roster.worker(value) }) }
    }
    val resolved = resolveRecipient(
        identities, roster, trustedTitle, label, role, ids,
        consistencyLabel = label, consistencyRole = role
    )
    var failed = receipt.failed
    var unconfirmed = false
    if (!failed && receipt.present) {
        if (receipt.success) {
            if (isFailureValue(status) || isFailureValue(state)) failed = true
            else if (!(state == "delivered" || state == "queued")) unconfirmed = true
        } else {
            unconfirmed = true
        }
    }
    val fallbackFromResult = if (receipt.success) {
        displayFromFields(readText(root?.opt("label")), readText(root?.opt("role")), trustedTitle,
            listOfNotNull(resultSession, resultWorker) + roster.allIds)
    } else null
    val recipient = resolved.name ?: if (!resolved.conflict) fallbackFromResult else null
    val partial = call.inputPartial || parsed.problem || receipt.partial || unconfirmed || resolved.conflict
    return listOf(WorkerDispatch(recipient, body, failed = failed, partial = partial))
}

private fun createBatchDispatches(
    call: ToolCall, parsed: UnwrappedCall, receipt: Receipt, roster: Roster
): List<WorkerDispatch> {
    val args = parsed.args
    val specs = mutableListOf<BatchSpec>()
    var specsProblem = parsed.problem
    var batchTooLarge = false
    val workersValue = args?.opt("workers")
    if (args != null) {
        val array = parseArrayValue(workersValue)
        val arrayValue = array.value
        if (array.problem) {
            specsProblem = true
        } else if (arrayValue != null) {
            if (arrayValue.length() > MAX_DISPATCH_BATCH) batchTooLarge = true
            val limit = minOf(arrayValue.length(), MAX_DISPATCH_BATCH)
            for (i in 0 until limit) {
                val element = parseObjectValue(arrayValue.opt(i))
                val obj = element.value
                if (obj == null) {
                    specs.add(BatchSpec(null, null, null, problem = true))
                    continue
                }
                val label = readText(obj.opt("label"))
                val role = readText(obj.opt("role"))
                val body = readBody(obj.opt("initial_task"))
                val ids = mutableListOf<Pair<String?, (String?) -> Match>>()
                readIdentifier(obj.opt("target_session_id"))?.let { id ->
                    ids.add(id to { value: String? -> roster.session(value) })
                }
                readIdentifier(obj.opt("worker_id"))?.let { id ->
                    ids.add(id to { value: String? -> roster.worker(value) })
                }
                specs.add(BatchSpec(body, label, role, element.problem, ids))
            }
        } else if (args.has("workers") && !args.isNull("workers")) {
            specsProblem = true
        }
    }
    val items = batchItems(receipt.root, roster)
    val paired = pairBatch(specs, items)
    val hasResultsArray = batchResults(receipt.root)?.value != null
    val multiResults = hasResultsArray && (receipt.root?.optJSONArray("results")?.length() ?: 0) > MAX_DISPATCH_BATCH
    val failedBase = receipt.failed

    if (specs.isEmpty()) {
        if (receipt.present && hasResultsArray && items.isNotEmpty()) {
            return items.take(MAX_DISPATCH_BATCH).map { item ->
                val dummy = BatchSpec(null, null, null, false)
                val resolved = batchDisplayName(dummy, item, roster, item.title, listOfNotNull(item.sessionId, item.workerId))
                val itemFailed = failedBase || item.failed
                val itemConfirmed = item.confirmed
                val resolvedName = resolved.name ?: if (!resolved.conflict && !itemFailed) {
                    displayFromFields(item.label, item.role, item.title,
                        listOfNotNull(item.sessionId, item.workerId) + roster.allIds)
                } else null
                WorkerDispatch(
                    resolvedName, null, failed = itemFailed,
                    partial = call.inputPartial || specsProblem || receipt.partial || resolved.conflict ||
                        (!itemFailed && !itemConfirmed)
                )
            }
        }
        val partial = call.inputPartial || specsProblem || receipt.partial ||
            (receipt.present && !failedBase && !receipt.success) || batchTooLarge || multiResults
        return listOf(WorkerDispatch(null, null, failed = failedBase &&
            (receipt.present || receipt.failed), partial = partial))
    }

    val result = mutableListOf<WorkerDispatch>()
    for ((index, spec) in specs.withIndex()) {
        val item = paired[index]
        val ids = listOfNotNull(item?.sessionId, item?.workerId)
        val resolved = batchDisplayName(spec, item, roster, item?.title, ids)
        var failed = failedBase
        var unconfirmed = false
        if (!failed && receipt.present) {
            if (!receipt.success) {
                unconfirmed = true
            } else if (item == null) {
                unconfirmed = true
            } else if (item.failed) {
                failed = true
            } else if (!item.confirmed) {
                unconfirmed = true
            }
        }
        if (item != null && item.problem) unconfirmed = true
        val recipient = resolved.name ?: if (!resolved.conflict) {
            displayFromFields(spec.label, spec.role, null, ids + roster.allIds)
        } else null
        val partial = call.inputPartial || parsed.problem || spec.problem || item?.problem == true ||
            receipt.partial || resolved.conflict || unconfirmed || batchTooLarge || multiResults
        result.add(WorkerDispatch(recipient, spec.body, failed = failed, partial = partial))
    }
    return result
}

/** Parse only explicit Orca dispatch calls into display-safe records; unrelated tool calls yield none. */
internal fun ToolCall.workerDispatches(workers: List<WorkerMember>): List<WorkerDispatch> {
    val parsed = resolveCall(this) ?: return emptyList()
    val kind = parsed.kind ?: return emptyList()
    if (parsed.envelopeProblem) return emptyList()
    val receipt = parseReceipt(result)
    val roster = Roster(workers)
    return when (kind) {
        DispatchKind.SEND -> sendDispatches(this, parsed, receipt, roster)
        DispatchKind.CREATE -> createDispatches(this, parsed, receipt, roster)
        DispatchKind.CREATE_BATCH -> createBatchDispatches(this, parsed, receipt, roster)
    }
}
