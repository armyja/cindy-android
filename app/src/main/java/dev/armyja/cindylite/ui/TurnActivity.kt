package dev.armyja.cindylite.ui

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.tasks.Task
import kotlinx.coroutines.delay
import java.util.Locale

// Keep the 1 Hz invalidation local to this row. Only a desktop reading supplies the rate.
@Composable
internal fun TurnActivity(task: Task, vm: LiteModel) {
    val start = if (task.running && !task.needsInput) vm.observedStart(task) else null
    val percent = task.contextPercent
    if (start == null && percent == null) return
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, lineHeight = 16.sp)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        if (start != null) {
            val time by durationLabel(start, monotonic = true)
            Icon(Icons.Rounded.Timer, "本段用时", Modifier.size(14.dp), tint = colors.primary)
            Text(time, style = style, color = colors.onSurfaceVariant, maxLines = 1)
            val rate = vm.lastRate(task)
            if (rate != null) {
                Text("·", style = style, color = colors.onSurfaceVariant)
                Text(remember(rate) { String.format(Locale.ROOT, "%.1f token/s", rate) },
                    style = style, fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
        Spacer(Modifier.weight(1f))
        if (percent != null) {
            var detail by remember(task.id) { mutableStateOf(false) }
            val tint = if (percent >= 90) colors.error else colors.onSurfaceVariant
            Box {
                Row(Modifier.clickable(onClickLabel = "查看上下文用量") { detail = true }
                    .padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CircularProgressIndicator(progress = { percent / 100f }, modifier = Modifier.size(13.dp),
                        color = tint, trackColor = colors.outlineVariant, strokeWidth = 2.dp)
                    Text("上下文 $percent%", style = style, color = tint, maxLines = 1)
                }
                DropdownMenu(expanded = detail, onDismissRequest = { detail = false }) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text("上下文已用 $percent%", style = MaterialTheme.typography.titleSmall)
                        Text(String.format(Locale.US, "%,d / %,d tokens", task.contextTokens, task.contextWindow),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
internal fun durationLabel(start: Long, monotonic: Boolean): State<String> {
    fun elapsed() = ((if (monotonic) SystemClock.elapsedRealtime() else System.currentTimeMillis()) - start)
        .coerceAtLeast(0)
    return key(start, monotonic) {
        produceState(initialValue = formatDuration(elapsed())) {
            while (true) {
                val now = elapsed()
                value = formatDuration(now)
                delay(1000 - now % 1000)
            }
        }
    }
}

internal fun formatDuration(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1000
    if (seconds < 60) return "${seconds}秒"
    val mins = seconds / 60
    val rest = (seconds % 60).toString().padStart(2, '0')
    return if (mins < 60) "${mins}分${rest}秒" else "${mins / 60}小时${mins % 60}分${rest}秒"
}
