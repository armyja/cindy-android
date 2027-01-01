package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.ui.BuddyInput
import dev.armyja.cindylite.ui.ComposerMediaPicker
import dev.armyja.cindylite.ui.ModelComposer
import dev.armyja.cindylite.ui.composerModelLabel

/** Shared production editor, fictional roster and a local serialization echo. Never sends anything. */
@Composable
internal fun OfflineComposer() {
    var worker by remember { mutableStateOf(false) }
    val drafts = remember { mutableStateMapOf<Boolean, Pair<String, List<BuddyReference>>>() }
    val loads = remember { mutableStateMapOf<Boolean, Int>() }
    var echo by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!worker, { worker = false }, label = { Text("任务样例") })
            FilterChip(worker, { worker = true }, label = { Text("成员样例") })
        }
        key(worker) {
            val active = worker
            val roster = remember {
                if (active) listOf(Buddy("bot_review", "Rita", ""))
                else listOf(Buddy("bot_alpha1", "Mia", ""), Buddy("bot_alpha2", "Mia", ""), Buddy("bot_bravo", "Finn", ""))
            }
            val (text, refs) = drafts[active] ?: ("" to emptyList())
            val input = BuddyInput(active, refs, {
                loads[active] = (loads[active] ?: 0) + 1
                roster
            }) { next, tags -> drafts[active] = next to tags }
            Text("读取 ${loads[active] ?: 0} · 引用 ${refs.size}", Modifier.padding(horizontal = 16.dp))
            Text(echo, Modifier.padding(16.dp), maxLines = 2)
            Spacer(Modifier.weight(1f))
            ModelComposer(text, connected = true, sending = false, running = active,
                placeholder = if (active) tr(R.string.worker_input_placeholder) else tr(R.string.chat_task_prompt),
                model = composerModelLabel("Model A", "high"), showModels = { echo = "选择模型" },
                files = emptyList(), remove = {}, voiceTarget = { false },
                onDraft = { drafts[active] = it to emptyList() }, submit = {
                    echo = buddyPrompt(text, refs, roster).text
                    drafts.remove(active)
                }, stop = { echo = "确认停止" }, providerId = "openai", mentions = input,
                sendLabel = tr(if (active) R.string.worker_input_send else R.string.chat_send),
                stopLabel = tr(if (active) R.string.worker_input_stop else R.string.chat_stop)
            ) {
                ComposerMediaPicker(TaskAttachment.MAX_BYTES, true) {}
            }
        }
    }
}
