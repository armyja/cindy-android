package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

private const val WidthSampleRows = 6
private const val InlineRows = 24
private const val GridColumnLimit = 64
private val singleColumn = listOf(1f)

@Composable
internal fun MarkdownTable(
    headers: List<String>, rows: List<List<String>>, alignments: List<TextAlign>
) {
    if (headers.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    var fullScreen by rememberSaveable(headers) { mutableStateOf(false) }
    val horizontal = if (headers.size > 2) rememberScrollState() else null
    // Extremely wide tables can exceed Android's layout dimension limits.
    val cardsOnly = headers.size >= GridColumnLimit
    val inlineHeaders = if (cardsOnly) headers.take(6) else headers
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp), color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Column {
            val header = Modifier.openTableOnTap { fullScreen = true }
            if (rows.size <= InlineRows) {
                TableGrid(inlineHeaders, rows, alignments, horizontal, headerModifier = header)
            } else {
                // Only long tables need a bounded lazy viewport inside the scrollable chat.
                val height = LocalWindowInfo.current.containerSize.height
                val maxHeight = with(LocalDensity.current) { (height.toDp() * .85f).coerceIn(360.dp, 900.dp) }
                TableGrid(inlineHeaders, rows, alignments, horizontal, Modifier.heightIn(max = maxHeight),
                    vertical = rememberLazyListState(), headerModifier = header)
            }
        }
    }
    if (fullScreen) {
        TableDialog(headers, rows, alignments, cardsOnly) { fullScreen = false }
    }
}

// Leave the down event to selectable text and links. A drag, long press or consumed
// gesture must never replace a selection or horizontal scroll with a dialog.
private fun Modifier.openTableOnTap(open: () -> Unit) = semantics(mergeDescendants = true) {
    role = Role.Button
    onClick(tr(R.string.chat_table_fullscreen)) { open(); true }
}.pointerInput(open) {
    awaitEachGesture {
        val down = awaitFirstDown()
        val up = waitForUpOrCancellation() ?: return@awaitEachGesture
        if (up.id == down.id && up.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis &&
            (up.position - down.position).getDistance() <= viewConfiguration.touchSlop) {
            up.consume()
            open()
        }
    }
}

@Composable
private fun TableDialog(
    headers: List<String>, rows: List<List<String>>, alignments: List<TextAlign>,
    cardsOnly: Boolean, close: () -> Unit
) {
    LiteDialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val colors = MaterialTheme.colorScheme
        val vertical = rememberLazyListState()
        val horizontal = if (!cardsOnly && headers.size > 2) rememberScrollState() else null
        var cards by rememberSaveable(cardsOnly) { mutableStateOf(cardsOnly) }
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Column(Modifier.safeDrawingPadding()) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = close) { Icon(Icons.Rounded.Close, tr(R.string.chat_table_close)) }
                    Spacer(Modifier.weight(1f))
                    if (!cardsOnly) {
                        Row(
                            Modifier.clip(RoundedCornerShape(14.dp)).background(colors.surfaceVariant)
                                .padding(3.dp).selectableGroup()
                        ) {
                            listOf(tr(R.string.chat_table_grid), tr(R.string.chat_table_rows)).forEachIndexed { index, title ->
                                val selected = cards == (index == 1)
                                Box(
                                    Modifier.clip(RoundedCornerShape(11.dp))
                                        .then(if (selected) Modifier.background(colors.surface) else Modifier)
                                        .selectable(selected, role = Role.Tab) {
                                            if (!selected) {
                                                vertical.requestScrollToItem(vertical.firstVisibleItemIndex)
                                                cards = index == 1
                                            }
                                        }
                                        .heightIn(min = 38.dp).padding(horizontal = 16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(title, style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                if (cards) {
                    TableCards(headers, rows, vertical, Modifier.weight(1f))
                } else {
                    TableGrid(headers, rows, alignments, horizontal,
                        Modifier.weight(1f).background(colors.surface), vertical = vertical)
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.TableGrid(
    headers: List<String>, rows: List<List<String>>, alignments: List<TextAlign>,
    horizontal: ScrollState?, modifier: Modifier = Modifier, vertical: LazyListState? = null,
    headerModifier: Modifier = Modifier
) {
    // Sample only for column widths. Every row is available in the grid.
    val sample = if (rows.size <= WidthSampleRows) rows else rows.take(WidthSampleRows)
    val widths = if (headers.size == 1) singleColumn else remember(headers, sample) {
        fun estimate(value: String) = value.take(30).sumOf { if (it.code < 128) 8.0 else 14.0 }.toFloat()
        headers.mapIndexed { column, label ->
            var width = estimate(label)
            for (row in sample) {
                width = maxOf(width, estimate(row.getOrNull(column).orEmpty()))
            }
            (width + 26f).coerceIn(88f, 222f)
        }
    }
    // The parser receives a fresh string on every delta. Keep equivalent lists stable
    // so Compose can skip the cells of rows that were already displayed.
    val labels = remember(headers) { headers }
    val alignment = remember(alignments) { alignments }
    val content: @Composable ColumnScope.() -> Unit = {
        TableLine(labels, widths, alignment, header = true, modifier = headerModifier)
        if (vertical == null) {
            rows.forEach { row -> TableLine(remember(row) { row }, widths, alignment, header = false) }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = vertical) {
                items(rows.size) {
                    val row = rows[it]
                    TableLine(remember(row) { row }, widths, alignment, header = false)
                }
            }
        }
    }
    // One or two columns always fit. Inline rows can use the table's existing Column.
    when {
        horizontal == null && vertical == null -> content()
        horizontal == null -> Column(modifier.fillMaxWidth(), content = content)
        else -> BoxWithConstraints(modifier.fillMaxWidth()) {
            val natural = widths.sum().dp
            val viewport = if (natural < maxWidth * 1.12f) Modifier.fillMaxWidth()
                else Modifier.horizontalScroll(horizontal).width(natural)
            Column(viewport, content = content)
        }
    }
}

@Composable
private fun TableLine(
    values: List<String>, widths: List<Float>, alignments: List<TextAlign>, header: Boolean, modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val divider = colors.outlineVariant
    HorizontalDivider(color = divider)
    val line = modifier.fillMaxWidth().background(if (header) colors.surfaceContainerHigh else colors.surface)
    if (widths.size == 1) {
        Box(line.padding(11.dp, 9.dp)) {
            CellMarkdown(values.firstOrNull().orEmpty(), alignments.firstOrNull() ?: TextAlign.Start, header)
        }
        return
    }
    Row(
        line.drawBehind {
            val unit = size.width / widths.sum()
            var edge = 0f
            for (i in 0 until widths.lastIndex) {
                edge += widths[i] * unit
                val x = if (layoutDirection == LayoutDirection.Rtl) size.width - edge else edge
                drawLine(divider, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
            }
        }
    ) {
        widths.forEachIndexed { index, width ->
            val align = alignments.getOrNull(index) ?: TextAlign.Start
            val anchor = when (align) {
                TextAlign.Center -> Alignment.TopCenter
                TextAlign.Right, TextAlign.End -> Alignment.TopEnd
                else -> Alignment.TopStart
            }
            Box(Modifier.weight(width).padding(11.dp, 9.dp), contentAlignment = anchor) {
                CellMarkdown(values.getOrNull(index).orEmpty(), align, header)
            }
        }
    }
}

@Composable
private fun TableCards(
    headers: List<String>, rows: List<List<String>>, vertical: LazyListState, modifier: Modifier
) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(
        modifier.fillMaxWidth(), state = vertical, contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(rows.size) { index ->
            val values = rows[index]
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = colors.surface) {
                Column(Modifier.padding(16.dp)) {
                    Text(tr(R.string.chat_table_row, index + 1), color = colors.primary,
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    headers.forEachIndexed { column, field ->
                        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = colors.outlineVariant)
                        CellMarkdown(field.ifBlank { tr(R.string.chat_table_column, column + 1) }, TextAlign.Start, true)
                        Spacer(Modifier.height(4.dp))
                        CellMarkdown(values.getOrNull(column).orEmpty().ifBlank { "—" }, TextAlign.Start, false)
                    }
                }
            }
        }
    }
}
