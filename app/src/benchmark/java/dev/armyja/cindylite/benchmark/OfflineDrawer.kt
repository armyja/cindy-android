package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.auth.AccountPortrait
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.ui.AccountButton
import dev.armyja.cindylite.ui.AccountDrawer

/** Real drawer and avatar. Actions record their target locally, without opening accounts or URLs. */
@Composable
internal fun OfflineDrawer(dark: Boolean, onTheme: (Boolean) -> Unit) {
    val portrait = remember { AccountPortrait("demo", "Alex", null) }
    var action by rememberSaveable { mutableStateOf("TASKS") }
    val colors = MaterialTheme.colorScheme
    AccountDrawer(account = "alex@example.invalid", portrait = portrait, dark = dark,
        onTheme = {
            action = if (it) "DARK" else "LIGHT"
            onTheme(it)
        },
        navigate = { action = it.name },
        switch = { action = "SWITCH" },
        github = { action = "GITHUB" }
    ) {
        Column(Modifier.fillMaxSize().background(colors.background)) {
            Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 10.dp, top = 2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                AccountButton()
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    Row(Modifier.clip(CircleShape).clickable(role = Role.Button) { action = "ALL_DEVICES" }
                        .heightIn(min = 48.dp).padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).background(colors.secondary, CircleShape))
                        Text(tr(R.string.wb_all_devices), Modifier.padding(horizontal = 6.dp).weight(1f, fill = false),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium,
                            color = colors.onSurface)
                        Icon(Icons.Rounded.KeyboardArrowDown, tr(R.string.wb_select_device),
                            Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                    }
                }
                IconButton(onClick = { action = "SEARCH" }) {
                    Icon(Icons.Rounded.Search, tr(R.string.wb_search_tasks), Modifier.size(22.dp))
                }
                IconButton(onClick = { action = "NEW_TASK" }) {
                    Icon(Icons.Rounded.AddCircle, tr(R.string.wb_new_task), Modifier.size(26.dp), tint = colors.primary)
                }
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(action, style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}
