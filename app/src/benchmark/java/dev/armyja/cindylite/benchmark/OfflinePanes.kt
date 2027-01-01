package dev.armyja.cindylite.benchmark

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.ui.ConversationPanes
import dev.armyja.cindylite.ui.RosterRow
import dev.armyja.cindylite.ui.RosterSearch

/** --ez panes true. Real window breakpoints and chat views, isolated in-memory conversations. */
@Composable
internal fun OfflinePanes(finish: () -> Unit) {
    var group by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val page = if (group == null) Page.TASKS else Page.ROOM
    ConversationPanes(Tab.PEOPLE, page, linked = false, localBuddy = false, onBack = {
        if (group == null) finish() else group = null
    }, list = { dual ->
        RosterSearch(query) { query = it }
        val names = listOf("离线伙伴", "离线测试群")
        val rows = names.filter { it.contains(query.orEmpty().trim()) }
        rows.forEachIndexed { index, name ->
            val isGroup = name == names.last()
            RosterRow(index, rows.size, name, if (isGroup) "收到，@小林" else "收到，稍后查看。",
                isGroup, unread = false, stamp = "10:32", active = (group == isGroup).takeIf { dual }) {
                group = isGroup
            }
        }
    }) { back ->
        if (group == true) OfflineGroup(back) else OfflineBuddy(onClose = back)
    }
}
