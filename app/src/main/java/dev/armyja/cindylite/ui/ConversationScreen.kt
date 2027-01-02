package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.tasks.BuddyModelTarget
import dev.armyja.cindylite.tasks.buddyModelStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import dev.armyja.cindylite.tasks.Task

@Composable
fun ConversationScreen(vm: LiteModel) {
    val state = vm.conversations
    val room = state.target ?: return
    val source = room.actor?.let { actor -> vm.computers.firstOrNull { it.id == actor.homeDeviceId }?.name }
    val target = remember(room.actor) { room.actor?.let {
        BuddyModelTarget(it.homeDeviceId, it.externalId, it.id, it.name, it.avatar)
    } }
    var modelOpen by remember(target) { mutableStateOf(false) }
    var modelLabel by remember(target) { mutableStateOf<String?>(null) }
    var providerId by remember(target) { mutableStateOf<String?>(null) }
    val pc = target?.let { buddy -> vm.computers.firstOrNull { it.id == buddy.deviceId && it.online && it.enabled } }
    LaunchedEffect(target, pc?.id, modelOpen, modelLabel == null) {
        if (pc != null && !modelOpen && modelLabel == null) {
            try {
                val (route, followsDefault) = vm.withBuddyDevice(pc, target) { it.buddyModelStatus(pc, target) }
                modelLabel = buddyModelLabel(route, followsDefault)
                providerId = route?.providerId?.takeUnless { followsDefault }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                // The picker can retry on demand. An offline computer must not block cloud chat.
            }
        }
    }
    val control = target?.let { BuddyModelControl(modelLabel ?: tr(R.string.task_info_model), providerId) { modelOpen = true } }
    val currentActor = room.actor?.let { buddySettingsCurrentActor(state, it) }
    val settingsHost = remember(vm, state, currentActor) {
        currentActor?.let { actor ->
            BuddySettingsHost(
                devices = LinkedBuddyDevices(vm),
                state = state,
                target = BuddyModelTarget(actor.homeDeviceId, actor.externalId, actor.id, actor.name, actor.avatar),
                onChanged = {
                    modelLabel = null
                    providerId = null
                    state.rosterForeground(true, true)
                    state.refreshRoster()
                    vm.refreshPeople()
                },
                onDeleted = {
                    state.close()
                    vm.back()
                    state.rosterForeground(true, true)
                    state.refreshRoster()
                    vm.refreshPeople()
                }
            )
        }
    }
    Column(Modifier.fillMaxSize()) {
        state.error?.let { Issue(it) { state.refresh() } }
        state.sendError?.let { text ->
            LiteAlertDialog(onDismissRequest = state::dismissSendError, text = { Text(text) },
                confirmButton = { TextButton(onClick = state::dismissSendError) { Text(tr(R.string.wb_got_it)) } })
        }
        val holder = rememberSaveableStateHolder()
        val root = state.thread
        val content = @Composable {
            RoomTimeline(state, source.orEmpty(), vm::back)
        }
        val provided = @Composable {
            CompositionLocalProvider(
                LocalBuddyModelControl provides control,
                LocalBuddySettingsHost provides settingsHost,
                content = content
            )
        }
        if (root == null) holder.SaveableStateProvider(room.key, provided)
        else key(root.id) {
            CompositionLocalProvider(LocalChatVisit provides null) { provided() }
        }
        if (modelOpen && target != null) {
            BuddyModelSheet(vm, target, onSummary = { label, id -> modelLabel = label; providerId = id }) { modelOpen = false }
        }
    }
}

@Composable
internal fun RoomTimeline(state: Conversations, deviceName: String, onBack: () -> Unit) {
    val room = state.target ?: return
    val kind = tr(if (room.group == null) R.string.wb_buddy else R.string.wb_group)
    val task = remember(room, kind, state.running) {
        Task(room.key, room.name, null, "", kind, 0L, state.running, "")
    }
    ChatScreen(task, state.messages, state.live, state.draft, state.ready, state.sending,
        state.loading, state.hasOlder, { state.draft = it }, onBack, { state.refresh() },
        { state.refresh(older = true) }, state::send, {}, deviceName,
        historyCursor = state.cursor, historyBusy = state.historyBusy, failed = state.error != null,
        group = state, readOnly = state.readOnly, readOnlyHint = tr(when {
            state.thread?.locked == true -> R.string.group_panel_locked
            room.group?.archived == true -> R.string.chat_readonly
            else -> R.string.group_api_manager
        }))
}
