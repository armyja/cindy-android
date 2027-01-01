package dev.armyja.cindylite.tasks

/** A running-state update observed from a live push. Revision is per source device. */
internal data class OrcaTaskRunningPatch(
    val deviceId: String,
    val taskId: String,
    val running: Boolean,
    val startedAt: Long?,
    val fallbackStart: Long,
    val revision: Long
)

internal fun Task.withRunningPatch(patch: OrcaTaskRunningPatch): Task {
    if (!patch.running) {
        return if (running || startedAt != null || estimatedStart) {
            copy(running = false, startedAt = null, estimatedStart = false)
        } else this
    }
    val nextStart = patch.startedAt ?: startedAt?.takeIf { running } ?: patch.fallbackStart
    val nextEstimated = patch.startedAt == null && (!running || startedAt == null || estimatedStart)
    return if (running && startedAt == nextStart && estimatedStart == nextEstimated) this
    else copy(running = true, startedAt = nextStart, estimatedStart = nextEstimated)
}

/**
 * Live task running updates are recorded with a per-device revision. A list read snapshots
 * the revision before its RPC; only updates recorded after that read began are re-applied
 * over the response. This prevents a slow/old read from rolling a circle back on.
 */
internal class OrcaTaskRunningOverlay(private val limit: Int = 256) {
    private val revisions = mutableMapOf<String, Long>()
    private val patches = LinkedHashMap<Pair<String, String>, OrcaTaskRunningPatch>()

    fun revision(deviceId: String): Long = revisions[deviceId] ?: 0L

    fun record(
        deviceId: String, taskId: String, running: Boolean,
        startedAt: Long?, fallbackStart: Long
    ): OrcaTaskRunningPatch {
        val next = revision(deviceId) + 1L
        revisions[deviceId] = next
        val key = deviceId to taskId
        patches.remove(key)
        val patch = OrcaTaskRunningPatch(deviceId, taskId, running, startedAt, fallbackStart, next)
        patches[key] = patch
        while (patches.size > limit) patches.remove(patches.keys.first())
        return patch
    }

    fun overlay(deviceId: String, tasks: List<Task>, readRevision: Long): List<Task> {
        val newer = patches.values.filter { it.deviceId == deviceId && it.revision > readRevision }
        if (newer.isEmpty()) return tasks
        val byTask = newer.associateBy { it.taskId }
        return tasks.map { task -> byTask[task.id]?.let(task::withRunningPatch) ?: task }
    }

    /** Drop patches already covered by a successful read started at [readRevision]. */
    fun pruneThrough(deviceId: String, readRevision: Long) {
        val keys = patches.entries.filter {
            it.value.deviceId == deviceId && it.value.revision <= readRevision
        }.map { it.key }
        for (key in keys) patches.remove(key)
    }

    fun retainDevices(deviceIds: Set<String>) {
        revisions.keys.retainAll(deviceIds)
        patches.keys.retainAll { it.first in deviceIds }
    }

    fun clearDevice(deviceId: String) {
        revisions.remove(deviceId)
        patches.keys.retainAll { it.first != deviceId }
    }

    fun clear() {
        revisions.clear()
        patches.clear()
    }
}

/**
 * Merge a lightweight task-page read without dropping cached rows that are outside that
 * page (alerts can include verified tasks beyond the page) or dropping their alerts.
 * Full collection remains responsible for authoritative removal/archiving.
 */
internal fun mergeLightBoardSnapshot(
    old: BoardSnapshot?, computer: dev.armyja.cindylite.net.Computer,
    freshTasks: List<Task>
): BoardSnapshot {
    val fresh = freshTasks.distinctBy { it.id }
    val freshIds = fresh.mapTo(hashSetOf()) { it.id }
    val previous = old?.tasks.orEmpty().associateBy { it.id }
    val kept = old?.tasks.orEmpty().filterNot { it.id in freshIds }
    val tasks = fresh.map { it.withCachedBuddy(previous[it.id]) } + kept
    val visibleIds = tasks.mapTo(hashSetOf()) { it.id }
    return BoardSnapshot(
        computer = computer,
        tasks = tasks,
        attention = old?.attention.orEmpty().filter { it.taskId in visibleIds },
        inboxUnavailable = old?.inboxUnavailable ?: true,
        unreadRuns = old?.unreadRuns.orEmpty().filterKeys { it in visibleIds }
    )
}

internal enum class OrcaBoardSyncMode { ACTIVE, RECENT, SNAPSHOT, IDLE, STOPPED }

internal data class OrcaBoardSyncPeer(
    val deviceId: String,
    val hasSnapshot: Boolean,
    val active: Boolean,
    val pushConnected: Boolean = false
)

internal data class OrcaBoardSyncPlan(
    val deviceId: String?,
    val delayMs: Long?,
    val mode: OrcaBoardSyncMode,
    val immediate: Boolean = false
)

/**
 * Adaptive scheduling for all-devices foreground validation.
 * Active/known-worker boards are refreshed quickly on one reused peer read at a time;
 * recently changed boards get a bounded follow-up window; missing snapshots are read once;
 * otherwise idle polls back off geometrically. Hidden/background/collecting states stop.
 */
internal class OrcaBoardSyncPlanner(
    private val activeDelayMs: Long = 5_000L,
    private val recentDelayMs: Long = 15_000L,
    private val recentWindowMs: Long = 60_000L,
    private val idleDelaysMs: List<Long> = listOf(30_000L, 60_000L, 120_000L, 300_000L)
) {
    init {
        require(idleDelaysMs.isNotEmpty())
    }

    private var idleStep = 0
    private val lastChecked = mutableMapOf<String, Long>()
    private val lastOrder = mutableMapOf<String, Long>()
    private var order = 0L
    private val snapshotTried = mutableSetOf<String>()
    private val changedAt = mutableMapOf<String, Long>()
    private val failures = mutableMapOf<String, Int>()
    private var forceNext = false

    fun reset(clearHistory: Boolean = false) {
        idleStep = 0
        if (clearHistory) {
            forceNext = false
            lastChecked.clear()
            lastOrder.clear()
            order = 0L
            snapshotTried.clear()
            changedAt.clear()
            failures.clear()
        }
    }

    fun retainDevices(deviceIds: Set<String>) {
        lastChecked.keys.retainAll(deviceIds)
        lastOrder.keys.retainAll(deviceIds)
        snapshotTried.retainAll(deviceIds)
        changedAt.keys.retainAll(deviceIds)
        failures.keys.retainAll(deviceIds)
    }

    fun clearDevice(deviceId: String) {
        lastChecked.remove(deviceId)
        lastOrder.remove(deviceId)
        snapshotTried.remove(deviceId)
        changedAt.remove(deviceId)
        failures.remove(deviceId)
    }

    fun noteChanged(deviceId: String, now: Long) {
        changedAt[deviceId] = now
        failures.remove(deviceId)
        idleStep = 0
    }

    fun noteCollected(deviceId: String, now: Long, resetIdle: Boolean = true) {
        lastChecked[deviceId] = now
        failures.remove(deviceId)
        snapshotTried.remove(deviceId)
        changedAt.remove(deviceId)
        if (resetIdle) idleStep = 0
    }

    fun noteFailed(deviceId: String, now: Long) {
        lastChecked[deviceId] = now
        failures[deviceId] = ((failures[deviceId] ?: 0) + 1).coerceAtMost(idleDelaysMs.size)
        snapshotTried.add(deviceId)
    }

    fun requestImmediate() {
        forceNext = true
        idleStep = 0
        snapshotTried.clear()
    }

    fun decide(
        visible: Boolean, foreground: Boolean, collectionActive: Boolean,
        peers: List<OrcaBoardSyncPeer>, now: Long
    ): OrcaBoardSyncPlan {
        if (!visible || !foreground || collectionActive || peers.isEmpty()) {
            return OrcaBoardSyncPlan(null, null, OrcaBoardSyncMode.STOPPED)
        }
        for (peer in peers) if (peer.hasSnapshot) snapshotTried.remove(peer.deviceId)
        val eligible = peers.filterNot { it.pushConnected }
        if (eligible.isEmpty()) return OrcaBoardSyncPlan(null, null, OrcaBoardSyncMode.STOPPED)
        val idleDelay = idleDelaysMs[minOf(idleStep, idleDelaysMs.lastIndex)]
        data class Candidate(val peer: OrcaBoardSyncPeer, val mode: OrcaBoardSyncMode, val due: Long)
        val candidates = eligible.map { peer ->
            val last = lastChecked[peer.deviceId]
            val changed = changedAt[peer.deviceId]
            val mode: OrcaBoardSyncMode
            val due: Long
            when {
                !peer.hasSnapshot && peer.deviceId !in snapshotTried -> {
                    mode = OrcaBoardSyncMode.SNAPSHOT
                    due = now
                }
                peer.active -> {
                    mode = OrcaBoardSyncMode.ACTIVE
                    due = (last ?: (now - activeDelayMs)) + activeDelayMs
                }
                changed != null && now - changed <= recentWindowMs -> {
                    mode = OrcaBoardSyncMode.RECENT
                    due = if (last == null || changed > last) now else last + recentDelayMs
                }
                else -> {
                    mode = OrcaBoardSyncMode.IDLE
                    due = (last ?: now) + idleDelay
                }
            }
            // A stale running flag on an unreachable computer must not turn into
            // a new relay connection attempt every five seconds.
            val missed = failures[peer.deviceId] ?: 0
            val retryAt = if (missed == 0 || last == null) due else last + idleDelaysMs[missed - 1]
            Candidate(peer, mode, maxOf(due, retryAt))
        }
        val forced = forceNext
        val best = candidates.sortedWith(
            compareBy<Candidate> { it.due }
                .thenBy { priority(it.mode) }
                .thenBy { lastOrder[it.peer.deviceId] ?: Long.MIN_VALUE }
                .thenBy { it.peer.deviceId }
        ).first()
        if (forced) forceNext = false
        val delay = if (forced) 0L else maxOf(0L, best.due - now)
        return OrcaBoardSyncPlan(best.peer.deviceId, delay, best.mode, forced)
    }

    fun markStarted(plan: OrcaBoardSyncPlan, now: Long) {
        if (plan.mode == OrcaBoardSyncMode.SNAPSHOT) plan.deviceId?.let { snapshotTried.add(it) }
    }

    fun markFinished(plan: OrcaBoardSyncPlan, now: Long, success: Boolean = true) {
        val deviceId = plan.deviceId ?: return
        if (success) {
            lastChecked[deviceId] = now
            failures.remove(deviceId)
        } else noteFailed(deviceId, now)
        lastOrder[deviceId] = ++order
        if (plan.mode == OrcaBoardSyncMode.IDLE) {
            if (!plan.immediate) idleStep = (idleStep + 1).coerceAtMost(idleDelaysMs.lastIndex)
        } else if (plan.mode != OrcaBoardSyncMode.STOPPED) {
            idleStep = 0
        }
    }

    private fun priority(mode: OrcaBoardSyncMode): Int = when (mode) {
        OrcaBoardSyncMode.SNAPSHOT -> 0
        OrcaBoardSyncMode.ACTIVE -> 1
        OrcaBoardSyncMode.RECENT -> 2
        OrcaBoardSyncMode.IDLE -> 3
        OrcaBoardSyncMode.STOPPED -> 4
    }
}
