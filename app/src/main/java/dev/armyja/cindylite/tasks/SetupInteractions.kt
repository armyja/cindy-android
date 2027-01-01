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
import java.security.MessageDigest

internal enum class SetupDecision { CANCEL, SKIP, STAY }

internal class SetupIssue(message: String) : IOException(message)

private fun staleSetup(): Nothing = throw SetupIssue(tr(R.string.setup_api_stale))
private val deadlines = setOf("expiresAt", "expiresAtMs", "deadlineAt", "deadlineAtMs", "timeoutDeadlineAt")
private val scopeFields = deadlines + setOf(
    "requestId", "sessionId", "deviceId", "agentDeviceId", "targetDeviceId", "sourceDeviceId", "persistId", "status"
)
private val commonFields = scopeFields + setOf("kind", "revision", "terminal")
private val pluginFields = commonFields + setOf("ghost", "steps", "intro", "remoteOauth", "remoteSecret", "remoteConnection")
private val handoffFields = commonFields + setOf(
    "purpose", "note", "requester", "source", "controls", "phase", "stepNumber", "finishingUntil", "remoteInput", "liveView"
)
private val fieldKeys = setOf("id", "label", "kind", "contentType", "placeholder", "multiline")
private val sourceKeys = setOf("app", "window", "origin")

private fun String.setupId() = length in 1..512 &&
    none { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT } &&
    this !in setOf("__proto__", "prototype", "constructor")

private fun JSONObject.only(allowed: Set<String>) = keys().asSequence().all { it in allowed }

private fun JSONObject.fingerprint() = MessageDigest.getInstance("SHA-256").digest(toString().toByteArray())

private fun JSONObject.revision(): Long? {
    val value = opt("revision") as? Number ?: return null
    return value.toLong().takeIf { it in 0L..9007199254740991L && it.toDouble() == value.toDouble() }
}

// No submitting values, taking control or marking the handoff successful. The encrypted
// desktop input flow, account verification, terminal commands and claimed forms stay read-only.
private fun JSONObject.plainHandoff(): Boolean {
    if (!only(handoffFields) || string("purpose") == null) return false
    val source = optJSONObject("source") ?: return false
    if (!source.only(sourceKeys) || source.string("app") == null) return false
    val controls = optJSONArray("controls") ?: return false
    if (controls.length() > 40) return false
    for (i in 0 until controls.length()) {
        val field = controls.optJSONObject(i) ?: return false
        if (!field.only(fieldKeys) || field.opt("kind") != "text" || field.string("id") == null ||
            field.string("contentType") !in setOf("text", "search", "number")) return false
    }
    return true
}

private class SetupEntry(val card: SetupInfo, val revision: Long, val fingerprint: ByteArray)

/** Bound to a single live task on one computer. Only store a projection and a comparison
 * digest between reads. The original form, plugin actions and targets never become a payload. */
internal class SetupInteractions(
    private val rpc: TaskRpc,
    private val deviceId: String?,
    private val current: () -> Boolean
) {
    private val write = Mutex()
    private var session: String? = null
    private var pending = emptyMap<String, SetupEntry>()
    private val retired = hashSetOf<String>()
    private val sent = mutableMapOf<String, Long>()

    @Synchronized
    fun invalidate(requestId: String? = null) {
        if (requestId.isNullOrBlank()) pending = emptyMap() else {
            pending = pending - requestId
            retired.add(requestId)
        }
    }

    @Synchronized
    fun snapshot(sessionId: String, items: JSONArray): List<SetupInfo> {
        if (!current() || !sessionId.setupId() || session != null && session != sessionId) {
            invalidate()
            return emptyList()
        }
        session = sessionId
        val cards = setupInfos(sessionId, items)
        val rows = items.objects().associateBy { it.optJSONObject("request")?.string("requestId") }
        val next = mutableMapOf<String, SetupEntry>()
        val result = cards.mapNotNull { card ->
            val id = card.requestId
            val row = rows[id] ?: return@mapNotNull null
            val request = row.optJSONObject("request") ?: return@mapNotNull null
            if (id in retired || !id.setupId() || !inScope(card, row) || !inScope(card, request)) return@mapNotNull null
            val entry = parse(card, row) ?: return@mapNotNull card
            if (entry.revision <= (sent[id] ?: -1L)) return@mapNotNull card
            val live = pending[id]?.takeIf { it.fingerprint.contentEquals(entry.fingerprint) } ?: entry
            next[id] = live
            live.card
        }
        pending = next
        return result
    }

    private fun inScope(card: SetupInfo, row: JSONObject): Boolean =
        (!row.has("sessionId") || row.opt("sessionId") == card.sessionId) &&
            (!row.has("requestId") || row.opt("requestId") == card.requestId) &&
            listOf("deviceId", "agentDeviceId", "targetDeviceId", "sourceDeviceId").all {
                !row.has(it) || deviceId != null && row.opt(it) == deviceId
            }

    private fun parse(card: SetupInfo, row: JSONObject): SetupEntry? {
        if (deviceId == null || !deviceId.setupId() || deviceId.length > 128 ||
            deviceId.startsWith("[") || deviceId.startsWith("share:") || !row.only(scopeFields + "request")) return null
        val request = row.optJSONObject("request") ?: return null
        val revision = request.revision() ?: return null
        var expires: Long? = null
        for (obj in listOf(row, request)) {
            if (obj.has("status") && obj.opt("status") != "pending" ||
                obj.has("terminal") && obj.opt("terminal") != false) return null
            for (key in deadlines) if (obj.has(key)) {
                val at = obj.millis(key) ?: return null
                expires = minOf(expires ?: at, at)
            }
        }
        val decision = when (card.kind) {
            "plugin_setup" -> {
                if (!request.only(pluginFields) || card.name == null || request.optJSONObject("ghost")?.string("id") == null ||
                    card.steps.none { it.phase !in setOf(SetupPhase.DONE, SetupPhase.CANCELLED) } ||
                    card.steps.any { it.phase == SetupPhase.UNKNOWN }) return null
                SetupDecision.CANCEL
            }
            "input_handoff" -> {
                if (!request.plainHandoff() || card.stepNumber == null) return null
                when (card.phase) {
                    SetupPhase.FINISHING -> {
                        val until = (request.opt("finishingUntil") as? Number)?.toLong() ?: return null
                        expires = minOf(expires ?: until, until)
                        SetupDecision.STAY
                    }
                    SetupPhase.READING, SetupPhase.PENDING, SetupPhase.WORKING ->
                        if (!request.has("finishingUntil")) SetupDecision.SKIP else return null
                    else -> return null
                }
            }
            else -> return null
        }
        if (expires != null && expires <= System.currentTimeMillis()) return null
        val live = card.copy(decisions = listOf(decision), expiresAt = expires, origin = Any())
        return SetupEntry(live, revision, row.fingerprint())
    }

    @Synchronized
    private fun checked(card: SetupInfo, action: SetupDecision): SetupEntry {
        if (!current() || session != card.sessionId || card.expiresAt?.let { it <= System.currentTimeMillis() } == true)
            staleSetup()
        return pending[card.requestId]?.takeIf { it.card === card && action in it.card.decisions } ?: staleSetup()
    }

    suspend fun decide(request: SetupInfo, action: SetupDecision): Unit = write.withLock {
        currentCoroutineContext().ensureActive()
        val selected = checked(request, action)
        val id = request.requestId
        val live = rpc.invoke("maker:get-pending-interactions", JSONArray().put(request.sessionId)) as? JSONArray
        currentCoroutineContext().ensureActive()
        val row = live?.objects()?.singleOrNull { it.optJSONObject("request")?.string("requestId") == id }
        val fingerprint = row?.fingerprint()
        synchronized(this) {
            checked(request, action)
            pending = pending - id
            if (fingerprint == null || !selected.fingerprint.contentEquals(fingerprint)) staleSetup()
            // A lost reply must not cause duplicate sends. A newer revision of the same
            // handoff can still be actionable, e.g. returning to ready after stay.
            sent[id] = selected.revision
        }
        val decision = JSONObject().put("kind", request.kind)
            .put("action", if (action == SetupDecision.STAY) "stay" else "cancel")
            .put("expectedRevision", selected.revision)
        currentCoroutineContext().ensureActive()
        if (!current()) staleSetup()
        val result = rpc.invoke("maker:resolve-interaction", JSONArray().put(id).put(decision)) as? JSONObject
        currentCoroutineContext().ensureActive()
        if (!current()) staleSetup()
        if (result?.opt("accepted") == false) throw SetupIssue(tr(R.string.setup_api_rejected))
        if (result == null || result.opt("accepted") != true || !inScope(request, result) ||
            !result.isNull("error") || result.has("ok") && result.opt("ok") != true)
            throw SetupIssue(tr(R.string.setup_api_unconfirmed))
    }
}
