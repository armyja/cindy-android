package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Assignment
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.PlanReview
import dev.armyja.cindylite.tr
import kotlinx.coroutines.delay

private const val FeedbackMax = 4000

/** The plan is immutable. Only the original request and a bounded revision note can leave this UI. */
@Composable
internal fun PlanReviewPrompt(
    request: PlanReview,
    computerName: String,
    enabled: Boolean,
    submitting: Boolean,
    onDecision: (PlanReview, Boolean, String) -> Unit,
    error: String? = null,
    visible: Boolean = true
) {
    key(request, computerName) {
        val colors = MaterialTheme.colorScheme
        val deadline = request.expiresAt
        fun expiredNow() = deadline != null && System.currentTimeMillis() >= deadline
        var expired by remember { mutableStateOf(expiredNow()) }
        var resumed by remember { mutableStateOf(false) }
        var opened by remember { mutableStateOf(true) }
        var raw by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf(false) }
        var confirming by remember(visible) { mutableStateOf(false) }
        var feedback by remember { mutableStateOf("") }
        var pressed by remember(enabled, submitting, error) { mutableStateOf(false) }
        val originalScroll = rememberLazyListState()
        val previewScroll = rememberLazyListState()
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
        }
        val readOnly = computerName.isBlank() || request.plan.isBlank() ||
            (!request.canAccept && !request.canRequestChanges)
        val busy = pressed || submitting
        val ready = visible && resumed && enabled && !expired && !busy && !readOnly
        LaunchedEffect(ready) { if (!ready) confirming = false }
        val title = tr(when {
            expired -> R.string.plan_review_expired
            busy -> R.string.plan_review_submitting
            else -> R.string.plan_review_title
        })
        fun collapse() {
            confirming = false
            opened = false
        }
        fun decide(accept: Boolean) {
            if (!ready || pressed || !resumed || expiredNow()) return
            val note = feedback.trim()
            if (accept) {
                if (!request.canAccept || !confirming || editing || note.isNotEmpty()) return
            } else if (!request.canRequestChanges || !editing || note.length !in 1..FeedbackMax) return
            pressed = true
            confirming = false
            onDecision(request, accept, if (accept) "" else note)
        }

        if (visible) Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
            shape = RoundedCornerShape(14.dp), color = colors.primaryContainer) {
            Row(Modifier.clickable(role = Role.Button) { opened = true }.padding(horizontal = 12.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Rounded.Assignment, null, Modifier.size(19.dp))
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
            }
        }
        if (visible && opened) LiteDialog(onDismissRequest = ::collapse,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val focus = LocalFocusManager.current
            Surface(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 10.dp, vertical = 8.dp)
                .widthIn(max = 620.dp).fillMaxWidth(),
                shape = RoundedCornerShape(22.dp), color = colors.surface) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold)
                            if (computerName.isNotBlank()) Text(computerName, style = MaterialTheme.typography.labelMedium,
                                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        TextButton({ raw = !raw }) {
                            Text(tr(if (raw) R.string.plan_review_preview else R.string.plan_review_original))
                        }
                        IconButton(onClick = ::collapse) {
                            Icon(Icons.Rounded.KeyboardArrowDown, tr(R.string.plan_review_collapse))
                        }
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false),
                        state = if (raw) originalScroll else previewScroll,
                        contentPadding = PaddingValues(vertical = 12.dp)) {
                        if (raw) {
                            item("original") {
                                SelectionContainer {
                                    Text(request.plan, fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        } else item("preview") {
                            MarkdownBody(request.plan, startsInCode = false, error = false)
                        }
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                    Spacer(Modifier.height(8.dp))
                    val notice = when {
                        expired -> tr(R.string.plan_review_expired)
                        readOnly -> tr(R.string.plan_review_desktop)
                        !enabled && !busy -> tr(R.string.plan_review_disabled)
                        !error.isNullOrBlank() -> error
                        !request.canAccept -> tr(R.string.plan_review_desktop_accept)
                        !editing -> tr(R.string.plan_review_permissions)
                        else -> null
                    }
                    if (notice != null) {
                        Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = if (expired || notice == error) colors.error else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (!readOnly && !expired) {
                        if (editing && request.canRequestChanges) {
                            val length = feedback.trim().length
                            OutlinedTextField(feedback, { feedback = it }, modifier = Modifier.fillMaxWidth(),
                                enabled = !busy, minLines = 1, maxLines = 3, isError = length > FeedbackMax,
                                label = { Text(tr(R.string.plan_review_feedback)) },
                                supportingText = if (length > FeedbackMax) {
                                    { Text(tr(R.string.plan_review_limit, FeedbackMax)) }
                                } else null)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton({
                                    focus.clearFocus()
                                    editing = false
                                    feedback = ""
                                }, enabled = !busy) {
                                    Text(tr(if (feedback.isBlank()) R.string.plan_review_back else R.string.plan_review_discard))
                                }
                                Spacer(Modifier.width(8.dp))
                                Button({
                                    focus.clearFocus()
                                    decide(false)
                                }, enabled = ready && length in 1..FeedbackMax) {
                                    Text(tr(R.string.plan_review_request_changes))
                                }
                            }
                        } else {
                            Row(Modifier.fillMaxWidth().padding(top = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (request.canRequestChanges) OutlinedButton({ editing = true },
                                    Modifier.weight(1f), enabled = ready, contentPadding = PaddingValues(8.dp)) {
                                    Text(tr(R.string.plan_review_adjust))
                                }
                                if (request.canAccept) Button({ confirming = true }, Modifier.weight(1f),
                                    enabled = ready, contentPadding = PaddingValues(8.dp)) {
                                    Text(tr(R.string.plan_review_accept))
                                }
                            }
                        }
                    }
                }
            }
            if (confirming && ready && request.canAccept && !editing) {
                // A second tap intended for the opening button must not execute the plan.
                var armed by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    delay(android.view.ViewConfiguration.getDoubleTapTimeout().toLong())
                    armed = true
                }
                LiteAlertDialog(onDismissRequest = { confirming = false },
                    title = { Text(tr(R.string.plan_review_confirm)) },
                    text = { Text(tr(R.string.plan_review_confirm_body, computerName)) },
                    dismissButton = {
                        TextButton({ confirming = false }) { Text(tr(R.string.plan_review_back)) }
                    },
                    confirmButton = {
                        Button({ decide(true) }, enabled = armed) { Text(tr(R.string.plan_review_execute)) }
                    })
            }
        }
    }
}
