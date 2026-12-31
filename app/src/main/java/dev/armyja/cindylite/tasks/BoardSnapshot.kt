package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

data class BoardSnapshot(
    val computer: Computer,
    val tasks: List<Task>,
    val attention: List<Attention>,
    val inboxUnavailable: Boolean = false
)

internal fun BoardSnapshot.withoutPrivateRooms(buddies: List<Buddy>): BoardSnapshot {
    val rooms = buddies.mapNotNullTo(hashSetOf()) { it.sessionId }
    if (rooms.isEmpty()) return this
    return copy(tasks = tasks.filterNot { it.id in rooms }, attention = attention.filterNot { it.taskId in rooms })
}

internal fun Task.requiresAttention(alert: Attention?): Boolean =
    needsInput || alert?.kind == "needs-interaction" || alert?.kind == "error"

/** Unmatched notifications never create task rows or a badge on their own. */
fun BoardSnapshot.pendingCount(): Int {
    val alerts = attention.associateBy { it.taskId }
    return tasks.distinctBy { it.id }.count { it.requiresAttention(alerts[it.id]) }
}

private val mobilePlatforms = setOf("android", "ios", "ipados", "iphone", "ipad", "harmony", "harmonyos")

private fun List<Computer>.availableDesktops() = filter {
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

/** Open one desktop at a time, publishing a stable copy after each read finishes. */
internal suspend fun collectBoards(
    computers: List<Computer>,
    read: suspend (Computer) -> BoardSnapshot,
    update: (List<BoardSnapshot>, List<Computer>) -> Unit
) {
    val context = currentCoroutineContext()
    context.ensureActive()
    val desktops = computers.availableDesktops()
    val boards = mutableListOf<BoardSnapshot>()
    val failed = mutableListOf<Computer>()
    if (desktops.isEmpty()) update(emptyList(), emptyList())
    for (desktop in desktops) {
        context.ensureActive()
        val snapshot = try {
            withTimeoutOrNull(12_000L) { read(desktop) }
        } catch (e: LoginRequired) {
            throw e
        } catch (_: TimeoutCancellationException) {
            // A shorter timeout inside read belongs to this desktop. Check the caller below.
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        context.ensureActive()
        if (snapshot == null || snapshot.computer.id != desktop.id) {
            failed.add(desktop)
        } else {
            boards.add(snapshot.copy(computer = desktop, tasks = snapshot.tasks.toList(),
                attention = snapshot.attention.toList()))
        }
        update(boards.toList(), failed.toList())
    }
    context.ensureActive()
}
