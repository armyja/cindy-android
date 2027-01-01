package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.UnreadRuns
import dev.armyja.cindylite.tasks.hasUnreadResult
import dev.armyja.cindylite.tasks.isPending
import dev.armyja.cindylite.tasks.Task
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class Group(private val labelId: Int) {
    ACTION(R.string.wb_action_required), PINNED(R.string.wb_pinned), RUNNING(R.string.wb_running),
    RECENT(R.string.wb_recent), DONE(R.string.wb_completed), ARCHIVED(R.string.menu_archived);

    val label: String get() = tr(labelId)
}

internal enum class Period(private val labelId: Int) {
    TODAY(R.string.wb_today), YESTERDAY(R.string.wb_yesterday), WEEK(R.string.wb_week);

    val label: String get() = tr(labelId)
}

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
) {
    val id = task.id
    // Device IDs may themselves contain slashes. Prefix the length to keep keys unambiguous.
    val key = boardTaskKey(computer.id, id)
    // Both the lazy list and the open swipe/menu state identify a position within a section.
    fun rowKey(section: Group) = "${section.name}/$key"
    val unread = task.hasUnreadResult(alert, runs)
    val error = alert?.kind == "error" || runs?.hasFailure == true
    val active = taskListRunning(task)
    val group = when {
        task.archived -> Group.ARCHIVED
        task.isPending(alert, runs) -> Group.ACTION
        active -> Group.RUNNING
        task.manuallyCompleted -> Group.DONE
        else -> Group.RECENT
    }
    val section = if (!task.archived && group != Group.ACTION && task.pinnedAt != null) Group.PINNED else group
    val title = task.title
    val preview = task.preview
    val path = task.workingDir.orEmpty()
    val time = task.updatedAt.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()) }

    fun matches(query: String, project: String?, status: Group?, period: Period?, today: LocalDate): Boolean {
        if (task.archived != (status == Group.ARCHIVED)) return false
        if (project != null && project != path) return false
        when (status) {
            null -> Unit
            Group.PINNED -> if (task.pinnedAt == null) return false
            Group.RUNNING -> if (!active) return false
            else -> if (status != group) return false
        }
        if (period != null) {
            val day = time?.toLocalDate() ?: return false
            when (period) {
                Period.TODAY -> if (day != today) return false
                Period.YESTERDAY -> if (day != today.minusDays(1)) return false
                Period.WEEK -> if (day !in today.minusDays(6)..today) return false
            }
        }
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

internal data class BoardSections(val count: Int, val groups: Map<Group, List<BoardEntry>>)

/** Board and search results already have one entry per computer/task. Count and filter
 * each once. A running task can also be pinned and/or waiting for user input. */
internal fun boardSections(
    rows: List<BoardEntry>, today: LocalDate, status: Group? = null, project: String? = null, period: Period? = null
): BoardSections {
    val groups = mutableMapOf<Group, MutableList<BoardEntry>>()
    fun add(section: Group, entry: BoardEntry) {
        groups.getOrPut(section) { mutableListOf() }.add(entry)
    }
    var count = 0
    for (entry in rows) {
        if (!entry.matches("", project, status, period, today)) continue
        count++
        if (status != null) {
            add(status, entry)
        } else if (entry.task.archived) {
            add(Group.ARCHIVED, entry)
        } else {
            if (entry.group == Group.ACTION) add(Group.ACTION, entry)
            if (entry.task.pinnedAt != null) add(Group.PINNED, entry)
            if (entry.active) add(Group.RUNNING, entry)
            else if (entry.group != Group.ACTION && entry.task.pinnedAt == null) add(entry.group, entry)
        }
    }
    return BoardSections(count, groups)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskBoard(vm: LiteModel, scroll: LazyListState, dual: Boolean = false) {
    val all = vm.allDevices
    val detail = dual && vm.page == Page.CHAT
    val selectedId by remember(vm) { derivedStateOf { vm.selected?.id } }
    val selectedComputer = if (detail) vm.computer?.id else null
    val manager = LocalFocusManager.current
    val scope = if (all) "all" else vm.computer?.let { "device/${it.id}" } ?: "none"
    var status by rememberSaveable(scope) { mutableStateOf<Group?>(null) }
    val archived = status == Group.ARCHIVED
    val boards = if (archived) vm.archivedBoards else vm.boards
    // Creating a new task still targets a live, authorized computer, even while viewing archives.
    val destinations = if (archived && all) vm.boards else boards
    val canCreate = if (all) destinations.isNotEmpty() else vm.connected
    val archiveTargets: Set<String> = when {
        !archived -> emptySet()
        all -> vm.computers.filter { it.enabled && it.online }.mapTo(mutableSetOf()) { it.id }
        vm.connected -> setOfNotNull(vm.computer?.id)
        else -> emptySet()
    }
    val archiveReady = archiveTargets.isNotEmpty()
    if (archiveReady) {
        // Neither the result nor its loading state is a trigger. Empty results must stay idle.
        LaunchedEffect(scope, archiveTargets) { vm.refreshArchives() }
    }
    val busy = if (archived) vm.archiveLoading else vm.loading
    val archiveIssue = if (archiveReady) vm.archiveIssue else null
    val refresh: () -> Unit = if (archived) vm::refreshArchives else vm::refresh
    val colors = MaterialTheme.colorScheme
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState == Lifecycle.State.RESUMED) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState == Lifecycle.State.RESUMED
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val animateRunning = vm.animate && resumed
    val today = LocalDate.now()
    val dates = rememberBoardDates()
    val entries = remember(boards, archived, archiveTargets) {
        val visible = if (archived) boards.filter { it.computer.id in archiveTargets } else boards
        boardEntries(visible, archived)
    }
    var searching by rememberSaveable(scope) { mutableStateOf(false) }
    var searchFocused by remember(scope) { mutableStateOf(false) }
    var query by rememberSaveable(scope) { mutableStateOf("") }
    var project by rememberSaveable(scope) { mutableStateOf<String?>(null) }
    var period by rememberSaveable(scope) { mutableStateOf<Period?>(null) }
    var folded by rememberSaveable(scope) { mutableIntStateOf(0) }
    val term = if (searching) query.trim() else ""
    val search = rememberBoardSearch(vm, term, archived)
    val devices = if (all) vm.computers else listOfNotNull(vm.computer)
    val rows = if (term.isEmpty()) entries else {
        val buddies = if (search.hits.isEmpty()) emptyMap() else vm.buddyLists
        remember(entries, term, search.hits, devices, archived, buddies) {
            boardSearchRows(entries, term, search.hits, devices, archived, buddies)
        }
    }
    val projects = remember(entries, rows) {
        (entries.asSequence() + rows.asSequence().filterNot { it.listed }).map { it.path }.distinct().sorted().toList()
    }
    val filtered = term.isNotEmpty() || status != null || period != null || project != null
    val (taskCount, groups) = remember(rows, project, status, period, today) {
        boardSections(rows, today, status, project, period)
    }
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
    val closeSearch = {
        searching = false
        if (query.isNotEmpty()) {
            query = ""
            resetPosition()
        }
    }
    BackHandler(enabled = searching && (!detail || searchFocused), onBack = closeSearch)
    BackHandler(enabled = exposed != null) { exposed = null }
    Column(Modifier.fillMaxSize().background(colors.background)) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (searching) {
                val focus = remember { FocusRequester() }
                OutlinedTextField(query, { query = it; resetPosition() },
                    modifier = Modifier.weight(1f).focusRequester(focus).onFocusChanged { searchFocused = it.isFocused },
                    singleLine = true,
                    shape = RoundedCornerShape(20.dp), placeholder = {
                        Text(tr(R.string.board_search_hint), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { manager.clearFocus() }))
                TextButton(onClick = closeSearch) { Text(tr(R.string.wb_cancel)) }
                LaunchedEffect(Unit) { if (!detail || query.isEmpty()) focus.requestFocus() }
            } else {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    ScopePicker(vm) { pc ->
                        vm.fromTaskList(pc) {
                            resetPosition()
                            vm.chooseScope(pc)
                        }
                    }
                }
                if (entries.isNotEmpty() || devices.any { it.enabled && it.online }) IconButton(onClick = { searching = true }) {
                    Icon(Icons.Rounded.Search, tr(R.string.wb_search_tasks), Modifier.size(22.dp))
                }
                if (canCreate) Box {
                    var picker by remember { mutableStateOf(false) }
                    IconButton(onClick = { if (all) picker = true else vm.fromTaskList { vm.newTask() } }) {
                        Icon(Icons.Rounded.AddCircle, tr(R.string.wb_new_task), Modifier.size(26.dp), tint = colors.primary)
                    }
                    LiteDropdownMenu(picker, { picker = false }, shape = RoundedCornerShape(18.dp)) {
                        destinations.forEach { board ->
                            DropdownMenuItem(text = { Text(board.computer.name) },
                                leadingIcon = { Icon(Icons.Rounded.Computer, null) },
                                onClick = {
                                    picker = false
                                    vm.fromTaskList(board.computer) { vm.createOn(board.computer) }
                                })
                        }
                    }
                }
            }
        }
        BoardFilters(projects, project, status, period,
            { project = it; resetPosition() }, { status = it; resetPosition() }, { period = it; resetPosition() })
        val content: @Composable () -> Unit = {
            LazyColumn(state = scroll, modifier = Modifier.fillMaxSize(), overscrollEffect = null,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = dockClearance)) {
                if (archiveIssue != null) item(key = "archive-issue") { Issue(archiveIssue, refresh) }
                if (term.isNotEmpty()) item(key = "search-summary", contentType = "summary") {
                    val label = when {
                        search.pending -> R.string.board_search_pending
                        search.incomplete -> R.string.board_search_partial
                        else -> R.string.board_search_count
                    }
                    Text(tr(label, taskCount), Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (groups.isEmpty() && archiveIssue == null && (term.isEmpty() || !search.pending)) item(key = "empty") {
                    if (busy) {
                        Text(tr(if (archived) R.string.menu_loading_archived else R.string.wb_syncing_tasks),
                            Modifier.padding(vertical = 10.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    } else if (archived || vm.issue == null && vm.inboxError == null) {
                        val ready = if (archived) archiveReady else vm.boardReady && boards.isNotEmpty()
                        val emptyArchive = archived && entries.isEmpty() && term.isEmpty()
                        Column(Modifier.fillMaxWidth().padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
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
                            else if (filtered && !emptyArchive) TextButton(onClick = {
                                project = null; period = null
                                if (!archived) status = null
                                closeSearch(); resetPosition()
                            }) { Text(tr(R.string.wb_clear_filters)) }
                        }
                    }
                }
                for (section in Group.entries) {
                    val rows = groups[section] ?: continue
                    val mask = 1 shl section.ordinal
                    val collapsed = folded and mask != 0
                    item(key = "section/$section", contentType = "section") {
                        GroupHeader(section, rows.size, collapsed, vm.animate) { folded = folded xor mask }
                    }
                    if (!collapsed) itemsIndexed(rows, key = { _, entry -> entry.rowKey(section) },
                        contentType = { _, _ -> "task" }) { i, entry ->
                        val motion = if (vm.animate && term.isEmpty()) Modifier.animateItem(
                            fadeInSpec = tween(120), placementSpec = spring(dampingRatio = 1f, stiffness = 580f),
                            fadeOutSpec = tween(80)
                        ) else Modifier
                        val id = entry.task.buddyId
                        val local = if (id == null) null else vm.buddyLists[entry.computer]?.firstOrNull { it.id == id }
                        val cloud = if (id == null) null else vm.conversations.actors.firstOrNull {
                            it.externalId == id && it.homeDeviceId == entry.computer.id
                        }
                        val task = entry.task
                        val active = detail && selectedComputer == entry.computer.id && selectedId == entry.id
                        val row = motion.clip(RoundedCornerShape(16.dp))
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
                            BoardRow(entry, section, today, dates, vm.compact, i == rows.lastIndex,
                                task.buddyName ?: local?.name ?: cloud?.name,
                                task.avatar ?: local?.avatar ?: cloud?.avatar, dual && all, term,
                                animateRunning)
                        }
                    }
                }
            }
        }
        val canRefresh = if (archived) archiveReady else !detail
        if (canRefresh) BoardRefresh(busy, refresh, content) else content()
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

@Composable
internal fun BoardFilters(
    projects: List<String>, project: String?, status: Group?, period: Period?,
    projectChanged: (String?) -> Unit, statusChanged: (Group?) -> Unit, periodChanged: (Period?) -> Unit
) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
        .padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        if (projects.size > 1 || project != null) BoardFilter(tr(R.string.wb_all_projects), project, projects, { it.projectName() },
            detail = { it }, update = projectChanged)
        BoardFilter(tr(R.string.wb_all_statuses), status, Group.entries,
            { it.label }, update = statusChanged)
        BoardFilter(tr(R.string.wb_all_time), period, Period.entries, { it.label }, update = periodChanged)
    }
}

@Composable
private fun <T : Any> BoardFilter(
    all: String, selected: T?, options: List<T>, title: (T) -> String, detail: ((T) -> String)? = null,
    update: (T?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box {
        Surface(onClick = { expanded = true }, shape = CircleShape,
            color = if (selected == null) colors.surfaceContainerHigh else colors.primaryContainer,
            contentColor = if (selected == null) colors.onSurfaceVariant else colors.onPrimaryContainer) {
            Row(Modifier.padding(start = 12.dp, end = 7.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(selected?.let(title) ?: all, Modifier.widthIn(max = 130.dp),
                    style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(16.dp))
            }
        }
        if (detail != null) {
            if (expanded) ProjectSheet(options, selected, all, title, detail,
                onDismiss = { expanded = false }) { expanded = false; update(it) }
            return@Box
        }
        LiteDropdownMenu(expanded, { expanded = false }, shape = RoundedCornerShape(18.dp)) {
            for (option in listOf(null) + options) {
                DropdownMenuItem(text = {
                    Text(option?.let(title) ?: all, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }, onClick = { expanded = false; update(option) }, trailingIcon = {
                    if (option == selected) Icon(Icons.Rounded.Check, null, tint = colors.primary)
                })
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
    ListSectionHeader(section.label, count, collapsed, animate, section.tint(), toggle)
}

@Composable
internal fun ListSectionHeader(title: String, count: Int, collapsed: Boolean, animate: Boolean,
                               tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, toggle: () -> Unit) {
    val angle = animateFloatAsState(if (collapsed) -90f else 0f,
        if (animate) spring(dampingRatio = .92f, stiffness = 730f) else snap(), label = "Task section")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClickLabel = if (collapsed) tr(R.string.wb_expand) else tr(R.string.wb_collapse), onClick = toggle)
        .padding(horizontal = 4.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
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
    animateRunning: Boolean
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
    val preview = remember(entry, term, showComputer, colors.primary) {
        val text = snippet ?: entry.preview.takeIf { it.isNotBlank() && it != entry.title }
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
        val icon = when {
            error -> Icons.Rounded.ErrorOutline
            entry.group == Group.ARCHIVED -> Icons.Rounded.Archive
            entry.group == Group.ACTION && !entry.unread -> Icons.Rounded.PanTool
            task.agent == "codex" -> Icons.Rounded.Terminal
            task.agent == "claude-code" -> Icons.Rounded.Code
            task.agent == "pi" -> Icons.Rounded.AutoAwesome
            else -> Icons.Rounded.Forum
        }
        RunningRingBox(running = entry.active, size = size, animate = animateRunning) {
            if (buddy != null || avatar != null) BuddyAvatar(buddy ?: tr(R.string.wb_buddy), avatar, size)
            else Box(Modifier.size(size).background(tint.copy(alpha = .12f), CircleShape),
                contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(17.dp), tint = tint) }
        }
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
    val horizontal = 3.dp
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
    running: Boolean, size: Dp, animate: Boolean, content: @Composable BoxScope.() -> Unit
) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        content()
        if (running) {
            val accent = MaterialTheme.colorScheme.primary
            if (animate) {
                val transition = rememberInfiniteTransition(label = "Task running ring")
                val angle by transition.animateFloat(
                    initialValue = 0f,
                    targetValue = 360f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 2400, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart
                    ),
                    label = "Task running ring angle"
                )
                Canvas(Modifier.matchParentSize()) { drawRunningArc(accent, 0.9f, angle) }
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
