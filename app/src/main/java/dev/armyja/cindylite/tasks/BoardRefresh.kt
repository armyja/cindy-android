package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.agentnet.enrollmentRevoked
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tr
import kotlinx.coroutines.*
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal val revokedCodes = setOf("ACCESS_REVOKED", "DEVICE_REVOKED", "REMOTE_DISABLED")

internal enum class BoardFault(val label: Int, val retry: Boolean = false) {
    CONNECT_TIMEOUT(R.string.board_connect_timeout, true),
    LIST_TIMEOUT(R.string.board_list_timeout, true),
    CONNECT(R.string.board_connect_failed),
    LIST(R.string.board_list_failed),
    OFFLINE(R.string.board_offline),
    INTERRUPTED(R.string.board_interrupted, true),
    ACCESS(R.string.board_access),
    UNSUPPORTED(R.string.board_unsupported),
    RATE(R.string.board_rate),
    LARGE(R.string.board_large)
}

/** Refresh on user navigation or resume, never by a background timer. A partial retry
 * must not postpone the next check for new activity on the other computers. */
internal class BoardRefreshWindow {
    private var full: Long? = null
    fun finished(now: Long, partial: Boolean) {
        if (!partial) full = now
    }
    fun expired(now: Long) = full?.let { now - it >= 60_000L } == true
}

internal fun archiveReadAllowed(
    expectedOwner: String,
    currentOwner: String?,
    expectedProtocol: Boolean,
    currentProtocol: Boolean,
    expectedGeneration: Long,
    currentGeneration: Long,
    expectedScope: String,
    currentScope: String,
    onTasksTab: Boolean,
    sourceWantsArchive: Boolean,
    hasTarget: Boolean,
    signingOut: Boolean
): Boolean =
    !signingOut &&
        onTasksTab &&
        sourceWantsArchive &&
        hasTarget &&
        currentOwner == expectedOwner &&
        currentProtocol == expectedProtocol &&
        currentGeneration == expectedGeneration &&
        currentScope == expectedScope

internal data class BoardFailure(val computer: Computer, val fault: BoardFault)

internal fun List<BoardFailure>.summary(cached: List<BoardSnapshot>): String =
    groupBy { it.fault }.entries.joinToString("\n") { (fault, rows) ->
        val names = rows.joinToString(tr(R.string.lite_separator)) { it.computer.name.take(60) }
        val reason = tr(fault.label)
        val detail = if (rows.all { row -> cached.any { it.computer.id == row.computer.id } })
            tr(R.string.board_issue, reason, tr(R.string.board_cached)) else reason
        tr(R.string.board_issue, names, detail)
    }

private fun Exception.fault(listing: Boolean): BoardFault {
    val code = (this as? LinkError)?.code
    return when {
        this is TimeoutCancellationException || this is SocketTimeoutException || code == "TIMEOUT" ->
            if (listing) BoardFault.LIST_TIMEOUT else BoardFault.CONNECT_TIMEOUT
        code in revokedCodes -> BoardFault.ACCESS
        code == "DEVICE_OFFLINE" -> BoardFault.OFFLINE
        code == "RATE_LIMITED" -> BoardFault.RATE
        code == "PAYLOAD_TOO_LARGE" -> BoardFault.LARGE
        code == "VERSION_MISMATCH" || code == "CHANNEL_NOT_ALLOWED" -> BoardFault.UNSUPPORTED
        code == "NOT_CONNECTED" || code == "LINK_NOT_OPEN" || code == "RELAY_UNAVAILABLE" ||
            this is SocketException || this is UnknownHostException -> BoardFault.INTERRUPTED
        listing -> BoardFault.LIST
        else -> BoardFault.CONNECT
    }
}

/** A partial result can only originate from a successful list response on this attempt.
 * Never promote a cached board to a fresh one when a new connection fails. */
internal class BoardRead(private val computer: Computer) {
    var listing = false
        private set
    var primary: BoardSnapshot? = null
        private set

    fun connected() { listing = true }

    suspend fun publish(board: BoardSnapshot, show: (BoardSnapshot) -> Unit) {
        currentCoroutineContext().ensureActive()
        require(board.computer.id == computer.id)
        primary = board
        show(board)
    }
}

/** One live peer at a time. A slow peer is retried only after the other computers have had
 * their first turn. Retry is restricted to this read-only path, never a task action. */
internal suspend fun collectBoards(
    computers: List<Computer>,
    read: suspend BoardRead.(Computer) -> BoardSnapshot,
    update: (List<BoardSnapshot>, List<BoardFailure>) -> Unit
) {
    val context = currentCoroutineContext()
    context.ensureActive()
    val peers = computers.availableDesktops()
    val results = mutableMapOf<String, BoardSnapshot>()
    val failures = mutableMapOf<String, BoardFailure>()
    suspend fun visit(pc: Computer) {
        context.ensureActive()
        val attempt = BoardRead(pc)
        val board = try {
            withTimeout(25_000L) { attempt.read(pc) }
        } catch (e: Exception) {
            context.ensureActive()
            if (e is LoginRequired || e.enrollmentRevoked() ||
                e is CancellationException && e !is TimeoutCancellationException) throw e
            val reason = e.fault(attempt.listing)
            // Loss of access invalidates the task list too, even during optional enrichment.
            val usable = attempt.primary.takeUnless { reason == BoardFault.ACCESS || reason == BoardFault.OFFLINE }
            if (usable == null) failures[pc.id] = BoardFailure(pc, reason)
            usable
        }
        context.ensureActive()
        if (board != null && board.computer.id == pc.id) {
            results[pc.id] = board.copy(computer = pc, tasks = board.tasks.toList(), attention = board.attention.toList())
            failures.remove(pc.id)
        } else if (board != null) failures[pc.id] = BoardFailure(pc, BoardFault.LIST)
        update(peers.mapNotNull { results[it.id] }, failures.values.toList())
    }
    if (peers.isEmpty()) update(emptyList(), emptyList())
    for (peer in peers) visit(peer)
    val retry = failures.values.filter { it.fault.retry }
    if (retry.isNotEmpty()) delay(500)
    for (failure in retry) visit(failure.computer)
    context.ensureActive()
}

/** Optional work has its own deadline. A slow buddy roster cannot change an already loaded
 * task list into a connection error, or erase the known mapping of private rooms. */
internal suspend fun WorkspaceApi.enrichBoard(
    pc: Computer,
    sessions: List<Task>,
    known: List<Buddy>,
    previous: BoardSnapshot? = null,
    onAlerts: (TaskAlerts) -> Unit = {},
    onRoster: (List<Buddy>) -> Unit
): BoardSnapshot = coroutineScope {
    val alerts = async { boardAlerts(sessions, known, previous) }
    val refreshed = try {
        withTimeoutOrNull(4_000L) { buddies() }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        if (e is CancellationException || e is LoginRequired || e.enrollmentRevoked() ||
            e is LinkError && e.code in revokedCodes) throw e
        null
    }
    currentCoroutineContext().ensureActive()
    val people = refreshed?.also(onRoster) ?: known
    val pending = alerts.await().also(onAlerts)
    val rows = attribute(sessions + pending.extraTasks, people)
    BoardSnapshot(pc, rows, pending.items, pending.incomplete, pending.unreadRuns).withoutPrivateRooms(people)
}
