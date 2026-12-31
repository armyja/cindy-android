package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.auth.AccountChoice
import dev.armyja.cindylite.tr

@Composable
internal fun SavedAccounts(vm: LiteModel) {
    if (vm.savedAccounts.isEmpty()) return
    var removing by remember { mutableStateOf<AccountChoice?>(null) }
    Text(tr(R.string.accounts_saved), style = MaterialTheme.typography.labelLarge)
    vm.savedAccounts.forEach { account ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { vm.resumeAccount(account.id) }, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.AccountCircle, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(account.label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { removing = account }) {
                Icon(Icons.Rounded.Close, tr(R.string.accounts_remove), Modifier.size(19.dp))
            }
        }
    }
    HorizontalDivider(Modifier.padding(vertical = 10.dp))
    removing?.let { account ->
        LiteAlertDialog(onDismissRequest = { removing = null },
            title = { Text(tr(R.string.accounts_remove)) },
            text = { Text(tr(R.string.accounts_forget, account.label)) },
            confirmButton = { TextButton(onClick = { removing = null; vm.forgetAccount(account.id) }) {
                Text(tr(R.string.accounts_remove))
            } }, dismissButton = { TextButton(onClick = { removing = null }) { Text(tr(R.string.wb_cancel)) } })
    }
}

@Composable
internal fun MembershipPicker(vm: LiteModel) {
    if (vm.memberships.isEmpty()) return
    LiteAlertDialog(onDismissRequest = vm::cancelLogin, title = { Text(tr(R.string.accounts_select)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                vm.memberships.forEach { item ->
                    TextButton(onClick = { vm.chooseMembership(item.id) }, modifier = Modifier.fillMaxWidth()) {
                        Text(item.label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = vm::cancelLogin) { Text(tr(R.string.wb_cancel)) } })
}
