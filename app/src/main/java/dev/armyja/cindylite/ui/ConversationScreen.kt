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
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.tasks.BuddyModelTarget
import dev.armyja.cindylite.tasks.Task

@Composable
fun ConversationScreen(vm: LiteModel) {
    val state = vm.conversations
    val room = state.target ?: return
    val kind = tr(if (room.group == null) R.string.wb_buddy else R.string.wb_group)
    val task = remember(room, kind) {
        Task(room.key, room.name, null, "", kind, 0L, false, "")
    }
    val source = room.actor?.let { actor -> vm.computers.firstOrNull { it.id == actor.homeDeviceId }?.name }
    var modelTarget by remember(room.key) { mutableStateOf<CompanionActor?>(null) }
    val openModels: ((CompanionActor) -> Unit)? = room.actor?.let { actor -> { modelTarget = actor } }
    Column(Modifier.fillMaxSize()) {
        state.error?.let { Issue(it) { state.refresh() } }
        state.sendError?.let { text ->
            LiteAlertDialog(onDismissRequest = state::dismissSendError, text = { Text(text) },
                confirmButton = { TextButton(onClick = state::dismissSendError) { Text(tr(R.string.wb_got_it)) } })
        }
        val holder = rememberSaveableStateHolder()
        val root = state.thread
        val content = @Composable {
            ChatScreen(task, state.messages, "", state.draft, state.ready, state.sending,
                state.loading, state.hasOlder, { state.draft = it }, vm::back, { state.refresh() },
                { state.refresh(older = true) }, state::send, {}, source.orEmpty(),
                historyCursor = state.cursor, historyBusy = state.historyBusy, failed = state.error != null,
                group = state, readOnly = state.readOnly, readOnlyHint = tr(when {
                    state.thread?.locked == true -> R.string.group_panel_locked
                    room.group?.archived == true -> R.string.chat_readonly
                    else -> R.string.group_api_manager
                }))
        }
        val provided = @Composable {
            CompositionLocalProvider(LocalBuddyModelOpen provides openModels, content = content)
        }
        if (root == null) holder.SaveableStateProvider(room.key, provided)
        else key(root.id) {
            CompositionLocalProvider(LocalChatVisit provides null) { provided() }
        }
        modelTarget?.let { actor ->
            BuddyModelSheet(
                vm,
                BuddyModelTarget(actor.homeDeviceId, actor.externalId, actor.id, actor.name, actor.avatar)
            ) { modelTarget = null }
        }
    }
}
