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
import dev.armyja.cindylite.BuildConfig
import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.pendingCount
import dev.armyja.cindylite.tr

private val c @Composable get() = MaterialTheme.colorScheme
private val headings = listOf(R.string.wb_buddies, R.string.wb_tasks, R.string.wb_profile)
private val glyphs = listOf(Icons.Rounded.Groups, Icons.Rounded.Forum, Icons.Rounded.Person)
private val tile = RoundedCornerShape(16.dp)
// The capsule floats over the content. Only the end of each list clears its touch area.
internal val dockClearance = 68.dp

@Composable
fun Workbench(vm: LiteModel, scroll: LazyListState, dual: Boolean = false) {
    val state = rememberSaveableStateHolder()
    val focus = vm.tab
    var plugins by rememberSaveable { mutableStateOf(false) }
    if (plugins && focus == Tab.PROFILE) {
        PageArrival(forward = true) { InstalledPlugins(vm) { plugins = false } }
        return
    }
    var automations by rememberSaveable { mutableStateOf(false) }
    if (automations && focus == Tab.PROFILE) {
        PageArrival(forward = true) { Automations(vm) { automations = false } }
        return
    }
    var settings by rememberSaveable { mutableStateOf(false) }
    if (settings && focus == Tab.PROFILE) {
        PageArrival(forward = true) { Settings(vm) { settings = false } }
        return
    }
    Box(Modifier.fillMaxSize()) {
        val backdrop = dockBackdrop(vm.frosted)
        val boards = vm.boards
        val pending = remember(boards) { boards.sumOf { it.pendingCount() } }
        state.SaveableStateProvider(focus.name) {
            Column(backdrop?.capture(Modifier.fillMaxSize()) ?: Modifier.fillMaxSize()) {
                when {
                    focus == Tab.PROFILE -> Profile(vm, { automations = true }, { plugins = true }) { settings = true }
                    focus == Tab.PEOPLE -> People(vm)
                    else -> {
                        if (vm.page == Page.TASKS) {
                            if (vm.allDevices) vm.collectionIssue?.let { Issue(it, vm::refresh) }
                            vm.inboxError?.let { Issue(it, vm::refresh) }
                        }
                        TaskBoard(vm, scroll, dual)
                    }
                }
            }
        }
        Dock(focus, pending, vm.animate, Modifier.align(Alignment.BottomCenter), backdrop) { page ->
            vm.fromTaskList { vm.navigate(page) }
        }
    }
}

@Composable
internal fun Dock(active: Tab, pending: Int, animate: Boolean, modifier: Modifier = Modifier,
                  backdrop: DockBackdrop? = null, navigate: (Tab) -> Unit) {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    Row(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).dockGlass(backdrop)) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(3.dp)) {
                val width = maxWidth / Tab.entries.size
                val position = animateFloatAsState(active.ordinal.toFloat(),
                    if (animate) spring(dampingRatio = 1f, stiffness = 950f) else snap(),
                    label = "Dock selection")
                Box(Modifier.size(width, 48.dp).graphicsLayer {
                    translationX = direction * position.value * size.width
                    if (backdrop != null && animate) {
                        val distance = kotlin.math.abs(active.ordinal - position.value).coerceIn(0f, 1f)
                        val stretch = 4f * distance * (1f - distance)
                        scaleX = 1f + stretch * .09f
                        scaleY = 1f - stretch * .055f
                    }
                }.dockLens(backdrop != null))
                Row(Modifier.fillMaxWidth()) {
                    Tab.entries.forEachIndexed { i, page ->
                        val current = page == active
                        val tint = if (current) c.primary else c.onSurfaceVariant
                        val touches = remember { MutableInteractionSource() }
                        val pressed by touches.collectIsPressedAsState()
                        val scale = animateFloatAsState(if (pressed && animate) .94f else 1f,
                            if (animate) spring(dampingRatio = .90f, stiffness = if (pressed) 1250f else 640f)
                            else snap(), label = "Dock press")
                        Column(Modifier.weight(1f).height(48.dp).clip(CircleShape)
                            .semantics { selected = current }
                            .clickable(interactionSource = touches, indication = null, role = Role.Tab) {
                                if (!current) navigate(page)
                            }.graphicsLayer { scaleX = scale.value; scaleY = scale.value },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Box {
                                Icon(glyphs[i], null, Modifier.size(21.dp), tint = tint)
                                if (page == Tab.TASKS && !current && pending > 0) Box(Modifier.align(Alignment.TopEnd)
                                    .offset(x = 4.dp).size(7.dp).background(c.tertiary, CircleShape))
                            }
                            Text(tr(headings[i]), color = tint, fontSize = 10.sp, lineHeight = 15.sp,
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
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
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
        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back_settings)) }
        Text(tr(R.string.wb_devices), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
    vm.devicesIssue?.let { Issue(it, vm::refreshComputers) }
    PullToRefreshBox(isRefreshing = vm.devicesLoading, onRefresh = vm::refreshComputers) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)) {
            if (vm.computers.isEmpty() && !vm.devicesLoading && vm.devicesIssue == null) item {
                EmptyPanel(Icons.Rounded.Computer, tr(R.string.wb_devices_empty),
                    tr(R.string.wb_devices_hint))
            }
            for (online in listOf(true, false)) {
                val group = vm.computers.filter { it.online == online }
                if (group.isEmpty()) continue
                item { Label((if (online) tr(R.string.wb_online) else tr(R.string.wb_offline)) + "  ·  " + group.size) }
                itemsIndexed(group, key = { _, pc -> pc.id }, contentType = { _, _ -> "computer" }) { i, pc ->
                    DeviceRow(pc, vm.connected && vm.computer?.id == pc.id, i, group.size) { open(pc) }
                }
            }
            if (vm.phones.isNotEmpty()) {
                item { Label(tr(R.string.wb_other_mobile) + "  ·  " + vm.phones.size) }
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
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back_profile)) }
            Text(tr(R.string.wb_settings), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Label(tr(R.string.wb_connections))
            Surface(shape = tile) {
                Column {
                    Line(Icons.Rounded.Devices, tr(R.string.wb_devices), "", {
                        showDevices = true
                        vm.refreshComputers()
                    }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                    }
                    Line(Icons.Rounded.SwapHoriz, tr(R.string.wb_connection_type), "", { picker = true }) {
                        Text(if (vm.encrypted) "AgentNet" else "Device Link",
                            color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                    }
                }
            }
            NewTaskPermissionPreference(vm)
            Label(tr(R.string.wb_appearance))
            Surface(shape = tile) {
                Column {
                    FontScalePreference(vm.fontStep, vm::setFontSize)
                    Preference(Icons.Rounded.DarkMode, tr(R.string.wb_dark_mode), vm.dark, vm::theme)
                    Preference(Icons.AutoMirrored.Rounded.ViewList, tr(R.string.wb_compact_list), vm.compact, vm::density)
                    if (Build.VERSION.SDK_INT >= 31) Preference(Icons.Rounded.BlurOn, tr(R.string.wb_glass), vm.frosted, vm::frost)
                    Preference(Icons.Rounded.Animation, tr(R.string.wb_motion), vm.animate, vm::motion)
                    HorizontalDivider(Modifier.padding(start = 48.dp), color = c.outlineVariant)
                    LanguagePreference()
                }
            }
        }
    }
    if (picker) LiteModalBottomSheet(onDismissRequest = { picker = false }, containerColor = c.surface) {
        Text(tr(R.string.wb_connection_type), Modifier.padding(20.dp, 4.dp), style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold)
        listOf(true, false).forEach { secure ->
            Line(if (secure) Icons.Rounded.Lock else Icons.Rounded.Link,
                if (secure) "AgentNet" else "Device Link",
                if (secure) tr(R.string.wb_agentnet_description) else tr(R.string.wb_device_link_description),
                {
                    picker = false
                    if (secure != vm.encrypted) {
                        vm.switchProtocol(secure)
                        back()
                    }
                }) {
                if (secure == vm.encrypted) Icon(Icons.Rounded.Check, tr(R.string.wb_selected), tint = c.primary)
            }
        }
        if (vm.computer != null) Text(tr(R.string.wb_switch_warning),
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
        mobile -> if (pc.online) tr(R.string.wb_online) else tr(R.string.wb_offline)
        !pc.online -> ""
        !pc.enabled -> tr(R.string.wb_unauthorized)
        current -> tr(R.string.wb_current)
        pc.busy -> tr(R.string.wb_running)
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
                if (current) tr(R.string.wb_current_computer) else tr(R.string.wb_connect), Modifier.size(16.dp), tint = color)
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
    Heading(tr(R.string.wb_buddies))
    (cloud.rosterError ?: vm.buddyError)?.let { Issue(it, refresh) }
    PullToRefreshBox(isRefreshing = false, onRefresh = refresh) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = dockClearance)) {
            item {
                RosterHeader(tr(R.string.wb_buddies), count, folded and 1 != 0) { folded = folded xor 1 }
            }
            if (folded and 1 == 0) {
                itemsIndexed(actors, key = { _, actor -> "cloud/" + actor.id }) { i, actor ->
                    RosterRow(i, count, actor.name, cloud.preview(actor), false, actor.avatar) {
                        vm.openRoom(ConversationTarget(actor = actor))
                    }
                }
                itemsIndexed(locals, key = { _, pair -> "local/" + pair.first.id + "/" + pair.second.id }) { i, (pc, buddy) ->
                    val go = buddy.sessionId?.let { id -> { vm.openBoardTask(pc, null, id) } }
                    RosterRow(actors.size + i, count, buddy.name,
                        buddy.preview, false, buddy.avatar, go)
                }
                if (!loading && count == 0 && cloud.rosterError == null && vm.buddyError == null) item {
                    RosterEmpty(if (vm.computer == null && !vm.allDevices) tr(R.string.wb_no_cloud_buddies) else tr(R.string.wb_no_buddies))
                }
            }
            item { RosterHeader(tr(R.string.wb_groups), groups.size, folded and 2 != 0) { folded = folded xor 2 } }
            if (folded and 2 == 0) {
                itemsIndexed(groups, key = { _, group -> "room/" + group.id }) { i, group ->
                    RosterRow(i, groups.size, group.name, cloud.preview(group), true) {
                        vm.openRoom(ConversationTarget(group = group))
                    }
                }
                if (!loading && groups.isEmpty() && cloud.rosterError == null) item { RosterEmpty(tr(R.string.wb_no_groups)) }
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
            if (folded) tr(R.string.wb_expand) else tr(R.string.wb_collapse), Modifier.size(17.dp), tint = c.onSurfaceVariant)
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
            Text(detail.ifBlank { tr(R.string.chat_no_messages) }, style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (open != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            if (group) tr(R.string.wb_open_group) else tr(R.string.wb_open_buddy), Modifier.size(16.dp), tint = c.onSurfaceVariant)
    }
}

@Composable
private fun RosterEmpty(text: String) {
    Text(text, Modifier.padding(horizontal = 6.dp, vertical = 8.dp), color = c.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Profile(vm: LiteModel, automations: () -> Unit, plugins: () -> Unit, settings: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    if (switching) LiteAlertDialog(onDismissRequest = { switching = false },
        title = { Text(tr(R.string.accounts_switch)) }, text = { Text(tr(R.string.accounts_explain)) },
        confirmButton = { TextButton(onClick = { switching = false; vm.switchAccount() }) { Text(tr(R.string.accounts_switch)) } },
        dismissButton = { TextButton(onClick = { switching = false }) { Text(tr(R.string.wb_cancel)) } })
    Heading(tr(R.string.wb_profile))
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = dockClearance)) {
        Surface(shape = tile) {
            Line(Icons.Rounded.AccountCircle, vm.account, tr(R.string.wb_global), { switching = true }) {
                Icon(Icons.Rounded.SwitchAccount, tr(R.string.accounts_switch), tint = c.onSurfaceVariant)
            }
        }
        UsagePanel(vm)
        Label(tr(R.string.wb_app))
        Surface(shape = tile) {
            Column {
                Line(Icons.Rounded.Schedule, tr(R.string.automation_title), "", automations) {
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                }
                HorizontalDivider(Modifier.padding(start = 50.dp), color = c.outlineVariant)
                Line(Icons.Rounded.Extension, tr(R.string.plugin_list_title), "", plugins) {
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                }
                HorizontalDivider(Modifier.padding(start = 50.dp), color = c.outlineVariant)
                Line(Icons.Rounded.Settings, tr(R.string.wb_settings), "", settings) {
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                }
                HorizontalDivider(Modifier.padding(start = 50.dp), color = c.outlineVariant)
                Line(Icons.Rounded.PhoneAndroid, tr(R.string.wb_this_device), "${Build.MODEL}  ·  Android ${Build.VERSION.RELEASE}")
            }
        }
        Label(tr(R.string.wb_about))
        Surface(shape = tile) {
            Line(Icons.Rounded.Info, "Cindy Lite  ${BuildConfig.VERSION_NAME}", tr(R.string.wb_about_license))
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = { confirm = true }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Icon(Icons.AutoMirrored.Rounded.Logout, null, Modifier.size(17.dp), tint = c.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text(tr(R.string.wb_sign_out), color = c.onSurfaceVariant)
        }
    }
    if (confirm) LiteAlertDialog(onDismissRequest = { confirm = false }, title = { Text(tr(R.string.wb_sign_out_title)) },
        text = { Text(tr(R.string.wb_sign_out_hint)) },
        confirmButton = { TextButton(onClick = { confirm = false; vm.logout() }) { Text(tr(R.string.wb_sign_out)) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr(R.string.wb_cancel)) } })
}

@Composable
private fun Preference(icon: ImageVector, label: String, value: Boolean, change: (Boolean) -> Unit) {
    Line(icon, label, "", { change(!value) }) { Switch(value, onCheckedChange = null) }
}
