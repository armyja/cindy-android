package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.LiteModel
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
    Column(Modifier.fillMaxSize()) {
        state.error?.let { Issue(it) { state.refresh() } }
        state.sendError?.let { text ->
            LiteAlertDialog(onDismissRequest = state::dismissSendError, text = { Text(text) },
                confirmButton = { TextButton(onClick = state::dismissSendError) { Text(tr(R.string.wb_got_it)) } })
        }
        ChatScreen(task, state.messages, "", state.draft, state.ready, state.sending,
            state.loading, state.hasOlder, { state.draft = it }, vm::back, { state.refresh() },
            { state.refresh(older = true) }, state::send, {}, source.orEmpty(),
            historyCursor = state.cursor, historyBusy = state.historyBusy, failed = state.error != null,
            group = state, readOnly = room.readOnly, readOnlyHint = tr(R.string.wb_topic_chat_hint))
    }
}
