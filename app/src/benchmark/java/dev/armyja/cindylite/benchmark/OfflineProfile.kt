package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.auth.AccountPortrait
import dev.armyja.cindylite.ui.ProfileHeader
import dev.armyja.cindylite.ui.RosterSearch

/** The production headers with synthetic identities. Confirming only swaps local samples. */
@Composable
internal fun OfflineProfile(narrow: Boolean) {
    val profiles = remember {
        listOf(
            AccountPortrait("sample-a", "Alex · Chen", null,
                "alex.chen+mobile.workspace.long.address@engineering.example.invalid", "Design Lab"),
            AccountPortrait("sample-b", "小安", null, "an@example.org"),
            AccountPortrait("sample-c", "sample@example.org", null, "sample@example.org")
        )
    }
    var index by remember { mutableIntStateOf(0) }
    var query by remember(index) { mutableStateOf<String?>(null) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = if (narrow) 320.dp else 640.dp).fillMaxWidth()
            .verticalScroll(rememberScrollState())) {
            Box(Modifier.padding(horizontal = 16.dp)) {
                ProfileHeader(profiles[index], true) { index = (index + 1) % profiles.size }
            }
            HorizontalDivider()
            RosterSearch(query) { query = it }
        }
    }
}
