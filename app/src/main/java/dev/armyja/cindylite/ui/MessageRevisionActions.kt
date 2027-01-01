package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tr

internal enum class Revision { FORK, EDIT }

private fun List<Message>.revisionRow(selection: MessageSelection): Message? {
    if (selection.rowId == null || selection.clientId.isBlank()) return null
    return singleOrNull {
        it.id == selection.rowId && it.clientId == selection.clientId && it.text == selection.text &&
            it.role == "user" && it.canFork && !it.id.startsWith("pending/")
    }
}

private fun LiteModel.revisionsAvailable() = selected != null && sessionRpc != null &&
    connected && !verifyingLink && !readingBuddy && !sending

private fun List<Message>.canBranch(message: Message, hasOlder: Boolean) =
    hasOlder || firstOrNull { it.role == "user" } != message

/** The system toolbar is created outside composition. Recheck transient blockers in the dialog. */
internal fun revisionOptions(vm: LiteModel, selection: MessageSelection, hasOlder: Boolean): Set<Revision> {
    if (!vm.revisionsAvailable()) return emptySet()
    return revisionOptions(vm.messages, selection, hasOlder)
}

internal fun revisionOptions(messages: List<Message>, selection: MessageSelection, hasOlder: Boolean): Set<Revision> {
    val original = messages.revisionRow(selection) ?: return emptySet()
    return buildSet {
        if (messages.canBranch(original, hasOlder)) add(Revision.FORK)
        if (original.canEdit && original == messages.lastOrNull { it.role == "user" }) add(Revision.EDIT)
    }
}

@Composable
internal fun MessageRevisionActions(
    vm: LiteModel, selection: MessageSelection, hasOlder: Boolean, action: Revision, close: () -> Unit
) {
    val editing = action == Revision.EDIT
    val task = vm.selected
    val original = remember(vm, selection) { vm.messages.revisionRow(selection) }
    val sessionId = remember(vm, selection) { task?.id }
    val connection = remember(vm, selection) { vm.sessionRpc }
    var replacement by remember(selection, action) { mutableStateOf(selection.text) }
    val queue = vm.queueState?.snapshot?.takeIf { it.sessionId == sessionId }
    val blocked = when {
        task == null || task.id != sessionId || connection !== vm.sessionRpc || !vm.revisionsAvailable() ->
            R.string.selection_task_changed
        original == null || original !in vm.messages -> R.string.selection_message_changed
        !editing -> if (vm.messages.canBranch(original, hasOlder)) null else R.string.selection_unsupported_history
        original != vm.messages.lastOrNull { it.role == "user" } -> R.string.selection_edit_latest
        !original.canEdit -> R.string.selection_edit_rich
        task.running || task.needsInput || vm.live.isNotEmpty() || queue == null || queue.paused ||
            queue.running == true || queue.entries.isNotEmpty() || vm.sendingInput != null ->
            R.string.selection_task_busy
        vm.draft.isNotEmpty() || vm.attachments.isNotEmpty() -> R.string.selection_edit_draft
        else -> null
    }
    val title = tr(if (editing) R.string.selection_edit else R.string.selection_fork)
    if (blocked != null || task == null || original == null) {
        LiteAlertDialog(
            onDismissRequest = close,
            title = { Text(title) },
            text = { Text(tr(blocked ?: R.string.selection_task_changed)) },
            confirmButton = { TextButton(onClick = close) { Text(tr(R.string.chat_close)) } }
        )
        return
    }
    val ready = !editing || replacement.isNotBlank() && replacement.trim() != original.text.trim()
    LiteAlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (editing) OutlinedTextField(replacement, { replacement = it }, Modifier.fillMaxWidth(),
                    minLines = 2, maxLines = 6, label = { Text(tr(R.string.selection_new_text)) })
                Text(tr(if (editing) R.string.selection_edit_warning else R.string.selection_fork_hint),
                    style = MaterialTheme.typography.bodyMedium)
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(tr(R.string.chat_cancel)) } },
        confirmButton = {
            Button(onClick = {
                if (ready) {
                    close()
                    if (editing) vm.editMessage(task, original, replacement.trim())
                    else vm.forkMessage(task, original)
                }
            }, enabled = ready) {
                Text(tr(if (editing) R.string.selection_resend else R.string.selection_create_fork))
            }
        }
    )
}
