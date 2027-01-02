package dev.armyja.cindylite.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only request archives for an explicit selection. A mixed list still receives live updates. */
internal enum class BoardSource(val live: Boolean, val archive: Boolean) {
    LIVE(true, false), ARCHIVED(false, true), BOTH(true, true)
}

internal val TaskFilter.source: BoardSource get() = when {
    Group.ARCHIVED !in statuses -> BoardSource.LIVE
    statuses.size == 1 -> BoardSource.ARCHIVED
    else -> BoardSource.BOTH
}

/** Deterministic write outcome returned directly to the caller without relying on recomposition. */
internal enum class TaskViewWriteResult {
    SAVED,
    CONFLICT,
    UNAVAILABLE,
    FAILED,
    INACTIVE
}

internal sealed interface ViewReplaceResult {
    data class Applied(val views: List<TaskView>) : ViewReplaceResult
    data class Conflict(val latest: List<TaskView>) : ViewReplaceResult
    data object Unavailable : ViewReplaceResult
    data object Failed : ViewReplaceResult
    data object Inactive : ViewReplaceResult
}

/** Keep temporary paths out of the activity state bundle. Only explicitly named views reach disk. */
internal class BoardFilterState(private val storage: SavedTaskViews) {
    private val writes = Mutex()
    private class Selection(val owner: String, val scope: String, val filter: TaskFilter, val name: String?)
    private var selection by mutableStateOf<Selection?>(null)

    private fun current(owner: String?, scope: String) =
        selection?.takeIf { it.owner == owner && it.scope == scope }

    fun filter(owner: String?, scope: String) = current(owner, scope)?.filter ?: TaskFilter()
    fun name(owner: String?, scope: String) = current(owner, scope)?.name
    fun reset() { selection = null }

    fun apply(owner: String?, scope: String, filter: TaskFilter, name: String?) {
        if (owner != null) selection = Selection(owner, scope, filter, name)
    }

    suspend fun forget(owner: String) {
        if (selection?.owner == owner) reset()
        writes.withLock { storage.clear(owner) }
    }

    suspend fun load(owner: String, scope: String) = storage.read(owner, scope)

    /** Serialize a save/delete with sign-out. An outdated sheet cannot replace a newer collection;
     * on conflict or corruption it returns the already-read state without extra IO or auto-replay. */
    suspend fun replace(
        owner: String, scope: String, previous: List<TaskView>, updated: List<TaskView>,
        stillActive: () -> Boolean
    ): ViewReplaceResult = writes.withLock {
        if (!stillActive()) return@withLock ViewReplaceResult.Inactive
        val latest = storage.read(owner, scope)
        if (!stillActive()) return@withLock ViewReplaceResult.Inactive
        if (latest == null) return@withLock ViewReplaceResult.Unavailable
        if (latest != previous) return@withLock ViewReplaceResult.Conflict(latest)
        if (!storage.write(owner, scope, updated)) return@withLock ViewReplaceResult.Failed
        if (!stillActive()) return@withLock ViewReplaceResult.Inactive
        val selected = current(owner, scope)
        if (selected?.name != null && updated.none { it.name == selected.name }) {
            apply(owner, scope, selected.filter, null)
        }
        ViewReplaceResult.Applied(updated)
    }
}
