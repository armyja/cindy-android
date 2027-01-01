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

/** Verify that the pull-to-refresh indicator never intercepts the middle chip. */
@Composable
internal fun OfflineFilters() {
    var project by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<Group?>(null) }
    var period by remember { mutableStateOf<Period?>(null) }
    var count by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Text("Refreshes $count", Modifier.padding(16.dp))
        BoardFilters(listOf("demo", "sample"), project, status, period,
            { project = it }, { status = it }, { period = it })
        BoardRefresh(false, { count++ }) {
            LazyColumn(Modifier.fillMaxSize()) {
                items(30) { Text("Task $it", Modifier.fillMaxWidth().padding(16.dp)) }
            }
        }
    }
}
