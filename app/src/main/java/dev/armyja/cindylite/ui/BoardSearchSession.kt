package dev.armyja.cindylite.ui

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Task
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class BoardSearchHit(
    val computer: Computer, val task: Task, val snippet: String, val clientId: String?,
    internal val scope: SearchScope? = null, internal val keyword: String = ""
) {
    override fun toString() = "BoardSearchHit"
}

internal data class BoardSearchState(
    val hits: List<BoardSearchHit> = emptyList(), val pending: Boolean = false, val incomplete: Boolean = false
)

internal data class SearchScope(
    val owner: String, val encrypted: Boolean, val singleDevice: String?, val desktops: List<Computer>
) {
    override fun toString() = "SearchScope"
}

// Keep a short-lived memory cache across the trip into a result and back.
// A different identity, transport, device set or archive filter always gets a fresh session.
internal class SearchStore {
    private var last: Pair<SearchScope, BoardSource>? = null
    private var session: BoardSearchSession? = null

    fun find(scope: SearchScope, source: BoardSource) = session?.takeIf { last == (scope to source) }
    fun retain(scope: SearchScope, source: BoardSource, value: BoardSearchSession) {
        last = scope to source
        session = value
    }
    fun clear() { last = null; session = null }
}

// Owned by one open search on one account and one device selection. The short cache only
// contains completed searches. Nothing here belongs in saved state, the board cache or logs.
internal class BoardSearchSession(private val source: BoardSource = BoardSource.LIVE, private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val cache = LinkedHashMap<String, Pair<Long, BoardSearchState>>()
    private val slots = Semaphore(2)

    fun cached(term: String): BoardSearchState? = cache[term]?.let { (time, rows) ->
        rows.takeIf { now() - time in 0L until 20_000L }
    }

    suspend fun search(
        keyword: String, computers: List<Computer>, publish: (BoardSearchState) -> Unit,
        read: suspend (Computer, Boolean) -> List<BoardSearchHit>
    ) {
        if (keyword.length !in 1..512 || computers.isEmpty()) {
            publish(BoardSearchState(incomplete = keyword.isNotBlank()))
            return
        }
        cached(keyword)?.let { publish(it); return }
        // No connections while typing. This coroutine is cancelled by query or lifecycle changes.
        delay(350)
        val hits = mutableListOf<BoardSearchHit>()
        var failed = false
        // Share one debounce, concurrency limit and progress count across both indexes.
        val indexes = when (source) {
            BoardSource.LIVE -> listOf(false)
            BoardSource.ARCHIVED -> listOf(true)
            BoardSource.BOTH -> listOf(false, true)
        }
        var pending = computers.size * indexes.size
        coroutineScope {
            for (archived in indexes) for (pc in computers) launch {
                val rows = try {
                    slots.withPermit { withTimeoutOrNull(15_000) { read(pc, archived) } }
                } catch (_: Exception) {
                    ensureActive()
                    null
                }
                ensureActive()
                if (rows == null) failed = true else hits.addAll(rows)
                val state = BoardSearchState(hits.toList(), --pending > 0, failed)
                if (!state.pending && !failed) {
                    cache[keyword] = now() to state
                    while (cache.size > 6) cache.remove(cache.keys.first())
                }
                publish(state)
            }
        }
    }
}

@Composable
internal fun rememberBoardSearch(vm: LiteModel, query: String, source: BoardSource): BoardSearchState {
    val term = query.trim()
    if (term.isEmpty()) {
        SideEffect { vm.searchStore.clear() }
        return BoardSearchState()
    }
    val scope = vm.searchScope ?: return BoardSearchState(incomplete = true)
    val owner = LocalLifecycleOwner.current
    val session = remember(vm, scope, source) { vm.searchStore.find(scope, source) ?: BoardSearchSession(source) }
    SideEffect { vm.searchStore.retain(scope, source, session) }
    var state by remember(session, term) { mutableStateOf(session.cached(term) ?: BoardSearchState(pending = true)) }
    LaunchedEffect(session, term, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            session.search(term, scope.desktops, { state = it }) { pc, archived ->
                vm.searchComputer(scope, pc, term, archived)
            }
        }
    }
    return state
}
