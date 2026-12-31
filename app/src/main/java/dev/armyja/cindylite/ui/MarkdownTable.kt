package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

internal val LocalTablePreview = staticCompositionLocalOf { false }
private const val PreviewRows = 6
private const val InlineRows = 12
private const val GridColumnLimit = 64

@Composable
internal fun MarkdownTable(
    headers: List<String>, rows: List<List<String>>, alignments: List<TextAlign>
) {
    if (headers.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    // Keep both choices stable while the answer streams in more rows.
    var expanded by rememberSaveable(headers) { mutableStateOf(false) }
    var fullScreen by rememberSaveable(headers) { mutableStateOf(false) }
    val horizontal = rememberScrollState()
    val canExpand = rows.size > PreviewRows
    // Extremely wide tables can exceed Android's layout dimension limits.
    val cardsOnly = headers.size >= GridColumnLimit
    val previewHeaders = if (cardsOnly) headers.take(6) else headers
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp), color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.TableChart, null, Modifier.size(18.dp), tint = colors.primary)
                IconButton(onClick = { fullScreen = true }, modifier = Modifier.size(38.dp)) {
                    Icon(Icons.Rounded.OpenInFull, tr(R.string.chat_table_fullscreen), Modifier.size(18.dp), tint = colors.primary)
                }
            }
            CompositionLocalProvider(LocalTablePreview provides !expanded) {
                if (expanded && rows.size > InlineRows) {
                    // The chat is itself a vertical lazy list. Only nest a list with a finite viewport.
                    val maxHeight = (LocalConfiguration.current.screenHeightDp * .56f).dp.coerceIn(340.dp, 500.dp)
                    TableGrid(previewHeaders, rows, alignments, horizontal, rememberLazyListState(),
                        Modifier.heightIn(max = maxHeight))
                } else {
                    TableGrid(previewHeaders, if (expanded) rows else rows.take(PreviewRows), alignments, horizontal)
                }
            }
            if (canExpand) {
                HorizontalDivider(color = colors.outlineVariant)
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
                        .heightIn(min = 36.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(if (expanded) tr(R.string.chat_collapse) else tr(R.string.chat_expand), color = colors.primary,
                        style = MaterialTheme.typography.labelMedium)
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        null, Modifier.size(17.dp), tint = colors.primary)
                }
            }
        }
    }
    if (fullScreen) {
        TableDialog(headers, rows, alignments, cardsOnly) { fullScreen = false }
    }
}

@Composable
private fun TableDialog(
    headers: List<String>, rows: List<List<String>>, alignments: List<TextAlign>,
    cardsOnly: Boolean, close: () -> Unit
) {
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val colors = MaterialTheme.colorScheme
        val vertical = rememberLazyListState()
        val horizontal = rememberScrollState()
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
                    TableGrid(headers, rows, alignments, horizontal, vertical,
                        Modifier.weight(1f).background(colors.surface))
                }
            }
        }
    }
}

@Composable
private fun TableGrid(
    headers: List<String>, rows: List<List<String>>, alignments: List<TextAlign>,
    horizontal: ScrollState, vertical: LazyListState? = null, modifier: Modifier = Modifier
) {
    // Sample only the preview, so long tables do not need a full text measurement pass.
    val sample = rows.take(PreviewRows)
    val widths = remember(headers, sample) {
        fun estimate(value: String) = value.take(30).sumOf { if (it.code < 128) 8.0 else 14.0 }.toFloat()
        headers.mapIndexed { column, label ->
            var width = estimate(label)
            for (row in sample) {
                width = maxOf(width, estimate(row.getOrNull(column).orEmpty()))
            }
            (width + 26f).coerceIn(88f, 222f)
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val natural = widths.sum().dp
        val width = if (headers.size <= 2 || natural < maxWidth * 1.12f) maxWidth else natural
        // One horizontal viewport wraps the fixed header and every body row.
        Column(Modifier.horizontalScroll(horizontal).width(width)) {
            TableLine(headers, widths, alignments, header = true)
            if (vertical == null) {
                rows.forEach { TableLine(it, widths, alignments, header = false) }
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = vertical) {
                    items(rows.size) { TableLine(rows[it], widths, alignments, header = false) }
                }
            }
        }
    }
}

@Composable
private fun TableLine(
    values: List<String>, widths: List<Float>, alignments: List<TextAlign>, header: Boolean
) {
    val colors = MaterialTheme.colorScheme
    val divider = colors.outlineVariant
    HorizontalDivider(color = divider)
    Row(
        Modifier.fillMaxWidth().background(if (header) colors.surfaceContainerHigh else colors.surface)
            .drawBehind {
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
