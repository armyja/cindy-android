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
import dev.armyja.cindylite.tasks.retainedChars
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val WORK_HINT_DELAY = 240L

/** Immutable prefix only. Never retain a reader, lazy slot, running job, failure or full
 * tool detail sheet. A cache hit can resume exactly at the next unread cursor. */
internal class WorkSnapshot(val window: WorkWindow, val parts: List<Part>, val marks: ToolMarks?) {
    val weight = window.rows.sumOf { row ->
        row.retainedChars() + row.id.length + row.tool?.name.orEmpty().length +
            row.tool?.useId.orEmpty().length + row.tool?.result?.rowId.orEmpty().length
    } + window.cursors.sumOf { it.length } + parts.sumOf { it.key.length + it.text.length }
}

/** Main thread, one visible task or Worker visit. Equality includes the desktop's
 * revision, parent, range and live IDs. An oversized group keeps its small prefix. */
internal class WorkPageCache(private val maxGroups: Int = 8, private val maxChars: Int = 384_000) {
    private val recent = LinkedHashMap<HistoryWork, WorkSnapshot>(8, .75f, true)

    operator fun get(work: HistoryWork) = recent[work]

    fun put(work: HistoryWork, value: WorkSnapshot) {
        if (work.revision.isBlank() || value.parts.size > 256 || value.window.cursors.size > 128 ||
            value.weight + work.retainedChars > maxChars) return
        recent.keys.removeAll { it.session == work.session && it.key == work.key }
        recent[work] = value
        while (recent.size > maxGroups || recent.entries.sumOf { it.key.retainedChars + it.value.weight } > maxChars) {
            recent.remove(recent.keys.first())
        }
    }
}

internal class WorkPages(val work: HistoryWork, private val cache: WorkPageCache? = null) {
    private var loaded by mutableStateOf(cache?.get(work))
    var entries by mutableStateOf(entriesFor(loaded))
        private set
    var failed by mutableStateOf(false)
        private set
    val marks get() = loaded?.marks

    private fun entriesFor(value: WorkSnapshot?): List<Part> {
        val parts = value?.parts.orEmpty()
        if (parts.isNotEmpty() && value?.window?.after == null) return parts
        return parts + Part("work-more/" + work.firstId, "more", work.start, "", "",
            true, true, false, 0, loadWork = this)
    }

    suspend fun load(reader: WorkReader) {
        if (exhausted) return
        val next = reader.page(work, loaded?.window ?: WorkWindow())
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
            }
            WorkSnapshot(next, parts, outcomes)
        }
        currentCoroutineContext().ensureActive()
        cache?.put(work, projected)
        loaded = projected
        entries = entriesFor(projected)
        failed = false
    }

    val exhausted get() = loaded != null && cursor == null
    val hasRows get() = !loaded?.parts.isNullOrEmpty()
    val cursor get() = loaded?.window?.after
    fun failure() { failed = true }
    fun retry() { failed = false }
}

@Composable
internal fun expandedWorkRows(projected: List<Part>, expanded: Set<String>): List<Part> {
    // Must be remembered even when the last open header is collapsed.
    val cache = remember { WorkPageCache() }
    val open = remember(projected, expanded) {
        if (expanded.isEmpty()) emptyList() else projected.filter { it.work != null && it.key in expanded }
    }
    if (open.isEmpty()) return projected
    val entries = open.associate { header ->
        val work = requireNotNull(header.work)
        val pages = key(header.key) { remember(work) { WorkPages(work, cache) } }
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
    val reading = active && reader != null && !pages.exhausted && !pages.failed
    var delayed by remember(pages, reading) { mutableStateOf(false) }
    if (reading && !pages.hasRows) LaunchedEffect(pages) {
        delay(WORK_HINT_DELAY)
        delayed = true
    }
    if (reading) {
        LaunchedEffect(pages, pages.cursor) {
            try {
                pages.load(reader)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                pages.failure()
            }
        }
    }
    Box(Modifier.fillMaxWidth().heightIn(min = if (pages.hasRows && !pages.failed) 1.dp else 40.dp),
        contentAlignment = Alignment.Center) {
        if (pages.failed) {
            TextButton(onClick = pages::retry, enabled = active && reader != null) { Text(tr(R.string.chat_retry)) }
        } else if (pages.exhausted || delayed && !pages.hasRows) {
            Text(tr(if (pages.exhausted) R.string.history_work_empty else R.string.history_work_loading),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
