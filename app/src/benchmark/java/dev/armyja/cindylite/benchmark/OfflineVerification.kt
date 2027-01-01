package dev.armyja.cindylite.benchmark

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ToolResult
import dev.armyja.cindylite.tasks.label
import dev.armyja.cindylite.tasks.originalCommand
import dev.armyja.cindylite.ui.ToolDetailSheet
import dev.armyja.cindylite.ui.ToolEntry
import dev.armyja.cindylite.ui.LocalContinuousMotion
import kotlinx.coroutines.delay
import org.json.JSONObject

internal fun countVisible(view: android.view.View, text: String): Int {
    fun count(node: SemanticsNode): Int =
        (node.config.getOrNull(SemanticsProperties.Text)?.count { it.text == text } ?: 0) +
            node.children.sumOf { count(it) }
    return (view as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode?.let(::count) ?: 0
}

private fun SemanticsNode.countLabels(visible: MutableSet<String>) {
    config.getOrNull(SemanticsProperties.Text)?.forEach { visible.remove(it.text) }
    children.forEach { it.countLabels(visible) }
}

@Composable
internal fun OfflineCommands(checked: ((String) -> Unit)? = null) {
    val samples = remember { listOf(
        "rg -n 'rememberInfiniteTransition|withFrameNanos' ui/",
        "rg 'Session|IN_PROGRESS|Running' ui/TaskBoard.kt",
        "rg 'class|fun|volatile' ui/SmoothProse.kt",
        "rg VisibleTimer ui/One.kt; rg LocalMotion ui/Two.kt",
        "git -C project diff --stat",
        "cd project && cat docs/README.md"
    ) }
    val calls = remember { samples.mapIndexed { index, cmd ->
        ToolCall("command-$index", "sample-$index", "exec_command",
            JSONObject().put("cmd", cmd).toString(), result = ToolResult("result-$index", "OK"))
    } }
    var open by remember { mutableStateOf<ToolCall?>(null) }
    Column { for (call in calls) ToolEntry(call, false) { open = call } }
    open?.let { ToolDetailSheet(it, null, false) { open = null } }
    if (checked != null) {
        val root = LocalView.current as? RootForTest
        LaunchedEffect(root) {
            delay(450)
            val labels = calls.map { it.label().action }.toMutableSet()
            val total = labels.size
            root?.semanticsOwner?.unmergedRootSemanticsNode?.countLabels(labels)
            val original = samples.indices.count { calls[it].originalCommand() == samples[it] }
            checked("unique=$total visible=" + (total - labels.size) + " originals=$original")
        }
    }
}

// Run only fictional fixtures. No accessibility, pointer injection, network or production data.
@Composable
internal fun OfflineVerification(done: () -> Unit) {
    val motion by rememberUpdatedState(LocalContinuousMotion.current)
    var rings by remember { mutableStateOf("") }
    var stream by remember { mutableStateOf("") }
    var buddy by remember { mutableStateOf("") }
    when {
        buddy.isEmpty() -> OfflineCompanionReplies { buddy = it }
        rings.isEmpty() -> OfflineRunning { rings = "motion=$motion $it" }
        stream.isEmpty() -> OfflineSmooth { stream = it }
        else -> OfflineCommands {
            Log.i("CindyLiteQA", "$buddy $rings $stream $it")
            done()
        }
    }
}
