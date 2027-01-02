package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tr

internal fun splitConversation(
    wide: Boolean, tab: Tab, page: Page, linked: Boolean, localBuddy: Boolean
): Boolean = wide && !linked && when (tab) {
    Tab.PEOPLE -> page == Page.TASKS || page == Page.ROOM || page == Page.CHAT && localBuddy
    Tab.TASKS -> page == Page.TASKS || page == Page.CHAT && !localBuddy
    Tab.PROFILE -> false
}

/** Never send task-list commands to a live chat or a linked conversation. */
internal fun LiteModel.allowPaneSwitch(): Boolean {
    if (page != Page.CHAT) return page == Page.TASKS
    if (canSwitchTask) return true
    notices.trySend(tr(if (attachments.isNotEmpty()) R.string.panes_attachments else R.string.lite_confirm_wait))
    return false
}

internal inline fun LiteModel.fromTaskList(target: Computer? = null, action: () -> Unit) {
    if (!allowPaneSwitch()) return
    if (target != null && computers.singleOrNull { it.id == target.id && it.enabled && it.online } == null) {
        notices.trySend(tr(R.string.lite_source_unavailable))
        return
    }
    if (page == Page.CHAT) back()
    if (page == Page.TASKS) action()
}

@Composable
internal fun TaskPanes(
    vm: LiteModel,
    list: @Composable (dual: Boolean) -> Unit,
    detail: @Composable (back: () -> Unit) -> Unit
) {
    val chatting = vm.page == Page.CHAT
    var confirmLeave by remember(vm.visit) { mutableStateOf(false) }
    ConversationPanes(vm.tab, vm.page, vm.inTaskLink, vm.readingBuddy, onBack = { dual ->
        if (dual && chatting && !vm.sending && vm.attachments.isNotEmpty()) confirmLeave = true
        else vm.back()
    }, list = { dual ->
        if (vm.page == Page.TASKS && vm.tab == Tab.TASKS && vm.computer != null) {
            vm.issue?.let { Issue(it, vm::refresh) }
        }
        list(dual)
    }) { back ->
        if (vm.computer != null && vm.page != Page.ROOM) {
            vm.issue?.let { Issue(it, vm::refresh) }
        }
        detail(back)
    }
    if (confirmLeave && chatting && vm.attachments.isNotEmpty()) {
        LiteAlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(tr(R.string.panes_discard_title)) },
            text = { Text(tr(R.string.panes_discard_note)) },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) { Text(tr(R.string.wb_cancel)) }
            },
            confirmButton = {
                TextButton(onClick = { confirmLeave = false; vm.back() }) {
                    Text(tr(R.string.panes_discard), color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }
}

@Composable
internal fun ConversationPanes(
    tab: Tab,
    page: Page,
    linked: Boolean,
    localBuddy: Boolean,
    onBack: (dual: Boolean) -> Unit,
    list: @Composable (dual: Boolean) -> Unit,
    detail: @Composable (back: () -> Unit) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        // Use the available window width, and exclude short landscape phone windows.
        val configuration = LocalConfiguration.current
        val wide = maxWidth >= 840.dp && configuration.smallestScreenWidthDp >= 600
        val listing = page == Page.TASKS
        val dual = splitConversation(wide, tab, page, linked, localBuddy)
        val listWidth = (maxWidth * .36f).coerceIn(340.dp, 432.dp)
        val back = { onBack(dual) }
        BackHandler(page == Page.CHAT || page == Page.CREATE || page == Page.ROOM ||
            (listing && tab != Tab.TASKS), onBack = back)
        Row(Modifier.widthIn(max = if (dual) 1440.dp else 760.dp).fillMaxSize()) {
            // Keep the list at one composition site so opening a task preserves all filters.
            if (listing || dual) {
                val width = if (dual) Modifier.width(listWidth) else Modifier.fillMaxWidth()
                Column(width.fillMaxHeight().clipToBounds()) { list(dual) }
            }
            if (dual) VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (dual || !listing) {
                Column(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
                    if (listing) EmptyDetail(tab == Tab.PEOPLE) else detail(back)
                }
            }
        }
    }
}

@Composable
private fun EmptyDetail(people: Boolean) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            val colors = MaterialTheme.colorScheme
            Icon(Icons.Rounded.Forum, null, Modifier.size(40.dp), tint = colors.outline)
            Text(tr(if (people) R.string.panes_people else R.string.panes_select), style = MaterialTheme.typography.titleMedium,
                color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}
