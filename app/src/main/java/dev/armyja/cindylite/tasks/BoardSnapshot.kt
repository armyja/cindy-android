package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.Computer

data class BoardSnapshot(
    val computer: Computer,
    val tasks: List<Task>,
    val attention: List<Attention>,
    val inboxUnavailable: Boolean = false,
    val unreadRuns: Map<String, UnreadRuns> = emptyMap()
)

internal fun BoardSnapshot.withoutPrivateRooms(buddies: List<Buddy>): BoardSnapshot {
    val rooms = buddies.mapNotNullTo(hashSetOf()) { it.sessionId }
    if (rooms.isEmpty()) return this
    return copy(tasks = tasks.filterNot { it.id in rooms }, attention = attention.filterNot { it.taskId in rooms },
        unreadRuns = unreadRuns - rooms)
}

internal fun Task.requiresAttention(alert: Attention?): Boolean =
    needsInput || alert?.kind == "needs-interaction" || alert?.kind == "error"

internal fun Task.isPending(alert: Attention?, runs: UnreadRuns?): Boolean =
    !archived && (requiresAttention(alert) || runs?.hasFailure == true || hasUnreadResult(alert, runs))

/** Unmatched notifications never create task rows or a badge on their own. */
fun BoardSnapshot.pendingCount(): Int {
    val alerts = attention.associateBy { it.taskId }
    return tasks.distinctBy { it.id }.count { it.isPending(alerts[it.id], unreadRuns[it.id]) }
}

private val mobilePlatforms = setOf("android", "ios", "ipados", "iphone", "ipad", "harmony", "harmonyos")

internal fun List<Computer>.availableDesktops() = filter {
    it.online && it.enabled && it.id.isNotBlank() && it.platform.trim().lowercase() !in mobilePlatforms
}.distinctBy { it.id }

/** Every computer owns its own snapshot. A successful empty read replaces a nonempty
 * cache; a slow or unreachable host leaves other computers' rows undisturbed. */
internal fun mergeBoards(
    roster: List<Computer>,
    cached: List<BoardSnapshot>,
    fresh: List<BoardSnapshot> = emptyList()
): List<BoardSnapshot> {
    val byId = (cached + fresh).associateBy { it.computer.id }
    return roster.availableDesktops().mapNotNull { pc ->
        byId[pc.id]?.let { if (it.computer == pc) it else it.copy(computer = pc) }
    }
}

/** Interim presentation only. Resolve ownership again using the untouched server rows. */
internal fun Task.withCachedBuddy(previous: Task?): Task {
    if (previous?.buddyId == null || id != previous.id || clearedAt != previous.clearedAt ||
        buddyId != null && buddyId != previous.buddyId) return this
    return copy(buddyId = previous.buddyId, buddyName = buddyName ?: previous.buddyName,
        avatar = avatar ?: previous.avatar)
}
