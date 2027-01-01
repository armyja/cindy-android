package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.HistoryIndex
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.historyIndex
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistoryIndexSheet(
    task: Task, rpc: TaskRpc, loaded: List<Message>, close: () -> Unit, select: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val dates = rememberBoardDates()
    val today = LocalDate.now()
    var page by remember(task.id, task.clearedAt, rpc) { mutableStateOf<HistoryIndex?>(null) }
    var failed by remember(task.id, task.clearedAt, rpc) { mutableStateOf(false) }
    val current = page
    LiteModalBottomSheet(onDismissRequest = close, dragHandle = null, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.8f)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.history_index), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (current?.local == true) Text(tr(R.string.history_index_local),
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                IconButton(close) { Icon(Icons.Rounded.Close, tr(R.string.chat_close)) }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(current?.turns.orEmpty(), key = { "turn/" + it.clientId }) { turn ->
                    Row(Modifier.fillMaxWidth().clickable { select(turn.clientId) }.heightIn(min = 48.dp)
                        .padding(horizontal = 16.dp, vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(turn.title.ifBlank { tr(R.string.lite_attachment) }, maxLines = 2,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            turn.answer?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                        turn.time?.let { time ->
                            Text(dates.stamp(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()), today),
                                color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                if (current == null || current.before != null) item(key = "more") {
                    val active = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
                        .isAtLeast(Lifecycle.State.STARTED)
                    if (active && !failed) LaunchedEffect(task.id, task.clearedAt, rpc, current?.before) {
                        try {
                            page = rpc.historyIndex(task.id, task.clearedAt, current, loaded)
                        } catch (_: Exception) {
                            currentCoroutineContext().ensureActive()
                            failed = true
                        }
                    }
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        if (failed) TextButton({ failed = false }) { Text(tr(R.string.chat_retry)) }
                        else Text(tr(R.string.history_index_loading), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                } else if (current.turns.isEmpty()) item {
                    Text(tr(R.string.chat_no_messages), Modifier.padding(16.dp), color = colors.onSurfaceVariant)
                }
            }
        }
    }
}
