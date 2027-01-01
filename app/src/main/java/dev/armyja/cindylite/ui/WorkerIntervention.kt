package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.WorkerPreview
import dev.armyja.cindylite.tasks.WorkerTarget
import dev.armyja.cindylite.tasks.executionSessionId
import dev.armyja.cindylite.tr

/**
 * Compact human intervention strip for a verified Worker's own conversation. Queue actions and
 * drafts belong to this member/target only and never touch the Lead composer or Lead queue.
 */
@Composable
internal fun WorkerIntervention(vm: LiteModel, preview: WorkerPreview) {
    val colors = MaterialTheme.colorScheme
    val draft = vm.workerInputDraft
    val queue = vm.workerInputQueue
    val busy = vm.workerInputBusy
    val issue = vm.workerInputIssue
    val ready = vm.workerInputReady
    val targetUnavailable = preview.target is WorkerTarget.Unavailable
    val editable = preview.connected && !preview.suspended && !targetUnavailable && !busy
    val usable = ready && preview.connected && !preview.suspended && preview.issue == null &&
        !targetUnavailable && !busy
    val running = preview.running || queue?.running == true
    val queueSessionId = preview.target.executionSessionId() ?: preview.worker.sessionId
    var pickModel by remember(preview.token, preview.target) { mutableStateOf(false) }
    if (pickModel) key(preview.token, preview.target) {
        WorkerModelSheet(vm, preview) { pickModel = false }
    }
    var confirmStop by remember(
        preview.leadSessionId, preview.token, preview.worker.id, preview.worker.sessionId, preview.target
    ) { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding(),
        color = colors.background
    ) {
        Column(Modifier.fillMaxWidth()) {
            key(preview.leadSessionId, preview.token, preview.worker.id) {
                QueuePanel(
                    sessionId = queueSessionId,
                    entries = queue?.entries.orEmpty(),
                    busy = busy,
                    onSteer = { vm.steerWorkerInput(preview, it) },
                    onCancel = { vm.cancelWorkerInput(preview, it) },
                    running = running,
                    paused = queue?.paused == true,
                    onResume = { vm.resumeWorkerInputQueue(preview) },
                    onEdit = { item, replacement ->
                        vm.editWorkerInputQueued(preview, item, replacement)
                        Unit
                    },
                    workers = remember(preview.worker) { listOf(preview.worker) },
                    onToggleHold = { vm.toggleWorkerInputHold(preview, it) },
                    onMoveFirst = { vm.moveWorkerInputFirst(preview, it) }
                )
            }
            val feedback = issue ?: when {
                preview.suspended || !preview.connected -> tr(R.string.worker_input_disconnected)
                targetUnavailable -> tr(R.string.worker_input_target_unavailable)
                preview.issue != null -> tr(R.string.worker_input_stale)
                else -> null
            }
            if (feedback != null) {
                Text(
                    feedback,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    color = colors.error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                IconButton(onClick = { pickModel = true }, enabled = usable, modifier = Modifier.size(40.dp, 52.dp)) {
                    Icon(Icons.Rounded.Tune, tr(R.string.chat_model_settings), Modifier.size(20.dp))
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { vm.setWorkerInputDraft(preview, it) },
                    modifier = Modifier.weight(1f),
                    enabled = editable,
                    placeholder = { Text(tr(R.string.worker_input_placeholder), maxLines = 1) },
                    minLines = 1,
                    maxLines = 4,
                    shape = RoundedCornerShape(22.dp),
                    textStyle = MaterialTheme.typography.bodyMedium
                )
                if (busy) {
                    Box(Modifier.size(40.dp, 52.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp)
                                .semantics { contentDescription = tr(R.string.worker_input_busy) },
                            strokeWidth = 2.dp,
                            color = colors.primary
                        )
                    }
                } else {
                    IconButton(
                        onClick = { vm.sendWorkerInput(preview) },
                        modifier = Modifier.size(40.dp, 52.dp),
                        enabled = usable && draft.isNotBlank()
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Send,
                            contentDescription = tr(R.string.worker_input_send),
                            modifier = Modifier.size(20.dp),
                            tint = if (usable && draft.isNotBlank()) colors.primary else colors.onSurfaceVariant
                        )
                    }
                }
                if (running) {
                    IconButton(
                        onClick = { confirmStop = true },
                        modifier = Modifier.size(40.dp, 52.dp),
                        enabled = usable && !busy
                    ) {
                        Icon(
                            Icons.Rounded.StopCircle,
                            contentDescription = tr(R.string.worker_input_stop),
                            modifier = Modifier.size(21.dp),
                            tint = if (usable && !busy) colors.error else colors.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    if (confirmStop) {
        LiteAlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(tr(R.string.worker_input_stop_title)) },
            text = { Text(tr(R.string.worker_input_stop_desc)) },
            dismissButton = {
                TextButton(onClick = { confirmStop = false }) {
                    Text(tr(R.string.worker_input_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmStop = false; vm.stopWorkerInput(preview) },
                    enabled = ready && !busy && preview.connected && !preview.suspended &&
                        preview.issue == null && !targetUnavailable
                ) {
                    Text(tr(R.string.worker_input_stop_confirm), color = colors.error)
                }
            }
        )
    }
}
