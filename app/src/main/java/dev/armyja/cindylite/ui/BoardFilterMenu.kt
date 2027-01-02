package dev.armyja.cindylite.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Tab

internal val LiteModel.boardViewScope: String
    get() = if (allDevices) "all" else computer?.let { "device/${it.id}" } ?: "none"

/** Owns the open sheet's view snapshot and syncs on conflict or corruption without auto-replaying writes. */
internal class BoardViewSession(
    private val state: BoardFilterState,
    private val owner: String?,
    private val scope: String,
    private val active: () -> Boolean
) {
    var views by mutableStateOf<List<TaskView>?>(null)
        private set

    suspend fun load() {
        if (owner == null || scope == "none") return
        val loaded = state.load(owner, scope)
        if (active()) views = loaded
    }

    suspend fun update(transform: (List<TaskView>) -> List<TaskView>): TaskViewWriteResult {
        if (!active()) return TaskViewWriteResult.INACTIVE
        val currentOwner = owner ?: return TaskViewWriteResult.UNAVAILABLE
        val previous = views ?: return TaskViewWriteResult.UNAVAILABLE
        val next = transform(previous)
        if (next == previous) return TaskViewWriteResult.FAILED
        return when (val result = state.replace(currentOwner, scope, previous, next, active)) {
            is ViewReplaceResult.Applied -> {
                if (!active()) return TaskViewWriteResult.INACTIVE
                views = result.views
                TaskViewWriteResult.SAVED
            }
            is ViewReplaceResult.Conflict -> {
                if (!active()) return TaskViewWriteResult.INACTIVE
                views = result.latest
                TaskViewWriteResult.CONFLICT
            }
            ViewReplaceResult.Unavailable -> {
                if (!active()) return TaskViewWriteResult.INACTIVE
                views = null
                TaskViewWriteResult.UNAVAILABLE
            }
            ViewReplaceResult.Failed -> {
                if (!active()) return TaskViewWriteResult.INACTIVE
                TaskViewWriteResult.FAILED
            }
            ViewReplaceResult.Inactive -> TaskViewWriteResult.INACTIVE
        }
    }
}

/** No disk access or project-name work during ordinary list updates. */
@Composable
internal fun BoardFilterMenu(
    vm: LiteModel, owner: String?, scope: String, filter: TaskFilter, name: String?,
    entries: List<BoardEntry>, rows: List<BoardEntry>, applied: () -> Unit, dismiss: () -> Unit
) {
    val state = vm.boardFilters
    val projects = remember(entries, rows) {
        (entries.asSequence() + rows.asSequence().filterNot { it.listed })
            .map { it.path }.distinct().toList()
    }
    var loading by remember(owner, scope) { mutableStateOf(true) }
    val alive = remember(owner, scope) { booleanArrayOf(true) }
    DisposableEffect(owner, scope) {
        onDispose { alive[0] = false }
    }
    fun current() = alive[0] && owner != null && vm.filterOwner == owner &&
        vm.tab == Tab.TASKS && vm.boardViewScope == scope
    val session = remember(state, owner, scope) { BoardViewSession(state, owner, scope, ::current) }
    LaunchedEffect(session) {
        session.load()
        if (alive[0]) loading = false
    }
    TaskFilterSheet(
        initial = filter, activeName = name, projects = projects, views = session.views,
        onApply = { next, label ->
            if (current()) {
                state.apply(owner, scope, next, label)
                applied()
            }
        },
        onSave = { view ->
            session.update { list ->
                if (list.any { it.name.trim() == view.name.trim() }) list else list + view
            }
        },
        onDelete = { label -> session.update { list -> list.filterNot { it.name == label } } },
        onDismiss = dismiss, loadingViews = loading
    )
}
