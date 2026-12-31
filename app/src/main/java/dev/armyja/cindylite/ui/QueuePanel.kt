package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.QueuedInput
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
    onEdit: suspend (QueuedInput, suspend () -> String?) -> Unit
) {
    val latest = entries.lastOrNull()
    var confirming by remember(sessionId) { mutableStateOf<QueuedInput?>(null) }
    var editing by remember(sessionId) { mutableStateOf<QueuedInput?>(null) }
    var unsaved by remember(sessionId) { mutableStateOf<String?>(null) }
    if (latest == null && editing == null && confirming == null && unsaved == null) return
    val colors = MaterialTheme.colorScheme
    val cancel: (QueuedInput) -> Unit = { item ->
        if (item.hasAttachments) confirming = item else onCancel(item)
    }
    if (latest != null) BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp)) {
        // Bound the entire queue, including the single resume action, above the composer.
        val minimum = if (maxHeight >= 224.dp) 96.dp else 48.dp
        val limit = (maxHeight * .38f).coerceIn(minimum, if (paused) 240.dp else 192.dp)
        val compact = maxWidth < 298.dp * LocalDensity.current.fontScale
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
        Surface(
            color = colors.surface, shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, colors.outlineVariant)
        ) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = limit), state = scroll, reverseLayout = true) {
                if (paused) item(key = "resume") {
                    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.PauseCircle, null, Modifier.size(17.dp), tint = colors.tertiary)
                        Text("队列已暂停", Modifier.weight(1f).padding(start = 6.dp), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, color = colors.tertiary,
                            style = MaterialTheme.typography.labelMedium)
                        TextButton(onClick = onResume, enabled = !busy) { Text("继续发送", maxLines = 1) }
                    }
                }
                items(entries.size, key = { offset -> "input/" + entries[entries.lastIndex - offset].clientId }) { offset ->
                    val index = entries.lastIndex - offset
                    QueueLine(entries[index], index + 1, busy, running, paused, compact, onSteer, cancel,
                        edit = { editing = it })
                }
            }
        }
    }

    // The desktop may consume or edit a message before the user confirms the action.
    confirming?.let { shown ->
        val current = entries.singleOrNull { it.matches(shown) && it.canCancel }
        if (current == null) {
            LaunchedEffect(shown) { confirming = null }
        } else {
            AlertDialog(
                onDismissRequest = { confirming = null },
                title = { Text("取消发送这条消息？") },
                text = { Text("取消后只会将文字放回草稿，附件无法恢复。若要重发，请重新添加附件。") },
                dismissButton = { TextButton({ confirming = null }) { Text("保留消息") } },
                confirmButton = {
                    TextButton(onClick = { confirming = null; onCancel(current) }, enabled = !busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                        Text("取消发送")
                    }
                }
            )
        }
    }
    editing?.let { shown ->
        // A successful edit lock disables canEdit on its own queue entry.
        val current = entries.singleOrNull { it.matches(shown) }
        EditQueuedText(shown, changed = current == null, onEdit = onEdit) { draft ->
            editing = null
            unsaved = draft
        }
    }
    unsaved?.let { text ->
        AlertDialog(
            onDismissRequest = { unsaved = null },
            title = { Text("未能确认修改") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (text.isBlank()) Text("请检查队列后重试。") else {
                        Text("请检查队列。你可以长按复制下方文字。")
                        OutlinedTextField(value = text, onValueChange = {}, readOnly = true,
                            modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 6)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { unsaved = null }) { Text("关闭") } }
        )
    }
}

private fun QueuedInput.matches(other: QueuedInput) =
    sessionId == other.sessionId && clientId == other.clientId && stamp == other.stamp

private val queueWhitespace = Regex("""\s+""")

@Composable
private fun QueueLine(
    item: QueuedInput, position: Int, busy: Boolean, running: Boolean, paused: Boolean,
    compact: Boolean, onSteer: (QueuedInput) -> Unit, cancel: (QueuedInput) -> Unit, edit: (QueuedInput) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val status = if (paused && item.status == "排队中") "已暂停" else item.status
    val preview = remember(item.text, item.hasAttachments) {
        item.text.take(360).replace(queueWhitespace, " ").trim().ifEmpty { if (item.hasAttachments) "附件消息" else "" }
    }
    val id = "第 $position 条排队消息"
    val button = Modifier.semantics { stateDescription = id }
    val tint = if (paused) colors.tertiary else colors.primary
    Row(Modifier.fillMaxWidth().padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        val showStatus = preview.isEmpty() || (!compact && status.length <= 5)
        Row(Modifier.weight(1f).semantics(mergeDescendants = true) {
            stateDescription = listOfNotNull(id, status.takeUnless { showStatus },
                if (item.hasAttachments) "含附件" else null).joinToString("，")
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showStatus) {
                Text(status, color = tint, style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                val icon = when {
                    paused -> Icons.Rounded.PauseCircle
                    status == "正在发送" -> Icons.AutoMirrored.Rounded.Send
                    else -> Icons.Rounded.Schedule
                }
                Icon(icon, null, Modifier.size(15.dp), tint = tint)
            }
            if (item.hasAttachments) Icon(Icons.Rounded.AttachFile, null, Modifier.size(15.dp),
                tint = colors.onSurfaceVariant)
            if (preview.isNotEmpty()) {
                Text(preview, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }
        TextButton(onClick = { onSteer(item) }, modifier = button.widthIn(min = 48.dp),
            enabled = item.canSteer && running && !paused && !busy, contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text("插话", fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
        }
        IconButton(onClick = { edit(item) }, enabled = item.canEdit && !busy, modifier = button) {
            Icon(Icons.Rounded.Edit, "编辑排队消息", Modifier.size(18.dp))
        }
        IconButton(onClick = { cancel(item) }, enabled = item.canCancel && !busy, modifier = button) {
            Icon(Icons.Rounded.Close, "取消发送", Modifier.size(19.dp))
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
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("编辑排队消息") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft, onValueChange = { draft = it }, readOnly = stale || pending,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus), label = { Text("消息内容") },
                    minLines = 2, maxLines = 6
                )
                if (stale && !pending) {
                    Text(if (interrupted) "编辑已中断。请检查队列，你可以复制文字后关闭。"
                        else "队列已变化，无法保存。你可以复制文字后关闭。", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                } else if (item.hasAttachments) {
                    Text("只修改文字，原附件会保留。", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                LaunchedEffect(Unit) { if (!stale) focus.requestFocus() }
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !pending) {
                Text(when { cancelling -> "取消中…"; stale -> "关闭"; else -> "取消" })
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (!decision.isCompleted) {
                    saving = true
                    decision.complete(draft.text)
                }
            }, enabled = ready && !stale && !pending && draft.text.isNotBlank() && draft.text != item.text) {
                Text(when { saving -> "保存中…"; !ready && !stale && !pending -> "连接中…"; else -> "保存" })
            }
        }
    )
}
