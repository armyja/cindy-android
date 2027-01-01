package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A confirmed write can only be opened again, never resubmitted. */
internal class GroupCreator {
    var busy by mutableStateOf(false)
        private set
    var sent by mutableStateOf(false)
        private set
    var receipt by mutableStateOf<String?>(null)
        private set
    var changed by mutableStateOf(false)
        private set

    fun reload() {
        if (!busy && !sent) changed = false
    }

    suspend fun submit(
        devices: BuddyDevices, host: Computer?, name: String, selection: List<GroupBuddy>,
        actors: () -> List<CompanionActor>, open: suspend (String) -> Boolean
    ): Boolean {
        if (busy || changed || sent && receipt == null) return false
        busy = true
        changed = false
        try {
            if (!sent) {
                if (host == null || !groupNameValid(name.trim()) || selection.size > GROUP_BUDDY_LIMIT ||
                    selection.distinctBy { it.id }.size != selection.size) return false
                devices.withBuddyDevice(host, null) { rpc ->
                    if (!rpc.supportsGroupCreation()) return@withBuddyDevice
                    val local = if (selection.isEmpty()) emptyList() else WorkspaceApi(rpc).buddies()
                    val choices = groupBuddies(host.id, local, actors())
                    val current = choices.filter { member ->
                        selection.any { it.id == member.id && it.device == member.device && it.name == member.name }
                    }
                    if (current.size != selection.size) return@withBuddyDevice
                    currentCoroutineContext().ensureActive()
                    sent = true
                    receipt = rpc.createBuddyGroup(name, current.map { it.id })
                }
                changed = !sent
            }
            return receipt?.let { open(it) } == true
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            changed = !sent
            return false
        } finally {
            busy = false
        }
    }
}

@Composable
internal fun GroupCreateSheet(vm: LiteModel, candidates: List<Computer>, onClose: () -> Unit) {
    val devices = remember(vm, vm.account) { LinkedBuddyDevices(vm) }
    GroupCreateSheet(devices, candidates, { vm.conversations.currentActors }, onClose) open@{ id ->
        val group = withTimeoutOrNull(5_000L) { vm.conversations.findCreatedGroup(id) }
            ?: return@open false
        var opened = false
        vm.fromRoster {
            vm.openRoom(ConversationTarget(group = group))
            opened = true
        }
        opened
    }
}

@Composable
internal fun GroupCreateSheet(
    devices: BuddyDevices, candidates: List<Computer>, actors: () -> List<CompanionActor>,
    onClose: () -> Unit, openCreated: suspend (String) -> Boolean
) {
    val scope = rememberCoroutineScope()
    val creator = remember(devices) { GroupCreator() }
    var hostId by remember { mutableStateOf(candidates.firstOrNull()?.id) }
    val host = candidates.firstOrNull { it.id == hostId }
    var name by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptyList<GroupBuddy>()) }
    var picker by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var local by remember(host?.id, refresh) { mutableStateOf<List<Buddy>?>(null) }
    var failed by remember(host?.id, refresh) { mutableStateOf(false) }
    val cloud = actors()
    val choices = remember(host?.id, local, cloud) {
        if (host == null || local == null) emptyList() else groupBuddies(host.id, local.orEmpty(), cloud)
    }
    val editable = !creator.busy && !creator.sent
    val ready = host != null && local != null && !creator.changed && groupNameValid(name.trim()) && selected.all { it in choices }
    val retryOpen = creator.receipt != null
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(devices, host?.id, refresh) {
        if (host == null || creator.sent) return@LaunchedEffect
        try {
            local = devices.withBuddyDevice(host, null) { rpc ->
                check(rpc.supportsGroupCreation())
                WorkspaceApi(rpc).buddies()
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            failed = true
        }
    }
    fun leave(action: () -> Unit) {
        if (!creator.busy) {
            if (creator.sent || name.isBlank() && selected.isEmpty()) action() else discard = action
        }
    }
    BuddyFormSheet(onBack = { leave(onClose) }) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ leave(onClose) }, enabled = !creator.busy) {
                    Text(tr(if (creator.sent) R.string.buddy_create_close else R.string.buddy_create_cancel))
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(tr(R.string.group_create_title), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(enabled = !creator.busy && (retryOpen || editable && ready), onClick = {
                    if (creator.busy) return@TextButton
                    scope.launch {
                        if (creator.submit(devices, host, name, selected, actors, openCreated)) onClose()
                    }
                }) {
                    Text(tr(if (retryOpen) R.string.group_create_open else R.string.buddy_create_create))
                }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)) {
                if (creator.sent && !creator.busy) item {
                    Text(tr(if (retryOpen) R.string.group_create_wait else R.string.group_create_unconfirmed))
                } else {
                    item {
                        Box {
                            Row(Modifier.fillMaxWidth().clickable(enabled = editable && candidates.isNotEmpty() &&
                                (candidates.size > 1 || host == null), role = Role.Button) { picker = true }
                                .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Rounded.Computer, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                                Text(host?.name ?: tr(R.string.buddy_create_select_device), Modifier.weight(1f),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (candidates.size > 1 || host == null) Icon(Icons.Rounded.KeyboardArrowDown, null)
                            }
                            LiteDropdownMenu(picker, { picker = false }) {
                                candidates.forEach { pc ->
                                    DropdownMenuItem(text = { Text(pc.name) }, onClick = {
                                        picker = false
                                        if (pc.id != hostId) leave {
                                            name = ""
                                            selected = emptyList()
                                            creator.reload()
                                            hostId = pc.id
                                        }
                                    })
                                }
                            }
                        }
                        OutlinedTextField(name, { if (it.length <= GROUP_NAME_LIMIT) name = it },
                            Modifier.fillMaxWidth(), enabled = editable, singleLine = true,
                            label = { Text(tr(R.string.group_create_name)) })
                    }
                    val stale = local != null && !selected.all { it in choices }
                    if (failed || host == null || stale || creator.changed) item {
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(tr(when {
                                host == null -> R.string.group_create_no_host
                                failed -> R.string.group_create_load_failed
                                else -> R.string.group_create_changed
                            }), Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.bodyMedium)
                            if (host != null) TextButton({
                                creator.reload()
                                selected = emptyList()
                                refresh++
                            }, enabled = editable) { Text(tr(R.string.buddy_create_retry)) }
                        }
                    }
                    if (local != null) item {
                        Text(tr(R.string.group_create_members, selected.size, GROUP_BUDDY_LIMIT),
                            Modifier.padding(top = 16.dp, bottom = 6.dp),
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                    }
                    items(choices, key = { it.id }) { buddy ->
                        val checked = buddy in selected
                        val enabled = editable && !stale && (checked || selected.size < GROUP_BUDDY_LIMIT)
                        Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Checkbox) {
                            selected = if (it) selected + buddy else selected - buddy
                        }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            BuddyAvatar(buddy.name, buddy.avatar, 34.dp)
                            Column(Modifier.weight(1f)) {
                                Text(buddy.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                devices.computers.firstOrNull { it.id == buddy.device && it.id != hostId }?.let {
                                    Text(it.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                }
                            }
                            Checkbox(checked, null, enabled = enabled)
                        }
                    }
                }
            }
        }
    }
    discard?.let { action ->
        LiteAlertDialog(onDismissRequest = { discard = null },
            title = { Text(tr(R.string.buddy_create_unsaved_title)) },
            text = { Text(tr(R.string.buddy_create_unsaved_body)) },
            dismissButton = { TextButton({ discard = null }) { Text(tr(R.string.buddy_create_keep_editing)) } },
            confirmButton = { TextButton({ discard = null; action() }) { Text(tr(R.string.buddy_create_discard)) } })
    }
}
