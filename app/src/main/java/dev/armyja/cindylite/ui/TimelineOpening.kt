package dev.armyja.cindylite.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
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

/** The first real row ends the loading treatment for this visit. Empty failures can retry.
 * The animation state is read in the draw layers only. No frame work when the list is settled. */
@Composable
internal fun rememberTimelineReveal(
    session: String,
    hasContent: Boolean,
    loading: Boolean,
    failed: Boolean
): State<Float>? = key(session) {
    var seen by remember { mutableStateOf(hasContent) }
    var shown by remember { mutableStateOf(false) }
    if (hasContent && !seen) SideEffect { seen = true }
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
            .padding(start = 16.dp, end = 16.dp, bottom = inset + 18.dp)
            .semantics { if (announce) contentDescription = description },
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom)
    ) {
        Spacer(Modifier.align(Alignment.End).fillMaxWidth(.48f).height(36.dp).background(tint, shape))
        Spacer(Modifier.fillMaxWidth(.72f).height(60.dp).background(tint, shape))
        Spacer(Modifier.align(Alignment.End).fillMaxWidth(.58f).height(36.dp).background(tint, shape))
        Spacer(Modifier.fillMaxWidth(.8f).height(76.dp).background(tint, shape))
    }
}
