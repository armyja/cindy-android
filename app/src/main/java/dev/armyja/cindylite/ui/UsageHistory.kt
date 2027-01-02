package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.trCount
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.sqrt

private val shortDate = DateTimeFormatter.ofPattern("M/d")
private fun LocalDate.label() = format(shortDate)
private fun countText(tokens: Long): String =
    NumberFormat.getIntegerInstance(Locale.forLanguageTag(uiLanguageTag())).format(tokens)

@Composable
internal fun UsageHistoryEntry(snapshots: List<UsageSnapshot>, onClick: () -> Unit) {
    val days = remember(snapshots) { combinedUsageHistory(snapshots)?.range(7).orEmpty() }
    if (snapshots.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    HorizontalDivider(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), color = colors.outlineVariant)
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
        .padding(start = 14.dp, end = 10.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(tr(R.string.usage_history_title), style = MaterialTheme.typography.titleSmall)
            if (days.isNotEmpty()) {
                Text(trCount(R.plurals.usage_history_recent, days.size, countText(days.sumOf { it.tokens })),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        val max = days.maxOfOrNull { it.tokens }?.coerceAtLeast(1) ?: 1L
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            days.forEach {
                Box(Modifier.width(5.dp).height((3f + 21f * it.tokens / max).dp)
                    .background(if (it.tokens > 0L) colors.primary else colors.outlineVariant, RoundedCornerShape(3.dp)))
            }
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), colors.onSurfaceVariant)
    }
}

/** The benchmark supplies snapshots only. A device read requires an explicit selection. */
@Composable
internal fun UsageHistoryPanel(
    snapshots: List<UsageSnapshot>,
    loadLong: (suspend (Computer) -> UsageHistory?)? = null
) {
    val colors = MaterialTheme.colorScheme
    val merged = remember(snapshots) { combinedUsageHistory(snapshots) }
    val devices = remember(snapshots, loadLong != null) {
        snapshots.distinctBy { it.computer.id }.filter {
            it.computer.enabled && (it.history?.scope == "local" || it.computer.online && loadLong != null)
        }
    }
    var chosen by remember { mutableStateOf<String?>(null) }
    var period by remember { mutableIntStateOf(7) }
    var menu by remember { mutableStateOf(false) }
    val selected = devices.singleOrNull { it.computer.id == chosen }
    val local = selected?.history?.takeIf { it.scope == "local" }
    val canLong = selected != null || devices.size == 1
    val needsRead = selected != null && (local == null || period == 90)
    var fetched by remember(selected) { mutableStateOf<UsageHistory?>(null) }
    var attempts by remember(selected) { mutableIntStateOf(0) }
    var loading by remember(selected) { mutableStateOf(false) }
    var failed by remember(selected) { mutableStateOf(false) }
    LaunchedEffect(selected, needsRead, attempts) {
        if (selected == null || !needsRead || fetched != null || loadLong == null) return@LaunchedEffect
        loading = true
        failed = false
        try {
            fetched = withTimeoutOrNull(15_000L) { loadLong(selected.computer) }
                ?.takeIf { it.scope == "local" && it.days.isNotEmpty() }
            failed = fetched == null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    val history = when {
        chosen == null -> merged
        needsRead -> fetched ?: local
        else -> local
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(colors.surfaceContainerHigh).clickable(enabled = devices.isNotEmpty() || chosen != null) {
                    menu = true
                }.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(selected?.computer?.name ?: tr(R.string.usage_history_summary),
                    Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                if (devices.isNotEmpty() || chosen != null) Icon(Icons.Rounded.ArrowDropDown, null)
            }
            LiteDropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(tr(R.string.usage_history_summary)) }, onClick = {
                    menu = false
                    chosen = null
                    if (period == 90) period = 30
                })
                devices.forEach { snapshot ->
                    DropdownMenuItem(text = { Text(snapshot.computer.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = { menu = false; chosen = snapshot.computer.id })
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val periods = if (canLong && (loadLong != null || (selected ?: devices.singleOrNull())
                    ?.history?.days.orEmpty().size > 30)) listOf(7, 30, 90) else listOf(7, 30)
            periods.forEach { length ->
                FilterChip(period == length, onClick = {
                    if (length == 90 && selected == null) chosen = devices.singleOrNull()?.computer?.id
                    period = length
                }, label = { Text(trCount(R.plurals.usage_history_period, length)) })
            }
        }
        if (loading) Text(tr(R.string.usage_history_reading), style = MaterialTheme.typography.bodySmall)
        if (failed && needsRead) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.usage_history_limited), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                TextButton(onClick = { attempts++ }) { Text(tr(R.string.usage_history_retry)) }
            }
        }
        if (chosen == null && merged != null) {
            Text(tr(if (merged.scope == "all") R.string.usage_history_all else R.string.usage_history_local),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (history != null && history.days.isNotEmpty()) {
            key(chosen, period) { Timeline(history, period) }
        } else if (!loading && !failed) {
            Text(tr(R.string.usage_history_empty), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Timeline(history: UsageHistory, period: Int) {
    val rows = remember(history, period) { history.range(period) }
    if (rows.isEmpty()) {
        Text(tr(R.string.usage_history_empty))
        return
    }
    val colors = MaterialTheme.colorScheme
    val end = history.end ?: rows.last().date
    val start = rows.first().date
    val values = remember(rows) { rows.associateBy { it.date } }
    val dates = remember(start, end) {
        List(ChronoUnit.DAYS.between(start, end).toInt() + 1) { start.plusDays(it.toLong()) }
    }
    var selection by remember { mutableStateOf<LocalDate?>(null) }
    val day = selection?.let(values::get)
    val selected = day?.let { listOf(it) } ?: rows
    val amount = selected.sumOf { it.tokens }
    val max = rows.maxOf { it.tokens }.coerceAtLeast(1)
    val ranking = remember(history, selected) { history.ranking(selected) }
    val toggle: (LocalDate) -> Unit = { selection = if (it == selection) null else it }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(day?.date?.toString() ?: trCount(R.plurals.usage_history_span, rows.size, start.label(), end.label()),
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Text(countText(amount), style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(tr(R.string.usage_history_unit), style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant)
        }
        if (day != null) TextButton({ selection = null }) { Text(tr(R.string.usage_history_reset)) }
    }
    DailyBars(dates, values, max, day?.date, toggle)
    Text(tr(R.string.usage_history_heatmap), style = MaterialTheme.typography.titleSmall)
    DayGrid(dates, values, max, day?.date, toggle)
    Text(tr(R.string.usage_history_hint), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    HorizontalDivider(color = colors.outlineVariant)
    ModelRanking(ranking, amount)
}

@Composable
private fun DailyBars(
    dates: List<LocalDate>, values: Map<LocalDate, UsageDay>, max: Long, chosen: LocalDate?,
    select: (LocalDate) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val count = minOf(dates.size, (maxWidth.value / 38).toInt().coerceIn(7, 14))
        val width = minOf(64.dp, maxWidth / count)
        val scroll = rememberLazyListState((dates.size - count).coerceAtLeast(0))
        LaunchedEffect(chosen, dates.last()) {
            if (chosen != null) scroll.animateScrollToItem((dates.indexOf(chosen) - count / 2).coerceAtLeast(0))
        }
        LazyRow(Modifier.fillMaxWidth(), state = scroll) {
            items(dates, key = { it.toEpochDay() }) { date ->
                val value = values[date]?.tokens
                val active = chosen == date
                val color = when {
                    active -> colors.secondary
                    value == null -> colors.outlineVariant
                    chosen != null -> colors.primary.copy(alpha = .45f)
                    else -> colors.primary
                }
                Column(Modifier.width(width).height(106.dp).clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = value != null, role = Role.Button) { select(date) }
                    .semantics { contentDescription = date.toString() + " " + (value?.let(::countText) ?: "–") },
                    verticalArrangement = Arrangement.Bottom, horizontalAlignment = Alignment.CenterHorizontally) {
                    if (value != null) {
                        val height = if (value == 0L) 2f else (76f * value / max).coerceAtLeast(4f)
                        Box(Modifier.width(18.dp).height(height.dp).background(color, RoundedCornerShape(5.dp)))
                    }
                    Text(date.label(), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelSmall,
                        color = if (active) color else colors.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun DayGrid(
    dates: List<LocalDate>, values: Map<LocalDate, UsageDay>, max: Long, chosen: LocalDate?,
    select: (LocalDate) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val locale = Locale.forLanguageTag(uiLanguageTag())
    val weekday = remember(locale) { DateTimeFormatter.ofPattern("EEE", locale) }
    val monday = dates.first().minusDays((dates.first().dayOfWeek.value - 1).toLong())
    val weeks = ChronoUnit.DAYS.between(monday, dates.last()).toInt() / 7 + 1
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(7) { col ->
                Text(monday.plusDays(col.toLong()).format(weekday), Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
                    color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
        repeat(weeks) { week ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(7) { col ->
                    val date = monday.plusDays(week * 7L + col)
                    val value = values[date]?.tokens
                    val active = date == chosen
                    val intensity = sqrt((value ?: 0).toFloat() / max)
                    val background = when {
                        active -> colors.secondary
                        value == null -> colors.surfaceContainerHigh
                        value == 0L -> colors.outlineVariant.copy(alpha = .5f)
                        else -> colors.primary.copy(alpha = .16f + .84f * intensity)
                    }
                    if (date !in dates.first()..dates.last()) Spacer(Modifier.weight(1f)) else {
                        Box(Modifier.weight(1f).height(31.dp).clip(RoundedCornerShape(7.dp))
                            .background(background)
                            .clickable(enabled = value != null, role = Role.Button) { select(date) }
                            .semantics { contentDescription = date.toString() + " " + (value?.let(::countText) ?: "–") },
                            contentAlignment = Alignment.Center) {
                            Text(when {
                                value == null -> "–"
                                date.dayOfMonth == 1 -> date.label()
                                else -> date.dayOfMonth.toString()
                            }, style = MaterialTheme.typography.labelSmall,
                                color = when {
                                    active -> colors.onSecondary
                                    intensity > .58f -> colors.onPrimary
                                    else -> colors.onSurface
                                })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelRanking(ranking: List<Pair<String, Long>>, total: Long) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember(ranking) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(R.string.usage_history_models), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        if (ranking.size > 5) InlineFold(expanded, { expanded = !expanded },
            actionLabel = if (expanded) foldLabel(true) else trCount(R.plurals.usage_history_more, ranking.size))
    }
    if (ranking.isEmpty()) {
        Text(tr(R.string.usage_history_no_models), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
        return
    }
    val visible = if (expanded) ranking else ranking.take(5)
    for ((model, tokens) in visible) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(model, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium)
                Text(countText(tokens), style = MaterialTheme.typography.labelLarge)
            }
            LinearProgressIndicator(progress = { (tokens.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(), color = colors.primary, trackColor = colors.surfaceContainerHighest)
        }
    }
    val unknown = total - ranking.sumOf { it.second }
    if (unknown > 0) Text(tr(R.string.usage_history_other, countText(unknown)),
        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
}
