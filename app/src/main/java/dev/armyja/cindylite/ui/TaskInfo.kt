package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.UsageSource
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class TaskSheetPage { MENU, INFO }

internal data class TaskSheetBack(val close: Boolean, val page: TaskSheetPage)

/** Subpage back/dismiss always returns to the parent menu before the next dismiss can close. */
internal fun taskSheetBack(page: TaskSheetPage): TaskSheetBack = when (page) {
    TaskSheetPage.INFO -> TaskSheetBack(close = false, page = TaskSheetPage.MENU)
    TaskSheetPage.MENU -> TaskSheetBack(close = true, page = TaskSheetPage.MENU)
}

internal fun matchedModelForTask(task: Task, model: ModelOption?): ModelOption? =
    model?.takeIf {
        it.current &&
            (task.model.isBlank() || task.model == it.model) &&
            (task.providerId.isNullOrBlank() || task.providerId == it.providerId) &&
            (it.agent.isBlank() || it.agent == task.agent)
    }

internal fun matchedTaskQuota(usage: UsageSource?): UsageSource? =
    usage?.takeIf { !it.stale && !it.reserve && it.accountCount == 1 && it.value.isNotBlank() }

internal fun taskInfoModelName(task: Task, model: ModelOption?): String? =
    matchedModelForTask(task, model)?.label?.takeIf { it.isNotBlank() }
        ?: task.model.trim().takeIf { it.isNotEmpty() }

internal fun taskInfoProviderName(task: Task, model: ModelOption?): String? =
    matchedModelForTask(task, model)?.providerName?.takeIf { it.isNotBlank() }
        ?: task.providerId?.trim()?.takeIf { it.isNotEmpty() }

internal fun taskInfoEffort(task: Task): String? =
    task.effort?.trim()?.takeIf { it.isNotEmpty() }

internal fun validContextUsage(task: Task): Pair<Long, Long>? {
    val tokens = task.contextTokens?.takeIf { it >= 0L } ?: return null
    val window = task.contextWindow?.takeIf { it > 0L } ?: return null
    return tokens to window
}

internal fun taskInfoWorkingDir(task: Task): String? =
    task.workingDir?.trim()?.takeIf { it.isNotEmpty() }

internal fun usageResetSummary(usage: UsageSource?): String? {
    if (usage == null) return null
    usage.resetLabel?.takeIf { it.isNotBlank() }?.let { return it }
    val timestamp = usage.resetsAtMs ?: return null
    val format = DateTimeFormatter.ofPattern(tr(R.string.wb_usage_pattern), Locale.forLanguageTag(uiLanguageTag()))
    val time = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).format(format)
    return tr(R.string.wb_usage_reset, time)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskInfoSheet(
    task: Task,
    deviceName: String,
    model: ModelOption?,
    usage: UsageSource?,
    onBack: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val unavailable = tr(R.string.task_info_unavailable)
    val matchedModel = remember(task, model) { matchedModelForTask(task, model) }
    val modelText = taskInfoModelName(task, matchedModel) ?: unavailable
    val providerText = taskInfoProviderName(task, matchedModel) ?: unavailable
    val effortText = taskInfoEffort(task)?.let(::effortName) ?: unavailable
    val contextUsage = remember(task) { validContextUsage(task) }
    val contextText = contextUsage?.let { (tokens, window) ->
        tr(R.string.task_info_context_tokens, tokens, window)
    } ?: unavailable
    val quota = remember(usage) { matchedTaskQuota(usage) }
    val limitLabel = quota?.name?.takeIf { it.isNotBlank() }
        ?: tr(if (quota?.kind == "balance") R.string.menu_balance else R.string.task_info_limit)
    val limitValue = quota?.value?.takeIf { it.isNotBlank() } ?: unavailable
    val resetText = remember(quota, uiLanguageTag()) { usageResetSummary(quota) } ?: unavailable
    val workingDir = remember(task) { taskInfoWorkingDir(task) }
    fun back() {
        scope.launch {
            try { sheetState.hide() } finally { onBack() }
        }
    }
    LiteModalBottomSheet(
        onDismissRequest = onBack,
        containerColor = colors.surface,
        sheetState = sheetState,
        dragHandle = {
            Box(Modifier.padding(vertical = 10.dp).size(34.dp, 4.dp).background(colors.outlineVariant, CircleShape))
        }
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = ::back) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.task_info_back), Modifier.size(22.dp))
                }
                Text(
                    tr(R.string.task_info_title),
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            InfoRow(tr(R.string.task_info_model), modelText)
            InfoRow(tr(R.string.task_info_provider), providerText)
            InfoRow(tr(R.string.task_info_effort), effortText)
            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = colors.outlineVariant)
            Text(
                tr(R.string.task_info_usage),
                Modifier.padding(vertical = 4.dp).semantics { heading() },
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurfaceVariant
            )
            InfoRow(tr(R.string.task_info_context), contextText)
            Text(
                tr(R.string.task_info_account_limits),
                Modifier.padding(top = 6.dp, bottom = 2.dp).semantics { heading() },
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurfaceVariant
            )
            InfoRow(limitLabel, limitValue)
            InfoRow(tr(R.string.task_info_reset), resetText)
            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = colors.outlineVariant)
            InfoRow(tr(R.string.task_info_device), deviceName.trim().ifEmpty { unavailable })
            if (workingDir != null) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        tr(R.string.task_info_working_dir),
                        Modifier.width(86.dp),
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = colors.onSurfaceVariant
                    )
                    Box(Modifier.weight(1f)) {
                        SelectionContainer {
                            Text(
                                workingDir,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                fontFamily = FontFamily.Monospace,
                                color = colors.onSurface,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    IconButton(onClick = { copyMessage(context, workingDir) }) {
                        Icon(Icons.Rounded.ContentCopy, tr(R.string.task_info_copy_path), Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            label,
            Modifier.width(86.dp),
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = colors.onSurfaceVariant
        )
        Text(
            value,
            Modifier.weight(1f),
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = if (value == tr(R.string.task_info_unavailable)) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis
        )
    }
}
