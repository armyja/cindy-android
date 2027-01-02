package dev.armyja.cindylite.tasks

import org.json.JSONObject

/** Device-scoped identity prevents workers with the same session ID on another computer from matching. */
internal data class OrcaWorkerKey(val deviceId: String?, val sessionId: String)
internal data class OrcaLeadKey(val deviceId: String?, val sessionId: String)

internal data class OrcaWorkerSnapshot(
    val bindings: Map<OrcaWorkerKey, Set<OrcaLeadKey>> = emptyMap(),
    val running: Set<OrcaWorkerKey> = emptySet(),
    val leadKeysBySessionId: Map<String, Set<OrcaLeadKey>> = emptyMap(),
    val sessions: Set<OrcaWorkerKey> = emptySet()
) {
    val isEmpty: Boolean get() = bindings.isEmpty()

    fun activeLeadKeys(overrides: Map<OrcaWorkerKey, Boolean> = emptyMap()): Set<OrcaLeadKey> = buildSet {
        for ((worker, leads) in bindings) {
            val active = overrides[worker] ?: (worker in running)
            if (active) addAll(leads)
        }
    }

    fun applyTo(tasks: List<Task>, activeLeads: Set<OrcaLeadKey> = activeLeadKeys()): List<Task> =
        tasks.map { task ->
            if (task.orcaRole != "lead" || task.archived) {
                if (task.workerRunning) task.copy(workerRunning = false) else task
            } else {
                val active = leadKeysBySessionId[task.id].orEmpty().any { it in activeLeads }
                if (task.workerRunning == active) task else task.copy(workerRunning = active)
            }
        }
}

private fun deviceId(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

private fun rowDevice(row: JSONObject, hostDeviceId: String?): String? =
    deviceId(row.string("deviceLinkDeviceId")) ?: deviceId(hostDeviceId)

private fun leadKeysForRow(row: JSONObject, hostDeviceId: String?): Set<OrcaLeadKey> {
    val sessionId = row.string("id") ?: return emptySet()
    return buildSet {
        val primary = rowDevice(row, hostDeviceId)
        add(OrcaLeadKey(primary, sessionId))
        val canonical = deviceId(row.string("canonicalDeviceId"))
        if (canonical != null && canonical != primary) add(OrcaLeadKey(canonical, sessionId))
    }
}

/** A raw session row is active only while it is not archived/closed and reports a live turn. */
private fun rowRunning(row: JSONObject): Boolean {
    val status = row.string("status")
    if (status != null && status != "active") return false
    val explicit = row.opt("isTurnRunning") as? Boolean
    if (explicit != null) return explicit
    return try {
        row.task().running
    } catch (_: Exception) {
        false
    }
}

private fun orcaRemoteLead(row: JSONObject): JSONObject? {
    val remote = row.optJSONObject("orcaRemoteLead") ?: return null
    if (remote.string("leadSessionId") == null) return null
    return remote
}

/**
 * Index live worker rows from one task-page snapshot before they are filtered out as visible tasks.
 * Both local workers (`orcaLeadSessionId`) and unreleased remote workers (`orcaRemoteLead`) bind to
 * the Lead on its real device. Archived/released workers are ignored.
 */
internal fun indexOrcaWorkers(rows: List<JSONObject>, hostDeviceId: String? = null): OrcaWorkerSnapshot {
    val bindings = mutableMapOf<OrcaWorkerKey, MutableSet<OrcaLeadKey>>()
    val running = mutableSetOf<OrcaWorkerKey>()
    val leadKeysBySessionId = mutableMapOf<String, MutableSet<OrcaLeadKey>>()
    val sessions = mutableSetOf<OrcaWorkerKey>()
    for (row in rows) {
        val sessionId = row.string("id") ?: continue
        val sessionDevice = rowDevice(row, hostDeviceId)
        sessions += OrcaWorkerKey(sessionDevice, sessionId)
        leadKeysForRow(row, hostDeviceId).let { keys ->
            if (keys.isNotEmpty()) leadKeysBySessionId.getOrPut(sessionId) { mutableSetOf() }.addAll(keys)
        }
        val status = row.string("status")
        if (status != null && status != "active") continue
        val workerDevice = rowDevice(row, hostDeviceId)
        val workerKey = OrcaWorkerKey(workerDevice, sessionId)
        val leads = mutableSetOf<OrcaLeadKey>()
        val remote = orcaRemoteLead(row)
        if (remote != null) {
            val released = remote.has("releasedAt") && !remote.isNull("releasedAt")
            if (released) continue
            val leadId = remote.string("leadSessionId") ?: continue
            val leadDevice = deviceId(remote.string("leadDeviceId"))
            leads.add(OrcaLeadKey(leadDevice, leadId))
        } else {
            val role = row.string("orcaRole")
            val leadId = row.string("orcaLeadSessionId") ?: row.string("leadSessionId")
            if (role == "worker" && leadId != null) {
                leads.add(OrcaLeadKey(workerDevice, leadId))
                val canonical = deviceId(row.string("canonicalDeviceId"))
                if (canonical != null && canonical != workerDevice) {
                    leads.add(OrcaLeadKey(canonical, leadId))
                }
            }
        }
        if (leads.isEmpty()) continue
        bindings.getOrPut(workerKey) { mutableSetOf() }.addAll(leads)
        if (rowRunning(row)) running.add(workerKey)
    }
    return OrcaWorkerSnapshot(
        bindings = bindings.mapValues { it.value.toSet() },
        running = running,
        leadKeysBySessionId = leadKeysBySessionId.mapValues { it.value.toSet() },
        sessions = sessions
    )
}

internal data class OrcaWorkerActivityEvent(val sessionId: String, val running: Boolean)

/**
 * Existing `local-db:sessions:activity` pushes mark a Worker running/idle. A waiting Worker stays
 * active unless the host explicitly reports `isTurnRunning: false`, matching the task activity parser.
 */
internal fun parseOrcaWorkerActivity(payload: Any?): OrcaWorkerActivityEvent? {
    val obj = payload as? JSONObject ?: return null
    val sessionId = obj.string("sessionId") ?: return null
    val phase = obj.string("phase") ?: return null
    val turn = obj.opt("isTurnRunning") as? Boolean
    val running = when (phase) {
        "running" -> true
        "needs-interaction" -> turn ?: true
        "completed", "error", "idle" -> false
        else -> turn ?: return null
    }
    return OrcaWorkerActivityEvent(sessionId, running)
}

internal enum class OrcaWorkerActivityResult { CHANGED, UNCHANGED, NEEDS_SNAPSHOT }

/**
 * Bounded in-memory state for the task list. Snapshots replace one computer's worker table;
 * activity pushes only override a worker indexed on that same computer. Pushes received
 * before the first snapshot (or before a newly created worker appears) are kept for a bounded
 * time and applied to the next snapshot only when they are newer than that read began.
 * The tracker is cleared on account/scope changes so IDs never mix between accounts/devices.
 */
internal class OrcaWorkerActivityStore {
    private class DeviceState(
        var snapshot: OrcaWorkerSnapshot? = null,
        val overrides: MutableMap<OrcaWorkerKey, Pair<Boolean, Long>> = mutableMapOf(),
        val pending: MutableMap<String, Pair<Boolean, Long>> = linkedMapOf()
    )

    private val devices = mutableMapOf<String, DeviceState>()

    private fun state(deviceId: String): DeviceState = devices.getOrPut(deviceId) { DeviceState() }

    private fun rememberPending(deviceId: String, sessionId: String, running: Boolean, now: Long) {
        val pending = state(deviceId).pending
        pending.remove(sessionId)
        pending[sessionId] = running to now
        while (pending.size > MAX_PENDING_ACTIVITIES) {
            pending.remove(pending.keys.first())
        }
    }

    fun hasSnapshot(deviceId: String): Boolean = devices[deviceId]?.snapshot != null

    fun clear() {
        devices.clear()
    }

    fun clearDevice(deviceId: String) {
        devices.remove(deviceId)
    }

    fun retainDevices(deviceIds: Set<String>) {
        devices.keys.retainAll(deviceIds)
    }

    /** Replace a device snapshot while preserving only pushes newer than the list read began. */
    fun updateSnapshot(deviceId: String, snapshot: OrcaWorkerSnapshot, startedAt: Long, now: Long) {
        val previous = devices[deviceId]
        val retained = mutableMapOf<OrcaWorkerKey, Pair<Boolean, Long>>()
        for ((worker, value) in previous?.overrides.orEmpty()) {
            if (value.second < startedAt) continue
            if (worker in snapshot.bindings) retained[worker] = value
        }
        val pending = linkedMapOf<String, Pair<Boolean, Long>>()
        for ((sessionId, value) in previous?.pending.orEmpty()) {
            if (value.second >= startedAt) pending[sessionId] = value
        }
        // A push that arrived after this snapshot read began wins for the newly indexed worker.
        val appliedSessions = hashSetOf<String>()
        for (worker in snapshot.bindings.keys) {
            val event = pending[worker.sessionId] ?: continue
            appliedSessions += worker.sessionId
            val existing = retained[worker]
            if (existing != null && existing.second > event.second) continue
            retained[worker] = event
        }
        for (sessionId in appliedSessions) pending.remove(sessionId)
        while (pending.size > MAX_PENDING_ACTIVITIES) pending.remove(pending.keys.first())
        devices[deviceId] = DeviceState(snapshot, retained, pending)
    }

    fun applyActivityResult(
        deviceId: String, event: OrcaWorkerActivityEvent, now: Long
    ): OrcaWorkerActivityResult {
        val current = state(deviceId)
        val snapshot = current.snapshot
        if (snapshot == null) {
            rememberPending(deviceId, event.sessionId, event.running, now)
            return OrcaWorkerActivityResult.NEEDS_SNAPSHOT
        }
        val workers = snapshot.bindings.keys.filter { it.sessionId == event.sessionId }
        if (workers.isEmpty()) {
            // A Lead/ordinary task already present in the snapshot needs no worker work.
            // An unindexed Worker may have been created since the last list read; keep
            // its event briefly for the next snapshot.
            if (OrcaWorkerKey(deviceId, event.sessionId) !in snapshot.sessions) {
                rememberPending(deviceId, event.sessionId, event.running, now)
            }
            return OrcaWorkerActivityResult.UNCHANGED
        }
        val before = activeLeadKeys()
        for (worker in workers) {
            // Even if the worker returned to the last snapshot's state, an older
            // in-flight read may still contain the intermediate state.
            current.overrides[worker] = event.running to now
        }
        return if (before != activeLeadKeys()) OrcaWorkerActivityResult.CHANGED
        else OrcaWorkerActivityResult.UNCHANGED
    }

    fun applyActivity(deviceId: String, event: OrcaWorkerActivityEvent, now: Long): Boolean =
        applyActivityResult(deviceId, event, now) == OrcaWorkerActivityResult.CHANGED

    fun activeLeadKeys(): Set<OrcaLeadKey> = buildSet {
        for (state in devices.values) {
            val snapshot = state.snapshot ?: continue
            for ((worker, leads) in snapshot.bindings) {
                val active = state.overrides[worker]?.first ?: (worker in snapshot.running)
                if (active) addAll(leads)
            }
        }
    }

    fun applyTasks(deviceId: String, tasks: List<Task>): List<Task> {
        val snapshot = devices[deviceId]?.snapshot ?: return tasks.map { task ->
            if (task.orcaRole == "lead" && task.workerRunning) task.copy(workerRunning = false) else task
        }
        return snapshot.applyTo(tasks, activeLeadKeys())
    }

    fun applyBoardTasks(deviceId: String, tasks: List<Task>): List<Task> = applyTasks(deviceId, tasks)

    private companion object {
        const val MAX_PENDING_ACTIVITIES = 512
    }
}

/** Apply a snapshot's own active Worker rows to its Lead tasks without any live override. */
internal fun List<Task>.withOrcaWorkerRunning(
    rows: List<JSONObject>, hostDeviceId: String? = null
): List<Task> {
    val snapshot = indexOrcaWorkers(rows, hostDeviceId)
    return snapshot.applyTo(this)
}
