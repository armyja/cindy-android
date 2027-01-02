package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.ui.AppliedTaskFilter
import dev.armyja.cindylite.ui.BoardDates
import dev.armyja.cindylite.ui.BoardEntry
import dev.armyja.cindylite.ui.BoardRefresh
import dev.armyja.cindylite.ui.BoardRow
import dev.armyja.cindylite.ui.BoardSort
import dev.armyja.cindylite.ui.Group
import dev.armyja.cindylite.ui.GroupHeader
import dev.armyja.cindylite.ui.SavedTaskViewsCodec
import dev.armyja.cindylite.ui.TaskFilter
import dev.armyja.cindylite.ui.TaskFilterButton
import dev.armyja.cindylite.ui.TaskFilterSheet
import dev.armyja.cindylite.ui.TaskView
import dev.armyja.cindylite.ui.TaskViewWriteResult
import dev.armyja.cindylite.ui.WorkbenchSearch
import dev.armyja.cindylite.ui.filteredBoardSections
import dev.armyja.cindylite.ui.isActive
import dev.armyja.cindylite.uiLanguageTag
import java.time.LocalDate
import java.time.ZoneId

private enum class OfflineViewsMode { AVAILABLE, LOADING, UNAVAILABLE }

/** Offline exercise reusing real BoardEntry, filteredBoardSections, GroupHeader, BoardRow,
 * search, pull-to-refresh, unified filter sheet, cross-group pinned tasks, and archived rows. */
@Composable
internal fun OfflineFilters() {
    val zone = remember { ZoneId.systemDefault() }
    val today = remember { LocalDate.now(zone) }
    val dates = remember { BoardDates(uiLanguageTag()) }
    val pc = remember { Computer("offline-filters", "Demo PC", "macos", true, true, false) }

    fun dayMillis(daysAgo: Long, hour: Int = 10): Long =
        today.minusDays(daysAgo).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    val entries = remember(today, pc) {
        val raw = listOf(
            // Cross-group: ACTION + PINNED
            BoardEntry(
                pc,
                Task(
                    id = "f1", title = "Needs input & pinned (app-a)", workingDir = "/work/team-a/app",
                    agent = "codex", model = "offline", updatedAt = dayMillis(0, 11),
                    running = false, preview = "Confirm layout details", pinnedAt = dayMillis(0, 11),
                    needsInput = true
                ),
                Attention("f1", "Waiting for input", "input")
            ),
            // Cross-group: RUNNING + PINNED
            BoardEntry(
                pc,
                Task(
                    id = "f2", title = "Running & pinned (app-b)", workingDir = "/work/team-b/app",
                    agent = "claude-code", model = "offline", updatedAt = dayMillis(0, 10),
                    running = true, preview = "Building module", pinnedAt = dayMillis(0, 10)
                ),
                null
            ),
            // Unpinned running task
            BoardEntry(
                pc,
                Task(
                    id = "f3", title = "Running standalone", workingDir = "",
                    agent = "pi", model = "offline", updatedAt = dayMillis(1, 16),
                    running = true, preview = "Checking logs"
                ),
                null
            ),
            // Manually completed task
            BoardEntry(
                pc,
                Task(
                    id = "f4", title = "Completed standalone", workingDir = "",
                    agent = "codex", model = "offline", updatedAt = dayMillis(2, 14),
                    running = false, preview = "Finished review",
                    inboxHandledAt = dayMillis(2, 15), activityAt = dayMillis(2, 14)
                ),
                null
            ),
            // Pinned recent task
            BoardEntry(
                pc,
                Task(
                    id = "f5", title = "Pinned docs update", workingDir = "/work/docs",
                    agent = "claude-code", model = "offline", updatedAt = dayMillis(6, 9),
                    running = false, preview = "Updated readme", pinnedAt = dayMillis(6, 9)
                ),
                null
            ),
            // Archived tasks mixed into source list
            BoardEntry(
                pc,
                Task(
                    id = "f6", title = "Archived app-a", workingDir = "/work/team-a/app",
                    agent = "codex", model = "offline", updatedAt = dayMillis(15, 12),
                    running = false, preview = "Old migration", archived = true
                ),
                null
            ),
            BoardEntry(
                pc,
                Task(
                    id = "f7", title = "Archived very old", workingDir = "/work/archive/demo",
                    agent = "pi", model = "offline", updatedAt = dayMillis(120, 8),
                    running = false, preview = "Legacy notes", archived = true
                ),
                null
            )
        )
        val extra = List(20) { i ->
            val path = when (i % 4) {
                0 -> "/work/team-a/app"
                1 -> "/work/team-b/app"
                2 -> "/work/docs"
                else -> ""
            }
            val daysAgo = (i * 3 + 3).toLong()
            val ts = dayMillis(daysAgo)
            BoardEntry(
                pc,
                Task(
                    id = "extra-$i", title = "Task $i", workingDir = path,
                    agent = if (i % 2 == 0) "codex" else "claude-code", model = "offline",
                    updatedAt = ts, running = i % 5 == 0, preview = "Offline sample $i",
                    pinnedAt = if (i % 7 == 0) ts else null,
                    inboxHandledAt = if (i % 4 == 1) ts else null,
                    activityAt = if (i % 4 == 1) ts else null
                ),
                null
            )
        }
        raw + extra
    }
    val projects = remember(entries) { entries.map { it.path }.distinct().sorted() }

    var filter by remember { mutableStateOf(TaskFilter()) }
    var activeName by remember { mutableStateOf<String?>(null) }
    var showSheet by remember { mutableStateOf(false) }
    var viewsMode by remember { mutableStateOf(OfflineViewsMode.AVAILABLE) }
    var folded by remember { mutableIntStateOf(0) }
    var savedViews by remember {
        mutableStateOf(
            listOf(
                TaskView(
                    "Active & Missing",
                    TaskFilter(
                        statuses = setOf(Group.ACTION, Group.RUNNING),
                        projects = setOf("/work/team-a/app", "/gone/old/app"),
                        days = 30
                    )
                ),
                TaskView(
                    "Archived Oldest",
                    TaskFilter(statuses = setOf(Group.ARCHIVED), sort = BoardSort.UPDATED_ASC)
                )
            )
        )
    }
    var count by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf<String?>(null) }
    val term = query.orEmpty().trim()

    val sections = remember(entries, filter, term, today) {
        val searched = if (term.isEmpty()) entries else entries.filter { it.matchesText(term) }
        filteredBoardSections(searched, today, filter)
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        WorkbenchSearch(
            query = query,
            hint = tr(R.string.board_search_hint),
            change = { query = it },
            searchLabel = tr(R.string.wb_search_tasks),
            actions = {
                TaskFilterButton(
                    active = filter.isActive() || !activeName.isNullOrBlank(),
                    onOpen = { showSheet = true }
                )
            }
        ) {
            Text(
                "Refreshes $count · ${sections.count}",
                Modifier.padding(horizontal = 6.dp),
                style = MaterialTheme.typography.titleSmall
            )
        }
        AppliedTaskFilter(
            filter = filter,
            name = activeName,
            edit = { showSheet = true },
            clear = {
                filter = TaskFilter()
                activeName = null
            }
        )
        BoardRefresh(onRefresh = { count++; kotlinx.coroutines.delay(1_600) }) {
            LazyColumn(Modifier.fillMaxSize(), overscrollEffect = null) {
                item(key = "views-mode") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for (mode in OfflineViewsMode.entries) {
                            FilterChip(
                                selected = viewsMode == mode,
                                onClick = { viewsMode = mode },
                                label = { Text(mode.name.lowercase()) }
                            )
                        }
                    }
                }
                if (sections.groups.isEmpty()) {
                    item(key = "empty") {
                        TextButton(
                            onClick = { filter = TaskFilter(); activeName = null },
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Text(tr(R.string.wb_clear_filters))
                        }
                    }
                } else {
                    for ((section, items) in sections.groups) {
                        val bit = 1 shl section.ordinal
                        val collapsed = folded and bit != 0
                        item(key = "header/${section.name}") {
                            GroupHeader(section, items.size, collapsed, animate = false) {
                                folded = folded xor bit
                            }
                        }
                        if (!collapsed) {
                            itemsIndexed(items, key = { _, entry -> entry.rowKey(section) }) { index, entry ->
                                BoardRow(
                                    entry = entry,
                                    section = section,
                                    today = today,
                                    dates = dates,
                                    compact = false,
                                    last = index == items.lastIndex,
                                    buddy = entry.task.buddyName,
                                    avatar = entry.task.avatar,
                                    showComputer = false,
                                    term = term,
                                    runningAngle = null
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSheet) {
        val currentViews = when (viewsMode) {
            OfflineViewsMode.AVAILABLE -> savedViews
            OfflineViewsMode.LOADING, OfflineViewsMode.UNAVAILABLE -> null
        }
        TaskFilterSheet(
            initial = filter,
            activeName = activeName,
            projects = projects,
            views = currentViews,
            onApply = { nextFilter, nextName ->
                filter = nextFilter
                activeName = nextName
            },
            onSave = { view ->
                when {
                    viewsMode != OfflineViewsMode.AVAILABLE -> TaskViewWriteResult.UNAVAILABLE
                    savedViews.any { it.name.trim() == view.name.trim() } ||
                        savedViews.size >= SavedTaskViewsCodec.MAX_VIEWS -> TaskViewWriteResult.FAILED
                    else -> {
                        savedViews = savedViews + view
                        TaskViewWriteResult.SAVED
                    }
                }
            },
            onDelete = { name ->
                if (viewsMode != OfflineViewsMode.AVAILABLE) TaskViewWriteResult.UNAVAILABLE
                else {
                    val before = savedViews.size
                    savedViews = savedViews.filterNot { it.name == name }
                    if (savedViews.size < before) TaskViewWriteResult.SAVED
                    else TaskViewWriteResult.FAILED
                }
            },
            onDismiss = { showSheet = false },
            loadingViews = viewsMode == OfflineViewsMode.LOADING
        )
    }
}
