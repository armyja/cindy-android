package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Neighbouring messages contribute half a gap each. Prebuild the four cases
 * so long messages split across lazy items never grow seams while streaming. */
private val halfGap = 3.dp
internal val messageEdges = Modifier.padding(vertical = halfGap)
private val messageStart = Modifier.padding(top = halfGap)
private val messageEnd = Modifier.padding(bottom = halfGap)

internal fun Modifier.timelineSpacing(part: Part): Modifier = then(when {
    // These are children of an expanded work group, including its paging sentinel.
    part.role == "tool" || part.role == "more" || part.workGroup != null -> Modifier
    part.first && part.last -> messageEdges
    part.first -> messageStart
    part.last -> messageEnd
    else -> Modifier
})
