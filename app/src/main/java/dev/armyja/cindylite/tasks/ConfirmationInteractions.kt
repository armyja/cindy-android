package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

private const val MAX_CONFIRMATION_ID = 512
private const val MAX_DEVICE_ID = 128
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
private const val MAX_ISSUE_TITLE = 200
private const val MAX_ISSUE_BODY = 4500
private const val MAX_ENV_FIELDS = 32
private const val MAX_ENV_CHARS = 4096
private const val MAX_VISIBILITY_ITEMS = 200
private const val MAX_PARSE_VISIBILITY_ITEMS = 2000
private const val MAX_AUDIENCE_MEMBERS = 2000
private const val MAX_AUDIENCE_UNRESOLVED = 200
private const val MAX_AUDIENCE_PAYLOAD_BYTES = 512 * 1024

private val deadlineFields = listOf("expiresAt", "expiresAtMs", "deadlineAt", "deadlineAtMs", "timeoutDeadlineAt")
private val endedFields = listOf(
    "expired", "dismissed", "withdrawn", "resolved", "retainedDraft", "migrated",
    "cancelled", "canceled", "handled", "terminal", "disabled"
)
private val deviceFields = listOf(
    "deviceId", "agentDeviceId", "targetDeviceId", "sourceDeviceId", "controllerDeviceId"
)
private val scopeFields = setOf("sessionId", "requestId") + deviceFields
private val commonFields = scopeFields + deadlineFields + endedFields +
    setOf("status", "withdrawalReason", "decision", "resolvedAt", "dismissedAt")
private val itemFields = commonFields + setOf("request", "persistId")
private val requestCommonFields = commonFields + "metadata"
private val issueRequestFields = requestCommonFields + setOf(
    "kind", "remoteConfirmSupported", "draft", "env", "submissionIdentity",
    "githubUserIdentity", "suggestedPublicName"
)
private val publishRequestFields = requestCommonFields + setOf("kind", "facts", "audience")
private val diagnosticsRequestFields = requestCommonFields + setOf(
    "kind", "revision", "purpose", "computerName"
)
private val protoNames = setOf("__proto__", "prototype", "constructor")
private val hiddenCharacters = Regex(
    """[\x00-\x08\x0B\x0C\x0E-\x1F\x7F-\x9F\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF\uFFFD]|\r(?!\n)"""
)
private val incompleteMarker = Regex("""(?i)\[(?:redacted|truncated|omitted|content omitted)[^\]]*]""")
private val credentialText = Regex(
    """(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----|(?<![a-z0-9])(?:sk-|ghp_|github_pat_)[a-z0-9_-]{10,}|""" +
        """\b(?:authorization|bearer)\s*[:=]?\s*[a-z0-9._~+/-]{8,}|""" +
        """\b(?:password|passphrase|api[_ -]?key|access[_ -]?token|refresh[_ -]?token|client[_ -]?secret)\s*[:=]\s*\S+"""
)
private val envKeyPattern = Regex("[A-Za-z0-9_.-]{1,64}")
private val sensitiveKey = Regex(
    "(?i)(secret|token|password|passwd|passphrase|credential|authorization|cookie|api[_-]?key|private[_-]?key|session[_-]?token|access[_-]?token|refresh[_-]?token)"
)
private val emailPattern = Regex("^[^\\s@]{1,64}@[^\\s@]{1,190}\\.[^\\s@]{2,}$")
private val languagePattern = Regex("[A-Za-z0-9-]{1,32}")

private class ConfirmationEntry(val card: PendingConfirmation, val fingerprint: ByteArray)

private fun staleConfirmation(): Nothing = throw ConfirmationIssue(tr(R.string.confirmation_stale))
private fun invalidConfirmation(): Nothing = throw ConfirmationIssue(tr(R.string.confirmation_invalid))
private fun unconfirmedConfirmation(): Nothing = throw ConfirmationIssue(tr(R.string.confirmation_unconfirmed))

private fun validId(value: String?): Boolean =
    value != null && value.length in 1..MAX_CONFIRMATION_ID && value !in protoNames &&
        value.none { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT } &&
        !hiddenCharacters.containsMatchIn(value)

private fun validDeviceId(value: String?): Boolean =
    value != null && value.length in 1..MAX_DEVICE_ID && !value.startsWith("[") && !value.startsWith("share:") &&
        value.none { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT } &&
        !hiddenCharacters.containsMatchIn(value)

private fun safeText(raw: String?, max: Int, multiline: Boolean = false, credentials: Boolean = false): String? {
    if (raw == null || raw.length !in 1..max) return null
    if (raw.trim().isEmpty()) return null
    if (hiddenCharacters.containsMatchIn(raw) || incompleteMarker.containsMatchIn(raw)) return null
    if (!multiline && (raw.contains('\n') || raw.contains('\r') || raw.contains('\t'))) return null
    if (credentials && credentialText.containsMatchIn(raw)) return null
    return raw
}

private fun safeTrimmedText(raw: String?, max: Int, multiline: Boolean = false, credentials: Boolean = false): String? =
    safeText(raw?.trim(), max, multiline, credentials)

private fun strictLong(value: Any?): Long? = when (value) {
    is Int -> value.toLong()
    is Long -> value
    is Number -> {
        val number = value.toDouble()
        if (!number.isFinite() || number % 1.0 != 0.0 || number < -MAX_SAFE_INTEGER.toDouble() ||
            number > MAX_SAFE_INTEGER.toDouble()) null else value.toLong()
    }
    else -> null
}

private fun strictPositiveLong(value: Any?): Long? =
    strictLong(value)?.takeIf { it in 0L..MAX_SAFE_INTEGER }

private fun deadlineOf(rows: List<JSONObject>): Long? {
    var earliest: Long? = null
    for (row in rows) for (key in deadlineFields) {
        if (row.has(key) && !row.isNull(key)) {
            val value = row.millis(key) ?: return Long.MIN_VALUE
            earliest = earliest?.let { minOf(it, value) } ?: value
        }
    }
    return earliest
}

private fun ended(row: JSONObject): Boolean =
    row.has("status") && row.opt("status") != "pending" ||
        endedFields.any { !row.isNull(it) && row.opt(it) != false } ||
        !row.isNull("withdrawalReason") || !row.isNull("decision") ||
        !row.isNull("resolvedAt") || !row.isNull("dismissedAt")

private fun scopeMatches(row: JSONObject, sessionId: String, requestId: String, deviceId: String): Boolean {
    if (row.has("sessionId") && row.opt("sessionId") != sessionId) return false
    if (row.has("requestId") && row.opt("requestId") != requestId) return false
    for (key in deviceFields) {
        if (!row.isNull(key) && row.opt(key) != deviceId) return false
    }
    return true
}

private fun canonical(value: Any?): String = when (value) {
    is JSONObject -> value.keys().asSequence().sorted().joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
        JSONObject.quote(key) + ":" + canonical(value.opt(key))
    }
    is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]", separator = ",") {
        canonical(value.opt(it))
    }
    is String -> JSONObject.quote(value)
    is Number -> value.toString()
    is Boolean -> value.toString()
    else -> "null"
}

private fun fingerprint(item: JSONObject): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(canonical(item).toByteArray(Charsets.UTF_8))

private fun safeIdentity(raw: JSONObject?, requiredKind: String? = null): IssueIdentity? {
    if (raw == null || raw.keys().asSequence().any { it != "kind" && it != "login" }) return null
    val kind = raw.string("kind") ?: return null
    if (kind !in setOf("platform", "github-user")) return null
    if (requiredKind != null && kind != requiredKind) return null
    val login = safeTrimmedText(raw.string("login"), 320, credentials = true) ?: return null
    if (login.any { it.isWhitespace() }) return null
    return IssueIdentity(kind, login)
}

private fun validPublicName(raw: String?): String? {
    val value = raw?.trim() ?: return null
    if (value.length !in 1..100) return null
    if (hiddenCharacters.containsMatchIn(value) || incompleteMarker.containsMatchIn(value)) return null
    if (value.any { it == '\n' || it == '\r' || it == '\t' }) return null
    return value
}

private fun safeEnvironment(raw: JSONObject?): Map<String, String>? {
    if (raw == null || raw.length() !in 1..MAX_ENV_FIELDS) return null
    val result = linkedMapOf<String, String>()
    var chars = 0
    for (key in raw.keys()) {
        if (!envKeyPattern.matches(key) || sensitiveKey.containsMatchIn(key)) return null
        val value = safeTrimmedText(raw.string(key), 256, credentials = true) ?: return null
        chars += key.length + value.length
        if (chars > MAX_ENV_CHARS) return null
        result[key] = value
    }
    return result
}

private fun parseIssue(request: JSONObject): IssueConfirmation? {
    if (request.opt("remoteConfirmSupported") != true) return null
    val draft = request.optJSONObject("draft") ?: return null
    if (draft.keys().asSequence().any { it !in setOf("title", "body", "type") }) return null
    val title = safeText(draft.string("title"), MAX_ISSUE_TITLE, credentials = true) ?: return null
    val body = safeText(draft.string("body"), MAX_ISSUE_BODY, multiline = true, credentials = true) ?: return null
    val type = when (draft.string("type")) {
        "bug" -> IssueType.BUG
        "feature" -> IssueType.FEATURE
        else -> return null
    }
    val env = safeEnvironment(request.optJSONObject("env")) ?: return null
    val submission = safeIdentity(request.optJSONObject("submissionIdentity"), requiredKind = "platform") ?: return null
    val githubRaw = request.opt("githubUserIdentity")
    val github = if (githubRaw == null || githubRaw == JSONObject.NULL) {
        null
    } else {
        val obj = githubRaw as? JSONObject ?: return null
        safeIdentity(obj, requiredKind = "github-user") ?: return null
    }
    val suggested = if (request.isNull("suggestedPublicName")) {
        null
    } else {
        val value = request.string("suggestedPublicName") ?: return null
        validPublicName(value) ?: return null
    }
    return IssueConfirmation(title, body, type, env, submission, github, suggested)
}

private fun parseVisibility(raw: JSONObject?): PublishVisibility? {
    if (raw == null) return null
    return when (raw.string("type")) {
        "all" -> if (raw.keys().asSequence().all { it == "type" }) PublishVisibility.All else null
        "matchAny" -> {
            if (raw.keys().asSequence().any { it !in setOf("type", "departmentIds", "membershipIds", "emails", "roles") }) return null
            fun values(key: String, emails: Boolean = false): List<String>? {
                if (!raw.has(key) || raw.isNull(key)) return emptyList()
                val array = raw.optJSONArray(key) ?: return null
                if (array.length() > MAX_PARSE_VISIBILITY_ITEMS) return null
                val result = ArrayList<String>(array.length())
                val seen = hashSetOf<String>()
                for (index in 0 until array.length()) {
                    val value = array.opt(index) as? String ?: return null
                    if (!seen.add(value)) return null
                    if (emails) {
                        if (value.length > 254 || !emailPattern.matches(value) || hiddenCharacters.containsMatchIn(value) ||
                            incompleteMarker.containsMatchIn(value)) return null
                    } else {
                        if (safeText(value, 256, credentials = true) == null || value.trim() != value) return null
                    }
                    result += value
                }
                return result
            }
            PublishVisibility.MatchAny(
                departmentIds = values("departmentIds") ?: return null,
                membershipIds = values("membershipIds") ?: return null,
                emails = values("emails", emails = true) ?: return null,
                roles = values("roles") ?: return null
            )
        }
        else -> null
    }
}

private fun visibilitySelection(visibility: PublishVisibility): PublishVisibility? = when (visibility) {
    PublishVisibility.All -> PublishVisibility.All
    is PublishVisibility.MatchAny -> visibility.takeIf {
        it.departmentIds.isNotEmpty() || it.membershipIds.isNotEmpty() ||
            it.emails.isNotEmpty() || it.roles.isNotEmpty()
    }
}

private fun sameVisibility(left: PublishVisibility, right: PublishVisibility): Boolean = when {
    left === PublishVisibility.All && right === PublishVisibility.All -> true
    left is PublishVisibility.MatchAny && right is PublishVisibility.MatchAny ->
        left.departmentIds.toSet() == right.departmentIds.toSet() &&
            left.membershipIds.toSet() == right.membershipIds.toSet() &&
            left.emails.toSet() == right.emails.toSet() &&
            left.roles.toSet() == right.roles.toSet()
    else -> false
}

private fun visibilityJson(visibility: PublishVisibility): JSONObject = when (visibility) {
    PublishVisibility.All -> JSONObject().put("type", "all")
    is PublishVisibility.MatchAny -> JSONObject().put("type", "matchAny").apply {
        if (visibility.departmentIds.isNotEmpty()) put("departmentIds", JSONArray(visibility.departmentIds))
        if (visibility.membershipIds.isNotEmpty()) put("membershipIds", JSONArray(visibility.membershipIds))
        if (visibility.emails.isNotEmpty()) put("emails", JSONArray(visibility.emails))
        if (visibility.roles.isNotEmpty()) put("roles", JSONArray(visibility.roles))
    }
}

private fun parseMembers(raw: Any?): List<PublishMember>? {
    val array = raw as? JSONArray ?: return null
    if (array.length() > MAX_AUDIENCE_MEMBERS) return null
    val result = ArrayList<PublishMember>(array.length())
    val seen = hashSetOf<String>()
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: return null
        if (row.keys().asSequence().any { it !in setOf("membershipId", "displayName", "email", "department") }) return null
        val id = safeText(row.string("membershipId"), 256, credentials = true) ?: return null
        if (!seen.add(id)) return null
        val display = if (row.isNull("displayName")) null else safeText(row.string("displayName"), 200) ?: return null
        val email = if (row.isNull("email")) null else {
            val value = safeText(row.string("email"), 320, credentials = true) ?: return null
            if (value.any { it.isWhitespace() }) return null
            value
        }
        val department = if (row.isNull("department")) null else {
            val obj = row.optJSONObject("department") ?: return null
            if (obj.keys().asSequence().any { it != "id" && it != "name" }) return null
            val deptId = safeText(obj.string("id"), 256, credentials = true) ?: return null
            val deptName = safeText(obj.string("name"), 200) ?: return null
            deptId to deptName
        }
        result += PublishMember(id, display, email, department?.first, department?.second)
    }
    return result
}

private fun parseUnresolved(raw: Any?): List<PublishUnresolved>? {
    val array = raw as? JSONArray ?: return null
    if (array.length() > MAX_AUDIENCE_UNRESOLVED) return null
    val result = ArrayList<PublishUnresolved>(array.length())
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: return null
        if (row.keys().asSequence().any { it !in setOf("kind", "text", "reason") }) return null
        val kind = row.string("kind") ?: return null
        if (kind !in setOf("department", "member", "email")) return null
        val text = safeText(row.string("text"), 200, credentials = true) ?: return null
        val reason = row.string("reason") ?: return null
        if (reason !in setOf("not_found", "ambiguous")) return null
        result += PublishUnresolved(kind, text, reason)
    }
    return result
}

private fun parseWrite(raw: JSONObject?): PublishWrite? {
    if (raw == null) return null
    if (raw.keys().asSequence().any { it != "expectedVisibilityRevision" && it != "explicit" }) return null
    val revision = safeText(raw.string("expectedVisibilityRevision"), 512, credentials = true) ?: return null
    val explicit = raw.opt("explicit") as? Boolean ?: return null
    return PublishWrite(revision, explicit)
}

private fun audiencePayloadTooLarge(
    selection: PublishVisibility,
    write: PublishWrite?,
    current: PublishVisibility,
    sizeBytes: Long
): Boolean {
    val request = JSONObject().put("visibilityAudience", visibilityJson(selection))
    if (write != null) request.put("expectedVisibilityRevision", write.expectedVisibilityRevision)
    request.put("sizeBytes", sizeBytes).put("sha256", "0".repeat(64))
    if (request.toString().toByteArray(Charsets.UTF_8).size <= MAX_AUDIENCE_PAYLOAD_BYTES) return false
    if (write?.explicit == true) return true
    return !sameVisibility(selection, current)
}

private fun parseAudience(raw: JSONObject, facts: PublishFacts): PublishAudience? {
    val kind = raw.string("kind") ?: return null
    return when (kind) {
        "locked" -> {
            if (raw.keys().asSequence().any { it != "kind" && it != "reason" }) return null
            val reason = if (raw.isNull("reason")) null else raw.string("reason") ?: return null
            if (reason != null && reason != "legacyRoles") return null
            PublishAudience.Locked(reason)
        }
        "blocked" -> {
            if (raw.keys().asSequence().any { it != "kind" && it != "reason" }) return null
            val reason = raw.string("reason") ?: return null
            if (reason !in setOf("locked", "legacyRoles")) return null
            PublishAudience.Blocked(reason)
        }
        "denied" -> {
            if (raw.keys().asSequence().any { it != "kind" && it != "reason" }) return null
            val reason = raw.string("reason") ?: return null
            if (reason !in setOf("forbidden", "archived", "commonManaged", "repositoryManaged")) return null
            PublishAudience.Denied(reason)
        }
        "editable" -> {
            if (raw.keys().asSequence().any {
                    it !in setOf("kind", "isNew", "write", "current", "initial", "members", "unresolved")
                }) return null
            val isNew = raw.opt("isNew") as? Boolean ?: return null
            val write = if (raw.isNull("write")) null else {
                val obj = raw.optJSONObject("write") ?: return null
                parseWrite(obj) ?: return null
            }
            val current = parseVisibility(raw.optJSONObject("current")) ?: return null
            val initial = parseVisibility(raw.optJSONObject("initial")) ?: return null
            val members = parseMembers(raw.opt("members")) ?: return null
            val unresolved = parseUnresolved(raw.opt("unresolved")) ?: return null
            val selection = visibilitySelection(initial)
            val limit = when {
                selection is PublishVisibility.MatchAny && listOf(
                    selection.departmentIds.size, selection.membershipIds.size,
                    selection.emails.size, selection.roles.size
                ).any { it > MAX_VISIBILITY_ITEMS } -> PublishLimit.TOO_MANY
                selection != null && audiencePayloadTooLarge(selection, write, current, facts.sizeBytes) ->
                    PublishLimit.PAYLOAD_TOO_LARGE
                else -> null
            }
            PublishAudience.Editable(isNew, write, current, initial, members, unresolved, selection, limit)
        }
        else -> null
    }
}

private fun parseFacts(raw: JSONObject?): PublishFacts? {
    if (raw == null || raw.keys().asSequence().any {
            it !in setOf("orgSlug", "orgName", "ghostId", "name", "version", "sizeBytes")
        }) return null
    val orgSlug = safeTrimmedText(raw.string("orgSlug"), 200, credentials = true) ?: return null
    val orgName = if (raw.isNull("orgName")) null else safeTrimmedText(raw.string("orgName"), 200) ?: return null
    val ghostId = safeTrimmedText(raw.string("ghostId"), 256, credentials = true) ?: return null
    val name = safeTrimmedText(raw.string("name"), 200) ?: return null
    val version = safeTrimmedText(raw.string("version"), 128, credentials = true) ?: return null
    val size = strictPositiveLong(raw.opt("sizeBytes")) ?: return null
    return PublishFacts(orgSlug, orgName, ghostId, name, version, size)
}

private fun parsePublish(request: JSONObject): PublishConfirmation? {
    val facts = parseFacts(request.optJSONObject("facts")) ?: return null
    val audience = parseAudience(request.optJSONObject("audience") ?: return null, facts) ?: return null
    return PublishConfirmation(facts, audience)
}

private fun parseDiagnostics(request: JSONObject): PhoneDiagnosticsConfirmation? {
    val revision = if (request.has("revision") && !request.isNull("revision")) {
        strictPositiveLong(request.opt("revision")) ?: return null
    } else {
        null
    }
    val purpose = safeText(request.string("purpose"), 400, multiline = true, credentials = true) ?: return null
    val computer = safeTrimmedText(request.string("computerName"), 200, credentials = true) ?: return null
    return PhoneDiagnosticsConfirmation(purpose, computer, revision)
}

private fun parseConfirmation(
    sessionId: String,
    deviceId: String,
    item: JSONObject,
    now: Long
): ConfirmationEntry? {
    val request = item.optJSONObject("request") ?: return null
    val id = request.string("requestId") ?: return null
    if (!validId(id) || request.string("requestId") != id) return null
    val kind = request.string("kind") ?: return null
    val requestAllowed = when (kind) {
        PendingConfirmation.KIND_ISSUE -> issueRequestFields
        PendingConfirmation.KIND_PUBLISH -> publishRequestFields
        PendingConfirmation.KIND_DIAGNOSTICS -> diagnosticsRequestFields
        else -> return null
    }
    if (item.keys().asSequence().any { it !in itemFields }) return null
    if (request.keys().asSequence().any { it !in requestAllowed }) return null
    val metadata = if (request.has("metadata") && !request.isNull("metadata")) {
        val obj = request.optJSONObject("metadata") ?: return null
        if (obj.keys().asSequence().any { it !in commonFields }) return null
        obj
    } else null
    val rows = listOfNotNull(item, request, metadata)
    if (rows.any { !scopeMatches(it, sessionId, id, deviceId) || ended(it) }) return null
    val expires = deadlineOf(rows)
    if (expires == Long.MIN_VALUE || expires != null && expires <= now) return null
    val payload = when (kind) {
        PendingConfirmation.KIND_ISSUE -> parseIssue(request)
        PendingConfirmation.KIND_PUBLISH -> parsePublish(request)
        PendingConfirmation.KIND_DIAGNOSTICS -> parseDiagnostics(request)
        else -> null
    } ?: return null
    val card = when (kind) {
        PendingConfirmation.KIND_ISSUE -> PendingConfirmation(
            sessionId, id, kind, expires, issue = payload as IssueConfirmation
        )
        PendingConfirmation.KIND_PUBLISH -> PendingConfirmation(
            sessionId, id, kind, expires, publish = payload as PublishConfirmation
        )
        else -> PendingConfirmation(
            sessionId, id, kind, expires, diagnostics = payload as PhoneDiagnosticsConfirmation
        )
    }
    return ConfirmationEntry(card, fingerprint(item))
}

/**
 * Bound to one live desktop connection and one open task. Only an authenticated pending-interaction
 * snapshot creates cards; every decision re-reads and compares the exact live row before writing.
 */
internal class ConfirmationInteractions(
    private val rpc: TaskRpc,
    private val deviceId: String?,
    private val current: () -> Boolean
) {
    private val write = Mutex()
    private var session: String? = null
    private var pending = emptyMap<String, ConfirmationEntry>()
    private val retired = hashSetOf<String>()

    @Synchronized
    fun invalidate(requestId: String? = null) {
        if (requestId.isNullOrBlank()) {
            pending = emptyMap()
        } else {
            if (requestId.length <= MAX_CONFIRMATION_ID) retired.add(requestId)
            pending = pending - requestId
        }
    }

    @Synchronized
    fun snapshot(sessionId: String, items: JSONArray): List<PendingConfirmation> {
        if (!current() || !validId(sessionId) || !validDeviceId(deviceId) ||
            session != null && session != sessionId) {
            invalidate()
            return emptyList()
        }
        val device = deviceId ?: return emptyList()
        session = sessionId
        val now = System.currentTimeMillis()
        val next = linkedMapOf<String, ConfirmationEntry>()
        val seen = hashSetOf<String>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val request = item.optJSONObject("request") ?: continue
            val id = request.string("requestId") ?: continue
            if (!validId(id)) continue
            if (!seen.add(id)) {
                next.remove(id)
                retired.add(id)
                continue
            }
            if (id in retired) continue
            val kind = request.string("kind") ?: continue
            if (kind != PendingConfirmation.KIND_ISSUE &&
                kind != PendingConfirmation.KIND_PUBLISH &&
                kind != PendingConfirmation.KIND_DIAGNOSTICS
            ) continue
            val parsed = parseConfirmation(sessionId, device, item, now) ?: continue
            next[id] = pending[id]?.takeIf { it.fingerprint.contentEquals(parsed.fingerprint) } ?: parsed
        }
        pending = next
        return next.values.map { it.card }
    }

    @Synchronized
    private fun checked(request: PendingConfirmation): ConfirmationEntry {
        if (!current() || !validDeviceId(deviceId) || session != request.sessionId ||
            request.expiresAt?.let { it <= System.currentTimeMillis() } == true ||
            !request.shapeValid()) staleConfirmation()
        return pending[request.requestId]?.takeIf { it.card === request } ?: staleConfirmation()
    }

    private fun decisionJson(request: PendingConfirmation, decision: ConfirmationDecision): JSONObject =
        when (request.kind) {
            PendingConfirmation.KIND_ISSUE -> {
                val issue = request.issue ?: invalidConfirmation()
                when (decision) {
                    ConfirmationDecision.CancelIssue ->
                        JSONObject().put("kind", request.kind).put("confirmed", false)
                    is ConfirmationDecision.ConfirmIssue -> {
                        val title = safeTrimmedText(decision.title, MAX_ISSUE_TITLE, credentials = true)
                            ?: invalidConfirmation()
                        val body = safeTrimmedText(
                            decision.body, MAX_ISSUE_BODY, multiline = true, credentials = true
                        ) ?: invalidConfirmation()
                        val allowed = listOfNotNull(issue.submissionIdentity, issue.githubUserIdentity)
                        if (decision.identity !in allowed) invalidConfirmation()
                        val publicName = when (decision.identity.kind) {
                            "platform" -> validPublicName(decision.publicName) ?: invalidConfirmation()
                            else -> {
                                if (decision.publicName != null) invalidConfirmation()
                                null
                            }
                        }
                        val language = (decision.uiLanguage ?: uiLanguageTag()).trim()
                        if (!languagePattern.matches(language)) invalidConfirmation()
                        JSONObject()
                            .put("kind", request.kind)
                            .put("confirmed", true)
                            .put("title", title)
                            .put("body", body)
                            .put("type", decision.type.wire)
                            .put("submissionIdentity", JSONObject()
                                .put("kind", decision.identity.kind)
                                .put("login", decision.identity.login))
                            .apply {
                                if (publicName != null) put("publicName", publicName)
                                put("uiLanguage", language)
                            }
                    }
                    else -> invalidConfirmation()
                }
            }
            PendingConfirmation.KIND_PUBLISH -> {
                val publish = request.publish ?: invalidConfirmation()
                when (decision) {
                    ConfirmationDecision.CancelPluginPublish ->
                        JSONObject().put("kind", request.kind).put("confirmed", false)
                    is ConfirmationDecision.ConfirmPluginPublish -> {
                        val audience = publish.audience
                        if (!audience.canConfirm) invalidConfirmation()
                        when (audience) {
                            is PublishAudience.Locked -> {
                                if (decision.visibilityAudience != null) invalidConfirmation()
                                JSONObject().put("kind", request.kind).put("confirmed", true)
                            }
                            is PublishAudience.Editable -> {
                                val selection = audience.selection ?: invalidConfirmation()
                                if (decision.visibilityAudience != selection) invalidConfirmation()
                                JSONObject().put("kind", request.kind).put("confirmed", true)
                                    .put("visibilityAudience", visibilityJson(selection))
                            }
                            else -> invalidConfirmation()
                        }
                    }
                    else -> invalidConfirmation()
                }
            }
            PendingConfirmation.KIND_DIAGNOSTICS -> {
                if (request.diagnostics == null || decision != ConfirmationDecision.DeclinePhoneDiagnostics)
                    invalidConfirmation()
                JSONObject().put("kind", request.kind).put("action", "declined")
            }
            else -> invalidConfirmation()
        }

    suspend fun decide(request: PendingConfirmation, decision: ConfirmationDecision): Unit = write.withLock {
        currentCoroutineContext().ensureActive()
        val selected = checked(request)
        val decisionPayload = decisionJson(request, decision)
        val sessionId = request.sessionId
        val id = request.requestId
        val device = deviceId ?: staleConfirmation()
        val live = try {
            rpc.invoke("maker:get-pending-interactions", JSONArray().put(sessionId))
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            unconfirmedConfirmation()
        }
        currentCoroutineContext().ensureActive()
        if (!current()) staleConfirmation()
        val rows = (live as? JSONArray)?.objects()?.filter {
            it.optJSONObject("request")?.string("requestId") == id
        }?.toList().orEmpty()
        if (rows.size != 1) {
            synchronized(this) {
                if (pending[id]?.card === request) pending = pending - id
            }
            staleConfirmation()
        }
        val fresh = parseConfirmation(sessionId, device, rows.single(), System.currentTimeMillis())
        if (fresh == null || !fresh.fingerprint.contentEquals(selected.fingerprint)) {
            synchronized(this) {
                if (pending[id]?.card === request) pending = pending - id
            }
            staleConfirmation()
        }
        synchronized(this) {
            checked(request)
            retired.add(id)
            pending = pending - id
        }
        currentCoroutineContext().ensureActive()
        if (!current()) staleConfirmation()
        val receipt = try {
            rpc.invoke("maker:resolve-interaction", JSONArray().put(id).put(decisionPayload)) as? JSONObject
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            unconfirmedConfirmation()
        }
        currentCoroutineContext().ensureActive()
        if (!current()) staleConfirmation()
        if (receipt == null) unconfirmedConfirmation()
        if (receipt.opt("accepted") == false) throw ConfirmationIssue(tr(R.string.confirmation_rejected))
        if (receipt.opt("accepted") != true || !receipt.isNull("error") ||
            receipt.has("ok") && receipt.opt("ok") != true ||
            receipt.has("kind") && receipt.opt("kind") != request.kind ||
            !responseScopeMatches(receipt, sessionId, id, device)
        ) unconfirmedConfirmation()
    }

    private fun responseScopeMatches(receipt: JSONObject, sessionId: String, requestId: String, device: String): Boolean {
        if (receipt.has("sessionId") && receipt.opt("sessionId") != sessionId) return false
        if (receipt.has("requestId") && receipt.opt("requestId") != requestId) return false
        for (key in deviceFields) {
            if (!receipt.isNull(key) && receipt.opt(key) != device) return false
        }
        return true
    }
}
