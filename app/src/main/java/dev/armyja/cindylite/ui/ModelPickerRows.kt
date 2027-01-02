package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tr

@Composable
internal fun ModelProviderTile(
    option: ModelOption?,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val title = option?.providerName ?: tr(R.string.model_all_providers)
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(if (selected) colors.primaryContainer else colors.surfaceContainerLow)
            .then(if (selected) Modifier.border(1.dp, colors.primary, CircleShape) else Modifier)
            .semantics { contentDescription = title }
            .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (option == null) Icon(Icons.Rounded.GridView, null, Modifier.size(23.dp))
        else ProviderIcon(option, Modifier.size(24.dp))
    }
}

@Composable
internal fun ModelPickerRow(
    line: PickerLine,
    initialEffort: String?,
    source: String?,
    enabled: Boolean,
    notice: String? = null,
    onClick: () -> Unit
) {
    val option = line.option
    val selected = line.selected
    val engine = modelEngine(option.agent)
    val sourceTokens = source?.split(" · ")?.map { it.trim() }.orEmpty()
    val hint = listOfNotNull(
        source?.takeIf(String::isNotBlank),
        engine.takeUnless { it.isBlank() || it in sourceTokens },
        line.effort.takeIf(String::isNotBlank)?.let(::effortName)
    ).joinToString(" · ")
    val colors = MaterialTheme.colorScheme
    val description = buildList {
        add(option.label)
        if (hint.isNotBlank()) add(hint)
        if (line.isCurrent(initialEffort)) add(tr(R.string.model_picker_current))
        if (line.isPending) add(tr(R.string.model_picker_pending))
        notice?.takeIf { it.isNotBlank() }?.let(::add)
        option.unavailable?.takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString(", ")
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = description }
            .heightIn(min = 48.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    option.label,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (option.unavailable == null) colors.onSurface else colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (line.isCurrent(initialEffort)) ModelPickerBadge(tr(R.string.model_picker_current), colors.secondary)
                if (line.isPending) ModelPickerBadge(tr(R.string.model_picker_pending), colors.primary)
            }
            if (hint.isNotEmpty()) {
                Text(hint, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            notice?.takeIf { it.isNotBlank() }?.let { note ->
                Text(note, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            option.unavailable?.takeIf { it.isNotBlank() }?.let { reason ->
                Text(reason, style = MaterialTheme.typography.bodySmall, color = colors.error,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selected) {
            Icon(Icons.Rounded.Check, null, Modifier.size(20.dp), tint = colors.primary)
        }
    }
}

@Composable
private fun ModelPickerBadge(text: String, color: androidx.compose.ui.graphics.Color) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.background(colors.surfaceContainerHigh, CircleShape).padding(horizontal = 5.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = color,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
            maxLines = 1
        )
    }
}
