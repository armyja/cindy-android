package dev.armyja.cindylite.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// Only the newest items can enter. Do not allocate animations for paged history.
internal const val TAIL_ROWS = 8

/** Indices start at the bottom. Reuse the space left by a replaced placeholder,
 * pending send or live reply. An unrelated history replacement is not an arrival. */
internal fun arrivalHeights(
    old: List<Pair<String, Int>>, next: List<String>
): Map<String, Int> {
    if (old.isEmpty() || next.isEmpty() || next.first() == old.first().first) return emptyMap()
    val anchor = next.indexOfFirst { key -> old.any { it.first == key } }
    if (anchor <= 0) return emptyMap()
    val removed = old.takeWhile { it.first != next[anchor] }
    // A live chunk that just moved up may also have changed its split boundary.
    // Its text has already been revealed. Never roll it back to zero.
    if (next[anchor].startsWith("live/stream/") && next[0].startsWith("live/stream/")) return emptyMap()
    if (removed.size > 1 && anchor > 1) {
        // Replacing a multi-chunk reply should retain each measured chunk separately.
        // Anchor from the oldest chunk, so extra rows (e.g. a tool) grow below it.
        if (!removed.all { it.first.startsWith("live/stream/") }) return emptyMap()
        return buildMap {
            for (i in 0 until anchor) put(next[i], 0)
            removed.asReversed().forEachIndexed { index, (_, height) ->
                val key = next[(anchor - 1 - index).coerceAtLeast(0)]
                put(key, getValue(key) + height)
            }
        }
    }
    return buildMap {
        for (i in 0 until anchor) put(next[i], 0)
        if (removed.isNotEmpty()) put(next[anchor - 1], removed.sumOf { it.second })
    }
}

/** Read the last measured frame once before layout, not as observable list state.
 * Changing focus, jumping to the end and recycling offscreen content never replay inserts. */
@Composable
internal fun rememberArrivals(
    state: LazyListState, keys: List<String>, enabled: Boolean
): Map<String, Int> {
    val prior = remember(state) { booleanArrayOf(false) }
    val result = remember(state, keys, enabled) {
        if (!enabled || !prior[0]) emptyMap()
        else Snapshot.withoutReadObservation {
            val old = state.layoutInfo.visibleItemsInfo
            if (state.isScrollInProgress || old.firstOrNull()?.index != 0) emptyMap()
            else arrivalHeights(old.take(TAIL_ROWS + 1).map { it.key.toString() to it.size }, keys)
        }
    }
    SideEffect { prior[0] = enabled }
    return result
}

/** One measured height drives both clipping and reverse-list placement. The spring
 * only requests frames while pixels are missing. There is no concurrent scroll job. */
private class RowGrowth(private val scope: CoroutineScope, start: Int?) {
    private val spring = StreamGrowth(easeCorrections = true).also { if (start != null) it.measure(start, false, 0) }
    private var frame: Job? = null
    private var pixels by mutableIntStateOf(start ?: 0)
    private var width = -1

    fun height(available: Int, target: Int): Int {
        val changedWidth = width >= 0 && width != available
        width = available
        spring.measure(target, !changedWidth, System.nanoTime() / 1_000_000L)
        if (!spring.pending) {
            pixels = target
            return target
        }
        if (frame?.isActive != true) {
            frame = scope.launch {
                while (spring.pending) {
                    withFrameNanos {
                        spring.advance(it / 1_000_000L)
                        pixels = spring.pixels
                    }
                }
            }
        }
        return pixels
    }
}

@Composable
internal fun Modifier.revealArrival(enabled: Boolean, key: String, start: Int?): Modifier {
    if (!enabled) return this
    val scope = rememberCoroutineScope()
    val growth = remember(key, LocalDensity.current) { RowGrowth(scope, start) }
    return drawWithContent {
        clipRect { this@drawWithContent.drawContent() }
    }.layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        val height = growth.height(constraints.maxWidth, child.height).coerceAtLeast(constraints.minHeight)
        layout(child.width, height) { child.placeRelative(0, 0) }
    }
}
