package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import dev.armyja.cindylite.tasks.WorkProgress
import dev.armyja.cindylite.tasks.WorkReader
import dev.armyja.cindylite.tasks.WorkSuperseded
import dev.armyja.cindylite.tasks.extendsRange
import dev.armyja.cindylite.tasks.readNext
import dev.armyja.cindylite.tasks.retainedChars
import dev.armyja.cindylite.tasks.sameDetails
import dev.armyja.cindylite.tasks.sameGroup
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val WORK_HINT_DELAY = 240L

/** Immutable prefix only. Never retain a reader, lazy slot, running job, failure or full
 * tool detail sheet. A cache hit can resume exactly at the next unread cursor. */
internal class WorkSnapshot(
    val progress: WorkProgress, val slices: List<List<Part>>, val marks: ToolMarks?
) {
    val window get() = progress.window
    val parts = slices.flatten()
    val weight = window.rows.sumOf { row ->
        row.retainedChars() + row.id.length + row.tool?.name.orEmpty().length +
            row.tool?.useId.orEmpty().length + row.tool?.result?.rowId.orEmpty().length
    } + window.cursors.sumOf { it.length } + parts.sumOf { it.key.length + it.text.length } +
        (window.beforeLive?.rows?.size ?: 0) * 8
}

/** Main thread, one visible task or Worker visit. Equality includes the desktop's
 * revision, parent, range and live IDs. An oversized group keeps its small prefix. */
internal class WorkPageCache(private val maxGroups: Int = 8, private val maxChars: Int = 384_000) {
    private val recent = LinkedHashMap<HistoryWork, WorkSnapshot>(8, .75f, true)

    operator fun get(work: HistoryWork) = recent[work]

    fun prefix(work: HistoryWork): WorkSnapshot? {
        val previous = recent.keys.firstOrNull { work.extendsRange(it) || work.sameDetails(it) } ?: return null
        return recent[previous]
    }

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

internal class WorkPages(initial: HistoryWork, private val cache: WorkPageCache? = null) {
    private var work by mutableStateOf(initial)
    private var loaded by mutableStateOf(cache?.prefix(initial))
    // Keep the visible snapshot intact until a replacement covers it. Progress is
    // separate so a repaired cursor never briefly replaces ten pages with one.
    var progress by mutableStateOf(loaded?.progress)
        private set
    var superseded by mutableStateOf<HistoryWork?>(null)
        private set
    var entries by mutableStateOf(entriesFor(loaded))
        private set
    var failed by mutableStateOf(false)
        private set
    val marks get() = loaded?.marks?.takeIf { it.size == work.count }

    fun update(next: HistoryWork) {
        if (next == work) return
        require(work.sameGroup(next))
        work = next
        entries = entriesFor(loaded)
    }

    private fun entriesFor(value: WorkSnapshot?): List<Part> {
        val showRunning = work.showRunningInDetails
        val parts = if (value != null && value.progress.work.showRunningInDetails != showRunning) {
            value.parts.map { if (it.tool != null && it.tool.result == null) it.copy(atTail = showRunning) else it }
        } else value?.parts.orEmpty()
        if (parts.isNotEmpty() && value?.window?.after == null) {
            if (exhausted) return parts
            // No extra lazy item, gap, arrival animation or change of scroll anchor.
            return parts.dropLast(1) + parts.last().copy(loadWork = this)
        }
        return parts + Part("work-more/" + work.firstId, "more", work.start, "", "",
            true, true, false, 0, loadWork = this)
    }

    suspend fun load(reader: WorkReader) {
        if (!canRead) return
        val requested = work
        val previous = loaded
        val page = try {
            reader.readNext(requested, progress)
        } catch (_: WorkSuperseded) {
            currentCoroutineContext().ensureActive()
            // If the controller advanced ahead of composition, wait for its actual
            // summary. Do not retry the old range or turn this race into an error.
            superseded = requested
            return
        }
        currentCoroutineContext().ensureActive()
        val next = page.window
        if (previous != null && next.after != null &&
            (next.received < previous.window.received || next.rows.size < previous.window.rows.size)) {
            superseded = null
            progress = page
            return
        }
        val projected = withContext(Dispatchers.Default) {
            val prefix = requested.firstId.length.toString() + "/" + requested.firstId + "/"
            val calls = next.rows.filter { it.tool != null }
            val outcomes = if (next.after == null && calls.isNotEmpty() && calls.size == requested.count)
                ToolMarks(calls, 0, calls.size) else null
            val showRunning = requested.showRunningInDetails
            val slices = next.rows.mapIndexed { index, row ->
                if (previous != null && previous.window.rows.getOrNull(index) === row &&
                    (row.tool == null || row.tool.result != null ||
                        previous.progress.work.showRunningInDetails == showRunning)) {
                    previous.slices[index]
                } else buildList {
                    if (row.tool != null) {
                        add(Part("work-call/" + prefix + row.id, "tool", row.createdAt, "", "", true, true,
                            false, 0, tool = row.tool, workGroup = "work/" + requested.firstId, atTail = showRunning))
                    } else {
                        // Work commentary is read-only. Never replay embedded actions.
                        splitMessage(row.copy(id = "work-text/" + prefix + row.id), row.text, 1536)
                    }
                }
            }
            WorkSnapshot(page, slices, outcomes)
        }
        currentCoroutineContext().ensureActive()
        // A later patch may have arrived during decoding. Finish the prefix once,
        // then let the next lazy read coalesce all newer announcements.
        superseded = null
        progress = page
        if (!work.sameDetails(requested) && !work.extendsRange(requested)) return
        cache?.put(requested, projected)
        loaded = projected
        entries = entriesFor(projected)
        failed = false
    }

    val exhausted get() = loaded?.let { it.window.after == null && work.sameDetails(it.progress.work) } == true
    val canRead get() = !exhausted && !failed && work != superseded
    val hasRows get() = !loaded?.parts.isNullOrEmpty()
    val cursor get() = progress?.window?.after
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
        val pages = key(header.key, work.session, work.key, work.parent) {
            remember { WorkPages(work, cache) }.also { SideEffect { it.update(work) } }
        }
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
    val reading = active && reader != null && pages.canRead
    var delayed by remember(pages, reading) { mutableStateOf(false) }
    if (reading && !pages.hasRows) LaunchedEffect(pages) {
        delay(WORK_HINT_DELAY)
        delayed = true
    }
    if (reading) {
        LaunchedEffect(pages, pages.progress, pages.superseded) {
            try {
                pages.load(reader)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                pages.failure()
            }
        }
    }
    if (pages.hasRows && !pages.failed) return
    Box(Modifier.fillMaxWidth().heightIn(min = 40.dp),
        contentAlignment = Alignment.Center) {
        if (pages.failed) {
            TextButton(onClick = pages::retry, enabled = active && reader != null) { Text(tr(R.string.chat_retry)) }
        } else if (pages.exhausted || delayed && !pages.hasRows) {
            Text(tr(if (pages.exhausted) R.string.history_work_empty else R.string.history_work_loading),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
