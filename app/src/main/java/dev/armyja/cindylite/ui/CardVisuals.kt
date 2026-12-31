package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import org.json.JSONObject
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10

// Rich table cells are literal values. Never interpret links, task references or actions.
internal val LocalCardPlainText = staticCompositionLocalOf { false }

internal class CardGrid(
    val headers: List<String>, val rows: List<List<String>>, val alignments: List<TextAlign>
)

private val blockedKeys = setOf("__proto__", "prototype", "constructor")
private fun JSONObject.title() = (opt("label") as? String)?.trim()?.takeIf { it.isNotEmpty() }

internal fun readCardTable(props: JSONObject): CardGrid? {
    if (!props.isNull("bind") || props.opt("editable") == true) return null
    val columns = props.optJSONArray("columns") ?: return null
    val raw = props.optJSONArray("rows") ?: return null
    if (columns.length() !in 1..20 || raw.length() > 200) return null
    val keys = linkedMapOf<String, String>()
    for (i in 0 until columns.length()) {
        val column = columns.optJSONObject(i) ?: return null
        val key = column.opt("key") as? String ?: return null
        if (key.isBlank() || key.length > 80 || '.' in key || key in blockedKeys || key in keys ||
            !column.isNull("input") || !column.isNull("value")) return null
        val label = column.title() ?: key
        if (label.length > 256) return null
        keys[key] = label
    }
    var remaining = 128_000
    val numeric = BooleanArray(keys.size)
    val textual = BooleanArray(keys.size)
    val rows = List(raw.length()) { index ->
        val row = raw.optJSONObject(index) ?: return null
        keys.keys.mapIndexed { column, key ->
            val text = when (val value = row.opt(key)) {
                null, JSONObject.NULL -> ""
                is Number -> {
                    if (!value.toDouble().isFinite()) return null
                    numeric[column] = true
                    value.toString()
                }
                is String, is Boolean -> value.toString().also { if (it.isNotBlank()) textual[column] = true }
                else -> return null
            }
            remaining -= text.length
            if (text.length > 4096 || remaining < 0) return null
            text
        }
    }
    val alignments = List(keys.size) { if (numeric[it] && !textual[it]) TextAlign.End else TextAlign.Start }
    return CardGrid(keys.values.toList(), rows, alignments)
}

@Composable
internal fun drawCardTable(props: JSONObject): Boolean {
    val data = remember(props) { readCardTable(props) } ?: return false
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        props.title()?.let {
            Text(it.take(512), style = MaterialTheme.typography.titleSmall, maxLines = 3,
                overflow = TextOverflow.Ellipsis)
        }
        CompositionLocalProvider(LocalCardPlainText provides true) {
            MarkdownTable(data.headers, data.rows, data.alignments)
        }
    }
    return true
}

internal data class PlotSample(val label: String, val value: Double)
internal class CardPlot(
    val points: List<PlotSample>, val line: Boolean, val low: Double, val high: Double,
    val height: Int, val digits: Int?, val labels: Boolean, val values: Boolean?
) {
    /** Distance from the top edge. Clamp the drawing only, never the displayed number. */
    fun position(value: Double) = ((high - value.coerceIn(low, high)) / (high - low)).toFloat()
}

internal fun readCardChart(props: JSONObject): CardPlot? {
    val raw = props.optJSONArray("data") ?: return null
    if (raw.length() !in 1..100) return null
    val line = when (props.opt("variant")) {
        "line" -> true
        null, "bar" -> false
        else -> return null
    }
    val points = List(raw.length()) { i ->
        val item = raw.optJSONObject(i) ?: return null
        val value = (item.opt("value") as? Number)?.toDouble()?.takeIf(Double::isFinite) ?: return null
        val label = item.title().orEmpty()
        if (label.length > 512) return null
        PlotSample(label, value)
    }
    var min = points.minOf { it.value }
    var max = points.maxOf { it.value }
    if (props.opt("includeZero") == true || (!line && props.opt("includeZero") != false)) {
        min = minOf(0.0, min)
        max = maxOf(0.0, max)
    }
    val pad = if (max > min) (max - min) * .1 else (abs(max) * .05).takeIf { it > 0 } ?: 1.0
    val low = (props.opt("yMin") as? Number)?.toDouble() ?: if (!line && min == 0.0 && max > 0) 0.0 else min - pad
    val high = (props.opt("yMax") as? Number)?.toDouble() ?: if (!line && max == 0.0 && min < 0) 0.0 else max + pad
    if (high <= low || !(high - low).isFinite()) return null
    return CardPlot(points, line, low, high, props.optInt("height", 220).coerceIn(144, 380),
        (props.opt("decimals") as? Number)?.toInt()?.coerceIn(0, 12),
        props.opt("showLabels") != false, props.opt("showValues") as? Boolean)
}

private class PlotNumbers(private val locale: Locale, plot: CardPlot) {
    private val tickDigits = ceil(-log10((plot.high - plot.low) / 3)).toInt().coerceIn(0, 11) + 1
    private fun formatter(places: Int) = NumberFormat.getNumberInstance(locale).apply {
        maximumFractionDigits = places
    }
    private val axis = formatter(plot.digits ?: tickDigits)
    private val labels = formatter(plot.digits ?: 12)
    private val scientific = DecimalFormat("0.##E0", DecimalFormatSymbols.getInstance(locale))
    fun axis(value: Double): String {
        val text = axis.format(value)
        return if (text.length <= 10 && (value == 0.0 || abs(value) >= 1e-10)) text else scientific.format(value)
    }
    fun value(value: Double): String {
        val text = labels.format(value)
        return if (text.length > 32 || value != 0.0 && abs(value) < 1e-12) value.toString() else text
    }
}

@Composable
internal fun drawCardChart(props: JSONObject): Boolean {
    val chart = remember(props) { readCardChart(props) } ?: return false
    val language = uiLanguageTag()
    val formatter = remember(chart, language) { PlotNumbers(Locale.forLanguageTag(language), chart) }
    val labels = remember(chart, formatter) { chart.points.map { formatter.value(it.value) } }
    val ticks = remember(chart, formatter) {
        List(4) { index -> formatter.axis(chart.high - (chart.high - chart.low) * (index / 3.0)) }
    }
    var selectedIndex by remember(chart.points) { mutableIntStateOf(-1) }
    val selected = chart.points.getOrNull(selectedIndex)
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(15.dp), color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(props.title()?.take(512) ?: tr(if (chart.line) R.string.card_visual_line else R.string.card_visual_bar),
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth()) {
                val height = (chart.height - 76).dp
                val axisWidth = (ticks.maxOf { it.length } * 7 + 8).coerceIn(28, 78).dp
                Column(Modifier.width(axisWidth).padding(end = 6.dp, top = 11.dp).height(height + 18.dp),
                    horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.SpaceBetween) {
                    ticks.forEach { label ->
                        Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                BoxWithConstraints(Modifier.weight(1f)) {
                    val minimum = if (chart.values == true)
                        (labels.maxOf { it.length } * 7 + 12).coerceIn(52, 116).dp else 52.dp
                    val slot = maxOf(minimum, maxWidth / chart.points.size)
                    val show = chart.values ?: (labels.maxOf { it.length } * 7 + 12 <= slot.value)
                    LazyRow(Modifier.fillMaxWidth()) {
                        itemsIndexed(chart.points) { index, point ->
                            val active = index == selectedIndex
                            val name = point.label.ifBlank { tr(R.string.card_visual_index, index + 1) }
                            val description = tr(R.string.card_visual_point, name, labels[index])
                            val toggle = { selectedIndex = if (active) -1 else index }
                            Column(Modifier.width(slot).clip(RoundedCornerShape(8.dp))
                                .then(if (active) Modifier.background(colors.primary.copy(alpha = .09f)) else Modifier)
                                .selectable(active, role = Role.Button, onClick = toggle)
                                .clearAndSetSemantics {
                                    contentDescription = description
                                    role = Role.Button
                                    this.selected = active
                                    onClick { toggle(); true }
                                }, horizontalAlignment = Alignment.CenterHorizontally) {
                                PlotColumn(chart, index, active, height, labels[index].takeIf { show })
                                if (chart.labels) Text(name, Modifier.padding(horizontal = 3.dp),
                                    color = if (active) colors.primary else colors.onSurfaceVariant, maxLines = 2,
                                    textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            val detail = if (selected == null) tr(R.string.card_visual_hint) else {
                val name = selected.label.ifBlank { tr(R.string.card_visual_index, selectedIndex + 1) }
                tr(R.string.card_visual_point, name, labels[selectedIndex])
            }
            Text(detail, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (selected == null) colors.onSurfaceVariant else colors.primary,
                style = MaterialTheme.typography.labelMedium)
        }
    }
    return true
}

/** Draw only the visible cells. Neighbouring half-segments meet at their common edge. */
@Composable
private fun PlotColumn(chart: CardPlot, index: Int, active: Boolean, height: Dp, label: String?) {
    val colors = MaterialTheme.colorScheme
    val point = chart.points[index]
    val fraction = chart.position(point.value)
    val color = if (active) colors.secondary else colors.primary
    Box(Modifier.fillMaxWidth().height(height + 40.dp).drawBehind {
        val top = 20.dp.toPx()
        val space = height.toPx()
        val x = size.width / 2
        val y = top + fraction * space
        val zero = top + chart.position(0.0) * space
        repeat(4) {
            val grid = top + space * it / 3f
            drawLine(colors.outlineVariant, Offset(0f, grid), Offset(size.width, grid), 1.dp.toPx())
        }
        if (chart.low <= 0.0 && chart.high >= 0.0) {
            drawLine(colors.outline, Offset(0f, zero), Offset(size.width, zero), 1.dp.toPx())
        }
        if (chart.line) {
            for (step in listOf(-1, 1)) {
                val neighbour = chart.points.getOrNull(index + step) ?: continue
                val mid = top + (chart.position(neighbour.value) + fraction) * space / 2
                drawLine(colors.primary, Offset(x, y), Offset(if (step < 0) 0f else size.width, mid),
                    2.dp.toPx(), cap = StrokeCap.Round)
            }
            drawCircle(colors.surface, (if (active) 7 else 5).dp.toPx(), Offset(x, y))
            drawCircle(color, (if (active) 5 else 3).dp.toPx(), Offset(x, y))
        } else {
            val width = minOf(36.dp.toPx(), size.width * .54f)
            val h = abs(zero - y).coerceAtLeast(1.dp.toPx())
            val radius = minOf(6.dp.toPx(), h / 2)
            drawRoundRect(color, Offset(x - width / 2, minOf(y, zero)), Size(width, h),
                CornerRadius(radius, radius))
        }
    }) {
        if (label != null) Text(label, Modifier.align(Alignment.TopCenter)
            .offset(y = height * fraction + if (point.value >= 0) (-2).dp else 24.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
            color = if (active) colors.secondary else colors.onSurface)
    }
}
