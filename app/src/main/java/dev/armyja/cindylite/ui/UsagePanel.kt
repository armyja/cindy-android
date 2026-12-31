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
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.tasks.UsageApi
import dev.armyja.cindylite.tasks.UsageSource
import dev.armyja.cindylite.tasks.providerIconInfo
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val usageDate = DateTimeFormatter.ofPattern("M月d日 HH:mm")
private fun usageTime(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(usageDate)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UsagePanel(vm: LiteModel) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val report = remember(vm.usage) { UsageApi.aggregate(vm.usage) }
    val top = remember(report) { (report.plans + report.balances).take(3) }
    val status = when {
        vm.usageIssue != null -> vm.usageIssue
        vm.usageLoading -> "正在更新"
        report.failures.isNotEmpty() && report.snapshotCount == 0 -> "暂时无法读取额度"
        report.failures.isNotEmpty() -> "部分电脑未能更新"
        report.snapshotCount == 0 -> null
        top.isEmpty() -> "电脑暂未提供套餐或余额"
        else -> report.updatedAtMs?.let { usageTime(it) + " 更新" }
    }
    DisposableEffect(vm) {
        vm.refreshUsage()
        onDispose { vm.stopUsage() }
    }
    val refresh: @Composable () -> Unit = {
        IconButton(onClick = { vm.refreshUsage(force = true) }, enabled = !vm.usageLoading) {
            Icon(Icons.Rounded.Refresh, "刷新套餐余量", Modifier.size(19.dp))
        }
    }
    Spacer(Modifier.height(8.dp))
    Surface(shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "查看全部额度") {
            expanded = true
        }) {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("套餐余量", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.width(8.dp))
                Text(status.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                refresh()
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), colors.onSurfaceVariant)
            }
            top.forEach { UsageLine(it, details = false) }
            if (top.isNotEmpty()) Spacer(Modifier.height(6.dp))
        }
    }
    if (expanded) ModalBottomSheet(
        onDismissRequest = { expanded = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("套餐余量", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(listOfNotNull(if (report.snapshotCount > 0) "${report.snapshotCount} 台电脑" else null,
                    status).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            refresh()
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
            for ((name, rows) in listOf("订阅套餐" to report.plans, "账户余额" to report.balances)) {
                if (rows.isEmpty()) continue
                item { Text(name, Modifier.padding(start = 18.dp, top = 14.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.labelLarge, color = colors.primary) }
                items(rows) { UsageLine(it, details = true) }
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
private fun UsageLine(source: UsageSource, details: Boolean) {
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
        source.stale -> "数据可能已过期"
        source.resetsAtMs != null -> usageTime(source.resetsAtMs) + " 重置"
        else -> source.resetLabel
    }
    val windows = if (source.shortFill != null && source.weekFill != null)
        "5 小时剩 ${(source.shortFill * 100).roundToInt()}% · 7 天剩 ${(source.weekFill * 100).roundToInt()}%" else null
    val subtitle = listOfNotNull(
        source.computer.name, if (source.accountCount > 1) "${source.accountCount} 个账号" else null,
        if (source.reserve) "使用备用点数" else null, reset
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
                    Text(usageTime(it) + " 更新", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
