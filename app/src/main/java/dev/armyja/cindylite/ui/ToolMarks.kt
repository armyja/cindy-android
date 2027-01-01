package dev.armyja.cindylite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tr
import kotlin.math.roundToInt

internal enum class ToolOutcome { SUCCESS, PENDING, FAILURE }

/** The timeline needs outcomes, not another retained copy of call inputs and results. */
internal class ToolMarks(messages: List<Message>, start: Int, end: Int) {
    val closedKey = "tools/" + messages[start].id
    val size = end - start
    private val outcomes = Array(size) { index ->
        val result = messages[start + index].tool?.result
        when {
            result == null -> ToolOutcome.PENDING
            result.failed == true -> ToolOutcome.FAILURE
            else -> ToolOutcome.SUCCESS
        }
    }
    val failures = outcomes.count { it == ToolOutcome.FAILURE }
    val pending = outcomes.count { it == ToolOutcome.PENDING }

    // When even a 1px stroke + gap cannot fit per call, group only adjacent calls.
    // A single error remains visible no matter how many other calls succeeded.
    fun outcome(column: Int, columns: Int): ToolOutcome {
        if (columns == size) return outcomes[column]
        val start = (column.toLong() * size / columns).toInt()
        val end = ((column + 1L) * size / columns).toInt()
        var value = ToolOutcome.SUCCESS
        for (i in start until end) {
            value = maxOf(value, outcomes[i])
            if (value == ToolOutcome.FAILURE) break
        }
        return value
    }
}

@Composable
internal fun ToolMarksBar(marks: ToolMarks?, active: Boolean, modifier: Modifier, count: Int = marks?.size ?: 0) {
    if (count < 1) return
    val colors = MaterialTheme.colorScheme
    val light = colors.background.luminance() > .5f
    val success = colors.onSurfaceVariant
    val failed = if (light) Color(0xFFC62828) else Color(0xFFFF7272)
    val pending = colors.outline
    val description = if (marks == null) tr(R.string.history_work_count, count)
    else tr(if (active) R.string.tool_marks_running else R.string.tool_marks_result,
        marks.size, marks.size - marks.pending - marks.failures, marks.failures, marks.pending)
    Canvas(modifier.height(14.dp).semantics { stateDescription = description }) {
        val columns = minOf(count, (size.width.toInt() / 2).coerceAtLeast(1))
        val pitch = minOf(4.dp.toPx(), size.width / columns)
        val width = minOf(2.dp.toPx(), pitch / 2).roundToInt().coerceAtLeast(1).toFloat()
        val half = 5.dp.toPx()
        for (column in 0 until columns) {
            val outcome = marks?.outcome(column, columns)
            val color = when (outcome) {
                ToolOutcome.SUCCESS -> success
                ToolOutcome.FAILURE -> failed
                ToolOutcome.PENDING, null -> pending
            }
            // Keep the same pixel bounds for all outcomes, even in dense runs.
            val x = ((column + .5f) * pitch - width / 2).roundToInt() + width / 2
            drawLine(color, Offset(x, center.y - half), Offset(x, center.y + half), strokeWidth = width)
        }
    }
}
