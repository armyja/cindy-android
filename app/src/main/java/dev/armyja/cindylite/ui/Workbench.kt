package dev.armyja.cindylite.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.*
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.pendingCount

private val c @Composable get() = MaterialTheme.colorScheme
private val headings = listOf("伙伴", "任务", "待处理", "我的")
private val glyphs = listOf(Icons.Rounded.Groups, Icons.Rounded.Forum, Icons.Rounded.Inbox,
    Icons.Rounded.Person)
private val tile = RoundedCornerShape(16.dp)

@Composable
fun Workbench(vm: LiteModel, scroll: LazyListState) {
    val state = rememberSaveableStateHolder()
    val inboxScroll = key(vm.scopeId) { rememberLazyListState() }
    val focus = vm.tab
    var settings by rememberSaveable { mutableStateOf(false) }
    if (settings && focus == Tab.PROFILE) {
        PageArrival(forward = true) { Settings(vm) { settings = false } }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            val target = focus
            state.SaveableStateProvider(target.name) {
                Column(Modifier.fillMaxSize()) {
                    when {
                        target == Tab.PROFILE -> Profile(vm) { settings = true }
                        target == Tab.PEOPLE -> People(vm)
                        else -> {
                            if (vm.allDevices) vm.collectionIssue?.let { Issue(it, vm::refresh) }
                            if (target == Tab.INBOX) vm.inboxError?.let { Issue(it, vm::refresh) }
                            TaskBoard(vm, if (target == Tab.INBOX) inboxScroll else scroll, target == Tab.INBOX)
                        }
                    }
                }
            }
        }
        Dock(vm)
    }
}

@Composable
private fun Dock(vm: LiteModel) {
    val active = vm.tab
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    val boards = vm.boards
    val pending = remember(boards) { boards.sumOf { it.pendingCount() } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(Modifier.weight(1f), color = c.surfaceContainerHigh, shape = CircleShape,
            border = BorderStroke(1.dp, c.outlineVariant)) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(3.dp)) {
                val width = maxWidth / Tab.entries.size
                val position = animateFloatAsState(active.ordinal.toFloat(),
                    if (vm.animate) spring(dampingRatio = 1f, stiffness = 950f) else snap(),
                    label = "切换栏目")
                Box(Modifier.size(width, 48.dp).graphicsLayer {
                    translationX = direction * position.value * size.width
                }.background(c.background, CircleShape))
                Row(Modifier.fillMaxWidth()) {
                    Tab.entries.forEachIndexed { i, page ->
                        val current = page == active
                        val tint = if (current) c.primary else c.onSurfaceVariant
                        val touches = remember { MutableInteractionSource() }
                        val pressed by touches.collectIsPressedAsState()
                        val scale = animateFloatAsState(if (pressed && vm.animate) .94f else 1f,
                            if (vm.animate) spring(dampingRatio = .90f, stiffness = if (pressed) 1250f else 640f)
                            else snap(), label = "按下栏目")
                        Column(Modifier.weight(1f).height(48.dp).clip(CircleShape)
                            .semantics { selected = current }
                            .clickable(interactionSource = touches, indication = null, role = Role.Tab) {
                                if (!current) vm.navigate(page)
                            }.graphicsLayer { scaleX = scale.value; scaleY = scale.value },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Box {
                                Icon(glyphs[i], null, Modifier.size(21.dp), tint = tint)
                                if (page == Tab.INBOX && pending > 0) Box(Modifier.align(Alignment.TopEnd)
                                    .offset(x = 4.dp).size(7.dp).background(c.tertiary, CircleShape))
                            }
                            Text(headings[i], color = tint, fontSize = 10.sp, lineHeight = 15.sp,
                                fontWeight = FontWeight.Medium, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String, action: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 12.dp, top = 2.dp)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold)
        action()
    }
}

@Composable
private fun EmptyPanel(icon: ImageVector, title: String, detail: String, action: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(20.dp, 28.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(36.dp), tint = c.onSurfaceVariant)
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        action()
    }
}

@Composable
private fun Line(icon: ImageVector, title: String, detail: String, onClick: (() -> Unit)? = null,
                 trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick))
        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp)) {
        Icon(icon, null, Modifier.size(21.dp), tint = c.onSurfaceVariant)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@Composable
private fun Label(value: String) {
    Text(value, Modifier.padding(start = 4.dp, top = 9.dp, bottom = 5.dp),
        style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Devices(vm: LiteModel, back: () -> Unit, open: (Computer) -> Unit) {
    BackHandler(onBack = back)
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回设置") }
        Text("设备", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
    vm.devicesIssue?.let { Issue(it, vm::refreshComputers) }
    PullToRefreshBox(isRefreshing = vm.devicesLoading, onRefresh = vm::refreshComputers) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)) {
            if (vm.computers.isEmpty() && !vm.devicesLoading && vm.devicesIssue == null) item {
                EmptyPanel(Icons.Rounded.Computer, "还没有可用的电脑",
                    "请在电脑上登录同一国际版账号，开启同账号设备控制。如需切换连接方式，请前往「我的 → 设置」。")
            }
            for (online in listOf(true, false)) {
                val group = vm.computers.filter { it.online == online }
                if (group.isEmpty()) continue
                item { Label((if (online) "在线" else "离线") + "  ·  " + group.size) }
                itemsIndexed(group, key = { _, pc -> pc.id }, contentType = { _, _ -> "computer" }) { i, pc ->
                    DeviceRow(pc, vm.connected && vm.computer?.id == pc.id, i, group.size) { open(pc) }
                }
            }
            if (vm.phones.isNotEmpty()) {
                item { Label("其他移动设备  ·  " + vm.phones.size) }
                itemsIndexed(vm.phones, key = { _, phone -> phone.id }, contentType = { _, _ -> "phone" }) { i, phone ->
                    DeviceRow(phone, false, i, vm.phones.size, null)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Settings(vm: LiteModel, back: () -> Unit) {
    var showDevices by rememberSaveable { mutableStateOf(false) }
    if (showDevices) {
        PageArrival(forward = true) {
            Column(Modifier.fillMaxSize()) {
                Devices(vm, back = { showDevices = false }) { pc ->
                    vm.choose(pc)
                    if (vm.tab == Tab.TASKS) back()
                }
            }
        }
        return
    }
    BackHandler(onBack = back)
    var picker by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回我的") }
            Text("设置", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Label("连接")
            Surface(shape = tile) {
                Column {
                    Line(Icons.Rounded.Devices, "设备", "", {
                        showDevices = true
                        vm.refreshComputers()
                    }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                    }
                    Line(Icons.Rounded.SwapHoriz, "连接方式", "", { picker = true }) {
                        Text(if (vm.encrypted) "AgentNet" else "Device Link",
                            color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                    }
                }
            }
            Label("外观与交互")
            Surface(shape = tile) {
                Column {
                    Preference(Icons.Rounded.DarkMode, "深色外观", vm.dark, vm::theme)
                    Preference(Icons.AutoMirrored.Rounded.ViewList, "紧凑任务列表", vm.compact, vm::density)
                    Preference(Icons.Rounded.Animation, "切换动效", vm.animate, vm::motion)
                }
            }
        }
    }
    if (picker) ModalBottomSheet(onDismissRequest = { picker = false }, containerColor = c.surface) {
        Text("连接方式", Modifier.padding(20.dp, 4.dp), style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold)
        listOf(true, false).forEach { secure ->
            Line(if (secure) Icons.Rounded.Lock else Icons.Rounded.Link,
                if (secure) "AgentNet" else "Device Link",
                if (secure) "默认方式，使用设备证书和端到端加密中继" else "兼容连接，仅使用 TLS 加密",
                {
                    picker = false
                    if (secure != vm.encrypted) {
                        vm.switchProtocol(secure)
                        back()
                    }
                }) {
                if (secure == vm.encrypted) Icon(Icons.Rounded.Check, "已选择", tint = c.primary)
            }
        }
        if (vm.computer != null) Text("切换会断开当前电脑，已启动的任务将继续运行。",
            Modifier.padding(20.dp, 8.dp), color = c.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(18.dp))
    }
}

@Composable
private fun DeviceRow(pc: Computer, current: Boolean, index: Int, count: Int, click: (() -> Unit)?) {
    val os = when (pc.platform) {
        "darwin", "macos" -> "macOS"
        "win32", "windows" -> "Windows"
        "linux" -> "Linux"
        "ios" -> "iOS"
        "android" -> "Android"
        "harmony", "harmonyos" -> "HarmonyOS"
        "null", "" -> ""
        else -> pc.platform
    }
    val mobile = click == null
    val status = when {
        mobile -> if (pc.online) "在线" else "离线"
        !pc.online -> ""
        !pc.enabled -> "未授权"
        current -> "当前"
        pc.busy -> "运行中"
        else -> ""
    }
    val color = when {
        current -> c.primary
        !pc.online -> c.onSurfaceVariant
        mobile -> c.secondary
        !pc.enabled -> c.tertiary
        else -> c.primary
    }
    GroupedRow(index, count, click) {
        Icon(if (mobile) Icons.Rounded.PhoneAndroid else Icons.Rounded.Computer,
            null, Modifier.size(19.dp), tint = if (current) c.primary else c.onSurfaceVariant)
        Text(pc.name, Modifier.weight(1f), fontSize = 15.sp, lineHeight = 20.sp,
            color = if (current) c.primary else c.onSurface, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (os.isNotEmpty()) Text(os, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        if (status.isNotEmpty()) Text(status, color = color, style = MaterialTheme.typography.labelMedium)
        if (!mobile && pc.online && pc.enabled) {
            Icon(if (current) Icons.Rounded.Check else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                if (current) "当前电脑" else "连接", Modifier.size(16.dp), tint = color)
        }
    }
}

@Composable
private fun GroupedRow(index: Int, count: Int, click: (() -> Unit)?, content: @Composable RowScope.() -> Unit) {
    val top = if (index == 0) 15.dp else 0.dp
    val bottom = if (index == count - 1) 15.dp else 0.dp
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(c.surface)) {
        Row(Modifier.fillMaxWidth().then(if (click == null) Modifier else Modifier.clickable(onClick = click))
            .heightIn(min = 48.dp).padding(horizontal = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically,
            content = content)
        if (index != count - 1) HorizontalDivider(Modifier.padding(start = 41.dp), color = c.outlineVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun People(vm: LiteModel) {
    val cloud = vm.conversations
    val actors = cloud.actors
    val groups = cloud.groups
    val local = vm.buddyLists
    val cloudIds = remember(actors) { actors.map { it.externalId }.toSet() }
    val locals = remember(local, cloudIds) {
        local.flatMap { (pc, buddies) -> buddies.filterNot { it.id in cloudIds }.map { pc to it } }
    }
    val count = actors.size + locals.size
    var folded by rememberSaveable { mutableIntStateOf(0) }
    val refresh = { cloud.refreshRoster(); vm.refreshPeople() }
    val loading = vm.buddyLoading || cloud.rosterLoading || (vm.allDevices && vm.loading)
    Heading("伙伴")
    (cloud.rosterError ?: vm.buddyError)?.let { Issue(it, refresh) }
    PullToRefreshBox(isRefreshing = false, onRefresh = refresh) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp, 0.dp)) {
            item {
                RosterHeader("伙伴", count, folded and 1 != 0) { folded = folded xor 1 }
            }
            if (folded and 1 == 0) {
                itemsIndexed(actors, key = { _, actor -> "cloud/" + actor.id }) { i, actor ->
                    val home = vm.computers.firstOrNull { it.id == actor.homeDeviceId }
                    RosterRow(i, count, actor.name, home?.name ?: "云端", false, actor.avatar) {
                        vm.openRoom(ConversationTarget(actor = actor))
                    }
                }
                itemsIndexed(locals, key = { _, pair -> "local/" + pair.first.id + "/" + pair.second.id }) { i, (pc, buddy) ->
                    val go = buddy.sessionId?.let { id -> { vm.openBoardTask(pc, null, id) } }
                    RosterRow(actors.size + i, count, buddy.name,
                        listOf(pc.name, buddy.detail).filter { it.isNotBlank() }.joinToString(" · "), false, buddy.avatar, go)
                }
                if (!loading && count == 0 && cloud.rosterError == null && vm.buddyError == null) item {
                    RosterEmpty(if (vm.computer == null && !vm.allDevices) "暂无云端伙伴，连接电脑后可查看本地伙伴" else "暂无伙伴")
                }
            }
            item { RosterHeader("群聊", groups.size, folded and 2 != 0) { folded = folded xor 2 } }
            if (folded and 2 == 0) {
                itemsIndexed(groups, key = { _, group -> "room/" + group.id }) { i, group ->
                    RosterRow(i, groups.size, group.name, group.description, true) {
                        vm.openRoom(ConversationTarget(group = group))
                    }
                }
                if (!loading && groups.isEmpty() && cloud.rosterError == null) item { RosterEmpty("暂无群聊") }
            }
        }
    }
}

@Composable
private fun RosterHeader(name: String, count: Int, folded: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(tile).clickable(onClick = toggle).padding(horizontal = 4.dp)
        .heightIn(min = 38.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$name  ·  $count", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
            color = c.onSurfaceVariant)
        Icon(if (folded) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.ExpandMore,
            if (folded) "展开" else "收起", Modifier.size(17.dp), tint = c.onSurfaceVariant)
    }
}

@Composable
private fun RosterRow(index: Int, size: Int, title: String, detail: String, group: Boolean,
                      avatar: String? = null, open: (() -> Unit)?) {
    GroupedRow(index, size, open) {
        if (group) Icon(Icons.Rounded.Groups, null, Modifier.size(21.dp), tint = c.secondary)
        else BuddyAvatar(title, avatar, 32.dp)
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (open != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            if (group) "打开群聊" else "打开伙伴会话", Modifier.size(16.dp), tint = c.onSurfaceVariant)
    }
}

@Composable
private fun RosterEmpty(text: String) {
    Text(text, Modifier.padding(horizontal = 6.dp, vertical = 8.dp), color = c.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Profile(vm: LiteModel, settings: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Heading("我的")
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Surface(shape = tile) {
            Line(Icons.Rounded.AccountCircle, vm.account, "Cindy 国际版")
        }
        Label("应用")
        Surface(shape = tile) {
            Column {
                Line(Icons.Rounded.Settings, "设置", "", settings) {
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                }
                HorizontalDivider(Modifier.padding(start = 50.dp), color = c.outlineVariant)
                Line(Icons.Rounded.PhoneAndroid, "本机", "${Build.MODEL}  ·  Android ${Build.VERSION.RELEASE}")
            }
        }
        Label("关于")
        Surface(shape = tile) {
            Line(Icons.Rounded.Info, "Cindy Lite  ${BuildConfig.VERSION_NAME}", "独立开发的非官方客户端 · Apache 2.0")
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = { confirm = true }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Icon(Icons.AutoMirrored.Rounded.Logout, null, Modifier.size(17.dp), tint = c.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text("退出登录", color = c.onSurfaceVariant)
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("退出 Cindy Lite？") },
        text = { Text("清除本机登录会话，保留加密的设备身份。电脑上的任务会继续运行。") },
        confirmButton = { TextButton(onClick = { confirm = false; vm.logout() }) { Text("退出登录") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
}

@Composable
private fun Preference(icon: ImageVector, label: String, value: Boolean, change: (Boolean) -> Unit) {
    Line(icon, label, "", { change(!value) }) { Switch(value, onCheckedChange = null) }
}
