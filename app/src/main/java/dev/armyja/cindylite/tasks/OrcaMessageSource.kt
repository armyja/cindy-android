package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal data class OrcaMessageInfo(
    val role: String,
    val author: String,
    val body: String,
    val senderSessionId: String?
)

internal data class OrcaQueueInfo(
    val author: String,
    val senderSessionId: String?,
    val body: String
)

private const val MAX_ORCA_JSON_CHARS = 4 * 1024 * 1024
private val bridgeHeader = Regex("""^[\uFEFF \t\r\n]*\[From\s+Orca\s+(Worker|Lead)([^\]\r\n]*)\]""")
private val bridgeId = Regex("""\(\s*(?:worker_id|worker_session_id|sender_id|session_id)\s*:\s*([^)\r\n]+)\s*\)""")
private val longIdentifier = Regex("""^(?:[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}|[A-Za-z0-9_-]{20,})$""")
private val whitespace = Regex("""\s+""")
private val genericSender = setOf("worker", "lead", "unknown")

private fun parseRecord(value: Any?): JSONObject? {
    if (value is JSONObject) return value
    if (value !is String) return null
    val text = value.trim()
    if (text.isEmpty() || text.length > MAX_ORCA_JSON_CHARS || text.first() != '{') return null
    return try {
        val parser = JSONTokener(text)
        val parsed = parser.nextValue() as? JSONObject ?: return null
        if (parser.nextClean() == '\u0000') parsed else null
    } catch (_: JSONException) {
        null
    }
}

private fun cleanSenderName(value: String?, ids: List<String?>): String? {
    val raw = value?.trim()?.replace(whitespace, " ") ?: return null
    if (raw.isEmpty() || raw.length > 80) return null
    if (raw.any { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return null
    val name = raw.replace(Regex("""^Worker\s*·\s*"""), "").trim()
    if (name.isEmpty() || name.lowercase() in genericSender) return null
    if (longIdentifier.matches(name)) return null
    if (ids.any { !it.isNullOrBlank() && name == it.trim() }) return null
    return name
}

private fun Any?.batchCount(): Int? {
    val number = this as? Number ?: return null
    val value = number.toDouble()
    if (!value.isFinite() || value < 2.0 || value > 1000.0 || value % 1.0 != 0.0) return null
    return value.toInt()
}

private fun batchFrom(origin: JSONObject?): Int? {
    if (origin?.opt("autoBridge") != true) return null
    return origin.opt("autoBridgeBatchCount").batchCount()
}

private fun sessionIdFrom(origin: JSONObject?, record: JSONObject?): String? =
    (origin?.string("senderSessionId") ?: record?.string("senderSessionId"))
        ?.trim()?.takeIf { it.length in 1..512 && it.none(Char::isISOControl) }

private data class BridgeHeader(val name: String?, val body: String)

private fun readBridgeHeader(body: String, role: String, senderSessionId: String?): BridgeHeader? {
    val header = bridgeHeader.find(body) ?: return null
    if (!header.groupValues[1].equals(role, ignoreCase = true)) return null
    val rest = header.groupValues[2]
    val id = bridgeId.find(rest)?.groupValues?.get(1)?.trim()
    val candidate = bridgeId.replace(rest, "").trim().trim(':', '：', '·', '-', '—').trim()
    val name = cleanSenderName(candidate, listOf(id, senderSessionId))
    val remaining = body.substring(header.range.last + 1).trimStart('\r', '\n')
    return BridgeHeader(name, remaining)
}

private fun authorFor(
    role: String, senderLabel: String?, headerName: String?, batch: Int?, ids: List<String?>
): String = when {
    role == "lead" -> tr(R.string.orca_sender_lead)
    batch != null -> tr(R.string.orca_sender_workers, batch)
    else -> {
        val name = cleanSenderName(senderLabel, ids) ?: cleanSenderName(headerName, ids)
        if (name != null) tr(R.string.orca_sender_worker_named, name) else tr(R.string.orca_sender_worker)
    }
}

/** Read only explicit structured Orca source fields; plain user prefixes never qualify. */
internal fun JSONObject.orcaMessage(meta: JSONObject?, fallbackBody: String?): OrcaMessageInfo? {
    val content = opt("content")
    val record = parseRecord(content)
    val origin = meta?.optJSONObject("origin")?.takeIf { it.string("kind") == "orca" }
    val recordSource = when (record?.opt("orcaSource")) {
        "worker" -> "worker"
        "lead" -> "lead"
        else -> null
    }
    if (recordSource == null && origin == null) return null
    val senderLabel = origin?.string("senderLabel")?.trim()?.takeIf { it.isNotEmpty() }
    val role = recordSource ?: (if (senderLabel?.equals("lead", ignoreCase = true) == true) "lead" else "worker")
    val senderSessionId = sessionIdFrom(origin, record)
    var body = when {
        recordSource != null -> record?.opt("content") as? String
        else -> fallbackBody ?: record?.string("content") ?: record?.string("text")
    }.orEmpty()
    val header = readBridgeHeader(body, role, senderSessionId)
    if (header != null) body = header.body
    val author = authorFor(role, senderLabel, header?.name, batchFrom(origin), listOf(senderSessionId))
    val text = body.takeIf { it.isNotBlank() } ?: tr(R.string.orca_message_empty)
    return OrcaMessageInfo(role, author, text, senderSessionId)
}

private fun safeChatText(value: Any?): String? = when (value) {
    is String -> value.takeIf { it.isNotBlank() }
    is JSONObject -> (value.string("text") ?: (value.opt("content") as? String))?.takeIf { it.isNotBlank() }
    else -> null
}

/** Queue rows require structured origin.kind=orca; displayText, persisted orca body and safe chat text only. */
internal fun orcaQueueSource(origin: JSONObject, persisted: Any?, chatContent: Any?): OrcaQueueInfo? {
    if (origin.string("kind") != "orca") return null
    val record = parseRecord(persisted)
    val recordSource = when (record?.opt("orcaSource")) {
        "worker" -> "worker"
        "lead" -> "lead"
        else -> null
    }
    val senderLabel = origin.string("senderLabel")?.trim()?.takeIf { it.isNotEmpty() }
    val role = recordSource ?: (if (senderLabel?.equals("lead", ignoreCase = true) == true) "lead" else "worker")
    val senderSessionId = sessionIdFrom(origin, record)
    val displayText = origin.opt("displayText") as? String
    val persistedBody = if (recordSource != null) record?.opt("content") as? String else null
    var body = listOf(displayText, persistedBody, safeChatText(chatContent))
        .firstOrNull { it != null && it.isNotBlank() }.orEmpty()
    val header = readBridgeHeader(body, role, senderSessionId)
    if (header != null) body = header.body
    val author = authorFor(role, senderLabel, header?.name, batchFrom(origin), listOf(senderSessionId))
    val text = body.takeIf { it.isNotBlank() } ?: tr(R.string.orca_message_empty)
    return OrcaQueueInfo(author, senderSessionId, text)
}

private fun workerMemberBase(member: WorkerMember): String {
    val role = member.role.trim()
    return when (role) {
        "developer" -> tr(R.string.worker_role_developer)
        "reviewer" -> tr(R.string.worker_role_reviewer)
        "tester" -> tr(R.string.worker_role_tester)
        else -> role.ifBlank { member.label.trim().ifBlank { tr(R.string.orca_sender_worker) } }
    }
}

private fun workerMemberNames(workers: List<WorkerMember>): Map<WorkerMember, String> {
    val bases = workers.associateWith(::workerMemberBase)
    val groups = workers.groupBy { bases.getValue(it) }
    return workers.associateWith { member ->
        val base = bases.getValue(member)
        val peers = groups.getValue(base)
        if (peers.size <= 1) return@associateWith base
        val label = member.label.trim()
        val unique = label.isNotEmpty() && label != base && peers.count { it.label.trim() == label } == 1
        if (unique) "$base #$label" else base
    }
}

private fun workerIdentity(member: WorkerMember): String? = when (val target = member.target) {
    is WorkerTarget.Local -> target.sessionId.takeIf { it.isNotBlank() }
    is WorkerTarget.Remote -> if (target.deviceId.isNotBlank() && target.remoteSessionId.isNotBlank())
        "${target.deviceId}::${target.remoteSessionId}" else null
    is WorkerTarget.Unavailable -> null
}

private fun uniqueWorkerNames(workers: List<WorkerMember>): Map<String, String> {
    if (workers.isEmpty()) return emptyMap()
    val names = workerMemberNames(workers)
    return workers.mapNotNull { member -> workerIdentity(member)?.let { it to member } }
        .groupBy({ it.first }, { it.second })
        .mapNotNull { (id, matches) ->
            val member = matches.singleOrNull() ?: return@mapNotNull null
            id to names.getValue(member)
        }.toMap()
}

/** Fill unnamed Worker rows from the current Lead's verified member table, only on a unique match. */
internal fun resolveOrcaSenders(messages: List<Message>, workers: List<WorkerMember>): List<Message> {
    if (messages.isEmpty() || workers.isEmpty()) return messages
    val names = uniqueWorkerNames(workers)
    if (names.isEmpty()) return messages
    val generic = tr(R.string.orca_sender_worker)
    var changed = false
    val mapped = messages.map { message ->
        if (message.role != "worker" || message.author != generic) {
            message
        } else {
            val name = message.orcaSenderSessionId?.let(names::get)
            if (name == null) message else {
                changed = true
                message.copy(author = tr(R.string.orca_sender_worker_named, name))
            }
        }
    }
    return if (changed) mapped else messages
}

/** Resolve an unnamed queued collaborative message for display only; never write back to the item. */
internal fun QueuedInput.displayAuthor(workers: List<WorkerMember>): String? {
    val author = orcaAuthor ?: return null
    if (author != tr(R.string.orca_sender_worker)) return author
    val senderId = orcaSenderSessionId ?: return author
    val name = uniqueWorkerNames(workers)[senderId] ?: return author
    return tr(R.string.orca_sender_worker_named, name)
}
