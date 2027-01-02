package dev.armyja.cindylite.tasks

import androidx.annotation.StringRes
import dev.armyja.cindylite.R
import dev.armyja.cindylite.agentnet.enrollmentRevoked
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** A Worker preview failure that is safe to show directly in the UI. */
class WorkerIssue(@StringRes val reason: Int) : IOException(tr(reason))

internal fun Exception.invalidatesWorkerHistory(): Boolean =
    this is LoginRequired || enrollmentRevoked() || (this is LinkError && code in revokedCodes) ||
        (this is WorkerIssue && reason != R.string.worker_load_error)

private fun workerReadFailure(error: Exception): Nothing {
    if (error.invalidatesWorkerHistory()) throw error
    throw WorkerIssue(R.string.worker_load_error)
}

/** How a verified team member relates to the Lead's computer and the open Worker preview. */
sealed interface WorkerTarget {
    data class Local(val sessionId: String) : WorkerTarget
    data class Remote(val deviceId: String, val remoteSessionId: String) : WorkerTarget
    data class Unavailable(@StringRes val reason: Int) : WorkerTarget
}

data class WorkerMember(
    val id: String,
    val sessionId: String,
    val role: String,
    val label: String,
    val status: String,
    val agent: String,
    val model: String?,
    val title: String?,
    val deviceId: String?,
    val remoteSessionId: String?,
    val deviceName: String?,
    val target: WorkerTarget
)

data class VerifiedWorker(val member: WorkerMember, val task: Task)

/**
 * Read-only Worker discovery and association checks. Writes always stay in TeamApi and require
 * an explicit Lead task; a Worker is never a task source or a task-link target.
 */
class WorkerApi(private val leadRpc: TaskRpc) {
    private fun args(value: String) = JSONArray().put(value)

    private suspend fun list(leadSessionId: String): JSONArray = try {
        currentCoroutineContext().ensureActive()
        leadRpc.invoke("local-db:orca-workflows:list-workers-by-lead", args(leadSessionId)) as? JSONArray
            ?: throw WorkerIssue(R.string.worker_load_error)
    } catch (e: CancellationException) {
        throw e
    } catch (e: WorkerIssue) {
        throw e
    } catch (e: Exception) {
        workerReadFailure(e)
    }

    private fun invalid(): Nothing = throw WorkerIssue(R.string.worker_changed)

    private fun JSONObject.retired(): Boolean {
        if (!isNull("archivedAt") || !isNull("hiddenAt") || !isNull("deletedAt")) return true
        if (optBoolean("archived") || optBoolean("hidden")) return true
        return string("status") in setOf("archived", "hidden", "deleted")
    }

    suspend fun members(leadSessionId: String): List<WorkerMember> {
        val rows = list(leadSessionId)
        val ids = HashSet<String>()
        val sessions = HashSet<String>()
        val result = ArrayList<WorkerMember>(rows.length())
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: invalid()
            val id = row.string("id") ?: invalid()
            val sessionId = row.string("sessionId") ?: invalid()
            val session = row.optJSONObject("session")
            if (id == leadSessionId || sessionId == leadSessionId || session?.string("id") == leadSessionId ||
                row.string("orcaRole") == "lead" || session?.string("orcaRole") == "lead") continue
            if (row.retired() || session?.retired() == true) continue
            if (!ids.add(id) || !sessions.add(sessionId)) invalid()
            row.string("leadSessionId")?.let { if (it != leadSessionId) invalid() }
            session?.string("id")?.let { if (it != sessionId) invalid() }
            session?.string("orcaLeadSessionId")?.let { if (it != leadSessionId) invalid() }
            val model = row.optJSONObject("modelIdentity") ?: session
            val execution = row.optJSONObject("executionDevice")
            val executionId = row.string("executionDeviceId")
            val deviceId = execution?.string("deviceId") ?: executionId
            if (execution?.string("deviceId") != null && executionId != null &&
                execution.string("deviceId") != executionId) invalid()
            val remoteSession = execution?.string("remoteSessionId")
            // agentDeviceId is the model execution placement, not the session execution device.
            // Official clients only treat executionDevice (or the explicit execution-pc fields) as remote.
            val remote = execution != null || executionId != null || session?.string("remoteHostId") != null
            val target = when {
                !remote -> WorkerTarget.Local(sessionId)
                deviceId == null -> WorkerTarget.Unavailable(R.string.worker_unavailable_remote_device)
                remoteSession == null -> WorkerTarget.Unavailable(R.string.worker_unavailable_remote_session)
                else -> WorkerTarget.Remote(deviceId, remoteSession)
            }
            val agent = when (val kind = model?.string("agentKind")) {
                "cc" -> "claude-code"
                null -> ""
                else -> kind
            }
            result += WorkerMember(
                id = id,
                sessionId = sessionId,
                role = row.string("role") ?: "developer",
                label = row.string("label").orEmpty(),
                status = row.string("status") ?: "idle",
                agent = agent,
                model = model?.string("model"),
                title = session?.string("title"),
                deviceId = deviceId,
                remoteSessionId = remoteSession,
                deviceName = execution?.string("deviceName"),
                target = target
            )
        }
        return result
    }

    /**
     * Re-read the realtime member table and prove the target session still belongs to this Lead
     * before any message history is requested. A remote member is read only through the
     * executionDevice.deviceId + remoteSessionId pair; it never falls back to a local session id.
     */
    private suspend fun teamLeadForWorker(workerSessionId: String): String {
        val team = try {
            currentCoroutineContext().ensureActive()
            leadRpc.invoke("local-db:orca-workflows:get-by-worker-session", args(workerSessionId)) as? JSONObject
                ?: throw WorkerIssue(R.string.worker_unsupported)
        } catch (e: CancellationException) {
            throw e
        } catch (e: WorkerIssue) {
            throw e
        } catch (e: Exception) {
            workerReadFailure(e)
        }
        return (team.opt("leadSessionId") as? String)?.takeIf { it.isNotBlank() }
            ?: throw WorkerIssue(R.string.worker_unsupported)
    }

    suspend fun verify(
        leadSessionId: String, leadDeviceId: String, expected: WorkerMember, targetRpc: TaskRpc
    ): VerifiedWorker {
        if (leadDeviceId.isBlank()) throw WorkerIssue(R.string.worker_unsupported)
        val latest = members(leadSessionId)
        val member = latest.singleOrNull { it.id == expected.id && it.sessionId == expected.sessionId }
            ?: throw WorkerIssue(R.string.worker_missing)
        if (member.target != expected.target) throw WorkerIssue(R.string.worker_changed)
        val targetId = when (val target = member.target) {
            is WorkerTarget.Local -> target.sessionId
            is WorkerTarget.Remote -> target.remoteSessionId
            is WorkerTarget.Unavailable -> throw WorkerIssue(target.reason)
        }
        val row = try {
            currentCoroutineContext().ensureActive()
            targetRpc.invoke("local-db:sessions:get", args(targetId)) as? JSONObject
                ?: throw WorkerIssue(R.string.worker_changed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: WorkerIssue) {
            throw e
        } catch (e: Exception) {
            workerReadFailure(e)
        }
        if (row.string("id") != targetId) throw WorkerIssue(R.string.worker_changed)
        if (row.string("status") != "active") throw WorkerIssue(R.string.worker_changed)
        val role = row.string("orcaRole")
        val rowLead = row.string("orcaLeadSessionId")
        val remoteLead = row.optJSONObject("orcaRemoteLead")
        if (member.target is WorkerTarget.Local) {
            // A mislabelled remote or SSH session must never be read from the local database.
            // agentDeviceId is only the model execution placement and stays a local session.
            if (row.string("remoteHostId") != null || !row.isNull("orcaRemoteLead"))
                throw WorkerIssue(R.string.worker_changed)
            // Missing orcaRole and orcaLeadSessionId together is valid for an active local Worker
            // when the fresh member table + official team lookup + session/host checks agree.
            if (role == null && rowLead != null) throw WorkerIssue(R.string.worker_changed)
            if (role != null && role != "worker") throw WorkerIssue(R.string.worker_changed)
            if (rowLead != null && rowLead != leadSessionId) throw WorkerIssue(R.string.worker_changed)
            val hosts = listOfNotNull(row.string("deviceLinkDeviceId"), row.string("canonicalDeviceId"))
            if (hosts.isNotEmpty() && leadDeviceId !in hosts) throw WorkerIssue(R.string.worker_wrong_host)
            val linkedLead = if (rowLead != null) rowLead else {
                val teamLead = teamLeadForWorker(targetId)
                if (teamLead != leadSessionId) throw WorkerIssue(R.string.worker_wrong_host)
                teamLead
            }
            if (linkedLead != leadSessionId) throw WorkerIssue(R.string.worker_changed)
        } else {
            if (remoteLead == null) {
                if ((role == null || role == "worker") && rowLead == null)
                    throw WorkerIssue(R.string.worker_unsupported)
                throw WorkerIssue(R.string.worker_changed)
            }
            if (!remoteLead.isNull("releasedAt")) throw WorkerIssue(R.string.worker_changed)
            if (remoteLead.string("leadSessionId") != leadSessionId ||
                remoteLead.string("leadDeviceId") != leadDeviceId) throw WorkerIssue(R.string.worker_wrong_host)
            if (role != null && role != "worker") throw WorkerIssue(R.string.worker_changed)
            if (rowLead != null && rowLead != leadSessionId) throw WorkerIssue(R.string.worker_wrong_host)
        }
        val task = row.task()
        return VerifiedWorker(member, task)
    }
}

/** Tracks which Worker preview token owns the current read; stale responses must be dropped. */
internal class WorkerPreviewTracker {
    var generation = 0L
        private set
    var leadSessionId: String? = null
        private set
    var worker: WorkerMember? = null
        private set

    fun open(leadSessionId: String, worker: WorkerMember): Long {
        generation++
        this.leadSessionId = leadSessionId
        this.worker = worker
        return generation
    }

    fun invalidate(): Long {
        generation++
        return generation
    }

    fun close(): Long {
        generation++
        leadSessionId = null
        worker = null
        return generation
    }

    fun current(token: Long, leadSessionId: String, workerId: String, workerSessionId: String): Boolean =
        token == generation && this.leadSessionId == leadSessionId &&
            worker?.id == workerId && worker?.sessionId == workerSessionId

    fun sameMember(latest: List<WorkerMember>, workerId: String, workerSessionId: String, target: WorkerTarget): WorkerMember? {
        val candidate = latest.singleOrNull { it.id == workerId && it.sessionId == workerSessionId }
            ?: return null
        return candidate.takeIf { it.target == target }
    }
}

internal const val WORKER_POLL_INTERVAL_MS = 12_000L

/** Polling is only a fallback for a visible, foreground, running Worker without an event subscription. */
internal fun workerPollInterval(visible: Boolean, foreground: Boolean, running: Boolean, subscribed: Boolean): Long? =
    if (visible && foreground && running && !subscribed) WORKER_POLL_INTERVAL_MS else null

/** Worker preview UI state. Lead messages, draft, attachments, queue and subscription remain separate. */
data class WorkerPreview(
    val token: Long,
    val leadSessionId: String,
    val worker: WorkerMember,
    val target: WorkerTarget,
    val title: String,
    val messages: List<Message> = emptyList(),
    val live: String = "",
    val liveId: String? = null,
    val loading: Boolean = true,
    val historyBusy: Boolean = false,
    val hasOlder: Boolean = false,
    val cursor: String? = null,
    val issue: String? = null,
    val running: Boolean = false,
    val connected: Boolean = true,
    val suspended: Boolean = false,
    val subscribed: Boolean = false,
    val executionModel: String? = null,
    val executionEffort: String? = null,
    val executionProvider: String? = null,
    val failedBefore: String? = null,
    // Text-only fallback is never part of the authoritative page or cursor.
    val failurePreview: List<Message> = emptyList()
)
