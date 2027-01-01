package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.ui.BoardFilters
import dev.armyja.cindylite.ui.BoardRefresh
import dev.armyja.cindylite.ui.Group
import dev.armyja.cindylite.ui.Period
import dev.armyja.cindylite.ui.WorkbenchSearch
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.R

/** Verify that the pull-to-refresh indicator never intercepts the middle chip. */
@Composable
internal fun OfflineFilters() {
    var project by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<Group?>(null) }
    var period by remember { mutableStateOf<Period?>(null) }
    var count by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        WorkbenchSearch(query, tr(R.string.board_search_hint), { query = it },
            searchLabel = tr(R.string.wb_search_tasks)) {
            Text("Refreshes $count", Modifier.padding(horizontal = 6.dp))
        }
        BoardFilters(listOf("demo", "sample"), project, status, period,
            { project = it }, { status = it }, { period = it })
        BoardRefresh(onRefresh = { count++; kotlinx.coroutines.delay(1_600) }) {
            LazyColumn(Modifier.fillMaxSize(), overscrollEffect = null) {
                items(30) {
                    if ("Task $it".contains(query.orEmpty().trim(), true))
                        Text("Task $it", Modifier.fillMaxWidth().padding(16.dp))
                }
            }
        }
    }
}
