package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.core.board.BoardItem
import dev.armyja.cindylite.core.board.boardSectionsFor
import dev.armyja.cindylite.core.board.matchesPeriod
import dev.armyja.cindylite.core.board.matchesStatus
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.UnreadRuns
import dev.armyja.cindylite.tasks.hasUnreadResult
import dev.armyja.cindylite.tasks.isPending
import dev.armyja.cindylite.tasks.Task
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal typealias Group = dev.armyja.cindylite.core.board.Group
internal typealias Period = dev.armyja.cindylite.core.board.Period

internal val Group.label: String get() = tr(when (this) {
    Group.ACTION -> R.string.wb_action_required
    Group.PINNED -> R.string.wb_pinned
    Group.RUNNING -> R.string.wb_running
    Group.RECENT -> R.string.wb_recent
    Group.DONE -> R.string.wb_completed
    Group.ARCHIVED -> R.string.menu_archived
})

internal val Period.label: String get() = tr(when (this) {
    Period.TODAY -> R.string.wb_today
    Period.YESTERDAY -> R.string.wb_yesterday
    Period.WEEK -> R.string.wb_week
})

internal class BoardDates(language: String) {
    private val locale = Locale.forLanguageTag(language)
    val time = DateTimeFormatter.ofPattern(tr(R.string.wb_time_pattern), locale)
    val monthDay = DateTimeFormatter.ofPattern(tr(R.string.wb_date_pattern), locale)
    val full = DateTimeFormatter.ofPattern(tr(R.string.wb_year_pattern), locale)

    fun stamp(updated: java.time.ZonedDateTime?, today: LocalDate): String = when {
        updated == null -> ""
        updated.toLocalDate() == today -> updated.format(time)
        updated.toLocalDate() == today.minusDays(1) -> tr(R.string.wb_yesterday)
        updated.year != today.year -> updated.format(full)
        else -> updated.format(monthDay)
    }
}

@Composable
internal fun rememberBoardDates(): BoardDates {
    val language = uiLanguageTag()
    return remember(language) { BoardDates(language) }
}

private fun String.projectName() = trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
    .ifBlank { if (isBlank()) tr(R.string.wb_standalone) else this }

/** List-only running state; it never changes the Lead task's own running flag or timers. */
internal fun taskListRunning(task: Task): Boolean =
    !task.archived && (task.running || task.orcaRole == "lead" && task.workerRunning)

internal data class BoardEntry(
    val computer: Computer,
    val task: Task,
    val alert: Attention?,
    val hit: BoardSearchHit? = null,
    val listed: Boolean = true,
    val runs: UnreadRuns? = null
) : BoardItem {
    val id = task.id
    // Device IDs may themselves contain slashes. Prefix the length to keep keys unambiguous.
    override val key = boardTaskKey(computer.id, id)
    // Both the lazy list and the open swipe/menu state identify a position within a section.
    fun rowKey(section: Group) = "${section.name}/$key"
    val unread = task.hasUnreadResult(alert, runs)
    val error = alert?.kind == "error" || runs?.hasFailure == true
    override val archived: Boolean get() = task.archived
    override val pinnedAt: Long? get() = task.pinnedAt
    override val updatedAt: Long get() = task.updatedAt
    override val active = taskListRunning(task)
    override val group = when {
        task.archived -> Group.ARCHIVED
        task.isPending(alert, runs) -> Group.ACTION
        active -> Group.RUNNING
        task.manuallyCompleted -> Group.DONE
        else -> Group.RECENT
    }
    val section = if (!task.archived && group != Group.ACTION && task.pinnedAt != null) Group.PINNED else group
    val title = task.title
    val preview = task.preview
    override val path = task.workingDir.orEmpty()
    val time = task.updatedAt.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()) }
    override val updatedDay: LocalDate? get() = time?.toLocalDate()

    fun matches(query: String, project: String?, status: Group?, period: Period?, today: LocalDate): Boolean {
        if (task.archived != (status == Group.ARCHIVED)) return false
        if (project != null && project != path) return false
        if (status != null && !matchesStatus(status)) return false
        if (period != null && !matchesPeriod(period, today)) return false
        return matchesText(query)
    }

    fun matchesText(query: String) = query.isEmpty() || computer.name.contains(query, true) ||
        title.contains(query, true) || path.contains(query, true) ||
        preview.contains(query, true) || task.agent.contains(query, true) ||
        task.model.contains(query, true) || task.buddyName?.contains(query, true) == true ||
        task.providerId?.contains(query, true) == true
}

internal fun boardEntries(boards: List<BoardSnapshot>, archived: Boolean = false): List<BoardEntry> =
    boards.flatMap { board ->
        val alerts = if (archived) emptyMap() else board.attention.associateBy { it.taskId }
        board.tasks.mapNotNull { task ->
            if (task.archived == archived) BoardEntry(board.computer, task, alerts[task.id],
                runs = if (archived) null else board.unreadRuns[task.id]) else null
        }
    }.distinctBy { it.key }
        .sortedWith(compareByDescending<BoardEntry> { if (archived) null else it.task.pinnedAt }
            .thenByDescending { it.task.updatedAt })

/** Board and search results already have one entry per computer/task. Count and filter
 * each once. A running task can also be pinned and/or waiting for user input. */
internal fun boardSections(
    rows: List<BoardEntry>, today: LocalDate, status: Group? = null, project: String? = null, period: Period? = null
): BoardSections = boardSectionsFor(rows, today, status, project, period)

/** Keep the pending shortcut and its corresponding row on the same device's avatar. */
private fun LiteModel.boardBuddy(entry: BoardEntry): Pair<String?, String?> {
    val task = entry.task
    val id = task.buddyId ?: return task.buddyName to task.avatar
    val local = buddyLists[entry.computer]?.firstOrNull { it.id == id }
    val cloud = conversations.currentActors.firstOrNull {
        it.externalId == id && it.homeDeviceId == entry.computer.id
    }
    return (task.buddyName ?: local?.name ?: cloud?.name) to (task.avatar ?: local?.avatar ?: cloud?.avatar)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskBoard(vm: LiteModel, scroll: LazyListState, dual: Boolean = false) {
    val all = vm.allDevices
    val detail = dual && vm.page == Page.CHAT
    val selectedId by remember(vm) { derivedStateOf { vm.selected?.id } }
    val selectedComputer = if (detail) vm.computer?.id else null
    val manager = LocalFocusManager.current
    val scope = vm.boardViewScope
    val owner = vm.filterOwner
    val filter = vm.boardFilters.filter(owner, scope)
    val viewName = vm.boardFilters.name(owner, scope)
    val hasFilter = taskFilterSummaryVisible(filter, viewName)
    var showFilters by remember(owner, scope) { mutableStateOf(false) }
    val source = filter.source
    val archived = source == BoardSource.ARCHIVED
    if (source.live && (vm.page == Page.TASKS || detail)) {
        DisposableEffect(vm) {
            vm.setTaskBoardVisible(true)
            onDispose { vm.setTaskBoardVisible(false) }
        }
    }
    val boards = vm.boards
    val canCreate = if (all) boards.isNotEmpty() else vm.connected
    val archiveTargets: Set<String> = when {
        !source.archive -> emptySet()
        all -> vm.computers.filter { it.enabled && it.online }.mapTo(mutableSetOf()) { it.id }
        vm.connected -> setOfNotNull(vm.computer?.id)
        else -> emptySet()
    }
    val archiveReady = archiveTargets.isNotEmpty()
    if (archiveReady) {
        DisposableEffect(vm, owner, scope, archiveTargets) {
            val lease = vm.acquireArchiveLease(owner, scope)
            onDispose { lease?.let(vm::releaseArchiveLease) }
        }
        // Neither the result nor its loading state is a trigger. Empty results must stay idle.
        LaunchedEffect(vm, owner, scope, archiveTargets) { vm.refreshArchivesFor(archiveTargets) }
    }
    val busy = source.live && vm.loading || archiveReady && vm.archiveLoading
    val archiveIssue = if (archiveReady) vm.archiveIssue else null
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now()
    val dates = rememberBoardDates()
    val activeRows = remember(boards, source.live) {
        if (source.live) boardEntries(boards) else emptyList()
    }
    val archives = if (archiveReady) vm.archivedBoards else emptyList()
    val archiveRows = remember(archives, archiveTargets) {
        boardEntries(archives.filter { it.computer.id in archiveTargets }, archived = true)
    }
    val entries = remember(activeRows, archiveRows) { combineBoardRows(activeRows, archiveRows) }
    var query by rememberSaveable(owner, scope) { mutableStateOf<String?>(null) }
    var folded by rememberSaveable(owner, scope) { mutableIntStateOf(0) }
    val term = query.orEmpty().trim()
    val search = rememberBoardSearch(vm, term, source)
    val devices = if (all) vm.computers else listOfNotNull(vm.computer)
    val rows = if (term.isEmpty()) entries else {
        val buddies = if (search.hits.isEmpty()) emptyMap() else vm.buddyLists
        remember(entries, term, search.hits, devices, source, buddies) {
            boardSearchRows(entries, term, search.hits, devices, source, buddies)
        }
    }
    val filtered = term.isNotEmpty() || hasFilter
    val (taskCount, groups) = remember(rows, filter, today) {
        filteredBoardSections(rows, today, filter)
    }
    val animateRows = term.isEmpty() && vm.animate && LocalContinuousMotion.current
    val runningAngle = rememberRunningAngle(scroll, groups, folded)
    var exposed by remember(scope, groups, folded, detail) {
        mutableStateOf<Pair<String, TaskPanel>?>(null)
    }
    LaunchedEffect(scroll, scope, groups, folded, detail) {
        snapshotFlow { scroll.isScrollInProgress }.collect { if (it) exposed = null }
    }
    val resetPosition = {
        folded = 0
        scroll.requestScrollToItem(0)
    }
    fun changeSearch(value: String?) {
        if (query.orEmpty() != value.orEmpty()) resetPosition()
        query = value
    }
    fun editFilters() {
        exposed = null
        manager.clearFocus()
        showFilters = true
    }
    fun clearFilters() {
        manager.clearFocus()
        query = null
        vm.boardFilters.reset()
        resetPosition()
    }
    Column(Modifier.fillMaxSize().background(colors.background)) {
        WorkbenchSearch(query, tr(R.string.board_search_hint), ::changeSearch,
            searchLabel = tr(R.string.wb_search_tasks), detailVisible = detail,
            searchActions = { TaskFilterButton(hasFilter, ::editFilters) }, actions = {
                TaskFilterButton(hasFilter, ::editFilters)
                if (canCreate) Box {
                    var picker by remember { mutableStateOf(false) }
                    WorkbenchAdd(tr(R.string.wb_new_task)) {
                        if (all) picker = true else vm.fromTaskList { vm.newTask() }
                    }
                    LiteDropdownMenu(picker, { picker = false }, shape = RoundedCornerShape(18.dp)) {
                        boards.forEach { board ->
                            DropdownMenuItem(text = { Text(board.computer.name) },
                                leadingIcon = { Icon(Icons.Rounded.Computer, null) },
                                onClick = {
                                    picker = false
                                    vm.fromTaskList(board.computer) { vm.createOn(board.computer) }
                                })
                        }
                    }
                }
            }) {
            ScopePicker(vm) { pc ->
                vm.fromTaskList(pc) {
                    resetPosition()
                    vm.chooseScope(pc)
                }
            }
        }
        BackHandler(enabled = exposed != null) { exposed = null }
        AppliedTaskFilter(filter, viewName, ::editFilters, ::clearFilters)
        if (showFilters) key(owner, scope) {
            BoardFilterMenu(vm, owner, scope, filter, viewName, entries, rows, resetPosition) { showFilters = false }
        }
        val content: @Composable () -> Unit = {
            LazyColumn(state = scroll, modifier = Modifier.fillMaxSize(), overscrollEffect = null,
                contentPadding = PaddingValues(bottom = dockClearance)) {
                if (archiveIssue != null) item(key = "archive-issue") {
                    ListTransition(animateRows) { Issue(archiveIssue, vm::refreshArchives) }
                }
                if (term.isNotEmpty()) item(key = "search-summary", contentType = "summary") {
                    val label = when {
                        search.pending -> R.string.board_search_pending
                        search.incomplete -> R.string.board_search_partial
                        else -> R.string.board_search_count
                    }
                    Text(tr(label, taskCount), Modifier.padding(horizontal = 20.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (groups.isEmpty() && archiveIssue == null && (term.isEmpty() || !search.pending)) item(key = "empty") {
                    ListTransition(animateRows) {
                        if (busy) {
                            val progress = vm.boardProgress.takeIf { all && !archived }
                            Text(progress ?: tr(if (archived) R.string.menu_loading_archived else R.string.wb_syncing_tasks),
                                Modifier.padding(horizontal = 16.dp, vertical = 10.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        } else if (archived || vm.issue == null && vm.inboxError == null) {
                            val ready = if (archived) archiveReady else vm.boardReady && boards.isNotEmpty()
                            val emptyArchive = archived && entries.isEmpty() && term.isEmpty()
                            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(when {
                                    !ready -> Icons.Rounded.Computer
                                    emptyArchive -> Icons.Rounded.Archive
                                    filtered -> Icons.Rounded.SearchOff
                                    else -> Icons.Rounded.Forum
                                },
                                    null, Modifier.size(36.dp), tint = colors.onSurfaceVariant)
                                Spacer(Modifier.height(14.dp))
                                Text(when {
                                    !ready && vm.computers.none { it.online && it.enabled } -> tr(R.string.wb_no_computers)
                                    !ready && archived -> tr(R.string.menu_connect_archived)
                                    !ready && all -> tr(R.string.wb_tasks_unavailable)
                                    !ready -> tr(R.string.wb_select_device_above)
                                    emptyArchive -> tr(R.string.menu_empty_archived)
                                    filtered -> tr(R.string.wb_no_matches)
                                    all -> tr(R.string.wb_empty_all)
                                    else -> tr(R.string.wb_empty_device)
                                }, style = MaterialTheme.typography.titleMedium)
                                if (!ready && !detail) TextButton(onClick = vm::refresh) { Text(tr(R.string.wb_refresh)) }
                                if (filtered) TextButton(onClick = ::clearFilters) { Text(tr(R.string.wb_clear_filters)) }
                            }
                        }
                    }
                }
                for (section in Group.entries) {
                    val rows = groups[section] ?: continue
                    val mask = 1 shl section.ordinal
                    val collapsed = folded and mask != 0
                    item(key = "section/$section", contentType = "section") {
                        ListTransition(animateRows) {
                            GroupHeader(section, rows.size, collapsed, animateRows) { folded = folded xor mask }
                        }
                    }
                    if (!collapsed) itemsIndexed(rows, key = { _, entry -> entry.rowKey(section) },
                        contentType = { _, _ -> "task" }) { i, entry ->
                        val task = entry.task
                        val active = detail && selectedComputer == entry.computer.id && selectedId == entry.id
                        val row = Modifier.listPlacement(this, animateRows)
                        val rowKey = entry.rowKey(section)
                        TaskActionRow(task.takeUnless { detail || it.archived || !entry.listed }, exposed?.takeIf { it.first == rowKey }?.second,
                            if (dual) row.semantics { selected = active } else row,
                            if (active) colors.primaryContainer else colors.background,
                            reveal = { next -> exposed = next?.let { rowKey to it } },
                            open = {
                                when {
                                    exposed != null -> exposed = null
                                    entry.hit != null -> if (!detail || active || vm.allowPaneSwitch()) {
                                        manager.clearFocus()
                                        vm.openSearchHit(entry.hit)
                                    }
                                    active -> manager.clearFocus()
                                    detail -> if (vm.allowPaneSwitch()) {
                                        manager.clearFocus()
                                        vm.showTaskBesideList(entry.computer, task)
                                    }
                                    else -> {
                                        if (dual) manager.clearFocus()
                                        vm.openBoardTask(entry.computer, task, entry.id)
                                    }
                                }
                            },
                            change = { action -> vm.changeTask(entry.computer, task, action) }
                        ) {
                            val preview by remember(vm, entry) {
                                derivedStateOf { vm.taskPreview(entry.computer.id, task) }
                            }
                            val (buddy, avatar) = vm.boardBuddy(entry)
                            BoardRow(entry, section, today, dates, vm.compact, i == rows.lastIndex,
                                buddy, avatar, dual && all, term, runningAngle, preview)
                        }
                    }
                }
            }
        }
        val canRefresh = source.live && !detail || archiveReady
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (canRefresh) BoardRefresh(
                onRefresh = {
                    if (source.live && !detail) vm.refreshTasksAndWait(false)
                    if (archiveReady && vm.filterOwner == owner && vm.boardViewScope == scope &&
                        vm.tab == Tab.TASKS && vm.boardFilters.filter(owner, scope).source.archive)
                        vm.refreshTasksAndWait(true)
                },
                scopeKey = scope to source,
                actionLabel = tr(R.string.wb_refresh_tasks),
                content = content
            ) else content()
            val pending = groups[Group.ACTION]
            if (!pending.isNullOrEmpty()) key(owner, scope, term, filter) {
                val mask = 1 shl Group.ACTION.ordinal
                val preceding = (if (archiveIssue != null) 1 else 0) + (if (term.isNotEmpty()) 1 else 0)
                BoardPendingHint(scroll, pending, folded and mask != 0, preceding, onExpand = {
                    exposed = null
                    folded = folded and mask.inv()
                }) { entry, size ->
                    val (buddy, avatar) = vm.boardBuddy(entry)
                    BoardAvatar(entry, buddy, avatar, size)
                }
            }
        }
    }
}

@Composable
private fun ScopePicker(vm: LiteModel, choose: (Computer?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val all = vm.allDevices
    val current = vm.computer
    var expanded by remember { mutableStateOf(false) }
    val angle = animateFloatAsState(
        if (expanded) 180f else 0f,
        if (vm.animate) spring(dampingRatio = .92f, stiffness = 730f) else snap(),
        label = "Device picker"
    )
    Box {
        Row(
            Modifier.clip(CircleShape).clickable(role = Role.Button) { expanded = true }
                .heightIn(min = 48.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val ready = vm.boardReady && vm.boards.isNotEmpty()
            Box(Modifier.size(6.dp).background(if (ready) colors.secondary else colors.outline, CircleShape))
            Text(if (all) tr(R.string.wb_all_devices) else current?.name ?: tr(R.string.wb_select_device),
                Modifier.padding(horizontal = 6.dp).weight(1f, fill = false),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            Icon(Icons.Rounded.KeyboardArrowDown, tr(R.string.wb_select_device),
                Modifier.size(20.dp).graphicsLayer { rotationZ = angle.value }, tint = colors.onSurfaceVariant)
        }
        LiteDropdownMenu(
            expanded = expanded, onDismissRequest = { expanded = false },
            modifier = Modifier.width(248.dp).heightIn(max = 352.dp),
            shape = RoundedCornerShape(18.dp), containerColor = colors.surface
        ) {
            val choices = remember(vm.computers) {
                vm.computers.distinctBy { it.id }
                    .sortedBy { if (!it.online) 2 else if (!it.enabled) 1 else 0 }
            }
            for (pc in listOf(null) + choices) {
                val chosen = if (pc == null) all else !all && pc.id == current?.id
                val unavailable = when {
                    pc == null -> null
                    !pc.online -> tr(R.string.wb_offline)
                    !pc.enabled -> tr(R.string.wb_remote_off)
                    else -> null
                }
                DropdownMenuItem(
                    modifier = Modifier.semantics { selected = chosen },
                    enabled = unavailable == null,
                    text = {
                        Column {
                            Text(pc?.name ?: tr(R.string.wb_all_devices), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal)
                            if (unavailable != null) Text(unavailable,
                                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        }
                    },
                    leadingIcon = {
                        Icon(if (pc == null) Icons.Rounded.Devices else Icons.Rounded.Computer,
                            null, Modifier.size(18.dp), tint = if (chosen) colors.primary else LocalContentColor.current)
                    },
                    trailingIcon = {
                        if (chosen) Icon(Icons.Rounded.Check, tr(R.string.wb_selected), Modifier.size(18.dp), tint = colors.primary)
                    },
                    onClick = {
                        expanded = false
                        if (!chosen || !vm.boardReady) choose(pc)
                    }
                )
                if (pc == null && choices.isNotEmpty()) HorizontalDivider(color = colors.outlineVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T : Any> ProjectSheet(
    options: List<T>, selected: T?, all: String?, title: (T) -> String, detail: (T) -> String,
    onDismiss: () -> Unit, onChoose: (T?) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    LiteModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surface) {
        Text(tr(R.string.wb_select_project), Modifier.padding(start = 20.dp, bottom = 10.dp),
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        LazyColumn(contentPadding = PaddingValues(bottom = 20.dp)) {
            val choices = if (all == null) options else listOf(null) + options
            itemsIndexed(choices) { _, item ->
                val path = item?.let(detail).orEmpty().trimEnd('/', '\\')
                val name = item?.let(title) ?: all.orEmpty()
                val parent = path.removeSuffix(name).trimEnd('/', '\\')
                val chosen = item == selected
                Row(Modifier.fillMaxWidth().clickable { onChoose(item) }.heightIn(min = 48.dp)
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(when {
                        item == null -> Icons.Rounded.FolderCopy
                        path.isEmpty() -> Icons.Rounded.Forum
                        else -> Icons.Rounded.FolderOpen
                    }, null, Modifier.size(21.dp), tint = if (chosen) colors.primary else colors.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                        if (parent.isNotBlank()) Text(parent, color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (chosen) Icon(Icons.Rounded.Check, tr(R.string.wb_selected), tint = colors.primary)
                }
            }
        }
    }
}

@Composable
fun RecentProjectSheet(options: List<String>, selected: String, dismiss: () -> Unit, choose: (String) -> Unit) {
    ProjectSheet(options, selected, null, { it.projectName() }, { it }, dismiss) { it?.let(choose) }
}

@Composable
private fun Group.tint(): Color = when (this) {
    Group.PINNED -> MaterialTheme.colorScheme.primary
    Group.ACTION -> MaterialTheme.colorScheme.tertiary
    Group.RUNNING -> MaterialTheme.colorScheme.primary
    Group.DONE -> MaterialTheme.colorScheme.secondary
    Group.RECENT, Group.ARCHIVED -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun GroupHeader(section: Group, count: Int, collapsed: Boolean, animate: Boolean, toggle: () -> Unit) {
    ListSectionHeader(section.label, count, collapsed, animate, section.tint(), toggle = toggle)
}

@Composable
internal fun ListSectionHeader(title: String, count: Int, collapsed: Boolean, animate: Boolean,
                               tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
                               toggle: () -> Unit) {
    val angle = animateFloatAsState(if (collapsed) -90f else 0f,
        if (animate) spring(dampingRatio = .92f, stiffness = 730f) else snap(), label = "Task section")
    // Keep the hit target as wide as its pane. Only the row content has a gutter.
    Row(Modifier.fillMaxWidth()
        .clickable(role = Role.Button,
            onClickLabel = tr(if (collapsed) R.string.wb_expand else R.string.wb_collapse), onClick = toggle)
        .padding(horizontal = 20.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.semantics { heading() }, fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(count.toString(), Modifier.padding(start = 7.dp)
            .background(tint.copy(alpha = .14f), CircleShape).padding(horizontal = 7.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall, color = tint)
        Spacer(Modifier.weight(1f))
        Icon(Icons.Rounded.KeyboardArrowDown, if (collapsed) tr(R.string.wb_expand) else tr(R.string.wb_collapse),
            Modifier.size(18.dp).graphicsLayer { rotationZ = angle.value }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun BoardRow(
    entry: BoardEntry, section: Group, today: LocalDate, dates: BoardDates, compact: Boolean,
    last: Boolean, buddy: String?, avatar: String?, showComputer: Boolean, term: String,
    runningAngle: State<Float>?, currentPreview: String = entry.preview
) {
    val colors = MaterialTheme.colorScheme
    val task = entry.task
    val error = entry.error
    val tint = when {
        error -> colors.error
        entry.unread -> Group.RECENT.tint()
        else -> entry.group.tint()
    }
    val stamp = remember(entry.time, today, dates) { dates.stamp(entry.time, today) }
    val title = remember(entry.title, term, colors.primary) { boardHighlight(entry.title, term, colors.primary) }
    val snippet = entry.hit?.snippet?.takeIf { it.isNotBlank() }
    val preview = remember(entry, term, showComputer, colors.primary, currentPreview) {
        val text = snippet ?: currentPreview.takeIf { it.isNotBlank() && it != entry.title }
        val summary = if (term.isNotEmpty() && text != null) boardExcerpt(text, term) else text
        val value = if (showComputer) listOfNotNull(entry.computer.name, summary).joinToString(" · ") else summary
        value?.let { boardHighlight(it, term, colors.primary) }
    }
    WorkbenchListRow(title, preview, stamp, entry.unread, compact, last,
        previewLines = if (snippet != null) 2 else 1,
        beforeTitle = {
            if (!task.archived && task.manuallyCompleted && entry.group != Group.DONE) {
                Icon(Icons.Rounded.CheckCircle, tr(R.string.wb_marked_done), Modifier.size(14.dp), tint = colors.secondary)
                Spacer(Modifier.width(4.dp))
            }
        },
        status = if (error || section == Group.PINNED && entry.group == Group.DONE) ({
            Icon(if (error) Icons.Rounded.Error else Icons.Rounded.CheckCircle, null, Modifier.size(13.dp), tint = tint)
            Spacer(Modifier.width(3.dp))
            Text(if (error) tr(R.string.wb_error) else entry.group.label, color = tint, style = MaterialTheme.typography.labelMedium)
        }) else null
    ) { size ->
        RunningRingBox(running = entry.active, size = size, angle = runningAngle) {
            BoardAvatar(entry, buddy, avatar, size)
        }
    }
}

@Composable
internal fun BoardAvatar(entry: BoardEntry, buddy: String?, avatar: String?, size: Dp) {
    val colors = MaterialTheme.colorScheme
    val task = entry.task
    val error = entry.error
    val tint = when {
        error -> colors.error
        entry.unread -> Group.RECENT.tint()
        else -> entry.group.tint()
    }
    val icon = when {
        error -> Icons.Rounded.ErrorOutline
        entry.group == Group.ARCHIVED -> Icons.Rounded.Archive
        entry.group == Group.ACTION && !entry.unread -> Icons.Rounded.PanTool
        task.agent == "codex" -> Icons.Rounded.Terminal
        task.agent == "claude-code" -> Icons.Rounded.Code
        task.agent == "pi" -> Icons.Rounded.AutoAwesome
        else -> Icons.Rounded.Forum
    }
    if (buddy != null || avatar != null) BuddyAvatar(buddy ?: tr(R.string.wb_buddy), avatar, size)
    else Box(Modifier.size(size).background(tint.copy(alpha = .12f), CircleShape),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(if (size >= 28.dp) 17.dp else size * 0.56f), tint = tint)
    }
}

/** Flat task, buddy and group rows share the avatar column, text baselines and timestamp gutter. */
@Composable
internal fun WorkbenchListRow(
    title: AnnotatedString, preview: AnnotatedString?, stamp: String, unread: Boolean, compact: Boolean,
    last: Boolean, modifier: Modifier = Modifier, previewLines: Int = 1,
    beforeTitle: @Composable () -> Unit = {}, status: (@Composable () -> Unit)? = null,
    avatar: @Composable (Dp) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val size = if (compact) 28.dp else 34.dp
    val horizontal = 19.dp
    Column(Modifier.fillMaxWidth()) {
        Row(modifier.fillMaxWidth().padding(horizontal = horizontal, vertical = if (compact) 7.dp else 11.dp)
            .heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(size), contentAlignment = Alignment.Center) { avatar(size) }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    beforeTitle()
                    Text(title, Modifier.weight(1f), fontSize = if (compact) 15.sp else 16.sp,
                        lineHeight = 21.sp, fontWeight = FontWeight.Medium, color = colors.onSurface,
                        maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(8.dp))
                    if (unread) {
                        UnreadDot()
                        Spacer(Modifier.width(5.dp))
                    }
                    if (status != null) status()
                    else if (stamp.isNotEmpty()) Text(stamp, maxLines = 1,
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (preview != null) Text(preview, color = colors.onSurfaceVariant, fontSize = 13.sp,
                    lineHeight = 19.sp, maxLines = previewLines, overflow = TextOverflow.Ellipsis)
            }
        }
        if (!last) HorizontalDivider(Modifier.padding(start = horizontal + size + 10.dp, end = horizontal),
            color = colors.outlineVariant.copy(alpha = .55f))
    }
}

@Composable
private fun RunningRingBox(
    running: Boolean, size: Dp, angle: State<Float>?, content: @Composable BoxScope.() -> Unit
) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        content()
        if (running) {
            val accent = MaterialTheme.colorScheme.primary
            if (angle != null) {
                Canvas(Modifier.matchParentSize().graphicsLayer { rotationZ = angle.value }) {
                    drawRunningArc(accent, 0.9f, -90f)
                }
            } else {
                Canvas(Modifier.matchParentSize()) { drawRunningArc(accent, 0.65f, -90f) }
            }
        }
    }
}

private fun DrawScope.drawRunningArc(color: Color, alpha: Float, start: Float) {
    val gap = 2.dp.toPx()
    val stroke = 1.5.dp.toPx()
    drawArc(
        color = color.copy(alpha = alpha),
        startAngle = start,
        sweepAngle = 270f,
        useCenter = false,
        topLeft = Offset(-gap, -gap),
        size = Size(size.width + gap * 2f, size.height + gap * 2f),
        style = Stroke(width = stroke, cap = StrokeCap.Round)
    )
}
