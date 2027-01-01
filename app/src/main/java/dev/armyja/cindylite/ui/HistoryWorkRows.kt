package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.HistoryWork
import dev.armyja.cindylite.tasks.WorkReader
import dev.armyja.cindylite.tasks.WorkWindow
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** State is owned by the open group. A collapse, new revision or a new visit
 * discards its pages. No work-detail data goes into RecentHistory or disk. */
internal class WorkPages(val work: HistoryWork) {
    private var window by mutableStateOf<WorkWindow?>(null)
    var entries by mutableStateOf(listOf(more()))
        private set
    var failed by mutableStateOf(false)
        private set
    var marks by mutableStateOf<ToolMarks?>(null)
        private set

    private fun more() = Part("work-more/" + work.firstId, "more", work.start, "", "",
        true, true, false, 0, loadWork = this)

    suspend fun load(reader: WorkReader) {
        val next = reader.page(work, window ?: WorkWindow())
        val projected = withContext(Dispatchers.Default) {
            val prefix = work.firstId.length.toString() + "/" + work.firstId + "/"
            val calls = next.rows.filter { it.tool != null }
            val outcomes = if (next.after == null && calls.isNotEmpty() && calls.size == work.count)
                ToolMarks(calls, 0, calls.size) else null
            val parts = buildList {
                for (row in next.rows) {
                    if (row.tool != null) {
                        add(Part("work-call/" + prefix + row.id, "tool", row.createdAt, "", "", true, true,
                            false, 0, tool = row.tool, work = work, atTail = work.streaming))
                    } else {
                        // Work commentary is read-only. Never replay embedded actions.
                        splitMessage(row.copy(id = "work-text/" + prefix + row.id), row.text, 1536)
                    }
                }
                if (next.after != null || isEmpty()) add(more())
            }
            parts to outcomes
        }
        currentCoroutineContext().ensureActive()
        window = next
        entries = projected.first
        marks = projected.second
        failed = false
    }

    val exhausted get() = window != null && window?.after == null
    val cursor get() = window?.after
    fun failure() { failed = true }
    fun retry() { failed = false }
}

@Composable
internal fun expandedWorkRows(projected: List<Part>, expanded: Set<String>): List<Part> {
    val open = remember(projected, expanded) {
        if (expanded.isEmpty()) emptyList() else projected.filter { it.work != null && it.key in expanded }
    }
    if (open.isEmpty()) return projected
    val entries = open.associate { header ->
        val work = requireNotNull(header.work)
        val pages = key(header.key) { remember(work) { WorkPages(work) } }
        header.key to (pages.entries to pages.marks)
    }
    return remember(projected, entries) {
        buildList {
            // The timeline uses reverseLayout. Details follow the header in reading order.
            for (part in projected) {
                val details = entries[part.key]
                if (details != null) addAll(details.first.asReversed())
                add(if (details?.second == null) part else part.copy(marks = details.second))
            }
        }
    }
}

/** Only compose the next page's read when its lazy slot approaches the viewport. */
@Composable
internal fun WorkPageSlot(pages: WorkPages, reader: WorkReader?, connected: Boolean) {
    val active = connected && !LocalConversationCovered.current &&
        LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    if (active && reader != null && !pages.exhausted && !pages.failed) {
        LaunchedEffect(pages, pages.cursor) {
            try {
                pages.load(reader)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                pages.failure()
            }
        }
    }
    Box(Modifier.fillMaxWidth().heightIn(min = 40.dp), contentAlignment = Alignment.Center) {
        if (pages.failed) {
            TextButton(onClick = pages::retry, enabled = active && reader != null) { Text(tr(R.string.chat_retry)) }
        } else {
            Text(tr(if (pages.exhausted) R.string.history_work_empty else R.string.history_work_loading),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
