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

/** Session IDs are local to one computer. The inbox may extend beyond the loaded task page. */
fun BoardSnapshot.pendingCount(): Int = buildSet<String> {
    for (item in attention) if (item.kind != "completed") add(item.taskId)
    for (task in tasks) if (task.needsInput) add(task.id)
}.size

private val mobilePlatforms = setOf("android", "ios", "ipados", "iphone", "ipad", "harmony", "harmonyos")

/** Open one desktop at a time, publishing a stable copy after each read finishes. */
internal suspend fun collectBoards(
    computers: List<Computer>,
    read: suspend (Computer) -> BoardSnapshot,
    update: (List<BoardSnapshot>, List<Computer>) -> Unit
) {
    val context = currentCoroutineContext()
    context.ensureActive()
    val desktops = computers.filter {
        it.online && it.enabled && it.id.isNotBlank() && it.platform.trim().lowercase() !in mobilePlatforms
    }.distinctBy { it.id }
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
