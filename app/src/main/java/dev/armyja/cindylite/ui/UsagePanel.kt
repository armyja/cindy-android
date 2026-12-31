package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.tasks.UsageApi
import dev.armyja.cindylite.tasks.UsageSource
import dev.armyja.cindylite.tasks.providerIconInfo
import dev.armyja.cindylite.tasks.readDeviceUsageHistory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private fun usageTime(ms: Long, format: DateTimeFormatter) =
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(format)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UsagePanel(vm: LiteModel) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var history by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val language = uiLanguageTag()
    val format = remember(language) {
        DateTimeFormatter.ofPattern(tr(R.string.wb_usage_pattern), Locale.forLanguageTag(language))
    }
    val report = remember(vm.usage, language) { UsageApi.aggregate(vm.usage) }
    val top = remember(report) { (report.plans + report.balances).take(3) }
    val status = when {
        vm.usageIssue != null -> vm.usageIssue
        vm.usageLoading -> tr(R.string.wb_usage_loading)
        report.failures.isNotEmpty() && report.snapshotCount == 0 -> tr(R.string.wb_usage_unavailable)
        report.failures.isNotEmpty() -> tr(R.string.wb_usage_partial)
        report.snapshotCount == 0 -> null
        top.isEmpty() -> tr(R.string.wb_usage_empty)
        else -> report.updatedAtMs?.let { tr(R.string.wb_usage_updated, usageTime(it, format)) }
    }
    DisposableEffect(vm) {
        vm.refreshUsage()
        onDispose { vm.stopUsage() }
    }
    val refresh: @Composable () -> Unit = {
        IconButton(onClick = { vm.refreshUsage(force = true) }, enabled = !vm.usageLoading) {
            Icon(Icons.Rounded.Refresh, tr(R.string.wb_usage_refresh), Modifier.size(19.dp))
        }
    }
    Spacer(Modifier.height(8.dp))
    Surface(shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = tr(R.string.wb_usage_view)) {
            expanded = true
        }) {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.wb_usage), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.width(8.dp))
                Text(status.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                refresh()
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), colors.onSurfaceVariant)
            }
            top.forEach { UsageLine(it, format, details = false) }
            UsageHistoryEntry(vm.usage) { history = true; expanded = true }
            if (top.isNotEmpty()) Spacer(Modifier.height(6.dp))
        }
    }
    if (expanded) LiteModalBottomSheet(
        onDismissRequest = { expanded = false; history = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr(if (history) R.string.usage_history_title else R.string.wb_usage),
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                val count = when (report.snapshotCount) {
                    0 -> null
                    1 -> tr(R.string.wb_usage_computer, 1)
                    else -> tr(R.string.wb_usage_computers, report.snapshotCount)
                }
                Text(listOfNotNull(count, status.takeUnless { history && top.isEmpty() }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            refresh()
        }
        Row(Modifier.padding(horizontal = 18.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!history, { history = false }, label = { Text(tr(R.string.wb_usage)) })
            FilterChip(history, { history = true }, label = { Text(tr(R.string.usage_history_title)) })
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
            if (history) {
                item("history") {
                    UsageHistoryPanel(vm.usage) { pc -> vm.readProfileDevice(pc) { readDeviceUsageHistory(it) } }
                }
                return@LazyColumn
            }
            for ((name, rows) in listOf(tr(R.string.wb_usage_plans) to report.plans, tr(R.string.wb_usage_balances) to report.balances)) {
                if (rows.isEmpty()) continue
                item { Text(name, Modifier.padding(start = 18.dp, top = 14.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.labelLarge, color = colors.primary) }
                items(rows) { UsageLine(it, format, details = true) }
            }
            items(report.failures) { failure ->
                Text(failure.computer.name + " · " + failure.error.orEmpty(),
                    Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = colors.error)
            }
        }
    }
}

@Composable
private fun UsageLine(source: UsageSource, format: DateTimeFormatter, details: Boolean) {
    val colors = MaterialTheme.colorScheme
    val color = when {
        source.stale -> colors.onSurfaceVariant
        source.level == "error" -> colors.error
        source.level == "warn" -> colors.tertiary
        else -> colors.primary
    }
    val info = remember(source.name, source.logo) {
        providerIconInfo(source.logo ?: source.name, source.name, source.logo)
    }
    val reset = when {
        source.stale -> tr(R.string.wb_usage_stale)
        source.resetsAtMs != null -> tr(R.string.wb_usage_reset, usageTime(source.resetsAtMs, format))
        else -> source.resetLabel
    }
    val windows = if (source.shortFill != null && source.weekFill != null)
        tr(R.string.wb_usage_windows, (source.shortFill * 100).roundToInt(), (source.weekFill * 100).roundToInt()) else null
    val subtitle = listOfNotNull(
        source.computer.name, if (source.accountCount > 1) tr(R.string.wb_usage_accounts, source.accountCount) else null,
        if (source.reserve) tr(R.string.wb_usage_reserve) else null, reset
    ).joinToString(" · ")
    Row(Modifier.fillMaxWidth().padding(horizontal = if (details) 18.dp else 14.dp,
        vertical = if (details) 9.dp else 5.dp), verticalAlignment = Alignment.CenterVertically) {
        ProviderIcon(info, source.name, Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(source.name, Modifier.weight(1f), maxLines = if (details) 2 else 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium)
                Spacer(Modifier.width(6.dp))
                if (source.kind == "subscription" && source.fill != null && !source.reserve) {
                    CircularProgressIndicator(progress = { source.fill }, modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp, color = color, trackColor = colors.outlineVariant)
                    Spacer(Modifier.width(6.dp))
                }
                Text(source.value, Modifier.widthIn(max = if (details) 150.dp else 114.dp),
                    color = color, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = if (details) 3 else 1, overflow = TextOverflow.Ellipsis)
            }
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = if (details) 3 else 1, overflow = TextOverflow.Ellipsis)
            if (details) {
                if (windows != null) Text(windows, color = color, style = MaterialTheme.typography.bodySmall)
                source.updatedAtMs?.let {
                    Text(tr(R.string.wb_usage_updated, usageTime(it, format)), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
