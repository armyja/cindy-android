package dev.armyja.cindylite.benchmark

import android.util.Log
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.ui.Timeline
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/** A short viewport first page and a supply of older rows, without a drag.
 * Use the same production RPC parser, prefetch effect and lazy detail slots. */
private class HistoryFixture(private val legacy: Boolean) : TaskRpc {
    val pages = AtomicInteger()
    val details = AtomicInteger()
    val tails = AtomicInteger()
    @Volatile var slow = false
    override fun offersHistoryView() = !legacy

    private fun row(id: String, role: String = "user", content: Any = id) =
        JSONObject().put("id", id).put("role", role).put("createdAt", 2000L)
            .put("sessionId", "sample").put("content", content)

    private fun tool(id: String) = row(id, "tool_use",
        JSONObject().put("toolName", "Read").put("input", JSONObject().put("path", "example.txt")))
        .put("toolUseId", id)

    override suspend fun invoke(channel: String, args: JSONArray): Any {
        delay(35)
        val options = args.getJSONObject(1)
        return when (channel) {
            "local-db:messages:list" -> {
                val n = pages.getAndIncrement()
                val limit = options.getInt("limit")
                if (n < 10) JSONArray(List(limit) { tool("row-$n-$it") })
                else JSONArray(List(14) { row("Earlier $it") })
            }
            "local-db:messages:view" -> {
                val first = pages.getAndIncrement() == 0
                fun item(value: JSONObject) = JSONObject().put("type", "messages")
                    .put("messages", JSONArray().put(value))
                val items = if (first) JSONArray().put(item(row("Question")))
                    .put(JSONObject("""{"type":"work","key":"sample","summary":{"key":"sample","toolCount":1,
                        "firstMessageId":"call","lastMessageId":"result","startedAtMs":100,"endedAtMs":1800,
                        "isStreaming":false,"messageCount":2,"revision":"sample"}}"""))
                    // Leave enough space below the pinned header for the detail continuation slot.
                    .put(item(row("Answer", "assistant", "Answer\nA second line\nA third line\nA fourth line")))
                else JSONArray(List(20) { item(row("Earlier $it")) })
                JSONObject().put("version", 1).put("items", items).put("hasMore", first)
                    .put("nextCursor", if (first) "Question" else JSONObject.NULL)
            }
            "local-db:messages:work-details" -> {
                details.incrementAndGet()
                val cursor = args.getJSONObject(2).optString("after", "")
                val first = cursor.isEmpty()
                if (cursor == "result" || cursor == "second") {
                    tails.incrementAndGet()
                    delay(360)
                    val row = if (cursor == "result") tool("second")
                        else row("second-result", "tool_result", "Done").put("toolUseId", "second")
                    return JSONObject().put("version", 1).put("messages", JSONArray().put(row)).put("hasMore", false)
                }
                if (first && slow) delay(550)
                val value = if (first) tool("call") else row("result", "tool_result", "Sample result")
                    .put("toolUseId", "call")
                JSONObject().put("version", 1).put("messages", JSONArray().put(value)).put("hasMore", first)
                    .put("nextCursor", if (first) "call" else JSONObject.NULL)
            }
            else -> error("Unexpected offline channel")
        }
    }
}

@Composable
internal fun OfflineHistoryView(legacy: Boolean, done: () -> Unit) {
    val fixture = remember { HistoryFixture(legacy) }
    val api = remember { TaskApi(fixture) }
    val scope = rememberCoroutineScope()
    val root = LocalView.current as? RootForTest
    var rows by remember { mutableStateOf(emptyList<Message>()) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    fun load() {
        if (busy) return
        busy = true
        scope.launch {
            val page = api.history("sample", cursor)
            rows = prependHistory(page.messages, rows)
            cursor = page.before
            busy = false
            finished = !page.hasOlder
        }
    }
    Timeline(rows, "", running = false, loading = false, hasOlder = cursor != null, connected = true,
        onOlder = ::load, modifier = Modifier.fillMaxSize(), entrance = null, controller = null,
        cursor = cursor, historyBusy = busy, failed = false, room = null, liveCard = null,
        liveMessageId = null, stateKey = "sample", workReader = WorkReader { group, window ->
            fixture.workPage(group, window)
        })
    LaunchedEffect(root) {
        fun find(node: SemanticsNode, label: String): SemanticsNode? {
            if (node.config.getOrNull(SemanticsActions.OnClick)?.label == label) return node
            for (child in node.children) find(child, label)?.let { return it }
            return null
        }
        fun header(open: Boolean) = root?.semanticsOwner?.unmergedRootSemanticsNode?.let {
            find(it, tr(if (open) R.string.chat_collapse_tools else R.string.chat_expand_tools))
        }
        fun y(open: Boolean) = header(open)?.positionInRoot?.y?.roundToInt()
        fun click(open: Boolean) = header(open)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
        val label = tr(R.string.history_work_loading)
        fun loading(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                node.children.any(::loading)
        suspend fun hintDuring(ms: Long): Boolean {
            val start = withFrameNanos { it }
            var shown = false
            do {
                val time = withFrameNanos { it }
                if (root?.semanticsOwner?.unmergedRootSemanticsNode?.let(::loading) == true) shown = true
            } while (time - start < ms * 1_000_000)
            return shown
        }
        load()
        repeat(80) { if (!finished) delay(50) }
        delay(350)
        val deferred = fixture.details.get() == 0
        val before = y(false)
        val opened = !legacy && click(false)
        val fastHint = opened && hintDuring(320)
        if (opened) {
            repeat(40) { if (fixture.details.get() < 2) delay(50) }
            delay(100)
        }
        val during = y(opened)
        val closed = !opened || click(true)
        delay(300)
        val after = y(false)
        val anchored = before != null && before == during && during == after
        var reuse = true
        var delayedHint = false
        var retained = false
        var stableFrames = 0
        fun toolCount(node: SemanticsNode): Int {
            if (node.config.getOrNull(SemanticsActions.OnClick)?.label == tr(R.string.chat_tool_view)) return 1
            return node.children.sumOf(::toolCount)
        }
        suspend fun checkGrowth(second: Boolean): Boolean {
            val expected = if (second) 2 else 1
            val anchor = y(true) ?: return false
            rows = rows.map { row ->
                val work = row.work ?: return@map row
                row.copy(work = work.copy(count = 2, revision = if (second) "r3" else "r2",
                    lastId = if (second) "second-result" else "second", streaming = !second,
                    messageCount = if (second) 4 else 3))
            }
            val start = withFrameNanos { it }
            var ok = true
            var calls: Int
            do {
                val time = withFrameNanos { it }
                val tree = root?.semanticsOwner?.unmergedRootSemanticsNode ?: return false
                calls = toolCount(tree)
                if (loading(tree) || calls < expected || y(true) != anchor) ok = false
                else stableFrames++
            } while (time - start < 650_000_000L)
            return ok && calls == 2
        }
        val firstReads = fixture.details.get()
        if (opened) {
            repeat(3) {
                val expanded = click(false)
                val shown = hintDuring(310)
                val held = y(true) == before
                val collapsed = click(true)
                delay(90)
                reuse = reuse && expanded && !shown && held && collapsed && y(false) == before &&
                    fixture.details.get() == firstReads
            }
            fixture.slow = true
            rows = rows.map { row -> row.work?.let { row.copy(work = it.copy(revision = "changed")) } ?: row }
            delay(110)
            if (click(false)) {
                val early = hintDuring(135)
                delayedHint = !early && hintDuring(335)
                delay(430)
                val added = checkGrowth(false)
                val settled = checkGrowth(true)
                retained = added && settled && fixture.tails.get() == 2
            }
        }
        val ok = finished && deferred && anchored && closed && fixture.pages.get() == (if (legacy) 11 else 2) &&
            (legacy || opened && !fastHint && firstReads == 2 && reuse && delayedHint &&
                retained && fixture.details.get() == 6)
        Log.i("CindyLiteQA", "historyView=$ok legacy=$legacy pages=" + fixture.pages.get() +
            " deferred=$deferred details=$firstReads reuse=$reuse fastHint=$fastHint slowHint=$delayedHint" +
            " total=" + fixture.details.get() + " anchor=$before/$during/$after" +
            " retained=$retained frames=$stableFrames tails=" + fixture.tails.get())
        done()
    }
}
