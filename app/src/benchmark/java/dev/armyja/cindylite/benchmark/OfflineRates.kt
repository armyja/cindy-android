package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.TurnRateStats
import dev.armyja.cindylite.ui.TurnReadout
import dev.armyja.cindylite.ui.formatDuration

private enum class RateSample { FULL, TIME_ONLY, SPEED_ONLY }

private val sampleSamples = listOf(
    12.0, 18.5, 15.2, 22.0, 31.4, 28.0, 36.8,
    33.1, 44.1, 38.0, 48.6, 40.2, 35.7, 32.5
)

/** --ez rates true. Production TurnReadout pill with fictional local values only. */
@Composable
internal fun OfflineRates() {
    var mode by remember { mutableStateOf(RateSample.FULL) }
    val colors = MaterialTheme.colorScheme
    val time = remember { formatDuration(72_000) }
    val rate = when (mode) {
        RateSample.FULL -> 32.5
        RateSample.TIME_ONLY -> null
        RateSample.SPEED_ONLY -> 32.5
    }
    val stats = when (mode) {
        RateSample.FULL -> TurnRateStats(
            latest = 32.5,
            average = 24.3,
            outputTokens = 1680L,
            peak = 48.6,
            samples = sampleSamples
        )
        RateSample.TIME_ONLY -> TurnRateStats()
        RateSample.SPEED_ONLY -> TurnRateStats(latest = 32.5)
    }
    Column(Modifier.fillMaxSize().background(colors.background)) {
        Surface(color = colors.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("固定顶部标记 TOP", Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall)
                    Text("样例时长 72 秒 · 速度 32.5 tok/s", style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(mode == RateSample.FULL, { mode = RateSample.FULL },
                        label = { Text("完整统计") })
                    FilterChip(mode == RateSample.TIME_ONLY, { mode = RateSample.TIME_ONLY },
                        label = { Text("仅时长") })
                    FilterChip(mode == RateSample.SPEED_ONLY, { mode = RateSample.SPEED_ONLY },
                        label = { Text("仅有速度（缺指标）") })
                }
            }
        }
        // Empty space lets the user tap outside the production stats panel to dismiss it.
        Box(Modifier.fillMaxWidth().weight(1f).padding(16.dp)) {
            Text("外部空白区域：点这里或空白处验证关闭统计浮层",
                Modifier.align(Alignment.Center), style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
        }
        // Content-width right-aligned production pill directly above a simulated composer.
        Column(Modifier.fillMaxWidth()) {
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                TurnReadout(time, rate, Modifier, stats = stats)
            }
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)
                    .height(46.dp),
                shape = RoundedCornerShape(23.dp),
                color = colors.surfaceContainerHigh,
                border = BorderStroke(1.dp, colors.outlineVariant)
            ) {
                Row(Modifier.fillMaxSize().padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("模拟输入框（不发送消息，不访问网络）",
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
        }
        Surface(color = colors.surfaceContainer) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("固定底部标记 BOTTOM", Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall)
                Text("统计行固定高度", style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant)
            }
        }
    }
}
