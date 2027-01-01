package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.SearchContext
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.searchContext
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

// Cindy links and search hits use a client ID. Only legacy links may use a database row ID.
internal fun List<Message>.linkedMessage(id: String?, search: Boolean): Message? {
    if (id.isNullOrBlank()) return null
    var client: Message? = null
    for (row in this) {
        if (row.clientId == id) {
            if (client != null) return null
            client = row
        }
    }
    return client ?: if (search) null else singleOrNull { it.id == id }
}

/** Count actual display chunks, including tables and cards, before the matched message. */
internal class SearchContextLayout(window: SearchContext, keyword: String = "") {
    val chunks = window.rows.map { row -> buildList<Part> { addParts(row.message) } }
    val focus = chunks.take(window.focus).sumOf { it.size } + chunks[window.focus].indexOfFirst {
        keyword.isNotEmpty() && it.text.contains(keyword, ignoreCase = true)
    }.coerceAtLeast(0)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SearchContextSheet(rpc: TaskRpc, taskId: String, clientId: String, keyword: String?, dismiss: () -> Unit) {
    key(rpc, taskId, clientId) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var attempt by remember { mutableIntStateOf(0) }
        var window by remember { mutableStateOf<SearchContext?>(null) }
        var failed by remember(attempt) { mutableStateOf(false) }
        LaunchedEffect(lifecycle, attempt) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (window != null || failed) return@repeatOnLifecycle
                window = try {
                    withTimeoutOrNull(15_000) { rpc.searchContext(taskId, clientId) }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                failed = window == null
            }
        }
        LiteModalBottomSheet(onDismissRequest = dismiss, dragHandle = null,
            containerColor = MaterialTheme.colorScheme.surface,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            val jump = LocalTaskJump.current
            // A link in an excerpt can lead back into the already open task.
            CompositionLocalProvider(LocalTaskJump provides { target -> dismiss(); jump(target) }) {
                Column(Modifier.fillMaxWidth().fillMaxHeight(.85f)) {
                    ContextContent(window, keyword, failed, { attempt++ }, dismiss)
                }
            }
        }
    }
}

@Composable
private fun ContextContent(window: SearchContext?, keyword: String?, failed: Boolean, retry: () -> Unit, dismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val layout = remember(window, keyword) { window?.let { SearchContextLayout(it, keyword.orEmpty()) } }
    val focus = layout?.focus ?: 0
    val state = key(window) { rememberLazyListState(initialFirstVisibleItemIndex = focus) }
    val away by remember(state, focus) {
        derivedStateOf {
            val visible = state.layoutInfo.visibleItemsInfo
            visible.isNotEmpty() && visible.none { it.index == focus }
        }
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(R.string.search_context_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        if (window != null && away) IconButton({ state.requestScrollToItem(focus) }) {
            Icon(Icons.Rounded.MyLocation, tr(if (keyword == null) R.string.link_context_focus else R.string.search_context_focus))
        }
        IconButton(dismiss) { Icon(Icons.Rounded.Close, tr(R.string.chat_close)) }
    }
    if (window == null || layout == null) {
        Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Text(tr(if (failed) R.string.search_context_failed else R.string.search_context_loading),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            if (failed) TextButton(retry) { Text(tr(R.string.chat_retry)) }
        }
        return
    }
    val cache = remember(window) { CardLayoutCache() }
    var selection by remember(window) { mutableStateOf<MessageSelection?>(null) }
    val select = remember(window) { { value: MessageSelection, _: Revision? -> selection = value } }
    selection?.let { FullMessageSelection(it) { selection = null } }
    LazyColumn(Modifier.fillMaxSize(), state = state,
        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 16.dp)) {
        layout.chunks.forEachIndexed { index, parts ->
            val match = index == window.focus
            items(parts, key = { it.key }) { part ->
                val top = if (part.first) 14.dp else 0.dp
                val bottom = if (part.last) 14.dp else 0.dp
                val highlight = if (match) Modifier.background(colors.primary.copy(alpha = .08f),
                    RoundedCornerShape(top, top, bottom, bottom)) else Modifier
                Column(Modifier.fillMaxWidth().then(highlight).padding(horizontal = 10.dp)
                    .padding(top = if (part.first) 7.dp else 0.dp, bottom = if (part.last) 3.dp else 0.dp)) {
                    if (match && part.first) Text(tr(if (keyword == null) R.string.link_context_match else R.string.search_context_match),
                        Modifier.semantics { heading() }, style = MaterialTheme.typography.labelSmall,
                        color = colors.primary)
                    MessagePart(part, null, select, cache)
                    if (part.last && window.rows[index].partial) Text(tr(R.string.search_context_partial),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}
