package dev.armyja.cindylite

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.VerifiedWorker
import dev.armyja.cindylite.tasks.WorkerApi
import dev.armyja.cindylite.tasks.WorkerIssue
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerPreview
import dev.armyja.cindylite.tasks.WorkerTarget
import dev.armyja.cindylite.tasks.executionSessionId
import dev.armyja.cindylite.tasks.millis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owns the one QuestionState for the currently verified Worker preview. It is isolated from the
 * Lead's own QuestionState and only talks to the Worker execution endpoint for interaction reads,
 * decisions, and the narrow verification reads required by WorkerApi.verify before a write.
 */
internal class WorkerInteractions(private val scope: CoroutineScope) {
    private data class BindInfo(
        val token: Long,
        val leadSessionId: String,
        val worker: WorkerMember,
        val target: WorkerTarget,
        val executionSessionId: String,
        val owner: String,
        val leadDeviceId: String,
        val deviceId: String,
        val leadRpc: TaskRpc,
        val targetRpc: TaskRpc
    )

    private class Binding(
        val generation: Long,
        val info: BindInfo,
        var guard: () -> String?,
        val job: Job,
        val scope: CoroutineScope
    ) {
        var state: QuestionState? = null
        var pendingSnapshot: JSONArray? = null
        var eventEpoch: Long = 0
    }

    private var stateValue by mutableStateOf<QuestionState?>(null)
    val state: QuestionState? get() = stateValue

    private var generation = 0L
    private var active: Binding? = null

    private fun validDeviceId(value: String): Boolean =
        value.isNotBlank() && value.length <= 128 &&
            value.none { it.isWhitespace() || it.isISOControl() } &&
            !value.startsWith("share:") && !value.startsWith("[") &&
            value !in setOf("__proto__", "prototype", "constructor")

    private fun bindInfo(
        preview: WorkerPreview,
        owner: String,
        leadDeviceId: String,
        leadRpc: TaskRpc,
        targetRpc: TaskRpc
    ): BindInfo? {
        if (!scope.isActive) return null
        if (!preview.connected || preview.suspended || preview.issue != null) return null
        if (owner.isBlank() || leadDeviceId.isBlank() || preview.leadSessionId.isBlank()) return null
        val worker = preview.worker
        if (worker.id.isBlank() || worker.sessionId.isBlank()) return null
        if (worker.target != preview.target) return null
        val target = preview.target
        val executionId = target.executionSessionId()?.takeIf { it.isNotBlank() } ?: return null
        if (executionId == preview.leadSessionId || worker.sessionId == preview.leadSessionId ||
            worker.id == preview.leadSessionId) return null
        val deviceId = when (target) {
            is WorkerTarget.Local -> {
                if (targetRpc !== leadRpc || !validDeviceId(leadDeviceId)) return null
                leadDeviceId
            }
            is WorkerTarget.Remote -> {
                if (targetRpc === leadRpc) return null
                if (!validDeviceId(target.deviceId) || target.deviceId == "local" ||
                    target.deviceId == leadDeviceId) return null
                target.deviceId
            }
            is WorkerTarget.Unavailable -> return null
        }
        return BindInfo(
            token = preview.token,
            leadSessionId = preview.leadSessionId,
            worker = worker,
            target = target,
            executionSessionId = executionId,
            owner = owner,
            leadDeviceId = leadDeviceId,
            deviceId = deviceId,
            leadRpc = leadRpc,
            targetRpc = targetRpc
        )
    }

    private fun sameBinding(binding: Binding, info: BindInfo): Boolean {
        val current = binding.info
        return current.token == info.token && current.leadSessionId == info.leadSessionId &&
            current.worker.id == info.worker.id && current.worker.sessionId == info.worker.sessionId &&
            current.target == info.target && current.executionSessionId == info.executionSessionId &&
            current.owner == info.owner && current.leadDeviceId == info.leadDeviceId &&
            current.deviceId == info.deviceId && current.leadRpc === info.leadRpc &&
            current.targetRpc === info.targetRpc
    }

    private fun endpointValid(info: BindInfo): Boolean = when (info.target) {
        is WorkerTarget.Local -> info.targetRpc === info.leadRpc
        is WorkerTarget.Remote -> info.targetRpc !== info.leadRpc
        is WorkerTarget.Unavailable -> false
    }

    private fun isUsable(binding: Binding): Boolean {
        if (active !== binding) return false
        if (!binding.job.isActive || !binding.scope.isActive) return false
        if (!endpointValid(binding.info)) return false
        return binding.guard() == null
    }

    private fun requireUsable(binding: Binding) {
        if (!isUsable(binding)) {
            revokeIfActive(binding)
            throw WorkerIssue(R.string.worker_changed)
        }
    }

    private fun revokeIfActive(binding: Binding) {
        if (active !== binding) return
        active = null
        generation++
        stateValue = null
        val questionState = binding.state
        binding.state = null
        questionState?.close()
        binding.job.cancel()
    }

    fun bind(
        preview: WorkerPreview,
        owner: String,
        leadDeviceId: String,
        leadRpc: TaskRpc,
        targetRpc: TaskRpc,
        guard: () -> String?
    ) {
        val info = bindInfo(preview, owner, leadDeviceId, leadRpc, targetRpc)
        val current = active
        if (info != null && current != null && sameBinding(current, info)) {
            current.guard = guard
            if (!isUsable(current)) revokeIfActive(current)
            return
        }
        if (current != null) close()
        if (info == null) return
        if (guard() != null) return
        val parent = scope.coroutineContext[Job]
        val bindingJob = SupervisorJob(parent)
        val bindingScope = CoroutineScope(scope.coroutineContext + bindingJob)
        if (!bindingScope.isActive) {
            bindingJob.cancel()
            return
        }
        val binding = Binding(++generation, info, guard, bindingJob, bindingScope)
        val currentCheck: () -> Boolean = {
            if (isUsable(binding)) true else {
                revokeIfActive(binding)
                false
            }
        }
        val questionState = QuestionState(
            scope = bindingScope,
            id = info.executionSessionId,
            rpc = scopedRpc(binding),
            deviceId = info.deviceId,
            current = currentCheck
        )
        binding.state = questionState
        active = binding
        stateValue = questionState
        bindingJob.invokeOnCompletion {
            if (active === binding) {
                active = null
                generation++
                stateValue = null
                val closed = binding.state
                binding.state = null
                closed?.close()
            }
        }
        questionState.refresh()
    }

    fun close() {
        val binding = active
        if (binding != null) revokeIfActive(binding)
        else {
            generation++
            stateValue = null
        }
    }

    private fun scopedRpc(binding: Binding): TaskRpc = TaskRpc { channel, args ->
        currentCoroutineContext().ensureActive()
        requireUsable(binding)
        val info = binding.info
        when (channel) {
            "maker:get-pending-interactions" -> {
                val session = args.opt(0) as? String
                if (args.length() != 1 || session != info.executionSessionId) {
                    throw WorkerIssue(R.string.worker_changed)
                }
                binding.pendingSnapshot = null
                val result = try {
                    readPending(binding)
                } catch (error: Exception) {
                    binding.pendingSnapshot = null
                    throw error
                }
                currentCoroutineContext().ensureActive()
                requireUsable(binding)
                binding.pendingSnapshot = JSONArray(result.toString())
                result
            }
            "maker:resolve-interaction" -> {
                if (args.length() != 2) throw WorkerIssue(R.string.worker_changed)
                val requestId = args.opt(0) as? String
                if (requestId.isNullOrBlank() || requestId.length > 512 ||
                    requestId.any { it.isWhitespace() || it.isISOControl() }) {
                    throw WorkerIssue(R.string.worker_changed)
                }
                val decision = args.optJSONObject(1) ?: throw WorkerIssue(R.string.worker_changed)
                if (decision.opt("kind") !is String) throw WorkerIssue(R.string.worker_changed)
                currentCoroutineContext().ensureActive()
                requireUsable(binding)
                val baseline = binding.pendingSnapshot?.let { JSONArray(it.toString()) }
                    ?: throw WorkerIssue(R.string.worker_changed)
                val eventEpoch = binding.eventEpoch
                val verified = try {
                    verifyBinding(binding)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    requireUsable(binding)
                    if (error !is WorkerIssue || error.reason != R.string.worker_load_error) {
                        revokeIfActive(binding)
                    }
                    throw error
                }
                currentCoroutineContext().ensureActive()
                requireUsable(binding)
                if (!verifiedMatches(binding, verified)) {
                    revokeIfActive(binding)
                    throw WorkerIssue(R.string.worker_changed)
                }
                // WorkerApi.verify suspends several times. Re-read the authoritative pending
                // list immediately before the write: withdrawn, expired or same-ID changed
                // requests must not be decided using the earlier snapshot.
                val fresh = readPending(binding)
                currentCoroutineContext().ensureActive()
                requireUsable(binding)
                if (binding.eventEpoch != eventEpoch ||
                    !pendingStillAuthoritative(binding, baseline, fresh, requestId)) {
                    throw WorkerIssue(R.string.worker_changed)
                }
                requireUsable(binding)
                val receipt = info.targetRpc.invoke(channel, JSONArray(args.toString()))
                currentCoroutineContext().ensureActive()
                requireUsable(binding)
                receipt
            }
            else -> throw WorkerIssue(R.string.worker_changed)
        }
    }

    private suspend fun readPending(binding: Binding): JSONArray {
        val info = binding.info
        currentCoroutineContext().ensureActive()
        requireUsable(binding)
        val result = info.targetRpc.invoke(
            "maker:get-pending-interactions", JSONArray().put(info.executionSessionId)
        )
        currentCoroutineContext().ensureActive()
        requireUsable(binding)
        return result as? JSONArray ?: throw WorkerIssue(R.string.worker_changed)
    }

    private fun pendingRow(items: JSONArray, requestId: String): JSONObject? {
        var found: JSONObject? = null
        for (index in 0 until items.length()) {
            val row = items.optJSONObject(index) ?: continue
            val request = row.optJSONObject("request") ?: continue
            if ((request.opt("requestId") as? String) != requestId) continue
            if (found != null) return null
            found = row
        }
        return found
    }

    private fun pendingInScope(binding: Binding, row: JSONObject, requestId: String): Boolean {
        val info = binding.info
        if (row.has("sessionId") && row.opt("sessionId") != info.executionSessionId) return false
        if (row.has("requestId") && row.opt("requestId") != requestId) return false
        for (key in pendingScopeDeviceFields) {
            if (!row.isNull(key) && row.opt(key) != info.deviceId) return false
        }
        return true
    }

    private fun pendingRowLive(binding: Binding, row: JSONObject, requestId: String): Boolean {
        val request = row.optJSONObject("request") ?: return false
        if ((request.opt("requestId") as? String) != requestId) return false
        val metadata = request.optJSONObject("metadata")
        if (request.has("metadata") && !request.isNull("metadata") && metadata == null) return false
        val now = System.currentTimeMillis()
        for (part in listOfNotNull(row, request, metadata)) {
            if (!pendingInScope(binding, part, requestId)) return false
            if (part.has("status") && part.opt("status") != "pending") return false
            for (field in pendingEndedFields) {
                if (!part.isNull(field) && part.opt(field) != false) return false
            }
            if (!part.isNull("withdrawalReason") || !part.isNull("decision") ||
                !part.isNull("resolvedAt") || !part.isNull("dismissedAt")) return false
            for (field in pendingDeadlineFields) {
                if (part.isNull(field)) continue
                val at = part.millis(field) ?: return false
                if (at <= now) return false
            }
        }
        return true
    }

    private fun sameJson(left: Any?, right: Any?): Boolean {
        val a = if (left === JSONObject.NULL) null else left
        val b = if (right === JSONObject.NULL) null else right
        if (a == null || b == null) return a == null && b == null
        if (a is JSONObject && b is JSONObject) {
            if (a.length() != b.length()) return false
            val keys = a.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!b.has(key) || !sameJson(a.opt(key), b.opt(key))) return false
            }
            return true
        }
        if (a is JSONArray && b is JSONArray) {
            if (a.length() != b.length()) return false
            for (index in 0 until a.length()) {
                if (!sameJson(a.opt(index), b.opt(index))) return false
            }
            return true
        }
        if (a is Number && b is Number) {
            val x = a.toDouble()
            val y = b.toDouble()
            return x.isFinite() && y.isFinite() && x == y
        }
        return a == b
    }

    private fun pendingStillAuthoritative(
        binding: Binding,
        baseline: JSONArray,
        fresh: JSONArray,
        requestId: String
    ): Boolean {
        val before = pendingRow(baseline, requestId) ?: return false
        val after = pendingRow(fresh, requestId) ?: return false
        if (!sameJson(before, after)) return false
        return pendingRowLive(binding, after, requestId)
    }

    private fun verifiedMatches(binding: Binding, verified: VerifiedWorker): Boolean {
        val info = binding.info
        val member = verified.member
        val task = verified.task
        return member.id == info.worker.id && member.sessionId == info.worker.sessionId &&
            member.target == info.target && member.target.executionSessionId() == info.executionSessionId &&
            task.id == info.executionSessionId && !task.archived
    }

    /** Narrow verification RPCs keep the guard check at every WorkerApi.verify suspension point. */
    private suspend fun verifyBinding(binding: Binding): VerifiedWorker {
        val info = binding.info
        val leadVerifyRpc = TaskRpc { channel, args ->
            currentCoroutineContext().ensureActive()
            requireUsable(binding)
            val valid = when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" ->
                    args.length() == 1 && args.opt(0) == info.leadSessionId
                "local-db:orca-workflows:get-by-worker-session" ->
                    args.length() == 1 && args.opt(0) == info.executionSessionId
                else -> false
            }
            if (!valid) throw WorkerIssue(R.string.worker_changed)
            val result = info.leadRpc.invoke(channel, JSONArray(args.toString()))
            currentCoroutineContext().ensureActive()
            requireUsable(binding)
            result
        }
        val targetVerifyRpc = TaskRpc { channel, args ->
            currentCoroutineContext().ensureActive()
            requireUsable(binding)
            if (channel != "local-db:sessions:get" || args.length() != 1 ||
                args.opt(0) != info.executionSessionId) {
                throw WorkerIssue(R.string.worker_changed)
            }
            val result = info.targetRpc.invoke(channel, JSONArray(args.toString()))
            currentCoroutineContext().ensureActive()
            requireUsable(binding)
            result
        }
        return WorkerApi(leadVerifyRpc).verify(
            info.leadSessionId, info.leadDeviceId, info.worker, targetVerifyRpc
        )
    }

    fun onEvent(rpc: TaskRpc, channel: String, payload: Any?) {
        val binding = active ?: return
        if (rpc !== binding.info.targetRpc) return
        if (!isUsable(binding)) {
            revokeIfActive(binding)
            return
        }
        if (binding.state?.onInteractionEvent(channel, payload) == true) {
            binding.eventEpoch++
        }
    }

    private companion object {
        val pendingScopeDeviceFields = listOf(
            "deviceId", "agentDeviceId", "targetDeviceId", "sourceDeviceId", "controllerDeviceId"
        )
        val pendingEndedFields = listOf(
            "expired", "dismissed", "withdrawn", "resolved", "retainedDraft", "migrated",
            "cancelled", "canceled", "handled", "terminal", "disabled"
        )
        val pendingDeadlineFields = listOf(
            "expiresAt", "expiresAtMs", "deadlineAt", "deadlineAtMs", "timeoutDeadlineAt"
        )
    }
}
