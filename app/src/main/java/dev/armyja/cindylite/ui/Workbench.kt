package dev.armyja.cindylite.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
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

private val c @Composable get() = MaterialTheme.colorScheme
private val headings = listOf("伙伴", "任务", "待处理", "设备", "我的")
private val glyphs = listOf(Icons.Rounded.Groups, Icons.Rounded.Forum, Icons.Rounded.Inbox,
    Icons.Rounded.Devices, Icons.Rounded.Person)
private val tile = RoundedCornerShape(16.dp)

@Composable
fun Workbench(vm: LiteModel, scroll: LazyListState) {
    val state = rememberSaveableStateHolder()
    val inboxScroll = key(vm.computer?.id) { rememberLazyListState() }
    val focus = vm.tab
    var settings by rememberSaveable { mutableStateOf(false) }
    if (settings) {
        Settings(vm) { settings = false }
        return
    }
    BackHandler(vm.page == Page.COMPUTERS && focus != Tab.DEVICES) { vm.navigate(Tab.DEVICES) }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            Crossfade(focus, animationSpec = tween(if (vm.animate) 130 else 0), label = "页面") { target ->
                state.SaveableStateProvider(target.name) {
                    Column(Modifier.fillMaxSize()) {
                        when {
                            target == Tab.DEVICES -> Devices(vm)
                            target == Tab.PROFILE -> Profile(vm) { settings = true }
                            vm.computer == null -> {
                                Heading(headings[target.ordinal])
                                EmptyPanel(Icons.Rounded.Computer, "先连接一台电脑", "在设备页选择运行 Cindy 的电脑") {
                                    FilledTonalButton(onClick = { vm.navigate(Tab.DEVICES) }) { Text("选择设备") }
                                }
                            }
                            target == Tab.PEOPLE -> People(vm)
                            else -> {
                                if (target == Tab.INBOX) vm.inboxError?.let { Issue(it, vm::refresh) }
                                TaskBoard(vm, if (target == Tab.INBOX) inboxScroll else scroll, target == Tab.INBOX)
                            }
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
    val pending = remember(vm.attention, vm.tasks) {
        (vm.attention.filter { it.kind != "completed" }.map { it.taskId } +
            vm.tasks.filter { it.needsInput }.map { it.id }).distinct().size
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(Modifier.weight(1f), color = c.surfaceContainerHigh, shape = CircleShape,
            border = BorderStroke(1.dp, c.outlineVariant)) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(3.dp)) {
                val width = maxWidth / 5
                val position by animateDpAsState(width * active.ordinal,
                    tween(if (vm.animate) 195 else 0), label = "切换栏目")
                Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(position.roundToPx(), 0) }
                    .size(width, 48.dp).background(c.background, CircleShape))
                Row(Modifier.fillMaxWidth()) {
                    Tab.entries.forEachIndexed { i, page ->
                        val current = page == active
                        val tint by animateColorAsState(if (current) c.primary else c.onSurfaceVariant,
                            tween(if (vm.animate) 140 else 0), label = "导航颜色")
                        Column(Modifier.weight(1f).height(48.dp).clip(CircleShape)
                            .semantics { selected = current }
                            .clickable(role = Role.Tab) { if (!current) vm.navigate(page) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Box {
                                Icon(glyphs[i], null, Modifier.size(21.dp), tint = tint)
                                if (page == Tab.INBOX && pending > 0) Box(Modifier.align(Alignment.TopEnd)
                                    .offset(x = 4.dp).size(7.dp).background(c.tertiary, CircleShape))
                            }
                            Text(headings[i], color = tint, fontSize = 10.sp, lineHeight = 15.sp,
                                fontWeight = if (current) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
                        }
                    }
                }
            }
        }
        AnimatedVisibility(vm.connected && active == Tab.TASKS,
            enter = expandHorizontally(tween(if (vm.animate) 155 else 0)),
            exit = shrinkHorizontally(tween(if (vm.animate) 125 else 0))) {
            Surface(onClick = vm::newTask, modifier = Modifier.size(50.dp), color = c.primary, shape = CircleShape) {
                Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Edit, "新建任务", Modifier.size(23.dp)) }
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
private fun Devices(vm: LiteModel) {
    Heading("设备")
    vm.issue?.let { Issue(it, vm::refreshComputers) }
    PullToRefreshBox(isRefreshing = vm.loading, onRefresh = vm::refreshComputers) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)) {
            if (vm.computers.isEmpty() && !vm.loading && vm.issue == null) item {
                EmptyPanel(Icons.Rounded.Computer, "还没有可用的电脑",
                    "请在电脑上登录同一国际版账号，开启同账号设备控制。如需切换连接方式，请前往「我的 → 设置」。")
            }
            for (online in listOf(true, false)) {
                val group = vm.computers.filter { it.online == online }
                if (group.isEmpty()) continue
                item { Label((if (online) "在线" else "离线") + "  ·  " + group.size) }
                itemsIndexed(group, key = { _, pc -> pc.id }, contentType = { _, _ -> "computer" }) { i, pc ->
                    DeviceRow(pc, vm.connected && vm.computer?.id == pc.id, i, group.size) { vm.choose(pc) }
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
                Line(Icons.Rounded.SwapHoriz, "连接方式", "", { picker = true }) {
                    Text(if (vm.encrypted) "AgentNet" else "Device Link",
                        color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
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
    Heading("伙伴")
    vm.buddyError?.let { Issue(it, vm::loadBuddies) }
    PullToRefreshBox(isRefreshing = vm.buddyLoading, onRefresh = vm::loadBuddies) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp, 0.dp)) {
            if (vm.buddies.isEmpty() && vm.buddyError == null && !vm.buddyLoading && vm.connected) item {
                EmptyPanel(Icons.Rounded.Groups, "这台电脑还没有伙伴", "在电脑端添加伙伴后，下拉即可刷新。")
            }
            if (vm.buddies.isNotEmpty()) item { Label(vm.computer?.name.orEmpty()) }
            itemsIndexed(vm.buddies, key = { _, buddy -> buddy.id }) { i, buddy ->
                val go = buddy.sessionId?.let { id -> { vm.openId(id) } }
                GroupedRow(i, vm.buddies.size, go) {
                    Icon(Icons.Rounded.SmartToy, null, Modifier.size(20.dp), tint = c.primary)
                    Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                        Text(buddy.name, style = MaterialTheme.typography.titleSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (buddy.detail.isNotBlank()) Text(buddy.detail, style = MaterialTheme.typography.bodySmall,
                            color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (go != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "打开会话",
                        Modifier.size(16.dp), tint = c.onSurfaceVariant)
                }
            }
        }
    }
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
