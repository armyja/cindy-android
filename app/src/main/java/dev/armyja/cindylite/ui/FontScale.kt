package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.FormatSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import java.text.NumberFormat
import java.util.Locale

private val fontSizes = floatArrayOf(.85f, .93f, 1f, 1.10f, 1.22f)
private val fontLabels = intArrayOf(R.string.font_small, R.string.font_smaller, R.string.font_system,
    R.string.font_larger, R.string.font_large)

internal fun fontFactor(index: Int): Float = fontSizes.getOrNull(index) ?: 1f

@Composable
internal fun FontScalePreference(value: Int, change: (Int) -> Unit) {
    val current = value.takeIf { it in fontSizes.indices } ?: 2
    var pending by rememberSaveable(current) { mutableStateOf<Int?>(null) }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { pending = current }
        .semantics(mergeDescendants = true) {}
        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.FormatSize, null, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
        Text(tr(R.string.font_title), Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Text(tr(fontLabels[current]), Modifier.widthIn(max = 112.dp), style = type.bodyMedium,
            color = colors.onSurfaceVariant)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
    }

    val preview = pending ?: return
    val language = uiLanguageTag()
    val percent = remember(language) { NumberFormat.getPercentInstance(Locale.forLanguageTag(language)) }
    // Base the sample on Android's scale so opening the dialog twice never compounds the app preference.
    val sample = Density(LocalDensity.current.density, LocalConfiguration.current.fontScale * fontFactor(preview))
    LiteAlertDialog(
        onDismissRequest = { pending = null },
        title = { Text(tr(R.string.font_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Surface(shape = RoundedCornerShape(12.dp), color = colors.surface) {
                    CompositionLocalProvider(LocalDensity provides sample) {
                        Text(tr(R.string.font_sample), Modifier.fillMaxWidth().padding(14.dp),
                            style = type.bodyLarge)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Column(Modifier.selectableGroup()) {
                    fontLabels.forEachIndexed { index, label ->
                        val selected = index == preview
                        Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) {
                            pending = index
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            RadioButton(selected, onClick = null)
                            Text(tr(label), Modifier.weight(1f), style = type.bodyLarge,
                                color = if (selected) colors.primary else colors.onSurface)
                            Text(percent.format(fontFactor(index).toDouble()), style = type.bodyMedium,
                                color = colors.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = { pending = null }) { Text(tr(R.string.lite_cancel)) } },
        confirmButton = {
            TextButton(onClick = {
                pending = null
                if (preview != current) change(preview)
            }) { Text(tr(R.string.font_apply)) }
        },
    )
}
