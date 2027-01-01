package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.taskLink
import dev.armyja.cindylite.ui.MessageSelection
import dev.armyja.cindylite.ui.OwnMessageActions
import dev.armyja.cindylite.ui.OwnMessageDropdown
import dev.armyja.cindylite.ui.quotedDraft
import dev.armyja.cindylite.ui.revisionOptions

/** The real task dropdown and revision policy. Replace destructive callbacks with a receipt. */
@Composable
internal fun OfflineOwnMenu() {
    val rows = remember {
        (1..3).map { Message("sample-$it", "user", "示例消息 $it", it.toLong(), "client-$it",
            canFork = true, canEdit = true) }
    }
    var status by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf("草稿") }
    Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.End) {
        rows.forEach { row ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(64.dp)) {
                Text(row.text)
                OwnMessageDropdown(row.id, row.clientId) {
                    val selection = MessageSelection(row.text, row.id, row.clientId, true)
                    OwnMessageActions(taskLink("fixture", "offline", row.clientId),
                        revisionOptions(rows, selection, false),
                        { draft = requireNotNull(quotedDraft(draft, row.text, false)) }
                    ) { status = row.id + " " + (it?.name ?: "SELECT") }
                }
            }
        }
        Text(status)
        Text(draft)
    }
}
