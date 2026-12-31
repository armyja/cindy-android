package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

private enum class Revision { FORK, EDIT }

@Composable
internal fun MessageRevisionActions(
    vm: LiteModel, selection: MessageSelection, hasOlder: Boolean, close: () -> Unit
) {
    val task = vm.selected ?: return
    val original = remember(selection) { vm.messages.singleOrNull {
        it.id == selection.rowId && it.clientId == selection.clientId && it.text == selection.text &&
            it.role == "user" && it.canFork
    } } ?: return
    val sessionId = remember(selection) { task.id }
    val connection = remember(selection) { vm.sessionRpc }
    val rows = vm.messages
    val present = task.id == sessionId && vm.connected && !vm.verifyingLink && !vm.readingBuddy &&
        connection != null && vm.sessionRpc === connection && !vm.sending && original in rows
    val canFork = hasOlder || rows.firstOrNull { it.role == "user" } != original
    val latest = original == rows.lastOrNull { it.role == "user" }
    val queue = vm.queueState?.snapshot?.takeIf { it.sessionId == task.id }
    val blocked = when {
        !present -> R.string.selection_task_changed
        !latest -> R.string.selection_edit_latest
        !original.canEdit -> R.string.selection_edit_rich
        task.running || task.needsInput || vm.live.isNotEmpty() || queue == null || queue.paused ||
            queue.running == true || queue.entries.isNotEmpty() || vm.sendingInput != null ->
            R.string.selection_task_busy
        vm.draft.isNotEmpty() || vm.attachments.isNotEmpty() -> R.string.selection_edit_draft
        else -> null
    }
    var action by remember(selection) { mutableStateOf<Revision?>(null) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (canFork) TextButton(onClick = { action = Revision.FORK }, enabled = present) {
            Icon(Icons.AutoMirrored.Rounded.CallSplit, null, Modifier.size(17.dp))
            Spacer(Modifier.width(5.dp))
            Text(tr(R.string.selection_fork))
        }
        if (latest) TextButton(onClick = { action = Revision.EDIT }, enabled = blocked == null) {
            Icon(Icons.Rounded.Edit, null, Modifier.size(17.dp))
            Spacer(Modifier.width(5.dp))
            Text(tr(R.string.selection_edit))
        }
    }
    if (latest && blocked != null) {
        Text(tr(blocked), Modifier.padding(horizontal = 18.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val requested = action ?: return
    val editing = requested == Revision.EDIT
    var replacement by remember(requested) { mutableStateOf(original.text) }
    val ready = present && if (editing) blocked == null && replacement.isNotBlank() &&
        replacement.trim() != original.text.trim() else canFork
    AlertDialog(
        onDismissRequest = { action = null },
        title = { Text(tr(if (editing) R.string.selection_edit else R.string.selection_fork)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (editing) OutlinedTextField(replacement, { replacement = it }, Modifier.fillMaxWidth(),
                    minLines = 2, maxLines = 6, label = { Text(tr(R.string.selection_new_text)) })
                Text(tr(if (editing) R.string.selection_edit_warning else R.string.selection_fork_hint),
                    style = MaterialTheme.typography.bodyMedium)
                if (!present || editing && blocked != null) {
                    Text(tr(blocked ?: R.string.selection_task_changed), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = { TextButton(onClick = { action = null }) { Text(tr(R.string.chat_cancel)) } },
        confirmButton = {
            Button(onClick = {
                if (ready) {
                    action = null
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
