package dev.armyja.cindylite.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.BuddyField
import dev.armyja.cindylite.tasks.BuddyPanel
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun BuddyMarkdown(text: String, modifier: Modifier = Modifier) {
    if (text.isBlank()) return
    Column(modifier.fillMaxWidth()) { MarkdownBody(text, startsInCode = false, error = false) }
}

@Composable
internal fun BuddyDynamicFields(
    panel: BuddyPanel,
    fields: List<BuddyField>,
    draft: Map<String, Any>,
    enabled: Boolean,
    onChange: (BuddyField, Any) -> Unit
) {
    for (field in fields) {
        if (field.id == "confirmName" && (panel.id == "delete" || panel.action?.destructive == true)) continue
        key(field.id) {
            BuddyDynamicField(panel, field, draft, enabled, onChange)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuddyDynamicField(
    panel: BuddyPanel,
    field: BuddyField,
    draft: Map<String, Any>,
    enabled: Boolean,
    onChange: (BuddyField, Any) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val label = field.label.ifBlank { field.id } + if (field.required) " *" else ""
    when {
        field.id == "avatarImageBase64" -> Column(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            BuddyPortraitField(
                value = buddySettingsEffectiveValue(panel, field, draft) as? String ?: "",
                enabled = enabled,
                onChange = { onChange(field, it) }
            )
        }
        field.id == "portrait" && panel.portraits.isNotEmpty() -> Column(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            val selected = (buddySettingsEffectiveValue(panel, field, draft) as? String).orEmpty()
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                panel.portraits.entries.forEachIndexed { index, portrait ->
                    BuddyPortraitChoice(
                        uri = portrait.value,
                        index = index,
                        isSelected = selected == portrait.key,
                        enabled = enabled
                    ) { onChange(field, portrait.key) }
                }
            }
        }
        field.kind == "toggle" -> Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                label,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant
            )
            val checked = buddySettingsEffectiveValue(panel, field, draft) as? Boolean ?: false
            Switch(
                checked = checked,
                onCheckedChange = { onChange(field, it) },
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = field.label }
            )
        }
        field.kind == "select" -> Column(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            val current = (buddySettingsEffectiveValue(panel, field, draft) as? String).orEmpty()
            if (field.options.isEmpty()) {
                Text(tr(R.string.buddy_settings_field_unsupported), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            } else {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for ((value, optionLabel) in field.options) {
                        FilterChip(
                            selected = value == current,
                            onClick = { onChange(field, value) },
                            enabled = enabled,
                            label = {
                                Text(optionLabel.ifBlank { value }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        )
                    }
                }
            }
        }
        field.kind == "text" || field.kind == "multiline" -> {
            val value = (buddySettingsEffectiveValue(panel, field, draft) as? String).orEmpty()
            val multiline = field.kind == "multiline"
            OutlinedTextField(
                value = value,
                onValueChange = { onChange(field, it) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                enabled = enabled,
                label = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                singleLine = !multiline,
                minLines = if (multiline) 3 else 1,
                maxLines = if (multiline) 8 else 1
            )
        }
        else -> Column(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            Text(tr(R.string.buddy_settings_field_unsupported), style = MaterialTheme.typography.bodySmall,
                color = colors.error)
        }
    }
}

@Composable
private fun BuddyPortraitChoice(
    uri: String,
    index: Int,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val bitmap by produceState<Bitmap?>(initialValue = null, uri) {
        this.value = withContext(Dispatchers.Default) { decodePortrait(uri) }
    }
    val label = tr(R.string.buddy_settings_portrait_option, index + 1)
    Box(
        Modifier
            .size(56.dp)
            .clip(CircleShape)
            .border(if (isSelected) 2.dp else 1.dp,
                if (isSelected) colors.primary else colors.outlineVariant, CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
                this.selected = isSelected
            },
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap!!.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize().clip(CircleShape),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(
                Modifier.fillMaxSize().clip(CircleShape)
                    .padding(10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    (index + 1).toString(),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant
                )
            }
        }
    }
}

private fun decodePortrait(uri: String): Bitmap? {
    if (!uri.startsWith("data:image/png;base64,") && !uri.startsWith("data:image/jpeg;base64,")) return null
    if (uri.length > 220_000) return null
    return try {
        val bytes = Base64.decode(uri.substringAfter(','), Base64.DEFAULT)
        if (bytes.isEmpty() || bytes.size > 160_000) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    }
}
