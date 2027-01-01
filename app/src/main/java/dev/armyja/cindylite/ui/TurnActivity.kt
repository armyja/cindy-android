package dev.armyja.cindylite.ui

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.tasks.Task

// Keep the 1 Hz invalidation local to this row. Only a desktop reading supplies the rate.
@Composable
internal fun TurnActivity(task: Task, vm: LiteModel, connected: Boolean) {
    TurnActivitySlot {
        if (connected) TurnMetrics(task, vm)
    }
}

// Reserve the same space before connection, during streaming and after the turn.
// Only a change to available width or font scale may change the number of lines.
@Composable
internal fun TurnActivitySlot(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
        val width = maxWidth / density.fontScale
        val line = with(density) { 18.sp.toDp() }.coerceAtLeast(16.dp)
        val height = if (width < 266.dp) line * 2 + 6.dp else line + 6.dp
        Box(Modifier.fillMaxWidth().height(height), contentAlignment = Alignment.CenterStart) {
            content()
        }
    }
}

@Composable
private fun TurnMetrics(task: Task, vm: LiteModel) {
    val start = if (task.running && !task.needsInput) vm.observedStart(task) else null
    val percent = task.contextPercent
    if (start == null && percent == null) return
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, lineHeight = 16.sp)
    Row(Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (percent != null) {
            var detail by remember(task.id) { mutableStateOf(false) }
            val tint = if (percent >= 90) colors.error else colors.onSurfaceVariant
            Box {
                Row(Modifier.clickable(onClickLabel = tr(R.string.chat_context_details)) { detail = true }
                    .padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CircularProgressIndicator(progress = { percent / 100f }, modifier = Modifier.size(13.dp),
                        color = tint, trackColor = colors.outlineVariant, strokeWidth = 2.dp)
                    Text(tr(R.string.chat_context_percent, percent), style = style, color = tint, maxLines = 1)
                }
                LiteDropdownMenu(expanded = detail, onDismissRequest = { detail = false }) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text(tr(R.string.chat_context_used, percent), style = MaterialTheme.typography.titleSmall)
                        Text(tr(R.string.chat_token_usage, task.contextTokens ?: 0L, task.contextWindow ?: 0L),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
        }
        if (start != null) {
            val time by durationLabel(start, monotonic = true)
            TurnReadout(time, vm.lastRate(task), Modifier.weight(1f))
        }
    }
}

@Composable
internal fun TurnReadout(time: String, rate: Double?, modifier: Modifier = Modifier) {
    // One paragraph keeps the numeric baseline and font metrics identical for both readings.
    val speed = rate?.let { tr(R.string.chat_token_rate, it) }
    val reading = listOfNotNull(time, speed).joinToString("\u2003") { it.replace(' ', '\u00a0') }
    Text(reading, modifier, style = MaterialTheme.typography.labelMedium.copy(
        fontSize = 12.sp, lineHeight = 16.sp, fontFeatureSettings = "tnum"),
        textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun durationLabel(start: Long, monotonic: Boolean): State<String> {
    fun elapsed() = ((if (monotonic) SystemClock.elapsedRealtime() else System.currentTimeMillis()) - start)
        .coerceAtLeast(0)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(start, monotonic) {
        val initial = remember { formatDuration(elapsed()) }
        produceState(initial, lifecycle) {
            lifecycle.visibleTimer(Lifecycle.State.STARTED) {
                val now = elapsed()
                value = formatDuration(now)
                1000 - now % 1000
            }
        }
    }
}

internal fun formatDuration(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1000
    if (seconds < 60) return tr(R.string.chat_seconds, seconds)
    val mins = seconds / 60
    val rest = (seconds % 60).toString().padStart(2, '0')
    return if (mins < 60) tr(R.string.chat_minutes, mins, rest) else tr(R.string.chat_hours, mins / 60, mins % 60, rest)
}
