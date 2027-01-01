package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    val low = if (!props.isNull("yMin")) (props.opt("yMin") as? Number)?.toDouble() ?: return null
        else if (!line && min == 0.0 && max > 0) 0.0 else min - pad
    val high = if (!props.isNull("yMax")) (props.opt("yMax") as? Number)?.toDouble() ?: return null
        else if (!line && max == 0.0 && min < 0) 0.0 else max + pad
    if (high <= low || !(high - low).isFinite()) return null
    return CardPlot(points, line, low, high, props.optInt("height", 220).coerceIn(144, 380),
        (props.opt("decimals") as? Number)?.toInt()?.coerceIn(0, 12),
        props.opt("showLabels") != false, props.opt("showValues") as? Boolean)
}

internal class PlotNumbers(locale: Locale, plot: CardPlot) {
    val labels: List<String>
    val ticks: List<String>

    init {
        // Only the formatted strings survive composition. Most charts never need scientific notation.
        val format = NumberFormat.getNumberInstance(locale)
        format.maximumFractionDigits = plot.digits ?: 12
        labels = plot.points.map { (_, value) ->
            val text = format.format(value)
            if (text.length > 32 || value != 0.0 && abs(value) < 1e-12) value.toString() else text
        }
        val span = plot.high - plot.low
        val tickDigits = ceil(-log10(span / 3)).toInt().coerceIn(0, 11) + 1
        // A rounded data label must not turn all four ticks into the same number.
        format.maximumFractionDigits = maxOf(plot.digits ?: 0, tickDigits)
        var scientific: DecimalFormat? = null
        ticks = List(4) { index ->
            val value = if (index == 3) plot.low else plot.high - span * (index / 3.0)
            val text = format.format(value)
            if (text.length <= 10 && (value == 0.0 || abs(value) >= 1e-10)) text
            else {
                val fallback = scientific ?: DecimalFormat("0.##E0", DecimalFormatSymbols.getInstance(locale))
                    .also { scientific = it }
                fallback.format(value)
            }
        }
    }
}

private const val SmallPlotLimit = 10

/** Fill the viewport exactly, growing horizontally only when the touch targets no longer fit. */
internal fun plotSlotWidths(count: Int, viewport: Int, minimum: Int): IntArray {
    require(count in 1..SmallPlotLimit && viewport >= 0 && minimum > 0)
    val width = maxOf(viewport, count * minimum)
    return IntArray(count) { width / count + if (it < width % count) 1 else 0 }
}

@Composable
internal fun drawCardChart(props: JSONObject): Boolean {
    val chart = remember(props) { readCardChart(props) } ?: return false
    val language = uiLanguageTag()
    val numbers = remember(chart, language) { PlotNumbers(Locale.forLanguageTag(language), chart) }
    val ticks = numbers.ticks
    val labels = numbers.labels
    var selectedIndex by remember(chart.points) { mutableIntStateOf(-1) }
    val selected = chart.points.getOrNull(selectedIndex)
    val toggle: (Int) -> Unit = { index -> selectedIndex = if (index == selectedIndex) -1 else index }
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(15.dp), color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(props.title()?.take(512) ?: tr(if (chart.line) R.string.card_visual_line else R.string.card_visual_bar),
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth()) {
                val density = LocalDensity.current
                val digit = with(density) { 7.sp.toDp() }
                val labelHeight = with(density) { 16.sp.toDp() }
                val height = maxOf((chart.height - 76).dp, (labelHeight + 2.dp) * 3)
                val gutter = maxOf(20.dp, labelHeight + 4.dp)
                val axisWidth = (digit * ticks.maxOf { it.length } + 8.dp).coerceIn(28.dp, 86.dp)
                Column(Modifier.width(axisWidth).padding(end = 6.dp, top = gutter - labelHeight / 2)
                    .height(height + labelHeight),
                    horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.SpaceBetween) {
                    ticks.forEach { label ->
                        Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                val preferred = digit * labels.maxOf { it.length } + 12.dp
                val minimum = if (chart.values == true) preferred.coerceIn(52.dp, 116.dp) else 52.dp
                val autoHide = if (chart.values == null && preferred > minimum) preferred else 0.dp
                if (chart.points.size <= SmallPlotLimit) {
                    // A small plot is a direct child of the chat row. Neither its viewport nor
                    // the individual samples need subcomposition during lazy-list measurement.
                    Layout(
                        modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        content = {
                            chart.points.indices.forEach { index ->
                                PlotCell(chart, index, index == selectedIndex, height, gutter, labels[index],
                                    autoHide, toggle)
                            }
                        }
                    ) { cells, constraints ->
                        val widths = plotSlotWidths(cells.size, constraints.minWidth, minimum.roundToPx())
                        val columns = cells.mapIndexed { i, cell ->
                            cell.measure(constraints.copy(minWidth = widths[i], maxWidth = widths[i]))
                        }
                        layout(widths.sum(), columns.maxOf { it.height }) {
                            var x = 0
                            for (column in columns) {
                                column.placeRelative(x, 0)
                                x += column.width
                            }
                        }
                    }
                } else {
                    BoxWithConstraints(Modifier.weight(1f)) {
                        val slot = maxOf(minimum, maxWidth / chart.points.size)
                        LazyRow(Modifier.fillMaxWidth()) {
                            itemsIndexed(chart.points) { index, _ ->
                                PlotCell(chart, index, index == selectedIndex, height, gutter, labels[index],
                                    autoHide, toggle, Modifier.width(slot))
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

@Composable
private fun PlotCell(
    chart: CardPlot, index: Int, active: Boolean, height: Dp, gutter: Dp, value: String,
    autoHide: Dp, onSelect: (Int) -> Unit, modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val name = chart.points[index].label.ifBlank { tr(R.string.card_visual_index, index + 1) }
    val description = tr(R.string.card_visual_point, name, value)
    val toggle = { onSelect(index) }
    Column(modifier.clip(RoundedCornerShape(8.dp))
        .then(if (active) Modifier.background(colors.primary.copy(alpha = .09f)) else Modifier)
        .selectable(active, role = Role.Button, onClick = toggle)
        .clearAndSetSemantics {
            contentDescription = description
            role = Role.Button
            selected = active
            onClick { toggle(); true }
        }, horizontalAlignment = Alignment.CenterHorizontally) {
        PlotColumn(chart, index, active, height, gutter, value.takeUnless { chart.values == false }, autoHide)
        if (chart.labels) Text(name, Modifier.padding(horizontal = 3.dp),
            color = if (active) colors.primary else colors.onSurfaceVariant, maxLines = 2,
            textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall,
            overflow = TextOverflow.Ellipsis)
    }
}

/** Draw only the visible cells. Neighbouring half-segments meet at their common edge. */
@Composable
private fun PlotColumn(
    chart: CardPlot, index: Int, active: Boolean, height: Dp, gutter: Dp, label: String?, autoHide: Dp
) {
    val colors = MaterialTheme.colorScheme
    val point = chart.points[index]
    val fraction = chart.position(point.value)
    val color = if (active) colors.secondary else colors.primary
    Box(Modifier.fillMaxWidth().height(height + gutter * 2).drawBehind {
        val top = gutter.toPx()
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
            for (step in -1..1 step 2) {
                val neighbour = chart.points.getOrNull(index + step) ?: continue
                val mid = top + (chart.position(neighbour.value) + fraction) * space / 2
                val left = (step < 0) == (layoutDirection == LayoutDirection.Ltr)
                drawLine(colors.primary, Offset(x, y), Offset(if (left) 0f else size.width, mid),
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
            .offset(y = height * fraction + if (point.value >= 0) 0.dp else gutter + 4.dp)
            .then(if (autoHide == 0.dp) Modifier else Modifier.layout { measurable, constraints ->
                if (constraints.maxWidth < autoHide.roundToPx()) layout(0, 0) {}
                else {
                    val child = measurable.measure(constraints)
                    layout(child.width, child.height) { child.placeRelative(0, 0) }
                }
            }),
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
            color = if (active) colors.secondary else colors.onSurface)
    }
}
