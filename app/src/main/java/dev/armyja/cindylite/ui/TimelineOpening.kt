package dev.armyja.cindylite.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.delay

internal const val HISTORY_PLACEHOLDER_DELAY = 150L
private const val HISTORY_REVEAL_MS = 170
private const val SHORT_PAGE_GRACE_MS = 400L

internal enum class TimelineOpening { DIRECT, DELAY, PLACEHOLDER, REVEAL }

internal fun timelineOpening(
    seen: Boolean, hasContent: Boolean, loading: Boolean, failed: Boolean,
    placeholderShown: Boolean, motion: Boolean
): TimelineOpening = when {
    !seen && !hasContent && loading && !failed ->
        if (placeholderShown) TimelineOpening.PLACEHOLDER else TimelineOpening.DELAY
    placeholderShown && motion -> TimelineOpening.REVEAL
    else -> TimelineOpening.DIRECT
}

/** A cold page with an older cursor can contain just one folded group. Let the
 * existing prefetch fill that first viewport before revealing a top-aligned list.
 * Never hold a warm cache, a stream, a failed page or a user already scrolling.
 * The deadline belongs to the visit, not the cursor, so a slow peer cannot starve UI. */
@Composable
internal fun fillingFirstViewport(
    session: String, state: LazyListState, hasRows: Boolean, hasOlder: Boolean, interrupt: Boolean
): Boolean {
    var settled by remember(session) { mutableStateOf(hasRows) }
    if (settled) return false
    val filling = hasOlder && !interrupt && !state.canScrollForward &&
        !state.canScrollBackward && !state.isScrollInProgress
    if (filling) {
        LaunchedEffect(session, state) {
            delay(SHORT_PAGE_GRACE_MS)
            settled = true
        }
    } else if (hasRows) SideEffect { settled = true }
    return filling
}

/** An authoritative page ends the loading treatment for this visit. Empty failures can retry.
 * The animation state is read in the draw layers only. No frame work when the list is settled. */
@Composable
internal fun rememberTimelineReveal(
    session: String,
    hasContent: Boolean,
    loading: Boolean,
    failed: Boolean
): State<Float>? = key(session) {
    var seen by remember { mutableStateOf(hasContent && !failed) }
    var shown by remember { mutableStateOf(false) }
    if (hasContent && !failed && !seen) SideEffect { seen = true }
    val phase = timelineOpening(
        seen, hasContent, loading, failed, shown,
        LocalContinuousMotion.current && !LocalConversationCovered.current
    )
    when (phase) {
        TimelineOpening.DIRECT -> {
            if (shown) SideEffect { shown = false }
            null
        }
        TimelineOpening.DELAY -> {
            LaunchedEffect(Unit) {
                delay(HISTORY_PLACEHOLDER_DELAY)
                shown = true
            }
            null
        }
        TimelineOpening.PLACEHOLDER, TimelineOpening.REVEAL -> {
            val progress = remember(phase) { Animatable(0f) }
            if (phase == TimelineOpening.REVEAL) LaunchedEffect(progress) {
                progress.animateTo(1f, tween(HISTORY_REVEAL_MS))
                shown = false
            }
            progress.asState()
        }
    }
}

/** Static even on high refresh rate screens. Its bounds never enter the lazy list. */
@Composable
internal fun TimelinePlaceholder(progress: State<Float>, inset: Dp, announce: Boolean) {
    val description = tr(R.string.chat_loading_conversation)
    val tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .105f)
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier.fillMaxSize().clipToBounds().graphicsLayer { alpha = 1f - progress.value }
            .padding(start = 12.dp, top = 4.dp, end = 12.dp, bottom = inset + 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Top)
    ) {
        repeat(4) { index ->
            val own = index % 2 == 0
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)
                .semantics { if (index == 0 && announce) contentDescription = description },
                horizontalAlignment = if (own) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Spacer(Modifier.fillMaxWidth(if (own) .18f else .27f).height(10.dp).background(tint, shape))
                Spacer(Modifier.fillMaxWidth(if (own) .52f else .86f).height(if (own) 32.dp else 14.dp)
                    .background(tint, shape))
                if (!own) Spacer(Modifier.fillMaxWidth(if (index == 1) .65f else .48f)
                    .height(14.dp).background(tint, shape))
            }
        }
    }
}
