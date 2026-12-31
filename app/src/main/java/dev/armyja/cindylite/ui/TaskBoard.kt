package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.material.icons.automirrored.rounded.Help
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.Task
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class Group(val label: String) {
    ACTION("需要你处理"), RUNNING("运行中"), DONE("已完成"), RECENT("最近更新")
}

private enum class Period(val label: String) {
    TODAY("今天"), YESTERDAY("昨天"), WEEK("近 7 天")
}

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val dateFormat = DateTimeFormatter.ofPattern("M月d日")
private val yearFormat = DateTimeFormatter.ofPattern("yyyy/M/d")

private fun String.projectName() = trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
    .ifBlank { if (isBlank()) "独立对话" else this }

private data class Entry(val task: Task?, val alert: Attention?) {
    val id = task?.id ?: requireNotNull(alert).taskId
    val group = when {
        alert?.kind == "error" || alert?.kind == "needs-interaction" -> Group.ACTION
        task?.needsInput == true && alert?.kind != "completed" -> Group.ACTION
        task?.running == true -> Group.RUNNING
        task?.completed == true || alert?.kind == "completed" -> Group.DONE
        else -> Group.RECENT
    }
    val title = task?.title ?: alert?.text?.takeIf { it.isNotBlank() } ?: "查看任务"
    val preview = alert?.text?.takeIf { it.isNotBlank() } ?: task?.preview.orEmpty()
    val path = task?.workingDir.orEmpty()
    val time = task?.updatedAt?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()) }

    fun matches(query: String, project: String?, status: Group?, period: Period?, today: LocalDate): Boolean {
        if (project != null && (task == null || project != path)) return false
        if (status != null && status != group) return false
        if (period != null) {
            val day = time?.toLocalDate() ?: return false
            when (period) {
                Period.TODAY -> if (day != today) return false
                Period.YESTERDAY -> if (day != today.minusDays(1)) return false
                Period.WEEK -> if (day !in today.minusDays(6)..today) return false
            }
        }
        return query.isEmpty() || title.contains(query, true) || path.contains(query, true) ||
            preview.contains(query, true) || task?.agent?.contains(query, true) == true ||
            task?.model?.contains(query, true) == true
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskBoard(vm: LiteModel, scroll: LazyListState, inbox: Boolean) {
    val computer = vm.computer ?: return
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now()
    val entries = remember(vm.tasks, vm.attention, inbox, today) {
        val alerts = vm.attention.distinctBy { it.taskId }.associateBy { it.taskId }.toMutableMap()
        buildList {
            vm.tasks.forEach { add(Entry(it, alerts.remove(it.id))) }
            alerts.values.forEach { add(Entry(null, it)) }
        }.filter { !inbox || it.group == Group.ACTION }
            .sortedByDescending { it.task?.updatedAt ?: Long.MAX_VALUE }
    }
    val projects = remember(entries) { entries.filter { it.task != null }.map { it.path }.distinct().sorted() }
    var searching by rememberSaveable(computer.id, inbox) { mutableStateOf(false) }
    var query by rememberSaveable(computer.id, inbox) { mutableStateOf("") }
    var project by rememberSaveable(computer.id, inbox) { mutableStateOf<String?>(null) }
    var status by rememberSaveable(computer.id, inbox) { mutableStateOf<Group?>(null) }
    var period by rememberSaveable(computer.id, inbox) { mutableStateOf<Period?>(null) }
    var folded by rememberSaveable(computer.id, inbox) { mutableIntStateOf(0) }
    val filtered = query.isNotBlank() || status != null || period != null || project != null
    val groups = remember(entries, query, project, status, period, today) {
        entries.filter { it.matches(query.trim(), project, status, period, today) }.groupBy { it.group }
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
    BackHandler(enabled = searching, onBack = closeSearch)
    Column(Modifier.fillMaxSize().background(colors.background)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (searching) {
                val focus = remember { FocusRequester() }
                val manager = LocalFocusManager.current
                OutlinedTextField(query, { query = it; resetPosition() },
                    modifier = Modifier.weight(1f).focusRequester(focus), singleLine = true,
                    shape = RoundedCornerShape(20.dp), placeholder = { Text("搜索任务、项目或模型") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { manager.clearFocus() }))
                TextButton(onClick = closeSearch) { Text("取消") }
                LaunchedEffect(Unit) { focus.requestFocus() }
            } else {
                Text(if (inbox) "待处理" else "任务", Modifier.semantics { heading() },
                    fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(groups.values.sumOf { it.size }.toString(), Modifier.padding(start = 9.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
                Row(Modifier.weight(1f).padding(start = 8.dp).clip(CircleShape)
                    .clickable { vm.navigate(Tab.DEVICES) }.heightIn(min = 48.dp).padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(6.dp).background(if (vm.connected) colors.secondary else colors.outline, CircleShape))
                    Text(computer.name, Modifier.padding(horizontal = 6.dp).weight(1f, fill = false),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Icon(Icons.Rounded.KeyboardArrowDown, "切换电脑", Modifier.size(17.dp), tint = colors.onSurfaceVariant)
                }
                if (entries.isNotEmpty()) IconButton(onClick = { searching = true }) {
                    Icon(Icons.Rounded.Search, "搜索任务", Modifier.size(22.dp))
                }
            }
        }
        if (entries.isNotEmpty() || filtered) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            if (projects.size > 1 || project != null) BoardFilter("全部项目", project, projects, { it.projectName() },
                detail = { it }) { project = it; resetPosition() }
            if (!inbox) BoardFilter("全部状态", status, Group.entries,
                { it.label }) { status = it; resetPosition() }
            BoardFilter("全部时间", period, Period.entries, { it.label }) { period = it; resetPosition() }
        }
        PullToRefreshBox(isRefreshing = vm.loading && entries.isNotEmpty(), onRefresh = vm::refresh) {
            LazyColumn(state = scroll, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
                if (groups.isEmpty()) item(key = "empty") {
                    if (vm.loading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
                    } else if (vm.connected && vm.issue == null && (!inbox || vm.inboxError == null)) {
                        Column(Modifier.fillMaxWidth().padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(if (filtered) Icons.Rounded.SearchOff else if (inbox) Icons.Rounded.Inbox else Icons.Rounded.Forum,
                                null, Modifier.size(36.dp), tint = colors.onSurfaceVariant)
                            Spacer(Modifier.height(14.dp))
                            Text(when {
                                filtered -> "没有符合条件的任务"
                                inbox -> "目前没有需要你处理的任务"
                                else -> "这台电脑上还没有任务"
                            }, style = MaterialTheme.typography.titleMedium)
                            if (filtered) TextButton(onClick = {
                                project = null; period = null; status = null; closeSearch(); resetPosition()
                            }) { Text("清除筛选") }
                        }
                    }
                }
                for (section in Group.entries) {
                    val rows = groups[section] ?: continue
                    val mask = 1 shl section.ordinal
                    val collapsed = folded and mask != 0
                    if (!inbox) item(key = "section/$section", contentType = "section") {
                        GroupHeader(section, rows.size, collapsed, vm.animate) { folded = folded xor mask }
                    }
                    if (!collapsed) itemsIndexed(rows, key = { _, entry -> "task/" + entry.id },
                        contentType = { _, _ -> "task" }) { i, entry ->
                        val motion = if (vm.animate) Modifier.animateItem(
                            fadeInSpec = tween(130), placementSpec = tween(180), fadeOutSpec = tween(90)
                        ) else Modifier
                        BoardRow(entry, today, vm.compact, inbox, i == 0, i == rows.lastIndex, motion) {
                            if (entry.task == null) vm.openId(entry.id) else vm.open(entry.task)
                        }
                    }
                }
            }
        }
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
        DropdownMenu(expanded, { expanded = false }, shape = RoundedCornerShape(18.dp)) {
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
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surface) {
        Text("选择项目", Modifier.padding(start = 20.dp, bottom = 10.dp),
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
                    if (chosen) Icon(Icons.Rounded.Check, "已选择", tint = colors.primary)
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
    Group.ACTION -> MaterialTheme.colorScheme.tertiary
    Group.RUNNING -> MaterialTheme.colorScheme.primary
    Group.DONE -> MaterialTheme.colorScheme.secondary
    Group.RECENT -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun GroupHeader(section: Group, count: Int, collapsed: Boolean, animate: Boolean, toggle: () -> Unit) {
    val angle by animateFloatAsState(if (collapsed) -90f else 0f, tween(if (animate) 150 else 0), label = "展开分组")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = toggle)
        .padding(horizontal = 4.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(section.label, Modifier.semantics { heading() }, fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(count.toString(), Modifier.padding(start = 7.dp)
            .background(section.tint().copy(alpha = .14f), CircleShape).padding(horizontal = 7.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall, color = section.tint())
        Spacer(Modifier.weight(1f))
        Icon(Icons.Rounded.KeyboardArrowDown, if (collapsed) "展开" else "收起",
            Modifier.size(18.dp).rotate(angle), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BoardRow(
    entry: Entry, today: LocalDate, compact: Boolean, inbox: Boolean,
    first: Boolean, last: Boolean, modifier: Modifier, open: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val task = entry.task
    val error = entry.alert?.kind == "error"
    val tint = if (error) colors.error else entry.group.tint()
    val top = if (!inbox || first) 16.dp else 0.dp
    val bottom = if (!inbox || last) 16.dp else 0.dp
    val stamp = remember(entry.time, today) {
        val updated = entry.time
        when {
            updated == null -> ""
            updated.toLocalDate() == today -> updated.format(clockFormat)
            updated.toLocalDate() == today.minusDays(1) -> "昨天"
            updated.year != today.year -> updated.format(yearFormat)
            else -> updated.format(dateFormat)
        }
    }
    val meta = remember(task) {
        if (task == null) "查看电脑上的任务" else {
            val engine = when (task.agent) {
                "cc", "claude-code" -> "Claude Code"
                "codex" -> "Codex"
                "pi" -> "Pi"
                else -> task.agent
            }
            listOfNotNull(task.workingDir?.projectName(), engine, task.model)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
        }
    }
    val horizontal = if (inbox) 13.dp else 3.dp
    val size = if (compact) 28.dp else 34.dp
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom))
        .background(if (inbox) colors.surface else Color.Transparent).clickable(onClick = open)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = horizontal, vertical = if (compact) 7.dp else 11.dp)) {
            val icon = when {
                error -> Icons.Rounded.ErrorOutline
                entry.group == Group.ACTION -> Icons.Rounded.PanTool
                task?.agent == "codex" -> Icons.Rounded.Terminal
                task?.agent == "claude-code" -> Icons.Rounded.Code
                task?.agent == "pi" -> Icons.Rounded.AutoAwesome
                else -> Icons.Rounded.Forum
            }
            Box(Modifier.size(size).background(tint.copy(alpha = .12f), RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(17.dp), tint = tint) }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.title, Modifier.weight(1f), fontSize = if (compact) 15.sp else 16.sp,
                        lineHeight = 21.sp, fontWeight = FontWeight.Medium, color = colors.onSurface,
                        maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(8.dp))
                    if (entry.group != Group.RECENT && (!compact || entry.group != Group.DONE)) {
                        Icon(when {
                            error -> Icons.Rounded.Error
                            entry.group == Group.ACTION -> Icons.AutoMirrored.Rounded.Help
                            entry.group == Group.DONE -> Icons.Rounded.CheckCircle
                            else -> Icons.Rounded.PlayCircle
                        }, null, Modifier.size(13.dp), tint = tint)
                        Spacer(Modifier.width(3.dp))
                        Text(when {
                            error -> "出错"
                            entry.group == Group.ACTION -> "待处理"
                            else -> entry.group.label
                        }, color = tint, style = MaterialTheme.typography.labelMedium)
                    }
                }
                if ((inbox || !compact || entry.group == Group.ACTION) &&
                    entry.preview.isNotBlank() && entry.preview != entry.title) {
                    Text(entry.preview, Modifier.padding(top = 3.dp), color = colors.onSurfaceVariant,
                        fontSize = 13.sp, lineHeight = 19.sp, maxLines = if (compact) 1 else 2,
                        overflow = TextOverflow.Ellipsis)
                }
                Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(meta, Modifier.weight(1f), color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (stamp.isNotEmpty()) Text(stamp, Modifier.padding(start = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        if (!last) HorizontalDivider(Modifier.padding(start = horizontal + size + 10.dp, end = horizontal),
            color = colors.outlineVariant.copy(alpha = .55f))
    }
}
