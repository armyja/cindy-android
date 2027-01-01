package dev.armyja.cindylite.ui

import android.view.ViewConfiguration
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.ConfirmationDecision
import dev.armyja.cindylite.tasks.IssueConfirmation
import dev.armyja.cindylite.tasks.IssueIdentity
import dev.armyja.cindylite.tasks.IssueType
import dev.armyja.cindylite.tasks.PendingConfirmation
import dev.armyja.cindylite.tasks.PhoneDiagnosticsConfirmation
import dev.armyja.cindylite.tasks.PublishAudience
import dev.armyja.cindylite.tasks.PublishConfirmation
import dev.armyja.cindylite.tasks.PublishLimit
import dev.armyja.cindylite.tasks.PublishMember
import dev.armyja.cindylite.tasks.PublishVisibility
import dev.armyja.cindylite.tr
import kotlinx.coroutines.delay

private data class ConfirmationPromptPending(
    val decision: ConfirmationDecision,
    val title: String,
    val body: String,
    val action: String
)

private class IssuePromptDraft(issue: IssueConfirmation, anonymous: String) {
    var title by mutableStateOf(issue.title)
    var body by mutableStateOf(issue.body)
    var type by mutableStateOf(issue.type)
    var editing by mutableStateOf(false)
    var identityKind by mutableStateOf(issue.submissionIdentity.kind)
    var publicName by mutableStateOf(issue.suggestedPublicName ?: anonymous)
    var environmentExpanded by mutableStateOf(false)
}

@Composable
internal fun ConfirmationPrompt(
    request: PendingConfirmation,
    computerName: String,
    enabled: Boolean,
    submitting: Boolean,
    onDecision: (PendingConfirmation, ConfirmationDecision) -> Unit,
    error: String? = null,
    visible: Boolean = true
) {
    if (!request.shapeValid()) return
    key(request) {
        val colors = MaterialTheme.colorScheme
        val deadline = request.expiresAt
        fun timedOut() = deadline != null && System.currentTimeMillis() >= deadline
        var expired by remember { mutableStateOf(timedOut()) }
        var resumed by remember { mutableStateOf(false) }
        var opened by remember { mutableStateOf(true) }
        var sent by remember(request) { mutableStateOf(false) }
        var sawSubmitting by remember(request) { mutableStateOf(false) }
        var pendingConfirm by remember(request, visible) { mutableStateOf<ConfirmationPromptPending?>(null) }
        val issueDraft = remember(request) {
            request.issue?.let { IssuePromptDraft(it, tr(R.string.confirmation_issue_anonymous)) }
        }
        LaunchedEffect(error) {
            if (!error.isNullOrBlank()) {
                sent = false
                sawSubmitting = false
                pendingConfirm = null
            }
        }
        LaunchedEffect(submitting) {
            if (submitting) {
                sawSubmitting = true
            } else if (sawSubmitting && sent) {
                sent = false
                sawSubmitting = false
                pendingConfirm = null
            }
        }
        LifecycleResumeEffect(Unit) {
            resumed = true
            if (timedOut()) expired = true
            onPauseOrDispose {
                resumed = false
                pendingConfirm = null
            }
        }
        if (!expired) ExpiryEffect(deadline) { expired = true }
        val ready = visible && resumed && enabled && !submitting && !expired && !sent &&
            computerName.isNotBlank()
        val busy = submitting || sent
        val title = if (expired) tr(R.string.confirmation_expired) else when (request.kind) {
            PendingConfirmation.KIND_ISSUE -> tr(R.string.confirmation_issue_title)
            PendingConfirmation.KIND_PUBLISH -> tr(
                R.string.confirmation_publish_title,
                request.publish?.facts?.name.orEmpty()
            )
            else -> tr(R.string.confirmation_diagnostics_title)
        }
        val summary = confirmationSummary(request)
        LaunchedEffect(visible) { if (!visible) pendingConfirm = null }
        LaunchedEffect(ready) { if (!ready) pendingConfirm = null }
        fun collapse() {
            pendingConfirm = null
            opened = false
        }
        fun send(decision: ConfirmationDecision) {
            if (!ready || sent || submitting || expired || timedOut()) return
            sent = true
            pendingConfirm = null
            onDecision(request, decision)
        }
        fun ask(decision: ConfirmationDecision, titleText: String, bodyText: String, actionText: String) {
            if (!ready) return
            pendingConfirm = ConfirmationPromptPending(decision, titleText, bodyText, actionText)
        }

        if (visible) {
            ConfirmationBar(
                title = title,
                summary = summary,
                icon = confirmationIcon(request),
                onClick = {
                    pendingConfirm = null
                    opened = true
                }
            )
        }
        if (visible && opened) {
            LiteDialog(
                onDismissRequest = { if (pendingConfirm != null) pendingConfirm = null else collapse() },
                properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
            ) {
                Surface(
                    Modifier.safeDrawingPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp)
                        .widthIn(max = 620.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    color = colors.surface
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(confirmationIcon(request), null, Modifier.size(21.dp), colors.primary)
                            Column(Modifier.weight(1f)) {
                                Text(title, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                if (computerName.isNotBlank()) {
                                    Row(verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Icon(Icons.Rounded.Computer, null, Modifier.size(14.dp),
                                            tint = colors.onSurfaceVariant)
                                        Text(tr(R.string.confirmation_computer, computerName),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.onSurfaceVariant, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            IconButton(onClick = { if (pendingConfirm != null) pendingConfirm = null else collapse() }) {
                                Icon(Icons.Rounded.KeyboardArrowDown, tr(R.string.confirmation_collapse))
                            }
                        }
                        HorizontalDivider(color = colors.outlineVariant)
                        LazyColumn(
                            Modifier.fillMaxWidth().weight(1f, fill = false),
                            contentPadding = PaddingValues(vertical = 10.dp)
                        ) {
                            item("confirmation-body") {
                                Column(Modifier.fillMaxWidth()) {
                                when (request.kind) {
                                    PendingConfirmation.KIND_ISSUE -> request.issue?.let { issue ->
                                        issueDraft?.let { draft ->
                                            IssueConfirmationBody(
                                                issue = issue,
                                                draft = draft,
                                                ready = ready,
                                                onCancel = { send(ConfirmationDecision.CancelIssue) },
                                                onConfirm = { decision ->
                                                    ask(
                                                        decision,
                                                        tr(R.string.confirmation_issue_confirm_title),
                                                        tr(R.string.confirmation_issue_confirm_body),
                                                        tr(R.string.confirmation_issue_confirm_action)
                                                    )
                                                }
                                            )
                                        }
                                    }
                                    PendingConfirmation.KIND_PUBLISH -> request.publish?.let { publish ->
                                        PublishConfirmationBody(
                                            request = request, publish = publish, ready = ready,
                                            onCancel = { send(ConfirmationDecision.CancelPluginPublish) },
                                            onConfirm = { decision, bodyText ->
                                                ask(
                                                    decision,
                                                    tr(R.string.confirmation_publish_confirm_title),
                                                    bodyText,
                                                    tr(R.string.confirmation_publish_confirm_action)
                                                )
                                            }
                                        )
                                    }
                                    PendingConfirmation.KIND_DIAGNOSTICS -> request.diagnostics?.let { diagnostics ->
                                        DiagnosticsConfirmationBody(
                                            diagnostics = diagnostics, ready = ready,
                                            onDecline = { send(ConfirmationDecision.DeclinePhoneDiagnostics) }
                                        )
                                    }
                                }
                                }
                            }
                        }
                        HorizontalDivider(color = colors.outlineVariant)
                        val notice = when {
                            expired -> tr(R.string.confirmation_expired_hint)
                            !resumed || !enabled -> tr(R.string.confirmation_unavailable)
                            computerName.isBlank() -> tr(R.string.confirmation_unavailable)
                            !error.isNullOrBlank() -> error
                            busy -> tr(R.string.confirmation_submitting)
                            else -> null
                        }
                        if (notice != null) {
                            Text(
                                notice,
                                Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (expired || !error.isNullOrBlank()) colors.error else colors.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
        if (visible && pendingConfirm != null) {
            val pending = pendingConfirm
            if (pending != null) {
                var armed by remember(pending) { mutableStateOf(false) }
                LaunchedEffect(pending) {
                    delay(ViewConfiguration.getDoubleTapTimeout().toLong())
                    armed = true
                }
                LiteAlertDialog(
                    onDismissRequest = { pendingConfirm = null },
                    title = { Text(pending.title) },
                    text = {
                        Text(pending.body, Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()))
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingConfirm = null }) {
                            Text(tr(R.string.confirmation_back))
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = { if (ready && armed) send(pending.decision) },
                            enabled = ready && armed
                        ) { Text(pending.action) }
                    }
                )
            }
        }
    }
}

private fun confirmationIcon(request: PendingConfirmation) = when (request.kind) {
    PendingConfirmation.KIND_ISSUE -> Icons.Rounded.Info
    PendingConfirmation.KIND_PUBLISH -> Icons.Rounded.Extension
    else -> Icons.Rounded.WarningAmber
}

private fun confirmationSummary(request: PendingConfirmation): String = when (request.kind) {
    PendingConfirmation.KIND_ISSUE -> request.issue?.title.orEmpty()
    PendingConfirmation.KIND_PUBLISH -> request.publish?.let { publish ->
        listOfNotNull(publish.facts.orgName ?: publish.facts.orgSlug, publish.facts.name, publish.facts.version)
            .joinToString(" · ")
    }.orEmpty()
    else -> request.diagnostics?.purpose.orEmpty()
}

@Composable
private fun ConfirmationBar(
    title: String,
    summary: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit
) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
                .heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            if (summary.isNotBlank()) {
                Text(summary, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                Spacer(Modifier.weight(1f))
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
        }
    }
}

@Composable
private fun IssueConfirmationBody(
    issue: IssueConfirmation,
    draft: IssuePromptDraft,
    ready: Boolean,
    onCancel: () -> Unit,
    onConfirm: (ConfirmationDecision) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val title = draft.title
    val body = draft.body
    val type = draft.type
    val editing = draft.editing
    val publicName = draft.publicName
    val envExpanded = draft.environmentExpanded
    val identities = remember(issue) {
        listOfNotNull(issue.submissionIdentity, issue.githubUserIdentity)
    }
    val selectedIdentity = identities.firstOrNull { it.kind == draft.identityKind } ?: issue.submissionIdentity
    val titleValid = title.trim().length in 1..200 && !title.any { it.isISOControl() }
    val bodyValid = body.trim().length in 1..4500 &&
        !body.any { it.isISOControl() && it != '\n' && it != '\t' }
    val nameValid = selectedIdentity.kind != "platform" ||
        (publicName.trim().length in 1..100 && !publicName.any { it.isISOControl() || it == '\n' || it == '\r' || it == '\t' })
    val valid = titleValid && bodyValid && nameValid
    val formReady = ready && !editing && valid
    val problem = when {
        !titleValid || !bodyValid -> tr(R.string.confirmation_issue_details_invalid)
        !nameValid -> tr(R.string.confirmation_issue_name_invalid)
        else -> null
    }

    Text(tr(R.string.confirmation_issue_limits), style = MaterialTheme.typography.bodySmall,
        color = colors.onSurfaceVariant)
    Spacer(Modifier.height(6.dp))
    if (editing) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in listOf(IssueType.BUG, IssueType.FEATURE)) {
                FilterChip(
                    selected = type == option,
                    onClick = { if (ready) draft.type = option },
                    enabled = ready,
                    label = {
                        Text(tr(if (option == IssueType.BUG) R.string.confirmation_issue_type_bug else R.string.confirmation_issue_type_feature))
                    }
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            title, { if (it.length <= 200) draft.title = it }, Modifier.fillMaxWidth(),
            enabled = ready, singleLine = true, isError = !titleValid,
            label = { Text(tr(R.string.confirmation_issue_title_label)) },
            shape = RoundedCornerShape(12.dp)
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            body, { if (it.length <= 4500) draft.body = it }, Modifier.fillMaxWidth(),
            enabled = ready, minLines = 4, maxLines = 8, isError = !bodyValid,
            label = { Text(tr(R.string.confirmation_issue_body_label)) },
            shape = RoundedCornerShape(12.dp)
        )
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = { draft.editing = false }, enabled = ready && valid) {
            Text(tr(R.string.confirmation_issue_done_editing))
        }
    } else {
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = colors.surfaceContainerLow) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr(R.string.confirmation_issue_preview), style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant)
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                SelectionContainer { Text(body, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = { draft.editing = true }, enabled = ready) {
            Text(tr(R.string.confirmation_issue_edit))
        }
    }
    Spacer(Modifier.height(10.dp))
    Text(tr(R.string.confirmation_issue_identity), style = MaterialTheme.typography.labelMedium,
        color = colors.onSurfaceVariant)
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        for (identity in identities) {
            val selected = identity.kind == selectedIdentity.kind
            Row(
                Modifier.fillMaxWidth().selectable(
                    selected = selected,
                    enabled = ready,
                    role = Role.RadioButton,
                    onClick = { if (ready) draft.identityKind = identity.kind }
                ).heightIn(min = 48.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = selected, onClick = null, enabled = ready)
                Column(Modifier.padding(start = 8.dp).weight(1f)) {
                    Text(
                        if (identity.kind == "platform") {
                            tr(R.string.confirmation_issue_identity_platform, identity.login)
                        } else {
                            tr(R.string.confirmation_issue_identity_github, identity.login)
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        tr(if (identity.kind == "platform") R.string.confirmation_issue_identity_platform_hint
                        else R.string.confirmation_issue_identity_github_hint),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
                    )
                }
            }
        }
    }
    if (selectedIdentity.kind == "platform") {
        OutlinedTextField(
            publicName, { if (it.length <= 100) draft.publicName = it }, Modifier.fillMaxWidth(),
            enabled = ready, singleLine = true, isError = !nameValid,
            label = { Text(tr(R.string.confirmation_issue_public_name)) },
            supportingText = { Text(tr(R.string.confirmation_issue_public_name_hint)) },
            shape = RoundedCornerShape(12.dp)
        )
    }
    Spacer(Modifier.height(8.dp))
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { draft.environmentExpanded = !envExpanded }
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(tr(R.string.confirmation_issue_environment), Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Icon(if (envExpanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
            tr(if (envExpanded) R.string.confirmation_collapse else R.string.confirmation_expand),
            Modifier.size(20.dp))
    }
    if (envExpanded) {
        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            for ((key, value) in issue.environment) {
                SelectionContainer {
                    Text("$key: $value", style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant)
                }
            }
        }
    }
    Text(tr(R.string.confirmation_issue_publication_notice), Modifier.padding(top = 6.dp),
        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    if (problem != null) {
        Text(problem, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall,
            color = colors.error)
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onCancel, enabled = ready) { Text(tr(R.string.confirmation_cancel)) }
        Spacer(Modifier.weight(1f))
        Button(
            onClick = {
                if (formReady) {
                    val identity = selectedIdentity
                    onConfirm(ConfirmationDecision.ConfirmIssue(
                        title = title.trim(),
                        body = body.trim(),
                        type = type,
                        identity = identity,
                        publicName = if (identity.kind == "platform") publicName.trim() else null
                    ))
                }
            },
            enabled = formReady,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
        ) { Text(tr(R.string.confirmation_issue_submit)) }
    }
}

@Composable
private fun PublishConfirmationBody(
    request: PendingConfirmation,
    publish: PublishConfirmation,
    ready: Boolean,
    onCancel: () -> Unit,
    onConfirm: (ConfirmationDecision, String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val facts = publish.facts
    val org = facts.orgName ?: facts.orgSlug
    PublishFactRow(R.string.confirmation_publish_org, org)
    PublishFactRow(R.string.confirmation_publish_plugin, facts.ghostId)
    PublishFactRow(R.string.confirmation_publish_version, facts.version)
    PublishFactRow(R.string.confirmation_publish_size,
        tr(R.string.confirmation_publish_size_value, facts.sizeBytes.toString()))
    Spacer(Modifier.height(8.dp))
    Text(tr(R.string.confirmation_publish_visibility), style = MaterialTheme.typography.labelMedium,
        color = colors.onSurfaceVariant)
    Spacer(Modifier.height(4.dp))
    val audience = publish.audience
    when (audience) {
        is PublishAudience.Locked -> Text(tr(R.string.confirmation_publish_keep_current),
            style = MaterialTheme.typography.bodyMedium)
        is PublishAudience.Denied -> {
            Text(tr(R.string.confirmation_publish_denied_title), style = MaterialTheme.typography.titleSmall,
                color = colors.error)
            Text(publishDeniedText(audience.reason), Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        is PublishAudience.Blocked -> {
            Text(
                tr(if (audience.reason == "legacyRoles") R.string.confirmation_publish_blocked_legacy
                else R.string.confirmation_publish_blocked_locked),
                style = MaterialTheme.typography.bodyMedium, color = colors.error
            )
        }
        is PublishAudience.Editable -> {
            val selection = audience.selection
            Text(publishSelectionText(audience), style = MaterialTheme.typography.bodyMedium)
            if (audience.unresolved.isNotEmpty()) {
                Text(tr(R.string.confirmation_publish_unresolved_title), Modifier.padding(top = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = colors.error)
                for (item in audience.unresolved) {
                    Text(
                        tr(if (item.reason == "ambiguous") R.string.confirmation_publish_unresolved_ambiguous
                        else R.string.confirmation_publish_unresolved_not_found, item.text),
                        style = MaterialTheme.typography.bodySmall, color = colors.error
                    )
                }
            }
            when (audience.limit) {
                PublishLimit.TOO_MANY -> Text(tr(R.string.confirmation_publish_limit_too_many),
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = colors.error)
                PublishLimit.PAYLOAD_TOO_LARGE -> Text(tr(R.string.confirmation_publish_limit_payload),
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = colors.error)
                null -> if (selection == null) Text(tr(R.string.confirmation_publish_empty_scope),
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = colors.error)
            }
        }
    }
    val visibilityText = publishVisibilityText(publish)
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onCancel, enabled = ready) { Text(tr(R.string.confirmation_cancel)) }
        Spacer(Modifier.weight(1f))
        Button(
            onClick = {
                if (!ready || !publish.audience.canConfirm) return@Button
                val decision = when (audience) {
                    is PublishAudience.Editable -> ConfirmationDecision.ConfirmPluginPublish(audience.selection)
                    else -> ConfirmationDecision.ConfirmPluginPublish()
                }
                onConfirm(
                    decision,
                    tr(R.string.confirmation_publish_confirm_body, facts.name, org, visibilityText)
                )
            },
            enabled = ready && publish.audience.canConfirm,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
        ) { Text(tr(R.string.confirmation_publish_confirm)) }
    }
}

@Composable
private fun PublishFactRow(label: Int, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr(label), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer(Modifier.weight(1f)) {
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun publishDeniedText(reason: String): String = tr(when (reason) {
    "archived" -> R.string.confirmation_publish_denied_archived
    "commonManaged" -> R.string.confirmation_publish_denied_common_managed
    "repositoryManaged" -> R.string.confirmation_publish_denied_repository_managed
    else -> R.string.confirmation_publish_denied_forbidden
})

private fun publishSelectionText(audience: PublishAudience.Editable): String {
    val selection = audience.selection ?: return tr(R.string.confirmation_publish_empty_scope)
    return when (selection) {
        PublishVisibility.All -> tr(R.string.confirmation_publish_all)
        is PublishVisibility.MatchAny -> {
            val members = audience.members.associateBy { it.membershipId }
            val parts = mutableListOf<String>()
            if (selection.departmentIds.isNotEmpty()) {
                parts += tr(R.string.confirmation_publish_departments) + ": " + selection.departmentIds.joinToString(", ")
            }
            if (selection.membershipIds.isNotEmpty()) {
                parts += tr(R.string.confirmation_publish_members) + ": " +
                    selection.membershipIds.joinToString(", ") { id ->
                        members[id]?.let { memberLabel(it) } ?: id
                    }
            }
            if (selection.emails.isNotEmpty()) {
                parts += tr(R.string.confirmation_publish_emails) + ": " + selection.emails.joinToString(", ")
            }
            if (selection.roles.isNotEmpty()) {
                parts += tr(R.string.confirmation_publish_roles) + ": " + selection.roles.joinToString(", ")
            }
            if (parts.isEmpty()) tr(R.string.confirmation_publish_empty_scope) else parts.joinToString(" · ")
        }
    }
}

private fun memberLabel(member: PublishMember): String =
    member.displayName?.takeIf { it.isNotBlank() }
        ?: member.email?.takeIf { it.isNotBlank() }
        ?: member.membershipId

private fun publishVisibilityText(publish: PublishConfirmation): String = when (val audience = publish.audience) {
    is PublishAudience.Locked -> tr(R.string.confirmation_publish_keep_current)
    is PublishAudience.Editable -> publishSelectionText(audience)
    is PublishAudience.Denied -> publishDeniedText(audience.reason)
    is PublishAudience.Blocked -> tr(if (audience.reason == "legacyRoles") R.string.confirmation_publish_blocked_legacy
    else R.string.confirmation_publish_blocked_locked)
}

@Composable
private fun DiagnosticsConfirmationBody(
    diagnostics: PhoneDiagnosticsConfirmation,
    ready: Boolean,
    onDecline: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Text(tr(R.string.confirmation_diagnostics_purpose), style = MaterialTheme.typography.labelMedium,
        color = colors.onSurfaceVariant)
    SelectionContainer {
        Text(diagnostics.purpose, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodyMedium)
    }
    Surface(Modifier.fillMaxWidth().padding(top = 10.dp), shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerLow) {
        Text(tr(R.string.confirmation_diagnostics_no_upload), Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodyMedium)
    }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.End) {
        Button(
            onClick = { if (ready) onDecline() },
            enabled = ready,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
        ) { Text(tr(R.string.confirmation_diagnostics_decline)) }
    }
}
