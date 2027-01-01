package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.auth.AccountPortrait
import dev.armyja.cindylite.tr
import kotlinx.coroutines.launch

internal enum class DrawerDestination { PROFILE, AUTOMATIONS, PLUGINS, SETTINGS }

internal val LocalProfilePage = compositionLocalOf<MutableState<DrawerDestination>> { error("No profile host") }
internal val LocalAccountButton = compositionLocalOf<(@Composable () -> Unit)?> { null }
internal val LocalDrawerCover = compositionLocalOf { false }

@Composable
internal fun AccountButton() { LocalAccountButton.current?.invoke() }

@Composable
internal fun repositoryAction(vm: LiteModel): () -> Unit {
    val browser = LocalUriHandler.current
    return {
        try {
            browser.openUri("https://github.com/armyja/cindy-android")
        } catch (_: RuntimeException) {
            vm.notices.trySend(tr(R.string.chat_link_error))
        }
    }
}

@Composable
internal fun ConfirmSwitch(vm: LiteModel, dismiss: () -> Unit) {
    LiteAlertDialog(onDismissRequest = dismiss, title = { Text(tr(R.string.accounts_switch)) },
        text = { Text(tr(R.string.accounts_explain)) },
        confirmButton = { TextButton(onClick = { dismiss(); vm.switchAccount() }) { Text(tr(R.string.accounts_switch)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(tr(R.string.wb_cancel)) } })
}

/** A quiet two-person outline for switching accounts; it follows the current theme tint. */
@Composable
internal fun AccountSwitchIcon(
    contentDescription: String?,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 21.dp
) {
    val description = contentDescription
    Canvas(modifier.size(size).then(
        if (description == null) Modifier
        else Modifier.semantics { this.contentDescription = description }
    )) {
        val unit = this.size.minDimension / 24f
        val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun point(x: Float, y: Float) = Offset(x * unit, y * unit)

        drawCircle(tint, 3.35f * unit, point(9.35f, 8f), style = stroke)
        drawPath(Path().apply {
            moveTo(2.8f * unit, 19.7f * unit)
            cubicTo(3.7f * unit, 15.65f * unit, 5.95f * unit, 13.3f * unit, 9.35f * unit, 13.3f * unit)
            cubicTo(12.75f * unit, 13.3f * unit, 15f * unit, 15.65f * unit, 15.9f * unit, 19.7f * unit)
        }, tint, style = stroke)

        drawCircle(tint, 2.55f * unit, point(16.65f, 8.4f), style = stroke)
        drawPath(Path().apply {
            moveTo(16.95f * unit, 14f * unit)
            cubicTo(18.85f * unit, 14.45f * unit, 20.4f * unit, 16.45f * unit, 21.15f * unit, 19.7f * unit)
        }, tint, style = stroke)
    }
}

/** Keep one composition site across navigation so leaving the drawer cannot reset a conversation. */
internal fun homeAccountVisible(page: Page, tab: Tab, section: DrawerDestination): Boolean =
    page == Page.TASKS && (tab != Tab.PROFILE || section == DrawerDestination.PROFILE)

@Composable
internal fun AccountNavigation(vm: LiteModel, content: @Composable () -> Unit) {
    if (vm.page == Page.START || vm.page == Page.LOGIN) {
        content()
        return
    }
    key(vm.account) {
        val portrait by vm.accountPortrait.collectAsStateWithLifecycle()
        val section = rememberSaveable { mutableStateOf(DrawerDestination.PROFILE) }
        var switching by remember { mutableStateOf(false) }
        val home = homeAccountVisible(vm.page, vm.tab, section.value)
        val navigate: (DrawerDestination) -> Unit = { destination ->
            if (homeAccountVisible(vm.page, vm.tab, section.value) && !vm.signingOut && !vm.sending) {
                section.value = destination
                if (vm.tab != Tab.PROFILE) vm.navigate(Tab.PROFILE)
            }
        }
        CompositionLocalProvider(LocalProfilePage provides section) {
            AccountDrawer(vm.account, portrait, vm.dark, vm::theme, navigate,
                switch = if (home && !vm.sending) ({ switching = true }) else null,
                github = repositoryAction(vm), enabled = home, content = content)
        }
        if (switching) ConfirmSwitch(vm) { switching = false }
    }
}

@Composable
internal fun AccountDrawer(
    account: String, portrait: AccountPortrait?, dark: Boolean, onTheme: (Boolean) -> Unit,
    navigate: ((DrawerDestination) -> Unit)?, switch: (() -> Unit)?, github: () -> Unit,
    enabled: Boolean = true, content: @Composable () -> Unit
) {
    val state = rememberDrawerState(DrawerValue.Closed)
    LaunchedEffect(enabled) { if (!enabled) state.snapTo(DrawerValue.Closed) }
    val scope = rememberCoroutineScope()
    val motion = LocalMotion.current
    val focus = LocalFocusManager.current
    val cover by remember(state) { derivedStateOf {
        state.isOpen || state.targetValue == DrawerValue.Open || state.isAnimationRunning
    } }
    val open: () -> Unit = {
        focus.clearFocus()
        scope.launch { if (motion) state.open() else state.snapTo(DrawerValue.Open) }
    }
    val close: (() -> Unit) -> Unit = { action ->
        scope.launch {
            if (motion) state.close() else state.snapTo(DrawerValue.Closed)
            if (state.isClosed) action()
        }
    }
    val person = portrait ?: AccountPortrait("", account.ifBlank { "C" }, null)
    val label = tr(R.string.account_open_drawer)
    val button: @Composable () -> Unit = {
        IconButton(onClick = open, modifier = Modifier.size(48.dp).semantics { contentDescription = label }) {
            ProfileAvatar(person, 32.dp)
        }
    }
    // Closed-state horizontal drags belong to the task row and the system back gesture.
    ModalNavigationDrawer(drawerState = state, gesturesEnabled = state.isOpen, drawerContent = {
        BoxWithConstraints {
            ModalDrawerSheet(
                modifier = Modifier.width(minOf(maxWidth * .86f, 336.dp)),
                drawerShape = RoundedCornerShape(topEnd = 26.dp, bottomEnd = 26.dp),
                drawerContainerColor = MaterialTheme.colorScheme.background,
                windowInsets = WindowInsets(0, 0, 0, 0)
            ) {
                if (cover) DrawerMenu(person, account, dark, onTheme, navigate, switch, github, close)
            }
        }
    }) {
        CompositionLocalProvider(LocalAccountButton provides (if (enabled) button else null), LocalDrawerCover provides cover, content = content)
    }
    BackHandler(cover) { close {} }
}

@Composable
private fun DrawerMenu(
    portrait: AccountPortrait, account: String, dark: Boolean, onTheme: (Boolean) -> Unit,
    navigate: ((DrawerDestination) -> Unit)?, switch: (() -> Unit)?, github: () -> Unit,
    close: (() -> Unit) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 2.dp, top = 22.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ProfileAvatar(portrait, 54.dp)
            Spacer(Modifier.weight(1f))
            if (switch != null) IconButton(onClick = { close(switch) }, modifier = Modifier.size(48.dp)) {
                AccountSwitchIcon(tr(R.string.accounts_switch), colors.onSurfaceVariant)
            }
        }
        val name = portrait.name.ifBlank { account }
        Text(name, Modifier.padding(horizontal = 10.dp), style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(account.takeUnless { it.isBlank() || it == name } ?: tr(R.string.wb_global),
            Modifier.padding(horizontal = 10.dp, vertical = 2.dp), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        HorizontalDivider(Modifier.padding(horizontal = 10.dp, vertical = 14.dp), color = colors.outlineVariant)
        if (navigate != null) {
            DrawerRow(Icons.Rounded.DataUsage, tr(R.string.wb_usage)) { close { navigate(DrawerDestination.PROFILE) } }
            DrawerRow(Icons.Rounded.Schedule, tr(R.string.automation_title)) { close { navigate(DrawerDestination.AUTOMATIONS) } }
            DrawerRow(Icons.Rounded.Extension, tr(R.string.plugin_list_title)) { close { navigate(DrawerDestination.PLUGINS) } }
            DrawerRow(Icons.Rounded.Settings, tr(R.string.wb_settings)) { close { navigate(DrawerDestination.SETTINGS) } }
        }
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .toggleable(value = dark, role = Role.Switch, onValueChange = onTheme)
            .heightIn(min = 52.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.DarkMode, null, Modifier.size(22.dp))
            Text(tr(R.string.wb_dark_mode), Modifier.weight(1f).padding(horizontal = 16.dp))
            Switch(dark, onCheckedChange = null)
        }
        TextButton(onClick = { close(github) }, Modifier.padding(bottom = 10.dp)) {
            Icon(painterResource(R.drawable.provider_github), null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text("Cindy Lite · GitHub", color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun DrawerRow(icon: ImageVector, label: String, click: () -> Unit) {
    NavigationDrawerItem(
        label = { Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium) },
        icon = { Icon(icon, null, Modifier.size(22.dp)) },
        selected = false, onClick = click, modifier = Modifier.heightIn(min = 48.dp),
        colors = NavigationDrawerItemDefaults.colors(unselectedContainerColor = MaterialTheme.colorScheme.background)
    )
}
