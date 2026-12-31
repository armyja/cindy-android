package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.SetupInfo
import dev.armyja.cindylite.tasks.SetupPhase
import dev.armyja.cindylite.tasks.setupName
import dev.armyja.cindylite.tr

/** This is deliberately a read-only status card. No remote strings are rendered as Markdown. */
@Composable
internal fun SetupInfoCard(info: SetupInfo, computerName: String) {
    val plugin = info.kind == "plugin_setup"
    if (!plugin && info.kind != "input_handoff") return
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val title = if (plugin) info.name?.let { tr(R.string.setup_info_named, it) } ?: tr(R.string.setup_info_plugin)
        else tr(R.string.setup_info_input)
    val progress = when {
        plugin && info.steps.isNotEmpty() -> tr(R.string.setup_info_progress, info.completed, info.steps.size)
        !plugin && info.stepNumber != null -> tr(R.string.setup_info_number, info.stepNumber)
        else -> null
    }
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(16.dp), color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (plugin) Icons.Rounded.Extension else Icons.Rounded.Lock, null,
                    Modifier.size(19.dp), tint = colors.primary)
                Text(title, Modifier.weight(1f), style = typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (progress != null) Text(progress, style = typography.labelMedium, color = colors.primary)
            }
            // Keep the current work in view on a narrow screen. The header counts the full group list.
            val active = info.steps.indexOfFirst { it.phase != SetupPhase.DONE }
            val first = (active - 1).coerceIn(0, (info.steps.size - 3).coerceAtLeast(0))
            info.steps.drop(first).take(3).forEachIndexed { index, step ->
                val done = step.phase == SetupPhase.DONE
                val tone = when (step.phase) {
                    SetupPhase.DONE -> colors.secondary
                    SetupPhase.FAILED -> colors.error
                    SetupPhase.WAITING, SetupPhase.PENDING -> colors.tertiary
                    else -> colors.onSurfaceVariant
                }
                Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Icon(if (done) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                        null, Modifier.size(15.dp), tint = tone)
                    Text(tr(R.string.setup_info_order, first + index + 1, tr(step.action.label)),
                        Modifier.weight(1f), style = typography.bodySmall)
                    Text(tr(step.phase.label), style = typography.labelMedium, color = tone)
                }
            }
            if (!plugin && info.phase != null) {
                Text(tr(info.phase.label), style = typography.labelMedium, color = colors.tertiary)
            }
            val name = setupName(computerName)
            Text(if (name == null) tr(R.string.setup_info_continue) else tr(R.string.setup_info_computer, name),
                style = typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}
