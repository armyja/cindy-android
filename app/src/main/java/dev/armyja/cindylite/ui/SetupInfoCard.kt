package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.SetupDecision
import dev.armyja.cindylite.tasks.SetupInfo
import dev.armyja.cindylite.tasks.SetupPhase
import dev.armyja.cindylite.tasks.setupName
import dev.armyja.cindylite.tr
import kotlinx.coroutines.delay

/** Only local labels and screened names are shown. The computer owns all input fields. */
@Composable
internal fun SetupInfoCard(
    info: SetupInfo,
    computerName: String,
    enabled: Boolean,
    submitting: Boolean,
    decide: (SetupInfo, SetupDecision) -> Unit,
    error: String?
) {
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
    Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
        shape = RoundedCornerShape(14.dp), color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
            key(info, computerName) {
                SetupFooter(info, setupName(computerName), enabled, submitting, decide, error)
            }
        }
    }
}

@Composable
private fun SetupFooter(
    info: SetupInfo,
    name: String?,
    enabled: Boolean,
    submitting: Boolean,
    decide: (SetupInfo, SetupDecision) -> Unit,
    error: String?
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val action = info.decisions.singleOrNull()?.takeIf { name != null }
    val deadline = info.expiresAt
    fun expiredNow() = deadline != null && System.currentTimeMillis() >= deadline
    var expired by remember { mutableStateOf(expiredNow()) }
    var resumed by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        if (expiredNow()) expired = true
        onPauseOrDispose {
            resumed = false
            confirming = false
        }
    }
    LaunchedEffect(deadline) {
        if (deadline == null) return@LaunchedEffect
        while (!expiredNow()) delay((deadline - System.currentTimeMillis()).coerceIn(1L, 60_000L))
        expired = true
        confirming = false
    }
    val ready = resumed && enabled && !submitting && !expired
    LaunchedEffect(ready) { if (!ready) confirming = false }
    val label = when (action) {
        SetupDecision.CANCEL -> tr(R.string.setup_info_cancel)
        SetupDecision.SKIP -> tr(R.string.setup_info_skip)
        SetupDecision.STAY -> tr(R.string.setup_info_stay)
        null -> null
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f)) {
            if (!expired && info.phase != null) {
                Text(tr(info.phase.label), style = typography.labelMedium, color = colors.tertiary)
            }
            val hint = when {
                !error.isNullOrBlank() -> error
                expired -> tr(R.string.setup_info_expired)
                submitting -> tr(R.string.setup_info_sending)
                name == null -> tr(R.string.setup_info_continue)
                else -> tr(R.string.setup_info_computer, name)
            }
            Text(hint, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = typography.bodySmall,
                color = if (!error.isNullOrBlank()) colors.error else colors.onSurfaceVariant)
        }
        if (label != null && !expired) {
            TextButton({ if (resumed && !expiredNow()) confirming = true }, enabled = ready,
                contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text(label)
            }
        }
    }
    if (confirming && ready && label != null && action != null && name != null) {
        var armed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(android.view.ViewConfiguration.getDoubleTapTimeout().toLong())
            armed = true
        }
        val title = when (action) {
            SetupDecision.CANCEL -> tr(R.string.setup_info_cancel_title)
            SetupDecision.SKIP -> tr(R.string.setup_info_skip_title)
            SetupDecision.STAY -> tr(R.string.setup_info_stay_title)
        }
        val body = when (action) {
            SetupDecision.CANCEL -> tr(R.string.setup_info_cancel_body, name, info.name ?: tr(R.string.setup_info_plugin))
            SetupDecision.SKIP -> tr(R.string.setup_info_skip_body, name)
            SetupDecision.STAY -> tr(R.string.setup_info_stay_body, name)
        }
        LiteAlertDialog(onDismissRequest = { confirming = false },
            title = { Text(title) },
            text = { Text(body) },
            dismissButton = {
                TextButton({ confirming = false }) { Text(tr(R.string.setup_info_back)) }
            },
            confirmButton = {
                val color = if (action == SetupDecision.STAY) colors.primary else colors.error
                TextButton({
                    if (confirming && armed && resumed && !expiredNow()) {
                        confirming = false
                        decide(info, action)
                    }
                }, enabled = armed, colors = ButtonDefaults.textButtonColors(contentColor = color)) { Text(label) }
            })
    }
}
