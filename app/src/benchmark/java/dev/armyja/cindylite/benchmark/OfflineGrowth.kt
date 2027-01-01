package dev.armyja.cindylite.benchmark

import android.util.Log
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.ui.LocalContinuousMotion
import dev.armyja.cindylite.ui.Timeline
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private fun SemanticsNode.findNode(match: (SemanticsNode) -> Boolean): SemanticsNode? {
    if (match(this)) return this
    for (child in children) child.findNode(match)?.let { return it }
    return null
}

/** Measure actual positions in the offline Compose tree without changing device input settings. */
@Composable
internal fun OfflineGrowth(done: () -> Unit) {
    val root = LocalView.current as? RootForTest
    val distance = with(LocalDensity.current) { 36.dp.toPx() }
    val motion by rememberUpdatedState(LocalContinuousMotion.current)
    val prefix = "观察这行字的位置"
    var history by remember { mutableStateOf(List(60) { Message("item$it", "user", "上文 $it", 1) }) }
    var live by remember { mutableStateOf(prefix) }
    Timeline(
        history, live, running = live.isNotEmpty(), loading = false, hasOlder = false, connected = true,
        onOlder = {}, modifier = Modifier.fillMaxSize(), entrance = null, controller = null,
        cursor = null, historyBusy = false, failed = false, room = null, liveCard = null,
        liveMessageId = null, stateKey = "growth"
    )
    LaunchedEffect(root) {
        fun tree() = root?.semanticsOwner?.unmergedRootSemanticsNode
        fun position(start: String): Int? = tree()?.findNode { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith(start) } == true
        }?.positionInRoot?.y?.roundToInt()
        fun scroll(px: Float) = tree()?.findNode {
            it.config.getOrNull(SemanticsActions.ScrollBy) != null
        }?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f, px) == true
        delay(650)
        val before = position(prefix)
        val prior = position("上文 59")
        val positions = mutableListOf<Int>()
        val times = mutableListOf<Long>()
        val start = withFrameNanos { it }
        live += "\n第二行"
        var elapsed: Long
        do {
            elapsed = (withFrameNanos { it } - start) / 1_000_000L
            val y = position(prefix)
            if (y != null && positions.lastOrNull() != y) {
                positions += y
                times += elapsed
            }
        } while (elapsed < 480)
        val after = position(prefix)
        val priorAfter = position("上文 59")
        val moved = scroll(distance)
        delay(550)
        val reading = position(prefix)
        live += "\n向上翻阅时保持位置"
        delay(390)
        val held = position(prefix)
        val returned = scroll(-distance * 8)
        delay(570)
        val back = position(prefix)
        live += "\n回到底部后继续跟随"
        delay(410)
        val resumed = position(prefix)
        // Cross the live 768-character boundary and persist as one history row.
        scroll(distance)
        delay(520)
        val previous = position(prefix)
        live += "\n" + "一段持续增长的模拟回复。".repeat(70)
        delay(250)
        val split = position(prefix)
        history = history + Message("persisted", "assistant", live, 2)
        live = ""
        delay(290)
        val persisted = position(prefix)
        val stable = previous != null && previous == split && split == persisted
        val continuous = positions.zipWithNext().all { (a, b) -> a > b }
        val together = before != null && prior != null && after != null && priorAfter != null &&
            before - after == prior - priorAfter && before > after
        val anchored = moved && reading != null && after != null && reading > after && held == reading
        val following = returned && back != null && resumed != null && resumed < back && after != null && back < after
        val passed = continuous && together && anchored && following && stable &&
            (if (motion) positions.size > 2 else positions.size <= 2)
        Log.i("CindyLiteQA", "growth=$passed motion=$motion together=$together anchor=$anchored follow=$following " +
            "y=$positions ms=$times read=$reading/$held bottom=$back/$resumed handoff=$previous/$split/$persisted")
        done()
    }
}
