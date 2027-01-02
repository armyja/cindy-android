package dev.armyja.cindylite.benchmark

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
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

internal const val HEADER_BOUNDS = "header-bounds"

private data class HeaderMark(val text: String, val left: Int, val width: Int, val y: Int) {
    val x get() = left + width / 2
    val right get() = left + width
    fun sameLine(other: HeaderMark) = abs(y - other.y) <= 2
}

private fun SemanticsNode.collectMarks(out: MutableList<HeaderMark>) {
    if (config.getOrNull(SemanticsProperties.TestTag) == HEADER_BOUNDS) {
        out += HeaderMark(HEADER_BOUNDS, positionInRoot.x.roundToInt(), size.width, 0)
    }
    config.getOrNull(SemanticsProperties.Text)?.forEach {
        out += HeaderMark(it.text, positionInRoot.x.roundToInt(), size.width,
            positionInRoot.y.roundToInt() + size.height / 2)
    }
    config.getOrNull(SemanticsProperties.ContentDescription)?.forEach {
        if (it == tr(R.string.group_actions)) {
            out += HeaderMark(it, positionInRoot.x.roundToInt(), size.width,
                positionInRoot.y.roundToInt() + size.height / 2)
        }
    }
    children.forEach { it.collectMarks(out) }
}

/** Measure rendered text in the real cards, including a late overflow decision.
 * Use unclipped positions so narrow viewports check every row in the scroll container. */
@Composable
internal fun CheckHeaderPositions(sample: List<Part>, setExpanded: (Map<String, Boolean>) -> Unit) {
    val root = LocalView.current as? RootForTest
    val maxNameGap = with(LocalDensity.current) { 10.dp.roundToPx() }
    val cardInset = with(LocalDensity.current) { 8.dp.roundToPx() }
    val dotInset = with(LocalDensity.current) { 3.dp.roundToPx() }
    LaunchedEffect(root, sample, maxNameGap, cardInset, dotInset) {
        val clock = Regex("""\p{Nd}{2}:\p{Nd}{2}""")
        val ids = sample.filter { it.automation != null || it.dispatch != null || it.fold != null }
            .filter { it.fullText.contains('\n') }.associate { it.key.substringBeforeLast('/') to true }
        val left = mutableSetOf<Int>()
        val right = mutableSetOf<Int>()
        val withMenu = mutableSetOf<Int>()
        val cards = mutableSetOf<Int>()
        val insets = mutableSetOf<Int?>()
        val counts = mutableListOf<Int>()
        var ok = ids.size == 4
        var initial = emptyList<HeaderMark>()
        for (open in listOf(false, true, false)) {
            setExpanded(if (open) ids else emptyMap())
            repeat(5) { withFrameNanos { } }
            val marks = mutableListOf<HeaderMark>()
            root?.semanticsOwner?.unmergedRootSemanticsNode?.collectMarks(marks)
            val times = marks.filter { clock.matches(it.text) }.sortedBy { it.y }
            val labels = marks.filter { it.text == foldLabel(open) }
            val edge = marks.singleOrNull { it.text == HEADER_BOUNDS }?.right
            val menus = marks.filter { it.text == tr(R.string.group_actions) }
            val authors = marks.filter { it.text == "Cindy" }
            counts += labels.size
            ok = ok && times.size == sample.size && labels.size == ids.size && menus.size == 1 &&
                authors.size == 2 && marks.none { it.text == tr(R.string.chat_me) }
            var leftFolds = 0
            var rightFolds = 0
            var cardFolds = 0
            for ((row, time) in sample.zip(times)) {
                val label = labels.singleOrNull(time::sameLine)
                val author = authors.singleOrNull(time::sameLine)
                val menu = menus.singleOrNull(time::sameLine)
                when {
                    row.role == "assistant" -> {
                        left += time.x
                        ok = ok && author != null && time.left - author.right in 0..maxNameGap
                        if (label != null && label.left >= time.right) leftFolds++
                    }
                    row.role == "user" && row.automation == null -> {
                        if (row.ownTaskInput) {
                            withMenu += time.x
                            ok = ok && menu != null && edge != null && abs(edge - menu.right) <= 1 &&
                                abs(menu.left - time.right - dotInset) <= 1 && abs(menu.width / 6 - dotInset) <= 1
                        } else {
                            right += time.x
                            ok = ok && menu == null && edge != null && abs(edge - time.right) <= 1
                        }
                        if (label != null && time.left - label.right in 0..maxNameGap) rightFolds++
                    }
                    else -> {
                        cards += time.x
                        insets += edge?.minus(time.right)
                        ok = ok && edge != null && abs(edge - time.right - cardInset) <= 1
                        if (label != null && time.left - label.right in 0..maxNameGap) cardFolds++
                    }
                }
            }
            ok = ok && leftFolds == 1 && rightFolds == 1 && cardFolds == 2
            if (initial.isEmpty()) initial = times
            if (!open) ok = ok && initial == times
        }
        ok = ok && left.size == 1 && right.size == 1 && withMenu.size == 1 && cards.size == 1 &&
            left.single() < right.single() && left.single() < cards.single()
        Log.i("CindyLiteQA", "headers=$ok rows=${initial.size} folds=$counts left=$left right=$right menu=$withMenu cards=$cards inset=$insets")
    }
}
