package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.PermissionSummary
import dev.armyja.cindylite.tasks.TaskPermission
import dev.armyja.cindylite.tasks.reviewSummary
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.delay

/** A decision belongs to this exact request on this desktop connection. Never restore a confirmation. */
@Composable
internal fun PermissionPrompt(
    request: TaskPermission,
    computerName: String,
    enabled: Boolean,
    submitting: Boolean,
    onDecision: (TaskPermission, Boolean) -> Unit,
    error: String? = null,
) {
    if (computerName.isBlank()) {
        PermissionDesktopHint(computerName)
        return
    }
    key(request, computerName) {
        val summary = remember(uiLanguageTag()) { request.reviewSummary() }
        var expanded by remember { mutableStateOf(true) }
        var confirming by remember { mutableStateOf(false) }
        var resumed by remember { mutableStateOf(false) }
        var pressed by remember(enabled, submitting, error) { mutableStateOf(false) }
        val deadline = request.expiresAt
        fun timedOut() = deadline != null && System.currentTimeMillis() >= deadline
        var expired by remember { mutableStateOf(timedOut()) }
        LifecycleResumeEffect(Unit) {
            resumed = true
            if (timedOut()) expired = true
            onPauseOrDispose {
                resumed = false
                confirming = false
            }
        }
        LaunchedEffect(deadline) {
            if (deadline == null) return@LaunchedEffect
            while (!timedOut()) delay((deadline - System.currentTimeMillis()).coerceIn(1L, 60_000L))
            expired = true
        }
        val busy = submitting || pressed
        val ready = resumed && enabled && !busy && !expired
        val risky = request.highRisk || !request.risk.isNullOrBlank()
        val stageTwo = confirming && ready
        var armed by remember(stageTwo) { mutableStateOf(false) }
        LaunchedEffect(stageTwo) {
            if (stageTwo) {
                delay(android.view.ViewConfiguration.getDoubleTapTimeout().toLong())
                armed = true
            }
        }
        LaunchedEffect(ready) { if (!ready) confirming = false }
        val colors = MaterialTheme.colorScheme
        val accent = if (risky) colors.error else colors.primary
        val icon = if (risky) Icons.Rounded.WarningAmber else Icons.Rounded.Shield
        val title = tr(when {
            expired -> R.string.permission_expired
            busy -> R.string.permission_submitting
            stageTwo -> R.string.permission_confirm
            risky -> R.string.permission_high_risk
            else -> R.string.permission_title
        })
        fun collapse() {
            confirming = false
            expanded = false
        }
        fun submit(allow: Boolean) {
            if (!ready || !resumed || pressed || timedOut()) return
            if (allow && risky && (!stageTwo || !confirming || !armed)) return
            pressed = true
            confirming = false
            onDecision(request, allow)
        }

        Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
            shape = RoundedCornerShape(14.dp), color = accent.copy(alpha = .10f)) {
            Row(Modifier.clickable(role = Role.Button, onClickLabel = tr(R.string.permission_open)) {
                expanded = true
            }.heightIn(min = 48.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null, Modifier.size(18.dp), accent)
                Text(title, style = MaterialTheme.typography.labelLarge, color = accent)
                Text(summary.action, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
            }
        }
        if (expanded) LiteDialog(
            onDismissRequest = { if (stageTwo) confirming = false else collapse() },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Surface(Modifier.safeDrawingPadding().padding(horizontal = 12.dp, vertical = 8.dp)
                .widthIn(max = 540.dp).fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = colors.surface) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(icon, null, Modifier.size(21.dp), accent)
                        Text(title, Modifier.weight(1f).semantics { heading(); liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.titleMedium, color = accent)
                        IconButton(onClick = ::collapse) {
                            Icon(Icons.Rounded.KeyboardArrowDown, tr(R.string.permission_collapse))
                        }
                    }
                    // A second review begins at the top. No action is placed over unreviewed input.
                    key(stageTwo) {
                        val chunks = remember(request.input) {
                            request.input.split('\n').chunked(48).map { it.joinToString("\n") }
                        }
                        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(),
                            contentPadding = PaddingValues(bottom = 8.dp)) {
                            item {
                                ActionSummary(summary, request.toolName, computerName)
                                request.description?.takeIf(String::isNotBlank)?.let {
                                    Evidence(R.string.permission_reason, it)
                                }
                                if (risky) Evidence(R.string.permission_risk,
                                    request.risk?.takeIf(String::isNotBlank) ?: tr(R.string.permission_risk_fallback),
                                    warning = true)
                                Text(tr(R.string.permission_arguments), Modifier.padding(bottom = 5.dp),
                                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            }
                            items(chunks) { part ->
                                Surface(color = colors.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                                    SelectionContainer {
                                        Text(part, Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr))
                                    }
                                }
                            }
                            item {
                                val message = when {
                                    expired -> tr(R.string.permission_expired_hint)
                                    busy -> tr(R.string.permission_submitting)
                                    !enabled -> tr(R.string.permission_unavailable)
                                    !error.isNullOrBlank() -> error
                                    stageTwo -> tr(R.string.permission_confirm_hint)
                                    else -> tr(R.string.permission_once_hint)
                                }
                                Text(message, Modifier.padding(vertical = 10.dp).semantics {
                                    liveRegion = LiveRegionMode.Polite
                                }, style = MaterialTheme.typography.bodySmall,
                                    color = if (stageTwo || !error.isNullOrBlank()) colors.error else colors.onSurfaceVariant)
                                if (!expired) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val action = Modifier.weight(1f).heightIn(min = 48.dp)
                                    val padding = PaddingValues(10.dp)
                                    if (stageTwo) {
                                        // A second tap in the initial allow position goes back, never approves.
                                        Button(onClick = { submit(true) }, enabled = armed, modifier = action, contentPadding = padding,
                                            colors = ButtonDefaults.buttonColors(containerColor = colors.error,
                                                contentColor = colors.onError)) {
                                            Text(tr(R.string.permission_confirm_once))
                                        }
                                        OutlinedButton(onClick = { confirming = false }, modifier = action,
                                            contentPadding = padding) {
                                            Text(tr(R.string.permission_review))
                                        }
                                    } else {
                                        OutlinedButton(onClick = { submit(false) }, enabled = ready,
                                            modifier = action, contentPadding = padding) {
                                            Text(tr(R.string.permission_deny))
                                        }
                                        Button(onClick = {
                                            if (risky) {
                                                if (ready && !pressed && !timedOut()) confirming = true
                                            } else submit(true)
                                        }, enabled = ready, modifier = action, contentPadding = padding) {
                                            Text(tr(R.string.permission_allow_once))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionSummary(summary: PermissionSummary, toolName: String, computerName: String) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Surface(Modifier.fillMaxWidth().padding(bottom = 10.dp), shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${summary.action} · $toolName", style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Computer, tr(R.string.permission_computer), Modifier.size(16.dp), colors.onSurfaceVariant)
                Text(computerName, style = typography.bodySmall, color = colors.onSurfaceVariant)
            }
            summary.subject?.let {
                SelectionContainer {
                    Text(it, style = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace,
                        textDirection = TextDirection.Ltr))
                }
            }
            summary.directory?.let {
                SelectionContainer {
                    Text(tr(R.string.permission_directory, it), style = typography.bodySmall.copy(
                        textDirection = TextDirection.Ltr), color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Evidence(label: Int, value: String, warning: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Text(tr(label), style = MaterialTheme.typography.labelMedium,
        color = if (warning) colors.error else colors.onSurfaceVariant)
    SelectionContainer {
        Text(value, Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 10.dp),
            style = MaterialTheme.typography.bodyMedium, fontWeight = if (warning) FontWeight.Medium else null,
            color = if (warning) colors.error else colors.onSurface)
    }
}

/** The host needs controls or consent details which this client cannot present. */
@Composable
internal fun PermissionDesktopHint(computerName: String, title: Int? = null) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
        shape = RoundedCornerShape(12.dp), color = colors.surfaceContainer) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.Computer, null, Modifier.size(18.dp), colors.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(tr(title ?: R.string.permission_title), style = MaterialTheme.typography.labelLarge)
                Text(if (computerName.isBlank()) tr(R.string.permission_desktop_unknown)
                    else tr(R.string.permission_desktop, computerName),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}
