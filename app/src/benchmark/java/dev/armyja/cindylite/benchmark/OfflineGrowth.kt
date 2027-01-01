package dev.armyja.cindylite.benchmark

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import androidx.activity.compose.LocalActivity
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
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.AutomationOrigin
import dev.armyja.cindylite.tasks.HistoryWork
import dev.armyja.cindylite.tasks.OpeningHistory
import dev.armyja.cindylite.tasks.TaskApi
import dev.armyja.cindylite.tasks.TaskChange
import dev.armyja.cindylite.tasks.WorkPatch
import dev.armyja.cindylite.tasks.applyWorkPatch
import dev.armyja.cindylite.ui.formatDuration
import dev.armyja.cindylite.tasks.DeliveredFile
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.ui.LocalContinuousMotion
import dev.armyja.cindylite.ui.Timeline
import dev.armyja.cindylite.ui.WorkerPreviewScreen
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerPreview
import dev.armyja.cindylite.tasks.WorkerTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private fun SemanticsNode.findNode(match: (SemanticsNode) -> Boolean): SemanticsNode? {
    if (match(this)) return this
    for (child in children) child.findNode(match)?.let { return it }
    return null
}

/** Measure an existing bubble through delta, partial snapshot, commit, tool and report updates. */
@Composable
internal fun OfflineWorkerGrowth(done: () -> Unit) {
    val root = LocalView.current as? RootForTest
    val motion by rememberUpdatedState(LocalContinuousMotion.current)
    val worker = remember { WorkerMember("member", "session", "developer", "QA", "running", "sample", null,
        null, null, null, null, WorkerTarget.Local("session")) }
    var preview by remember { mutableStateOf(WorkerPreview(1L, "lead", worker, worker.target, "离线测试",
        messages = List(50) { Message("history$it", "user", "上文 $it", 1) },
        running = true, loading = false)) }
    WorkerPreviewScreen(preview, listOf(worker), {}, {}, {})
    LaunchedEffect(root) {
        fun y() = root?.semanticsOwner?.unmergedRootSemanticsNode?.findNode { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "上文 49" } == true
        }?.positionInRoot?.y?.roundToInt()
        val prefix = "第一行"
        val full = prefix + "\n第二行\n第三行"
        val committed = Message("live", "assistant", full, 2)
        val initial = preview.messages
        val rows = initial + committed
        val withTool = rows + Message("tool", "tool_use", "", 3, tool = ToolCall("tool", null, "shell", "{}"))
        val withReport = withTool + Message("report", "worker", full + "\n第四行", 4, author = "测试成员")
        delay(650)
        var ok = true
        val counts = mutableListOf<Int>()
        suspend fun step(next: WorkerPreview, stable: Boolean = false, shrink: Boolean = false) {
            val values = mutableListOf<Int>()
            fun sample() {
                val value = y()
                if (value == null) ok = false
                else if (value != values.lastOrNull()) values.add(value)
            }
            sample()
            val start = withFrameNanos { it }
            preview = next
            do {
                val elapsed = withFrameNanos { it } - start
                sample()
            } while (elapsed < 440_000_000L)
            counts.add(values.size)
            ok = ok && if (stable) values.size == 1 else {
                values.zipWithNext().all { (old, new) -> if (shrink) old < new else old > new } &&
                    if (motion) values.size > 2 else values.size == 2
            }
        }
        step(preview.copy(live = prefix, liveId = "live"))
        step(preview.copy(live = full))
        step(preview.copy(messages = initial + committed.copy(text = prefix)), stable = true)
        step(preview.copy(messages = rows, live = "", liveId = null), stable = true)
        step(preview.copy(messages = withTool))
        step(preview.copy(messages = withReport))
        step(preview.copy(running = false), stable = true)
        step(preview.copy(messages = withTool + withReport.last().copy(text = prefix)), shrink = true)
        Log.i("CindyLiteQA", "workerGrowth=$ok motion=$motion positions=$counts")
        done()
    }
}

/** Measure actual positions in the offline Compose tree without changing device input settings. */
@Composable
internal fun OfflineGrowth(insertions: Boolean = false, done: () -> Unit) {
    val root = LocalView.current as? RootForTest
    val distance = with(LocalDensity.current) { 36.dp.toPx() }
    val motion by rememberUpdatedState(LocalContinuousMotion.current)
    val prefix = "观察这行字的位置"
    var history by remember { mutableStateOf(List(60) { Message("item$it", "user", "上文 $it", 1) }) }
    var live by remember { mutableStateOf(if (insertions) "" else prefix) }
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
        if (insertions) {
            val rows = listOf(
                Message("tool", "tool_use", "", 2, tool = ToolCall("tool", null, "shell", "{}")),
                Message("worker", "worker", "检查已完成", 3, author = "测试成员"),
                Message("answer", "assistant", "结果已汇总", 4, deliveredFiles =
                    listOf(DeliveredFile("example", "summary.pdf", 800))),
                Message("input", "user", "继续", 5)
            )
            val anchors = listOf("上文 59", "上文 59", "检查已完成", "结果已汇总")
            val counts = mutableListOf<Int>()
            var ok = true
            for ((i, row) in rows.withIndex()) {
                val ys = mutableListOf<Int>()
                fun sample() {
                    position(anchors[i])?.let { if (ys.lastOrNull() != it) ys.add(it) }
                }
                sample()
                val start = withFrameNanos { it }
                history = history + row
                do {
                    val elapsed = withFrameNanos { it } - start
                    sample()
                } while (elapsed < 500_000_000L)
                counts += ys.size
                ok = ok && ys.size >= 2 && ys.zipWithNext().all { (a, b) -> a > b } &&
                    (if (motion) ys.size > 2 else ys.size == 2)
            }
            val moved = scroll(distance * 3)
            delay(600)
            val reading = position("上文 59")
            history = history + Message("arrival", "assistant", "翻阅历史时的新消息", 6)
            delay(350)
            val held = moved && reading != null && reading == position("上文 59")
            Log.i("CindyLiteQA", "insertions=${ok && held} motion=$motion positions=$counts anchored=$held")
            done()
            return@LaunchedEffect
        }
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
        val priorSplit = position("上文 59")
        history = history + Message("persisted", "assistant", live, 2)
        live = ""
        delay(290)
        val persisted = position(prefix)
        val priorPersisted = position("上文 59")
        val stable = previous != null && previous == split && split == persisted &&
            priorSplit != null && priorSplit == priorPersisted
        val continuous = positions.zipWithNext().all { (a, b) -> a > b }
        val together = before != null && prior != null && after != null && priorAfter != null &&
            before - after == prior - priorAfter && before > after
        val anchored = moved && reading != null && after != null && reading > after && held == reading
        val following = returned && back != null && resumed != null && resumed < back && after != null && back < after
        val passed = continuous && together && anchored && following && stable &&
            (if (motion) positions.size > 2 else positions.size <= 2)
        Log.i("CindyLiteQA", "growth=$passed motion=$motion together=$together anchor=$anchored follow=$following " +
            "y=$positions ms=$times read=$reading/$held bottom=$back/$resumed " +
            "handoff=$previous/$split/$persisted neighbor=$priorSplit/$priorPersisted")
        done()
    }
}

/** Simulate a work patch during cold open, a short page, then a quiet patch.
 * Inspect every displayed frame rather than just comparing the final positions. */
@Composable
internal fun OfflineColdPage(done: () -> Unit) {
    val root = LocalView.current as? RootForTest
    val window = LocalActivity.current?.window
    val scope = rememberCoroutineScope()
    val motion by rememberUpdatedState(LocalContinuousMotion.current)
    val topLimit = with(LocalDensity.current) { 20.dp.roundToPx() }
    var messages by remember { mutableStateOf(emptyList<Message>()) }
    var loading by remember { mutableStateOf(true) }
    var older by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    Timeline(messages, "", running = false, loading = loading, hasOlder = older, connected = true,
        onOlder = {
            busy = true
            scope.launch {
                delay(235)
                messages = listOf(Message("prior", "user", "Prior turn", 1)) + messages
                older = false
                busy = false
            }
        }, modifier = Modifier.fillMaxSize(), entrance = null, controller = null,
        cursor = if (older) "start" else null, historyBusy = busy, failed = false, room = null,
        liveCard = null, liveMessageId = null, stateKey = "cold")
    LaunchedEffect(root) {
        fun tree() = root?.semanticsOwner?.unmergedRootSemanticsNode
        val label = tr(R.string.chat_loading_conversation)
        fun skeleton() = tree()?.findNode {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun y(value: String) = tree()?.findNode {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true
        }?.positionInRoot?.y?.roundToInt()
        val work = HistoryWork("cold", "group", "first", "last", 2L, 6002L, false, 1, "1",
            null, null, emptyList(), null)
        val opening = OpeningHistory("cold")
        val work22 = work.copy(revision = "2", end = 22_002L)
        delay(370)
        val list = checkNotNull(tree()?.findNode { it.config.getOrNull(SemanticsActions.ScrollBy) != null })
        val top = skeleton()?.positionInRoot?.let { (it.y - list.positionInRoot.y).roundToInt() }
        val bounds = list.boundsInWindow
        // The unmerged tree contains premeasured rows even behind an alpha-zero
        // layer. Compare pixels of this synthetic activity only. Nothing is saved.
        suspend fun frame(): Bitmap {
            val output = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888)
            val result = CompletableDeferred<Int>()
            PixelCopy.request(checkNotNull(window), Rect(bounds.left.toInt(), bounds.top.toInt(),
                bounds.right.toInt(), bounds.bottom.toInt()), output, { result.complete(it) }, Handler(Looper.getMainLooper()))
            check(result.await() == PixelCopy.SUCCESS)
            return output
        }
        val placeholder = frame()
        val page = opening.read({ true }, { error("unexpected refresh") }) {
            opening.receive(TaskChange("cold", historyOnly = true, workPatch = WorkPatch("1", work22)))
            delay(100)
            TaskApi.HistoryPage(listOf(
                Message("auto", "user", "Daily check", 2L, automation = AutomationOrigin("auto", "Daily")),
                Message("first", "work", "", 2L, work = work),
                Message("last", "assistant", "Answer", 25_000L)
            ), "start")
        }
        messages = page.messages
        older = true
        loading = false
        delay(105)
        val held = older && placeholder.sameAs(frame())
        var early = false
        val positions = linkedSetOf<Int>()
        val oldLabel = tr(R.string.chat_worked_time, formatDuration(6000L))
        val firstLabel = tr(R.string.chat_worked_time, formatDuration(22_000L))
        val nextLabel = tr(R.string.chat_worked_time, formatDuration(23_000L))
        suspend fun sample() {
            val start = withFrameNanos { it }
            do {
                val now = withFrameNanos { it }
                if (y(oldLabel) != null) early = true
                if (skeleton() == null) y("Answer")?.let {
                    if (y("Prior turn") == null) early = true
                    positions.add(it)
                }
            } while (now - start < 540_000_000L)
        }
        sample()
        val complete = !older && y(firstLabel) != null && y("Daily check") != null &&
            skeleton() == null && !placeholder.sameAs(frame())
        messages = checkNotNull(messages.applyWorkPatch(WorkPatch("2", work22.copy(end = 23_002L, revision = "3"))))
        sample()
        val updated = y(nextLabel) != null
        val ok = top != null && top in 0..topLimit && held && complete && updated && !early && positions.size == 1
        Log.i("CindyLiteQA", "coldPage=$ok motion=$motion top=$top held=$held complete=$complete " +
            "updated=$updated early=$early y=$positions")
        done()
    }
}

/** Exercise the real timeline and verify the list identity and last text baseline during reveal. */
@Composable
internal fun OfflineOpening(done: () -> Unit) {
    val root = LocalView.current as? RootForTest
    val motion by rememberUpdatedState(LocalContinuousMotion.current)
    val label = dev.armyja.cindylite.tr(dev.armyja.cindylite.R.string.chat_loading_conversation)
    val rows = remember { List(50) { Message("row$it", "user", "Sample $it", it + 1L) } }
    var messages by remember { mutableStateOf(emptyList<Message>()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var visit by remember { mutableIntStateOf(0) }
    key(visit) {
        Timeline(messages, "", running = false, loading = loading, hasOlder = false, connected = true,
            onOlder = {}, modifier = Modifier.fillMaxSize(), entrance = null, controller = null,
            cursor = null, historyBusy = loading, failed = failed, room = null, liveCard = null,
            liveMessageId = null, stateKey = "test-$visit")
    }
    LaunchedEffect(root) {
        fun tree() = root?.semanticsOwner?.unmergedRootSemanticsNode
        fun placeholder() = tree()?.findNode {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        } != null
        fun listId() = tree()?.findNode { it.config.getOrNull(SemanticsActions.ScrollBy) != null }?.id
        fun baseline() = tree()?.findNode {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Sample 49" } == true
        }?.positionInRoot?.y?.roundToInt()
        delay(450)
        val initialId = listId()
        val cold = placeholder()
        failed = true
        loading = false
        delay(360)
        val cleared = !placeholder()
        failed = false
        loading = true
        delay(380)
        val retry = placeholder()
        val positions = mutableSetOf<Int>()
        val start = withFrameNanos { it }
        messages = rows
        loading = false
        do {
            val elapsed = withFrameNanos { it } - start
            baseline()?.let { positions.add(it) }
        } while (elapsed < 390_000_000L)
        val stable = positions.size == 1 && initialId != null && listId() == initialId && !placeholder()
        loading = true
        delay(300)
        val refresh = !placeholder() && baseline() in positions
        visit++
        delay(320)
        val cached = !placeholder() && baseline() in positions
        val passed = cold && cleared && retry && stable && refresh && cached
        Log.i("CindyLiteQA", "opening=$passed motion=$motion cold=$cold cleared=$cleared retry=$retry " +
            "stable=$stable positions=$positions refresh=$refresh cached=$cached")
        done()
    }
}
