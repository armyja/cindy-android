package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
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
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.net.Computer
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

private data class Entry(val computer: Computer, val task: Task?, val alert: Attention?) {
    val id = task?.id ?: requireNotNull(alert).taskId
    // Device IDs may themselves contain slashes. Prefix the length to keep keys unambiguous.
    val key = "task/${computer.id.length}/${computer.id}/$id"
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
        return query.isEmpty() || computer.name.contains(query, true) ||
            title.contains(query, true) || path.contains(query, true) ||
            preview.contains(query, true) || task?.agent?.contains(query, true) == true ||
            task?.model?.contains(query, true) == true
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskBoard(vm: LiteModel, scroll: LazyListState, inbox: Boolean) {
    val all = vm.allDevices
    val scope = if (all) "all" else vm.computer?.let { "device/${it.id}" } ?: "none"
    val boards = vm.boards
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now()
    val entries = remember(boards, inbox, today) {
        buildList<Entry> {
            for (board in boards) {
                val alerts = board.attention.associateByTo(linkedMapOf<String, Attention>()) { it.taskId }
                board.tasks.forEach { add(Entry(board.computer, it, alerts.remove(it.id))) }
                alerts.values.forEach { add(Entry(board.computer, null, it)) }
            }
        }.distinctBy { it.key }.filter { !inbox || it.group == Group.ACTION }
            .sortedByDescending { it.task?.updatedAt ?: Long.MAX_VALUE }
    }
    val projects = remember(entries) { entries.filter { it.task != null }.map { it.path }.distinct().sorted() }
    var searching by rememberSaveable(scope, inbox) { mutableStateOf(false) }
    var query by rememberSaveable(scope, inbox) { mutableStateOf("") }
    var project by rememberSaveable(scope, inbox) { mutableStateOf<String?>(null) }
    var status by rememberSaveable(scope, inbox) { mutableStateOf<Group?>(null) }
    var period by rememberSaveable(scope, inbox) { mutableStateOf<Period?>(null) }
    var folded by rememberSaveable(scope, inbox) { mutableIntStateOf(0) }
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
                    shape = RoundedCornerShape(20.dp), placeholder = {
                        Text("任务、设备、项目或模型", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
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
                Box(Modifier.weight(1f).padding(start = 8.dp), contentAlignment = Alignment.CenterEnd) {
                    ScopePicker(vm) { pc ->
                        resetPosition()
                        vm.chooseScope(pc)
                    }
                }
                if (entries.isNotEmpty()) IconButton(onClick = { searching = true }) {
                    Icon(Icons.Rounded.Search, "搜索任务", Modifier.size(22.dp))
                }
                if (!inbox && (vm.connected || all && boards.isNotEmpty())) Box {
                    var picker by remember { mutableStateOf(false) }
                    IconButton(onClick = { if (all) picker = true else vm.newTask() }) {
                        Icon(Icons.Rounded.AddCircle, "新建任务", Modifier.size(26.dp), tint = colors.primary)
                    }
                    DropdownMenu(picker, { picker = false }, shape = RoundedCornerShape(18.dp)) {
                        boards.forEach { board ->
                            DropdownMenuItem(text = { Text(board.computer.name) },
                                leadingIcon = { Icon(Icons.Rounded.Computer, null) },
                                onClick = { picker = false; vm.createOn(board.computer) })
                        }
                    }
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
        BoardRefresh(vm.loading, vm::refresh) {
            LazyColumn(state = scroll, modifier = Modifier.fillMaxSize(), overscrollEffect = null,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
                if (groups.isEmpty()) item(key = "empty") {
                    if (vm.loading) {
                        Text("正在同步任务…", Modifier.padding(vertical = 10.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    } else if (vm.issue == null && (!inbox || vm.inboxError == null)) {
                        val ready = vm.boardReady && boards.isNotEmpty()
                        Column(Modifier.fillMaxWidth().padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(when {
                                !ready -> Icons.Rounded.Computer
                                filtered -> Icons.Rounded.SearchOff
                                inbox -> Icons.Rounded.Inbox
                                else -> Icons.Rounded.Forum
                            },
                                null, Modifier.size(36.dp), tint = colors.onSurfaceVariant)
                            Spacer(Modifier.height(14.dp))
                            Text(when {
                                !ready && vm.computers.none { it.online && it.enabled } -> "暂无可连接的电脑"
                                !ready && all -> "暂时无法读取电脑上的任务"
                                !ready -> "请在上方选择设备"
                                filtered -> "没有符合条件的任务"
                                inbox -> "目前没有需要你处理的任务"
                                all -> "这些电脑上还没有任务"
                                else -> "这台电脑上还没有任务"
                            }, style = MaterialTheme.typography.titleMedium)
                            if (!ready) TextButton(onClick = vm::refresh) { Text("刷新") }
                            else if (filtered) TextButton(onClick = {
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
                    if (!collapsed) itemsIndexed(rows, key = { _, entry -> entry.key },
                        contentType = { _, _ -> "task" }) { i, entry ->
                        val motion = if (vm.animate) Modifier.animateItem(
                            fadeInSpec = tween(120), placementSpec = spring(dampingRatio = 1f, stiffness = 580f),
                            fadeOutSpec = tween(80)
                        ) else Modifier
                        val id = entry.task?.buddyId
                        val local = if (id == null) null else vm.buddyLists[entry.computer]?.firstOrNull { it.id == id }
                        val cloud = if (id == null) null else vm.conversations.actors.firstOrNull {
                            it.externalId == id && it.homeDeviceId == entry.computer.id
                        }
                        BoardRow(entry, today, vm.compact, inbox, all, i == 0, i == rows.lastIndex, motion,
                            entry.task?.buddyName ?: local?.name ?: cloud?.name,
                            entry.task?.avatar ?: local?.avatar ?: cloud?.avatar) {
                            vm.openBoardTask(entry.computer, entry.task, entry.id)
                        }
                    }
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
        label = "选择设备"
    )
    Box {
        Row(
            Modifier.clip(CircleShape).clickable(role = Role.Button) { expanded = true }
                .heightIn(min = 48.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val ready = vm.boardReady && vm.boards.isNotEmpty()
            Box(Modifier.size(6.dp).background(if (ready) colors.secondary else colors.outline, CircleShape))
            Text(if (all) "全部设备" else current?.name ?: "选择设备",
                Modifier.padding(horizontal = 6.dp).weight(1f, fill = false),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Icon(Icons.Rounded.KeyboardArrowDown, "选择设备",
                Modifier.size(17.dp).graphicsLayer { rotationZ = angle.value }, tint = colors.onSurfaceVariant)
        }
        DropdownMenu(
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
                    !pc.online -> "离线"
                    !pc.enabled -> "未开启远程控制"
                    else -> null
                }
                DropdownMenuItem(
                    modifier = Modifier.semantics { selected = chosen },
                    enabled = unavailable == null,
                    text = {
                        Column {
                            Text(pc?.name ?: "全部设备", maxLines = 1, overflow = TextOverflow.Ellipsis,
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
                        if (chosen) Icon(Icons.Rounded.Check, "已选择", Modifier.size(18.dp), tint = colors.primary)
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
    val angle = animateFloatAsState(if (collapsed) -90f else 0f,
        if (animate) spring(dampingRatio = .92f, stiffness = 730f) else snap(), label = "展开分组")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = toggle)
        .padding(horizontal = 4.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(section.label, Modifier.semantics { heading() }, fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(count.toString(), Modifier.padding(start = 7.dp)
            .background(section.tint().copy(alpha = .14f), CircleShape).padding(horizontal = 7.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall, color = section.tint())
        Spacer(Modifier.weight(1f))
        Icon(Icons.Rounded.KeyboardArrowDown, if (collapsed) "展开" else "收起",
            Modifier.size(18.dp).graphicsLayer { rotationZ = angle.value }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BoardRow(
    entry: Entry, today: LocalDate, compact: Boolean, inbox: Boolean, showComputer: Boolean,
    first: Boolean, last: Boolean, modifier: Modifier, buddy: String?, avatar: String?, open: () -> Unit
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
            listOfNotNull(task.model, task.workingDir?.projectName(), engine)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
        }
    }
    val caption = remember(meta, showComputer, entry.computer.name, colors.primary) {
        buildAnnotatedString {
            if (showComputer) {
                withStyle(SpanStyle(color = colors.primary, fontWeight = FontWeight.Medium)) {
                    append(entry.computer.name)
                }
                if (meta.isNotBlank()) append(" · ")
            }
            append(meta)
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
            if (buddy != null || avatar != null) BuddyAvatar(buddy ?: "伙伴", avatar, size)
            else Box(Modifier.size(size).background(tint.copy(alpha = .12f), RoundedCornerShape(9.dp)),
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
                    if (showComputer) Icon(Icons.Rounded.Computer, null,
                        Modifier.padding(end = 4.dp).size(13.dp), tint = colors.primary)
                    Text(caption, Modifier.weight(1f), color = colors.onSurfaceVariant,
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
