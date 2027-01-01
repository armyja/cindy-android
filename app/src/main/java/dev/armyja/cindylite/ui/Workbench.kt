package dev.armyja.cindylite.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.armyja.cindylite.auth.AccountPortrait
import dev.armyja.cindylite.im.GroupFace
import dev.armyja.cindylite.BuildConfig
import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.ImageCache
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.ThemeMode
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BuddyModelTarget
import dev.armyja.cindylite.tasks.CloudPartner
import dev.armyja.cindylite.tasks.RosterBuddy
import dev.armyja.cindylite.tasks.buildBuddyRoster
import dev.armyja.cindylite.tasks.pendingCount
import dev.armyja.cindylite.tr
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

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
    var profilePage by LocalProfilePage.current
    if (focus == Tab.PROFILE && profilePage != ProfilePage.HOME) {
        val back = { profilePage = ProfilePage.HOME }
        PageArrival(forward = true) {
            when (profilePage) {
                ProfilePage.PLUGINS -> InstalledPlugins(vm, back)
                ProfilePage.AUTOMATIONS -> Automations(vm, back)
                ProfilePage.SETTINGS -> Settings(vm, back)
                ProfilePage.HOME -> Unit
            }
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        val backdrop = dockBackdrop(vm.frosted)
        val boards = vm.boards
        val pending = remember(boards) { boards.sumOf { it.pendingCount() } }
        val cloud = vm.conversations
        val buddyRows = rememberBuddyRoster(vm)
        val groupUnread = cloud.currentGroups.any { cloud.unread(it) }
        state.SaveableStateProvider(focus.name) {
            Column(Modifier.fillMaxSize().captureDock(backdrop)) {
                when {
                    focus == Tab.PROFILE -> Profile(vm, { profilePage = ProfilePage.AUTOMATIONS },
                        { profilePage = ProfilePage.PLUGINS }) { profilePage = ProfilePage.SETTINGS }
                    focus == Tab.PEOPLE -> People(vm, buddyRows, dual)
                    else -> {
                        if (vm.page == Page.TASKS) {
                            if (vm.allDevices) vm.collectionIssue?.let { Issue(it, vm::retryBoardReads) }
                            vm.inboxError?.let { Issue(it, vm::refresh) }
                        }
                        TaskBoard(vm, scroll, dual)
                    }
                }
            }
        }
        Dock(focus, pending, vm.animate, Modifier.align(Alignment.BottomCenter), backdrop,
            peopleUnread = buddyRows.any { it.unread } || groupUnread) { page ->
            if (focus == Tab.PEOPLE) {
                if (page != focus) vm.fromRoster { vm.navigate(page) }
            } else vm.fromTaskList { vm.navigate(page) }
        }
    }
}

@Composable
private fun rememberBuddyRoster(vm: LiteModel): List<RosterBuddy> {
    val cloud = vm.conversations
    val owner = cloud.currentOwner
    val partners = cloud.currentActors.map { actor ->
        val latest = cloud.snippet(actor)
        val detail by remember(cloud, actor) { derivedStateOf { cloud.preview(actor) } }
        CloudPartner(actor, cloud.unread(actor), detail,
            cloud.confirmedMainReadAt(actor), cloud.optimisticMainReadAt(actor),
            messageAt = latest?.createdAt, clearedAt = latest?.clearedAt ?: 0L)
    }
    val local = vm.buddyLists
    return remember(partners, local, owner) {
        buildBuddyRoster(partners, local, emptyList(), owner, owner)
    }
}

@Composable
internal fun Dock(active: Tab, pending: Int, animate: Boolean, modifier: Modifier = Modifier,
                  backdrop: DockBackdrop? = null, peopleUnread: Boolean = false, navigate: (Tab) -> Unit) {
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
                                if (page == Tab.PEOPLE && !current && peopleUnread)
                                    Box(Modifier.align(Alignment.TopEnd).offset(x = 4.dp)) { UnreadDot() }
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
internal fun Line(icon: ImageVector, title: String, detail: String, onClick: (() -> Unit)? = null,
                 leading: (@Composable () -> Unit)? = null,
                 trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick))
        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp)) {
        if (leading == null) Icon(icon, null, Modifier.size(21.dp), tint = c.onSurfaceVariant)
        else leading()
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
    Row(Modifier.fillMaxWidth().padding(start = 6.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back_settings)) }
        Text(tr(R.string.wb_devices), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
    vm.devicesIssue?.let { Issue(it, vm::refreshComputers) }
    BoardRefresh(onRefresh = vm::refreshComputersAndWait) {
        LazyColumn(Modifier.fillMaxSize(), overscrollEffect = null, contentPadding = PaddingValues(horizontal = 14.dp)) {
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
        Row(Modifier.fillMaxWidth().padding(start = 6.dp, top = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back_profile)) }
            Text(tr(R.string.wb_settings), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Label(tr(R.string.wb_appearance))
            Surface(shape = tile) {
                Column {
                    SettingsChoiceRow(
                        Icons.Rounded.DarkMode,
                        tr(R.string.wb_theme),
                        listOf(
                            SettingsChoice(ThemeMode.SYSTEM, tr(R.string.wb_theme_system)),
                            SettingsChoice(ThemeMode.LIGHT, tr(R.string.wb_theme_light)),
                            SettingsChoice(ThemeMode.DARK, tr(R.string.wb_theme_dark))
                        ),
                        vm.themeMode,
                        vm::chooseTheme
                    )
                    SettingsDivider()
                    FontScalePreference(vm.fontStep, vm::setFontSize)
                    SettingsDivider()
                    SettingsChoiceRow(
                        Icons.AutoMirrored.Rounded.ViewList,
                        tr(R.string.wb_density),
                        listOf(
                            SettingsChoice(true, tr(R.string.wb_density_compact)),
                            SettingsChoice(false, tr(R.string.wb_density_standard))
                        ),
                        vm.compact,
                        vm::density
                    )
                    SettingsDivider()
                    Preference(Icons.Rounded.Animation, tr(R.string.wb_motion), vm.animate, vm::motion)
                    if (Build.VERSION.SDK_INT >= 31) {
                        SettingsDivider()
                        Preference(Icons.Rounded.BlurOn, tr(R.string.wb_glass), vm.frosted, vm::frost)
                    }
                }
            }
            Surface(Modifier.padding(top = 10.dp), shape = tile) { LanguagePreference() }
            if (BuildConfig.BUILD_TYPE == "release") {
                Label(tr(R.string.wb_about))
                Surface(shape = tile) { UpdatePreference(vm.releases) }
            }
            Label(tr(R.string.wb_connections))
            Surface(shape = tile) {
                Column {
                    Line(Icons.Rounded.Devices, tr(R.string.wb_devices), "", {
                        showDevices = true
                        vm.refreshComputers()
                    }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                    }
                    SettingsDivider()
                    Line(Icons.Rounded.SwapHoriz, tr(R.string.wb_connection_type), "", { picker = true }) {
                        Text(if (vm.encrypted) "AgentNet" else "Device Link",
                            color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
                    }
                }
            }
            NewTaskPermissionPreference(vm)
            NoticeSettings(vm)
            ImageCacheSetting(vm.imageCache)
            HistoryCacheSetting(vm)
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupedRow(index: Int, count: Int, click: (() -> Unit)?, onLongClick: (() -> Unit)? = null,
                       content: @Composable RowScope.() -> Unit) {
    val top = if (index == 0) 15.dp else 0.dp
    val bottom = if (index == count - 1) 15.dp else 0.dp
    val interaction = when {
        click != null && onLongClick != null -> Modifier.combinedClickable(onClick = click, onLongClick = onLongClick)
        click != null -> Modifier.clickable(onClick = click)
        else -> Modifier
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(c.surface)) {
        Row(Modifier.fillMaxWidth().then(interaction)
            .heightIn(min = 48.dp).padding(horizontal = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically,
            content = content)
        if (index != count - 1) HorizontalDivider(Modifier.padding(start = 41.dp), color = c.outlineVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun People(vm: LiteModel, roster: List<RosterBuddy>, dual: Boolean) {
    val cloud = vm.conversations
    val room = cloud.target.takeIf { dual && vm.page == Page.ROOM }
    val sessionId = vm.selected?.id.takeIf { dual && vm.page == Page.CHAT && vm.readingBuddy }
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val term = query.orEmpty().trim()
    val normalScroll = rememberLazyListState()
    val resultScroll = rememberLazyListState()
    var creation by rememberSaveable(vm.account) { mutableStateOf<PeopleCreation?>(null) }
    val createHosts = remember(vm.computers, vm.computer?.id) {
        buddyCreationCandidateHosts(vm.computers, vm.computer?.id)
    }
    RosterSearch(query, onCreate = { choice ->
        if (createHosts.isEmpty()) {
            vm.notices.trySend(tr(if (choice == PeopleCreation.GROUP) R.string.group_create_no_host
                else R.string.buddy_create_no_host))
        } else vm.fromRoster { creation = choice }
    }, detailVisible = room != null || sessionId != null) {
        val next = it.orEmpty().trim()
        if (next.isNotEmpty() && next != term) resultScroll.requestScrollToItem(0)
        query = it
    }
    val rows = remember(roster, term) {
        if (term.isEmpty()) roster else roster.filter { it.title.contains(term, true) }
    }
    val allGroups = cloud.currentGroups
    val groups = remember(allGroups, term) {
        if (term.isEmpty()) allGroups else allGroups.filter { it.name.contains(term, true) }
    }
    val count = rows.size
    val today = LocalDate.now()
    val zone = ZoneId.systemDefault()
    val dates = rememberBoardDates()
    fun stamp(time: Long?) = dates.stamp(time?.takeIf { it in 1..253402300799999L }
        ?.let { Instant.ofEpochMilli(it).atZone(zone) }, today)
    // Searching a collapsed section should still reveal matches. Preserve the
    // unfiltered list's original groups and scroll position on cancellation.
    val normalFolds = rememberSaveable { mutableIntStateOf(0) }
    val searchFolds = remember(term) { mutableIntStateOf(0) }
    var folded by if (term.isEmpty()) normalFolds else searchFolds
    var models by remember { mutableStateOf<BuddyModelTarget?>(null) }
    val refresh = { cloud.refreshRoster(); if (vm.page == Page.TASKS) vm.refreshPeople() }
    val animateRows = term.isEmpty() && vm.animate && LocalContinuousMotion.current
    val loading = vm.buddyLoading || cloud.rosterLoading || (vm.allDevices && vm.loading)
    fun targetOf(row: RosterBuddy): BuddyModelTarget? {
        val actor = row.actor
        if (actor != null) return BuddyModelTarget(actor.homeDeviceId, actor.externalId, actor.id,
            row.title.ifBlank { actor.name }, row.avatar)
        val pc = row.computer ?: return null
        val buddy = row.buddy ?: return null
        if (buddy.id.isBlank()) return null
        return BuddyModelTarget(pc.id, buddy.id, null, row.title.ifBlank { buddy.name }, row.avatar)
    }
    val localError = if (vm.allDevices) vm.collectionIssue else vm.buddyError
    (cloud.rosterError ?: localError)?.let { Issue(it, refresh) }
    Box(Modifier.fillMaxSize()) {
        BoardRefresh(onRefresh = vm::refreshPeopleAndWait, scopeKey = vm.allDevices to vm.computer?.id) {
            LazyColumn(Modifier.fillMaxSize(), state = if (term.isEmpty()) normalScroll else resultScroll,
                overscrollEffect = null,
                contentPadding = PaddingValues(bottom = dockClearance)) {
                if (!loading && term.isNotEmpty() && count == 0 && groups.isEmpty())
                    item(key = "empty/search") { RosterEmpty(tr(R.string.roster_no_match)) }
                if (term.isEmpty() || count > 0) item(key = "section/buddies", contentType = "section") {
                    ListTransition(animateRows) {
                        ListSectionHeader(tr(R.string.wb_buddies), count, folded and 1 != 0, animateRows) { folded = folded xor 1 }
                    }
                }
                if (folded and 1 == 0) {
                    itemsIndexed(rows, key = { _, row -> row.key }, contentType = { _, _ -> "buddy" }) { i, row ->
                        val active = if (row.actor != null) room?.actor?.id == row.actor.id
                            else sessionId != null && row.computer?.id == vm.computer?.id && row.buddy?.sessionId == sessionId
                        val open: (() -> Unit)? = when {
                            row.actor != null -> {
                                val actor = row.actor
                                { if (!active) vm.fromRoster { vm.openRoom(ConversationTarget(actor = actor)) } }
                            }
                            row.computer != null && !row.buddy?.sessionId.isNullOrBlank() -> {
                                val pc = requireNotNull(row.computer)
                                val session = row.buddy.sessionId
                                { if (!active) vm.fromRoster { vm.openBoardTask(pc, null, session) } }
                            }
                            else -> null
                        }
                        val target = targetOf(row)
                        ListTransition(animateRows) {
                            val detail by remember(vm, row) { derivedStateOf { vm.buddyPreview(row) } }
                            RosterRow(i, count, row.title, detail, false, row.unread, row.avatar,
                                stamp = stamp(row.messageAt), compact = vm.compact, term = term,
                                active = active.takeIf { dual },
                                onLongClick = target?.let { selected -> { vm.fromRoster { models = selected } } }, open = open)
                        }
                    }
                    if (!loading && term.isEmpty() && count == 0 && cloud.rosterError == null && localError == null) item(key = "empty/buddies") {
                        ListTransition(animateRows) {
                            RosterEmpty(if (vm.computer == null && !vm.allDevices) tr(R.string.wb_no_cloud_buddies) else tr(R.string.wb_no_buddies))
                        }
                    }
                }
                if (term.isEmpty() || groups.isNotEmpty()) item(key = "section/groups", contentType = "section") {
                    ListTransition(animateRows) {
                        ListSectionHeader(tr(R.string.wb_groups), groups.size, folded and 2 != 0, animateRows) { folded = folded xor 2 }
                    }
                }
                if (folded and 2 == 0) {
                    itemsIndexed(groups, key = { _, group -> "room/" + group.id }, contentType = { _, _ -> "room" }) { i, group ->
                        val latest = cloud.snippet(group)
                        ListTransition(animateRows) {
                            RosterRow(i, groups.size, group.name, latest?.text.orEmpty(), true, cloud.unread(group),
                                avatar = group.avatar, faces = latest?.faces.orEmpty(),
                                stamp = stamp(latest?.createdAt), compact = vm.compact, term = term,
                                active = (room?.group?.id == group.id).takeIf { dual }) {
                                if (room?.group?.id != group.id) vm.fromRoster { vm.openRoom(ConversationTarget(group = group)) }
                            }
                        }
                    }
                    if (!loading && term.isEmpty() && groups.isEmpty() && cloud.rosterError == null) item(key = "empty/groups") {
                        ListTransition(animateRows) { RosterEmpty(tr(R.string.wb_no_groups)) }
                    }
                }
            }
        }
        models?.let { target -> BuddyModelSheet(vm, target) { models = null } }
        when (creation) {
            PeopleCreation.BUDDY -> BuddyCreateSheet(vm, createHosts) { creation = null }
            PeopleCreation.GROUP -> GroupCreateSheet(vm, createHosts) { creation = null }
            null -> Unit
        }
    }
}

internal enum class PeopleCreation { BUDDY, GROUP }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RosterSearch(query: String?, onCreate: ((PeopleCreation) -> Unit)? = null,
                          detailVisible: Boolean = false, change: (String?) -> Unit) {
    WorkbenchSearch(query, tr(R.string.roster_search), change, detailVisible = detailVisible, actions = {
        if (onCreate != null) {
            var menu by remember { mutableStateOf(false) }
            WorkbenchAdd(tr(R.string.people_create)) { menu = true }
            if (menu) LiteModalBottomSheet(onDismissRequest = { menu = false }, containerColor = c.surface,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                dragHandle = {
                    Box(Modifier.padding(vertical = 10.dp).size(34.dp, 4.dp).background(c.outlineVariant, CircleShape))
                }) {
                fun pick(choice: PeopleCreation) {
                    if (!menu) return
                    menu = false
                    onCreate(choice)
                }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
                    MenuLine(Icons.Rounded.PersonAdd, tr(R.string.buddy_create_entry), true) { pick(PeopleCreation.BUDDY) }
                    MenuLine(Icons.Rounded.GroupAdd, tr(R.string.group_create_title), true) { pick(PeopleCreation.GROUP) }
                }
            }
        }
    }) {
        Text(tr(R.string.wb_buddies), Modifier.padding(start = 6.dp),
            style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RosterRow(index: Int, size: Int, title: String, detail: String, group: Boolean,
                      unread: Boolean, avatar: String? = null, stamp: String = "", compact: Boolean = true,
                      term: String = "", onLongClick: (() -> Unit)? = null, faces: List<GroupFace> = emptyList(),
                      active: Boolean? = null, open: (() -> Unit)?) {
    val label = tr(if (group) R.string.wb_open_group else R.string.wb_open_buddy)
    val interaction = when {
        open != null && onLongClick != null -> Modifier.combinedClickable(
            onClickLabel = label, onClick = open, onLongClick = onLongClick)
        open != null -> Modifier.clickable(onClickLabel = label, onClick = open)
        onLongClick != null -> Modifier.combinedClickable(onClickLabel = tr(R.string.chat_model_settings),
            onClick = onLongClick, onLongClick = onLongClick)
        else -> Modifier
    }
    val accent = c.primary
    val name = remember(title, term, accent) { boardHighlight(title, term, accent) }
    val preview = detail.ifBlank { tr(R.string.chat_no_messages) }
    WorkbenchListRow(name, remember(preview) { AnnotatedString(preview) },
        stamp.takeIf { detail.isNotBlank() }.orEmpty(), unread, compact, index == size - 1,
        if (active == null) interaction else Modifier
            .background(if (active) c.primaryContainer else c.background)
            .semantics { selected = active }.then(interaction)) { diameter ->
        if (group) GroupAvatar(title, avatar, faces, diameter)
        else BuddyAvatar(title, avatar, diameter)
    }
}

@Composable
internal fun ImageCacheSetting(cache: ImageCache) {
    var confirm by remember { mutableStateOf(false) }
    var amount by remember(cache) { mutableStateOf<Long?>(null) }
    val job = cache.clearing
    var busy by remember(job) { mutableStateOf(job?.isActive == true) }
    LaunchedEffect(cache, job) {
        job?.join()
        amount = cache.bytes()
        busy = false
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    Label(tr(R.string.cache_storage))
    Surface(shape = tile) {
        Line(Icons.Rounded.CleaningServices, tr(R.string.cache_images_clear), "",
            onClick = if (busy) null else ({ confirm = true })) {
            Text(if (busy) tr(R.string.cache_images_busy) else amount?.let {
                android.text.format.Formatter.formatShortFileSize(context, it)
            } ?: "—", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        }
    }
    if (confirm) LiteAlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(tr(R.string.cache_images_title)) },
        text = { Text(tr(R.string.cache_images_detail)) },
        confirmButton = { TextButton(onClick = {
            confirm = false
            cache.clear()
        }) { Text(tr(R.string.cache_images_confirm)) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr(R.string.wb_cancel)) } }
    )
}

@Composable
private fun HistoryCacheSetting(vm: LiteModel) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    val job = vm.clearingHistory
    var amount by remember(job) { mutableStateOf<Long?>(null) }
    LaunchedEffect(job) {
        job?.join()
        amount = vm.historyBytes()
    }
    Surface(Modifier.padding(top = 8.dp), shape = tile) {
        Column {
            Preference(Icons.Rounded.Lock, tr(R.string.history_keep), vm.keepHistory, vm::keepRecentHistory)
            SettingsDivider()
            Line(Icons.Rounded.CleaningServices, tr(R.string.history_clear), "",
                onClick = if (amount == null) null else ({ confirm = true })) {
                Text(amount?.let { android.text.format.Formatter.formatShortFileSize(context, it) } ?: "—",
                    style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            }
        }
    }
    Text(tr(R.string.history_detail), Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        color = c.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    if (confirm) LiteAlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(tr(R.string.history_clear)) },
        text = { Text(tr(R.string.history_confirm)) },
        confirmButton = { TextButton(onClick = {
            confirm = false
            vm.clearHistoryCache()
        }) { Text(tr(R.string.cache_images_confirm)) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr(R.string.wb_cancel)) } }
    )
}

@Composable
private fun RosterEmpty(text: String) {
    Text(text, Modifier.padding(horizontal = 22.dp, vertical = 8.dp), color = c.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Profile(vm: LiteModel, automations: () -> Unit, plugins: () -> Unit, settings: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val portrait by vm.accountPortrait.collectAsStateWithLifecycle()
    val page = LocalProfilePage.current
    fun allowed() = accountSwitchAllowed(vm.page, vm.tab, page.value, vm.sending, vm.signingOut)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = dockClearance)) {
        ProfileHeader(portrait ?: AccountPortrait("", vm.account, null), canSwitch = allowed()) {
            if (allowed()) vm.switchAccount()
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
            Line(Icons.Rounded.Info, "Cindy Lite  ${BuildConfig.VERSION_NAME}", tr(R.string.wb_about_license)) {
                IconButton(onClick = repositoryAction(vm)) {
                    Icon(painterResource(R.drawable.provider_github), tr(R.string.wb_open_github),
                        Modifier.size(24.dp), tint = c.onSurface)
                }
            }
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
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = value, role = Role.Switch, onValueChange = change)
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
        Text(
            label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            maxLines = 2
        )
        Switch(checked = value, onCheckedChange = null)
    }
}
