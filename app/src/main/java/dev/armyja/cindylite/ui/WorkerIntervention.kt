package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.TaskAttachment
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
            key(vm.account, vm.computer?.id, preview.leadSessionId, preview.worker.id, preview.worker.sessionId, preview.target) {
                val files = vm.workerFiles
                val remaining = TaskAttachment.MAX_BYTES - files.sumOf { it.bytes.size }
                val remainingCount = (TaskAttachment.MAX_COUNT - files.size).coerceAtLeast(0)
                val model = preview.executionModel?.takeIf { it.isNotBlank() } ?: workerModelLabel(preview.worker)
                val mentions = BuddyInput(preview.token, vm.workerReferences, { vm.workerBuddies(preview) }) { text, tags ->
                    vm.setWorkerInputDraft(preview, text, tags)
                }
                ModelComposer(
                    draft, usable, busy, running, tr(R.string.worker_input_placeholder),
                    composerModelLabel(model, preview.executionEffort),
                    showModels = if (usable) ({ pickModel = true }) else null,
                    files = files, remove = { vm.removeWorkerFile(preview, it) },
                    voiceTarget = { vm.workerPreview?.token == preview.token && !vm.workerInputBusy },
                    onDraft = { vm.setWorkerInputDraft(preview, it) }, submit = { vm.sendWorkerInput(preview) },
                    stop = { confirmStop = true }, providerId = preview.executionProvider,
                    editable = editable, mentions = mentions, sendLabel = tr(R.string.worker_input_send),
                    stopLabel = tr(R.string.worker_input_stop), busyLabel = tr(R.string.worker_input_busy)
                ) {
                    ComposerAttachmentsPicker(
                        remaining,
                        remainingCount,
                        usable && vm.encrypted && remaining > 0 && remainingCount > 0,
                        scopeKey = listOf(vm.account, vm.computer?.id, preview.token, preview.leadSessionId, preview.worker.id, preview.worker.sessionId, preview.target)
                    ) {
                        vm.addWorkerFiles(preview, it)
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
