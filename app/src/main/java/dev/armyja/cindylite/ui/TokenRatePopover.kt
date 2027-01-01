package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.TurnRateStats
import dev.armyja.cindylite.tr
import java.util.Locale

internal enum class RatePopoverMode { CLOSED, PINNED, HELD }

internal fun ratePopoverTapped(mode: RatePopoverMode): RatePopoverMode =
    if (mode == RatePopoverMode.CLOSED) RatePopoverMode.PINNED else RatePopoverMode.CLOSED

internal fun ratePopoverHeld(): RatePopoverMode = RatePopoverMode.HELD

internal fun ratePopoverReleased(mode: RatePopoverMode): RatePopoverMode =
    if (mode == RatePopoverMode.HELD) RatePopoverMode.CLOSED else mode

internal fun formatTokenRate(rate: Double?): String {
    if (rate == null || !rate.isFinite() || rate < 0.0) return "—"
    if (rate == 0.0) return "0"
    return when {
        rate < 0.1 -> "<0.1"
        rate >= 100.0 -> String.format(Locale.US, "%.0f", rate)
        else -> String.format(Locale.US, "%.1f", rate).removeSuffix(".0")
    }
}

internal fun formatTokenCount(tokens: Long?): String {
    if (tokens == null || tokens < 0L) return "—"
    return if (tokens >= 1000L) String.format(Locale.US, "%.1fk", tokens / 1000.0)
    else tokens.toString()
}

internal fun formatThinkingPercent(percent: Int?): String? =
    percent?.takeIf { it in 0..100 }?.let { "$it%" }

internal fun formatRateWithUnit(rate: Double?, unit: String, none: String = "—"): String {
    val value = rate?.takeIf { it.isFinite() && it >= 0.0 } ?: return none
    return "${formatTokenRate(value)} $unit"
}

internal data class RateChartPoint(val x: Float, val y: Float)

internal fun rateChartPoints(
    samples: List<Double>,
    width: Float = 120f,
    height: Float = 48f
): List<RateChartPoint> {
    val valid = samples.filter { it.isFinite() && it >= 0.0 }
    if (valid.isEmpty()) return emptyList()
    val left = 4f
    val right = (width - 8f).coerceAtLeast(left)
    val baseline = (height - 4f).coerceAtLeast(0f)
    val top = 8f.coerceAtMost(baseline)
    val spanY = baseline - top
    val ceiling = maxOf(1.0, valid.maxOrNull() ?: 1.0)
    return valid.mapIndexed { index, rate ->
        val x = if (valid.size == 1) right else left + (right - left) * index / (valid.size - 1).toFloat()
        val y = baseline - (rate / ceiling).toFloat() * spanY
        RateChartPoint(x, y)
    }
}

internal data class RatePopoverPosition(val x: Int, val y: Int)

internal fun ratePopoverPosition(
    anchorLeft: Int,
    anchorTop: Int,
    anchorRight: Int,
    anchorBottom: Int,
    popupWidth: Int,
    popupHeight: Int,
    windowWidth: Int,
    windowHeight: Int,
    margin: Int,
    gap: Int
): RatePopoverPosition {
    val minX = margin.coerceAtLeast(0)
    val maxX = maxOf(minX, windowWidth - minX - popupWidth.coerceAtLeast(1))
    val x = (anchorRight - popupWidth.coerceAtLeast(1)).coerceIn(minX, maxX)
    val minY = margin.coerceAtLeast(0)
    val maxY = maxOf(minY, windowHeight - minY - popupHeight.coerceAtLeast(1))
    val preferredAbove = anchorTop - popupHeight.coerceAtLeast(1) - gap.coerceAtLeast(0)
    val y = preferredAbove.coerceIn(minY, maxY)
    return RatePopoverPosition(x, y)
}

internal fun rateMetrics(stats: TurnRateStats, unit: String, tokens: String): List<Pair<Int, String>> = buildList {
    stats.average?.takeIf { it.isFinite() && it >= 0.0 }?.let {
        add(R.string.turn_rate_average to formatRateWithUnit(it, unit))
    }
    stats.outputTokens?.takeIf { it >= 0L }?.let {
        add(R.string.turn_rate_output to "${formatTokenCount(it)} $tokens")
    }
    stats.peak?.takeIf { it.isFinite() && it >= 0.0 }?.let {
        add(R.string.turn_rate_peak to formatRateWithUnit(it, unit))
    }
    formatThinkingPercent(stats.thinkingPercent)?.let { add(R.string.turn_rate_thinking to it) }
}

@Composable
internal fun TokenRatePopoverCard(
    stats: TurnRateStats,
    rate: Double?,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val shownRate = (stats.latest ?: rate)?.takeIf { it.isFinite() && it >= 0.0 }
    val label = tr(if (stats.lastRequest) R.string.turn_rate_last_request else R.string.turn_rate_current)
    val value = formatTokenRate(shownRate)
    val unit = tr(R.string.turn_rate_unit)
    val metrics = rateMetrics(stats, unit, tr(R.string.turn_rate_tokens))
    val points = remember(stats.samples) { rateChartPoints(stats.samples) }
    Surface(
        modifier = modifier.semantics {
            contentDescription = tr(R.string.turn_rate_card_description, "$value $unit")
        },
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact = maxWidth < 240.dp
                if (points.size < 2) {
                    RateHeadline(label, value, unit, Modifier.fillMaxWidth())
                } else if (compact) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        RateHeadline(label, value, unit, Modifier.fillMaxWidth())
                        RateChart(points, Modifier.fillMaxWidth().height(46.dp))
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        RateHeadline(label, value, unit, Modifier.weight(1f))
                        RateChart(points, Modifier.width(116.dp).height(48.dp))
                    }
                }
            }
            for (chunk in metrics.chunked(2)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for ((key, text) in chunk) {
                        MetricCell(key, text, Modifier.weight(1f))
                    }
                    if (chunk.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun RateHeadline(label: String, value: String, unit: String, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            label,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                fontSize = 22.sp,
                lineHeight = 26.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.width(5.dp))
            Text(
                unit,
                Modifier.padding(bottom = 3.dp),
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun MetricCell(label: Int, value: String, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
            tr(label),
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            value,
            fontSize = 13.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.Medium,
            color = colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun RateChart(points: List<RateChartPoint>, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val description = tr(R.string.turn_rate_chart)
    Canvas(modifier.semantics { contentDescription = description }) {
        val sx = size.width / 120f
        val sy = size.height / 48f
        val baselineY = 44f * sy
        drawLine(
            color = colors.onSurface.copy(alpha = 0.12f),
            start = Offset(4f * sx, baselineY),
            end = Offset(112f * sx, baselineY),
            strokeWidth = 1.dp.toPx()
        )
        val line = Path()
        points.forEachIndexed { index, point ->
            val x = point.x * sx
            val y = point.y * sy
            if (index == 0) line.moveTo(x, y) else line.lineTo(x, y)
        }
        drawPath(line, color = colors.onSurface, style = Stroke(width = 1.5.dp.toPx()))
    }
}
