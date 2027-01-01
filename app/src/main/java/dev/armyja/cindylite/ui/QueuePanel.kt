package dev.armyja.cindylite.ui

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.VerticalAlignTop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.QueueStatus
import dev.armyja.cindylite.tasks.QueuedInput
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.displayAuthor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun QueuePanel(
    sessionId: String,
    entries: List<QueuedInput>,
    busy: Boolean,
    onSteer: (QueuedInput) -> Unit,
    onCancel: (QueuedInput) -> Unit,
    running: Boolean,
    paused: Boolean,
    onResume: () -> Unit,
    onEdit: suspend (QueuedInput, suspend () -> String?) -> Unit,
    workers: List<WorkerMember> = emptyList(),
    onToggleHold: (QueuedInput) -> Unit = {},
    onMoveFirst: (QueuedInput) -> Unit = {}
) {
    val latest = entries.lastOrNull()
    var confirming by remember(sessionId) { mutableStateOf<QueuedInput?>(null) }
    var editing by remember(sessionId) { mutableStateOf<QueuedInput?>(null) }
    var unsaved by remember(sessionId) { mutableStateOf<String?>(null) }
    var detail by remember(sessionId) { mutableStateOf<QueuedInput?>(null) }
    if (latest == null && editing == null && confirming == null && unsaved == null && detail == null) return
    val colors = MaterialTheme.colorScheme
    val cancel: (QueuedInput) -> Unit = { item ->
        if (item.hasAttachments) confirming = item else onCancel(item)
    }
    if (latest != null) BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp)) {
        // Bound the entire queue, including the single resume action, above the composer.
        val minimum = if (maxHeight >= 224.dp) 96.dp else 48.dp
        val limit = (maxHeight * .38f).coerceIn(minimum, if (paused) 240.dp else 192.dp)
        val scroll = key(sessionId) { rememberLazyListState() }
        var follow by remember(scroll) { mutableStateOf(true) }
        LaunchedEffect(scroll) {
            var moving = false
            snapshotFlow { scroll.isScrollInProgress to scroll.canScrollBackward }.collect { (active, away) ->
                if (active || moving) follow = !away
                moving = active
            }
        }
        LaunchedEffect(latest.clientId, paused) {
            if (follow && !scroll.isScrollInProgress) scroll.requestScrollToItem(0)
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = limit), state = scroll, reverseLayout = true) {
            if (paused) item(key = "resume") {
                Box(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Surface(
                        modifier = Modifier.align(Alignment.CenterStart),
                        shape = RoundedCornerShape(24.dp),
                        color = colors.surfaceContainerHigh
                    ) {
                        Row(Modifier.padding(start = 12.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.PauseCircle, null, Modifier.size(17.dp), tint = colors.tertiary)
                            Text(tr(R.string.lite_queue_paused), Modifier.padding(start = 6.dp), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, color = colors.tertiary,
                                style = MaterialTheme.typography.labelMedium)
                            TextButton(onClick = onResume, enabled = !busy) { Text(tr(R.string.lite_resume), maxLines = 1) }
                        }
                    }
                }
            }
            items(entries.size, key = { offset -> "input/" + entries[entries.lastIndex - offset].clientId }) { offset ->
                val index = entries.lastIndex - offset
                QueueLine(entries[index], index + 1, busy, running, paused, workers, onSteer, cancel,
                    onToggleHold, edit = { editing = it }, detail = { detail = it })
            }
        }
    }

    // The desktop may consume or edit a message before the user confirms the action.
    confirming?.let { shown ->
        val current = entries.singleOrNull { it.matches(shown) && it.canCancel }
        if (current == null) {
            LaunchedEffect(shown) { confirming = null }
        } else {
            val worker = !current.orcaAuthor.isNullOrBlank()
            LiteAlertDialog(
                onDismissRequest = { confirming = null },
                title = { Text(tr(R.string.lite_cancel_question)) },
                text = { Text(tr(if (worker) R.string.queue_worker_cancel_detail else R.string.lite_cancel_detail)) },
                dismissButton = { TextButton({ confirming = null }) { Text(tr(R.string.lite_keep_message)) } },
                confirmButton = {
                    TextButton(onClick = { confirming = null; onCancel(current) }, enabled = !busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                        Text(tr(R.string.lite_cancel_send))
                    }
                }
            )
        }
    }
    detail?.let { shown ->
        val current = entries.singleOrNull { it.matches(shown) }
        if (current == null) {
            LaunchedEffect(shown) { detail = null }
        } else {
            val position = entries.indexOfFirst { it.matches(shown) } + 1
            val worker = !current.orcaAuthor.isNullOrBlank()
            val sender = if (worker) {
                current.displayAuthor(workers)?.takeIf { it.isNotBlank() } ?: current.orcaAuthor
            } else null
            val itemHeld = queueItemHeld(current)
            val status = queueStatusForDisplay(current, paused)
            val move = worker && current.canMoveFirst && position > 1 && !busy
            fun close() { detail = null }
            LiteAlertDialog(
                onDismissRequest = ::close,
                title = { Text(tr(R.string.queue_worker_details_title)) },
                text = {
                    Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (sender != null) Text(tr(R.string.queue_worker_sender, sender),
                            style = MaterialTheme.typography.titleSmall)
                        Text(tr(R.string.lite_queue_summary, tr(R.string.lite_queue_position, position),
                            tr(status.label)), style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant)
                        if (paused) Text(tr(R.string.queue_worker_global_paused_hint),
                            style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
                        if (itemHeld) Text(tr(R.string.queue_worker_held_hint),
                            style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
                        if (current.hasAttachments) Text(tr(R.string.queue_worker_attachments),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        Text(current.text.ifBlank {
                            if (current.hasAttachments) tr(R.string.lite_attachment_message) else tr(R.string.lite_message)
                        }, style = MaterialTheme.typography.bodyMedium)
                        if (move) Text(tr(R.string.queue_worker_move_first_hint),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                },
                dismissButton = { TextButton(onClick = ::close) { Text(tr(R.string.lite_close)) } },
                confirmButton = {
                    if (move) TextButton(onClick = { close(); onMoveFirst(current) }, enabled = !busy) {
                        Text(tr(R.string.queue_worker_move_first))
                    }
                }
            )
        }
    }
    editing?.let { shown ->
        if (!shown.orcaAuthor.isNullOrBlank()) {
            LaunchedEffect(shown) { editing = null }
        } else {
            // A successful edit lock disables canEdit on its own queue entry.
            val current = entries.singleOrNull { it.matches(shown) }
            EditQueuedText(shown, changed = current == null, onEdit = onEdit) { draft ->
                editing = null
                unsaved = draft
            }
        }
    }
    unsaved?.let { text ->
        LiteAlertDialog(
            onDismissRequest = { unsaved = null },
            title = { Text(tr(R.string.lite_edit_failed)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (text.isBlank()) Text(tr(R.string.lite_check_queue)) else {
                        Text(tr(R.string.lite_copy_unsaved))
                        OutlinedTextField(value = text, onValueChange = {}, readOnly = true,
                            modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 6)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { unsaved = null }) { Text(tr(R.string.lite_close)) } }
        )
    }
}

private fun QueuedInput.matches(other: QueuedInput) =
    sessionId == other.sessionId && clientId == other.clientId && stamp == other.stamp

private val queueWhitespace = Regex("""\s+""")

/** Single-entry hold is independent from the queue-wide pause flag. */
internal fun queueItemHeld(item: QueuedInput): Boolean =
    item.held || item.status == QueueStatus.HELD

internal fun queueStatusForDisplay(item: QueuedInput, paused: Boolean): QueueStatus = when {
    queueItemHeld(item) && item.status in setOf(QueueStatus.PENDING, QueueStatus.PAUSED) -> QueueStatus.HELD
    !queueItemHeld(item) && paused && item.status == QueueStatus.PENDING -> QueueStatus.PAUSED
    else -> item.status
}

internal data class QueueLineState(
    val itemHeld: Boolean,
    val status: QueueStatus,
    val held: Boolean,
    val steerEnabled: Boolean,
    val toggleEnabled: Boolean,
    val showsResume: Boolean
)

internal fun queueLineState(
    item: QueuedInput, paused: Boolean, running: Boolean, busy: Boolean
): QueueLineState {
    val itemHeld = queueItemHeld(item)
    val status = queueStatusForDisplay(item, paused)
    val held = paused || itemHeld || status == QueueStatus.HELD || status == QueueStatus.PAUSED
    return QueueLineState(
        itemHeld = itemHeld,
        status = status,
        held = held,
        steerEnabled = item.canSteer && running && !held && !busy,
        toggleEnabled = item.canToggleHold && !busy,
        showsResume = itemHeld
    )
}

@Composable
private fun QueueLine(
    item: QueuedInput, position: Int, busy: Boolean, running: Boolean, paused: Boolean,
    workers: List<WorkerMember>, onSteer: (QueuedInput) -> Unit, cancel: (QueuedInput) -> Unit,
    onToggleHold: (QueuedInput) -> Unit, edit: (QueuedInput) -> Unit, detail: (QueuedInput) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val worker = !item.orcaAuthor.isNullOrBlank()
    val sender = remember(item.orcaAuthor, item.orcaSenderSessionId, workers, worker) {
        if (worker) item.displayAuthor(workers)?.takeIf { it.isNotBlank() } ?: item.orcaAuthor else null
    }
    val line = queueLineState(item, paused, running, busy)
    val itemHeld = line.itemHeld
    val status = line.status
    val held = line.held
    val icon = when {
        held -> Icons.Rounded.PauseCircle
        status == QueueStatus.SENDING -> Icons.AutoMirrored.Rounded.Send
        else -> Icons.Rounded.Schedule
    }
    val preview = remember(item.text, item.hasAttachments) {
        item.text.take(360).replace(queueWhitespace, " ").trim()
            .ifEmpty { if (item.hasAttachments) tr(R.string.lite_attachment_message) else "" }
    }
    val body = preview.ifEmpty {
        if (status == QueueStatus.PENDING) tr(R.string.lite_message) else tr(status.label)
    }
    val id = tr(R.string.lite_queue_position, position)
    val summary = if (worker && sender != null) {
        tr(if (item.hasAttachments) R.string.queue_worker_summary_files else R.string.queue_worker_summary,
            sender, id, tr(status.label))
    } else {
        tr(if (item.hasAttachments) R.string.lite_queue_summary_files else R.string.lite_queue_summary,
            id, tr(status.label))
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        // Fixed chrome around the text: start/end padding, body icons/spacing and three 40dp touch targets.
        val fixedWidth = if (item.hasAttachments) 184.dp else 165.dp
        val maxText = (maxWidth - fixedWidth).coerceAtLeast(40.dp)
        Surface(
            modifier = Modifier.align(Alignment.CenterStart),
            shape = RoundedCornerShape(24.dp),
            color = colors.surfaceContainerHigh
        ) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.padding(end = 6.dp)
                    .clickable(role = Role.Button, onClickLabel = tr(R.string.queue_worker_open_details)) { detail(item) }
                    .semantics(mergeDescendants = true) { stateDescription = summary },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(icon, null, Modifier.size(15.dp), tint = if (held) colors.tertiary else colors.primary)
                    if (item.hasAttachments) Icon(Icons.Rounded.AttachFile, null, Modifier.size(15.dp),
                        tint = colors.onSurfaceVariant)
                    Column(Modifier.widthIn(max = maxText)) {
                        if (worker && sender != null) Text(sender, style = MaterialTheme.typography.labelSmall,
                            color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(body, style = MaterialTheme.typography.bodyMedium, maxLines = 1, softWrap = false,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    val button = Modifier.size(40.dp, 48.dp).semantics { stateDescription = id }
                    val glyph = Modifier.size(18.dp)
                    IconButton(onClick = { onSteer(item) }, modifier = button,
                        enabled = line.steerEnabled,
                        colors = IconButtonDefaults.iconButtonColors(contentColor = colors.primary)) {
                        Icon(Icons.Rounded.VerticalAlignTop, tr(R.string.lite_steer), glyph)
                    }
                    if (worker) {
                        IconButton(onClick = { onToggleHold(item) },
                            enabled = line.toggleEnabled, modifier = button) {
                            Icon(if (line.showsResume) Icons.Rounded.PlayArrow else Icons.Rounded.PauseCircle,
                                tr(if (line.showsResume) R.string.queue_worker_resume else R.string.queue_worker_pause), glyph)
                        }
                    } else {
                        IconButton(onClick = { edit(item) }, enabled = item.canEdit && !busy, modifier = button) {
                            Icon(Icons.Rounded.Edit, tr(R.string.lite_edit_message), glyph)
                        }
                    }
                    IconButton(onClick = { cancel(item) }, enabled = item.canCancel && !busy, modifier = button) {
                        Icon(Icons.Rounded.Close, tr(R.string.lite_cancel_send), glyph)
                    }
                }
            }
        }
    }
}

@Composable
private fun EditQueuedText(
    item: QueuedInput, changed: Boolean,
    onEdit: suspend (QueuedInput, suspend () -> String?) -> Unit, finish: (String?) -> Unit
) {
    var draft by remember(item) { mutableStateOf(TextFieldValue(item.text, TextRange(item.text.length))) }
    val decision = remember(item) { CompletableDeferred<String?>() }
    var ready by remember(item) { mutableStateOf(false) }
    var saving by remember(item) { mutableStateOf(false) }
    var cancelling by remember(item) { mutableStateOf(false) }
    var interrupted by remember(item) { mutableStateOf(false) }
    val stale = changed || interrupted
    val pending = saving || cancelling
    val focus = remember { FocusRequester() }
    LaunchedEffect(item) {
        var finished = false
        try {
            onEdit(item) {
                withContext(Dispatchers.Main.immediate) { ready = true }
                decision.await()
            }
            ensureActive()
            finish(draft.text.takeIf { !decision.isCompleted && it != item.text })
            finished = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ensureActive()
            finish(draft.text.takeUnless { cancelling })
            finished = true
        } finally {
            // Backgrounding releases the host lock. Keep any local edits readable on return.
            if (!finished) {
                interrupted = true
                saving = false
                cancelling = false
            }
            decision.cancel()
        }
    }
    val dismiss: () -> Unit = {
        if (interrupted) {
            finish(null)
        } else if (!saving && !cancelling && !decision.isCompleted) {
            cancelling = true
            decision.complete(null)
        }
    }
    LiteAlertDialog(
        onDismissRequest = dismiss,
        title = { Text(tr(R.string.lite_edit_message)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft, onValueChange = { draft = it }, readOnly = stale || pending,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus), label = { Text(tr(R.string.lite_content)) },
                    minLines = 2, maxLines = 6
                )
                if (stale && !pending) {
                    Text(if (interrupted) tr(R.string.lite_edit_interrupted)
                        else tr(R.string.lite_edit_stale), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                } else if (item.hasAttachments) {
                    Text(tr(R.string.lite_edit_keep_files), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                LaunchedEffect(Unit) { if (!stale) focus.requestFocus() }
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !pending) {
                Text(when { cancelling -> tr(R.string.lite_canceling); stale -> tr(R.string.lite_close); else -> tr(R.string.lite_cancel) })
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (!decision.isCompleted) {
                    saving = true
                    decision.complete(draft.text)
                }
            }, enabled = ready && !stale && !pending && draft.text.isNotBlank() && draft.text != item.text) {
                Text(when { saving -> tr(R.string.lite_saving); !ready && !stale && !pending -> tr(R.string.lite_connecting); else -> tr(R.string.lite_save) })
            }
        }
    )
}
