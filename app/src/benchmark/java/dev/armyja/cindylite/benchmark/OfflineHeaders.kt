package dev.armyja.cindylite.benchmark

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.ui.Part
import dev.armyja.cindylite.ui.addParts
import dev.armyja.cindylite.ui.foldLabel
import dev.armyja.cindylite.ui.historyParts
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun longReplies(at: Long): List<Part> {
    val messages = listOf(
        Message("question", "user", "核对长消息。\n".repeat(10), at, canFork = true),
        Message("result", "assistant", "列出检查结果。\n".repeat(14), at)
    )
    return historyParts(messages, emptySet(), messages.map { message -> buildList { addParts(message) } },
        replyColumns = 34, followedByUser = true)
}

private data class HeaderMark(val text: String, val x: Int, val y: Int)

private fun SemanticsNode.collectMarks(out: MutableList<HeaderMark>) {
    config.getOrNull(SemanticsProperties.Text)?.forEach {
        out += HeaderMark(it.text, positionInRoot.x.roundToInt() + size.width / 2,
            positionInRoot.y.roundToInt() + size.height / 2)
    }
    children.forEach { it.collectMarks(out) }
}

/** Measure rendered text in the real cards, including a late overflow decision.
 * Use unclipped positions so narrow viewports check every row in the scroll container. */
@Composable
internal fun CheckHeaderPositions(sample: List<Part>, setExpanded: (Map<String, Boolean>) -> Unit) {
    val root = LocalView.current as? RootForTest
    LaunchedEffect(root, sample) {
        val clock = Regex("""\p{Nd}{2}:\p{Nd}{2}""")
        val ids = sample.filter { it.automation != null || it.dispatch != null || it.fold != null }
            .filter { it.fullText.contains('\n') }.associate { it.key.substringBeforeLast('/') to true }
        val columns = mutableSetOf<Int>()
        val counts = mutableListOf<Int>()
        var ok = ids.size == 4
        var initial = emptyList<HeaderMark>()
        for (open in listOf(false, true, false)) {
            setExpanded(if (open) ids else emptyMap())
            repeat(5) { withFrameNanos { } }
            val marks = mutableListOf<HeaderMark>()
            root?.semanticsOwner?.unmergedRootSemanticsNode?.collectMarks(marks)
            val times = marks.filter { clock.matches(it.text) }
            val labels = marks.filter { it.text == foldLabel(open) }
            val mine = marks.filter { it.text == tr(R.string.chat_me) }
            columns += times.map { it.x }
            counts += labels.size
            ok = ok && times.size == sample.size && labels.size == ids.size && mine.size == 2 &&
                labels.all { label -> times.any { abs(it.y - label.y) <= 2 && label.x < it.x } } &&
                labels.any { label -> mine.any { abs(it.y - label.y) <= 2 && label.x < it.x } }
            if (initial.isEmpty()) initial = times
            if (!open) ok = ok && initial == times
        }
        Log.i("CindyLiteQA", "headers=${ok && columns.size == 1} rows=${initial.size} folds=$counts x=$columns")
    }
}
