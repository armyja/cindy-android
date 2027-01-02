package dev.armyja.cindylite.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.appLanguage
import dev.armyja.cindylite.selectLanguage
import dev.armyja.cindylite.supportedLanguages
import dev.armyja.cindylite.tr
import java.util.Locale

@Composable
internal fun LanguagePreference() {
    val activity = LocalActivity.current ?: return
    val choices = remember(activity) { listOf("") + activity.supportedLanguages() }
    val current = activity.appLanguage()
    fun name(tag: String): String = if (tag.isEmpty()) tr(R.string.lang_system)
        else Locale.forLanguageTag(tag).let { it.getDisplayName(it) }
    val colors = MaterialTheme.colorScheme
    var showing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { showing = true }
        .semantics(mergeDescendants = true) {}
        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Language, null, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
        Text(tr(R.string.lang_title), Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Text(name(current), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
    }
    if (showing) LiteAlertDialog(onDismissRequest = { showing = false },
        title = { Text(tr(R.string.lang_title)) },
        text = {
            Column {
                for (tag in choices) {
                    Row(Modifier.fillMaxWidth().selectable(tag == current, role = Role.RadioButton) {
                        showing = false
                        activity.selectLanguage(tag)
                    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = current == tag, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(name(tag))
                    }
                }
            }
        },
        confirmButton = { TextButton({ showing = false }) { Text(tr(R.string.lite_cancel)) } })
}
