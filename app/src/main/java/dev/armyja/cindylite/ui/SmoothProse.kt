package dev.armyja.cindylite.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.collect

internal enum class ProseMotion { FIRST_BATCH, APPEND, HOLD }

private class StreamVisit { var wasEmpty = false }

/** Returning from history, a dialog, another tab or the background must never replay a reply. */
@Composable
internal fun proseMotion(visit: String, empty: Boolean, active: Boolean, scrolling: Boolean): ProseMotion? {
    val seen = remember(visit) { StreamVisit() }
    val first = seen.wasEmpty
    SideEffect { seen.wasEmpty = empty }
    if (empty || !active || !LocalContinuousMotion.current || LocalConversationCovered.current) return null
    if (scrolling) return ProseMotion.HOLD
    return if (first) ProseMotion.FIRST_BATCH else ProseMotion.APPEND
}

private fun AnnotatedString.atomicRuns(): List<IntRange> = buildList {
    for (run in spanStyles) if (run.item.fontFamily == FontFamily.Monospace) add(run.start until run.end)
    for (link in getLinkAnnotations(0, length)) add(link.start until link.end)
}

private class Fade(val start: Int, val end: Int, val born: Long) {
    var path: Path? = null
}

private class ProseReveal(initial: AnnotatedString, firstBatch: Boolean) {
    private val pacer = StreamPacer()
    private val growth = StreamGrowth()
    private var frameMs = 0L
    var visibleHeight by mutableIntStateOf(Int.MAX_VALUE)
        private set
    private val fades = ArrayDeque<Fade>()
    private var clock by mutableLongStateOf(0)
    private var layout: TextLayoutResult? = null
    var visible by mutableIntStateOf(0)
        private set

    init {
        if (firstBatch) advance(initial, System.nanoTime() / 1_000_000)
        else {
            pacer.finish(initial.text)
            visible = initial.length
        }
    }

    // The data layer may replace a provisional span when its Markdown delimiter closes.
    // Never apply the previous string's offsets to a rewritten paragraph.
    fun countFor(value: AnnotatedString) = if (pacer.extends(value.text)) visible else value.length

    fun advance(value: AnnotatedString, now: Long): Boolean {
        frameMs = now
        if (growth.pending) {
            growth.advance(now)
            visibleHeight = growth.pixels
        }
        if (!pacer.matches(value.text)) {
            if (!pacer.extends(value.text)) {
                fades.clear()
                pacer.finish(value.text)
                visible = value.length
                clock = now
                return false
            }
            pacer.offer(value.text, now, value.atomicRuns())
        }
        val end = pacer.advance(now)
        if (end > visible) {
            fades.addLast(Fade(visible, end, now))
            visible = end
        }
        if (fades.isNotEmpty()) {
            while (fades.isNotEmpty() && now - fades.first().born >= StreamPacer.FADE_MS) fades.removeFirst()
            clock = now
        }
        return pacer.pending || fades.isNotEmpty() || growth.pending
    }

    fun measured(result: TextLayoutResult) {
        val old = layout?.layoutInput
        val input = result.layoutInput
        // Width/font changes and Markdown corrections must be applied in full.
        val append = fades.isNotEmpty() && old != null && old.constraints.maxWidth == input.constraints.maxWidth &&
            old.density == input.density && input.text.text.startsWith(old.text.text)
        growth.measure(result.size.height, append, frameMs)
        visibleHeight = growth.pixels
        layout = result
        for (run in fades) run.path = null
    }

    // On the opaque chat surface a same-color veil gives the new glyphs their effective
    // opacity without an offscreen texture. Only drawing observes the animation clock.
    fun fade(scope: DrawScope, backdrop: Color) {
        val time = clock
        val result = layout ?: return
        for (run in fades) {
            if (run.end > result.layoutInput.text.length) continue
            val path = run.path ?: result.getPathForRange(run.start, run.end).also { run.path = it }
            scope.drawPath(path, backdrop, alpha = 1f - StreamPacer.opacity(time - run.born))
        }
    }
}

@Composable
internal fun SmoothProse(value: AnnotatedString, motion: ProseMotion) {
    val state = remember { ProseReveal(value, motion == ProseMotion.FIRST_BATCH) }
    val latest by rememberUpdatedState(value)
    // A single clock samples the latest packet. Do not restart or cancel an in-flight
    // frame on every delta. After the last fade, wait for actual data without polling.
    val holding = motion == ProseMotion.HOLD
    LaunchedEffect(state, holding) {
        if (holding) return@LaunchedEffect
        snapshotFlow { latest }.collect {
            do {
                val more = withFrameNanos { state.advance(latest, it / 1_000_000) }
            } while (more)
        }
    }
    val count = state.countFor(value)
    val text = remember(value, count) { if (count >= value.length) value else value.subSequence(0, count) }
    val colors = MaterialTheme.colorScheme
    val backdrop = colors.background
    InlineLinkTargets(text) {
        // Expose only the measured portion of the next line. Layout observes the
        // spring, so scrolling follows the same pixels without a second animation.
        Text(text, Modifier.clipToBounds().layout { measurable, constraints ->
            val child = measurable.measure(constraints)
            val height = state.visibleHeight.coerceIn(constraints.minHeight, child.height)
            layout(child.width, height) { child.placeRelative(0, 0) }
        }.drawWithContent {
            drawContent()
            state.fade(this, backdrop)
        }, color = colors.onSurface, fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp,
            onTextLayout = state::measured)
    }
}
