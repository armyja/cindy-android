package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.UsageSource
import dev.armyja.cindylite.tasks.parseTaskReference
import dev.armyja.cindylite.tasks.providerIconInfo
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class Confirmation { ARCHIVE, DELETE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskOptionsSheet(
    task: Task, deviceName: String, connected: Boolean, dismiss: () -> Unit,
    onRename: (() -> Unit)? = null, onModel: (() -> Unit)? = null,
    onPin: (() -> Unit)? = null, onArchive: (() -> Unit)? = null, onDelete: (() -> Unit)? = null,
    archived: Boolean = task.archived, link: String? = null, usage: UsageSource? = null,
    model: ModelOption? = null, busy: Boolean = false, archiveWarning: Boolean = true,
    quotaLoading: Boolean = false, onHistory: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val enabled = connected && !busy
    val validLink = remember(task.id, link) {
        link?.takeIf { parseTaskReference(it)?.sessionId == task.id }
    }
    var confirming by remember(task.id, deviceName, archived) { mutableStateOf<Confirmation?>(null) }
    var page by remember(task.id) { mutableStateOf(TaskSheetPage.MENU) }
    fun choose(action: () -> Unit) {
        dismiss()
        action()
    }
    LiteModalBottomSheet(
        onDismissRequest = {
            val back = taskSheetBack(page)
            if (back.close) dismiss() else page = back.page
        },
        containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = {
            Box(Modifier.padding(vertical = 10.dp).size(34.dp, 4.dp).background(colors.outlineVariant, CircleShape))
        }
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(task.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold)
                    if (deviceName.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(Icons.Rounded.Computer, null, Modifier.size(15.dp), tint = colors.onSurfaceVariant)
                        Text(deviceName, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
                IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, tr(R.string.chat_close), Modifier.size(20.dp)) }
            }
            if (task.model.isNotBlank() || task.agent.isNotBlank() || onModel != null || model != null || usage != null) {
                ModelDetails(task, model, usage, quotaLoading, enabled) { page = TaskSheetPage.INFO }
            }
            if (onHistory != null) {
                MenuLine(Icons.Rounded.History, tr(R.string.history_index), connected) { choose(onHistory) }
            }
            if (validLink != null) {
                MenuLine(Icons.Rounded.Link, tr(R.string.menu_copy_link), true) {
                    if (copyMessage(context, validLink)) dismiss()
                }
            }
            if (onRename != null) {
                MenuLine(Icons.Rounded.Edit, tr(R.string.menu_rename), enabled) { choose(onRename) }
            }
            if (onPin != null) {
                val pinned = task.pinnedAt != null
                MenuLine(if (pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                    tr(if (pinned) R.string.wb_unpin else R.string.wb_pin), enabled) { choose(onPin) }
            }
            if (onArchive != null) {
                MenuLine(if (archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                    tr(if (archived) R.string.menu_unarchive else R.string.menu_archive), enabled) {
                    if (!archived && archiveWarning) confirming = Confirmation.ARCHIVE else choose(onArchive)
                }
            }
            if (onDelete != null) {
                HorizontalDivider(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), color = colors.outlineVariant)
                MenuLine(Icons.Rounded.DeleteOutline, tr(R.string.menu_delete), enabled, danger = true) {
                    confirming = Confirmation.DELETE
                }
            }
        }
    }
    confirming?.let { operation ->
        val deleting = operation == Confirmation.DELETE
        val action = if (deleting) onDelete else onArchive?.takeUnless { archived }
        if (action == null) {
            LaunchedEffect(operation) { confirming = null }
        } else {
            LiteAlertDialog(
                onDismissRequest = { confirming = null },
                title = { Text(tr(if (deleting) R.string.menu_delete_title else R.string.menu_archive_title)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(task.title, style = MaterialTheme.typography.titleSmall)
                        if (deviceName.isNotBlank()) Text(deviceName, style = MaterialTheme.typography.bodySmall)
                        Text(tr(if (deleting) R.string.menu_delete_note else R.string.menu_archive_note))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirming = null }) { Text(tr(R.string.chat_cancel)) }
                },
                confirmButton = {
                    TextButton(onClick = { confirming = null; choose(action) }, enabled = enabled,
                        colors = ButtonDefaults.textButtonColors(contentColor = if (deleting) colors.error else colors.primary)) {
                        Text(tr(if (deleting) R.string.menu_confirm_delete else R.string.menu_archive))
                    }
                }
            )
        }
    }
    if (page == TaskSheetPage.INFO) {
        TaskInfoSheet(
            task = task,
            deviceName = deviceName,
            model = model,
            usage = usage,
            onBack = {
                val back = taskSheetBack(page)
                page = back.page
            }
        )
    }
}

@Composable
private fun ModelDetails(
    task: Task, model: ModelOption?, usage: UsageSource?, quotaLoading: Boolean, enabled: Boolean, open: (() -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    val engine = modelEngine(task.agent)
    val current = model?.takeIf {
        it.current && (task.model.isBlank() || task.model == it.model) &&
            (task.providerId.isNullOrBlank() || task.providerId == it.providerId) &&
            (it.agent.isBlank() || it.agent == task.agent)
    }
    val title = current?.label ?: task.model.ifBlank { engine.ifBlank { tr(R.string.chat_model_settings) } }
    val detail = listOfNotNull(current?.providerName, engine, task.effort?.let(::effortName))
        .filter { it.isNotBlank() && it != title }.distinct().joinToString(" · ")
    val logo = remember(task.providerId) {
        task.providerId?.let { providerIconInfo(it, "").takeIf { info -> info.kind != null } }
    }
    // An active Codex task reserves both quota rows from the first frame. This
    // affects layout only. Matching the account and route belongs to the caller.
    val reserveQuota = task.agent == "codex" && !task.archived && open != null
    val quota = matchedTaskQuota(usage)
    val cardModifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).then(
        if (open == null) Modifier else Modifier.clickable(
            role = Role.Button, onClickLabel = tr(R.string.task_info_open), onClick = open
        )
    )
    Surface(cardModifier,
        shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh) {
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                when {
                    current != null -> ProviderIcon(current, Modifier.size(24.dp))
                    logo != null -> ProviderIcon(logo, "", Modifier.size(24.dp))
                    else -> Icon(Icons.Rounded.Memory, null, Modifier.size(24.dp), tint = colors.onSurfaceVariant)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    DetailLine(title, MaterialTheme.typography.titleSmall)
                    if (reserveQuota || detail.isNotBlank()) DetailLine(detail, MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant)
                }
                if (open != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
                    Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            }
            if (reserveQuota || quota != null) {
                HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = colors.outlineVariant)
                TaskQuota(quota, quotaLoading, reserveQuota)
            }
        }
    }
}

@Composable
private fun DetailLine(
    text: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = LocalContentColor.current,
    textAlign: TextAlign? = null
) {
    // The font scale sets the line slot, independent of the glyphs in the reply.
    val height = with(LocalDensity.current) { style.lineHeight.toDp() }
    Text(text, modifier.height(height).wrapContentHeight(), color = color, style = style, textAlign = textAlign,
        maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun TaskQuota(usage: UsageSource?, loading: Boolean, reserveReset: Boolean) {
    val colors = MaterialTheme.colorScheme
    val language = uiLanguageTag()
    // The label can describe several independent windows. The timestamp is only the next reset.
    val reset = remember(usage?.resetLabel, usage?.resetsAtMs, language) {
        usage?.resetLabel?.takeIf { it.isNotBlank() } ?: usage?.resetsAtMs?.let { timestamp ->
            val format = DateTimeFormatter.ofPattern(tr(R.string.wb_usage_pattern), Locale.forLanguageTag(language))
            val time = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).format(format)
            tr(R.string.wb_usage_reset, time)
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            DetailLine(tr(if (usage?.kind == "balance") R.string.menu_balance else R.string.menu_quota),
                MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            DetailLine(usage?.value ?: "—", MaterialTheme.typography.labelLarge, Modifier.weight(1f),
                textAlign = TextAlign.End, color = when (usage?.level) {
                    "error" -> colors.error
                    "warn" -> colors.tertiary
                    else -> colors.onSurface
                })
        }
        if (reserveReset || reset != null) {
            val note = if (!loading && usage == null) tr(R.string.wb_usage_unavailable) else reset.orEmpty()
            DetailLine(note, MaterialTheme.typography.bodySmall, Modifier.fillMaxWidth(),
                textAlign = TextAlign.End, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun MenuLine(icon: ImageVector, label: String, enabled: Boolean, danger: Boolean = false, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val color = when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        danger -> colors.error
        else -> colors.onSurface
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .clickable(enabled, role = Role.Button, onClick = click)
        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (danger || !enabled) color else colors.onSurfaceVariant)
        Text(label, color = color, style = MaterialTheme.typography.bodyLarge)
    }
}
