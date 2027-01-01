package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.WorkerDispatch
import dev.armyja.cindylite.tr
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class DispatchCardStatus { NORMAL, FAILED, UNKNOWN }

internal fun dispatchCardStatus(dispatch: WorkerDispatch): DispatchCardStatus = when {
    dispatch.failed -> DispatchCardStatus.FAILED
    dispatch.partial -> DispatchCardStatus.UNKNOWN
    else -> DispatchCardStatus.NORMAL
}

internal fun dispatchRecipient(dispatch: WorkerDispatch): String? =
    dispatch.recipient?.trim()?.takeIf { it.isNotEmpty() }

internal fun dispatchBody(dispatch: WorkerDispatch, unavailable: String): String =
    dispatch.body?.trim()?.takeIf { it.isNotEmpty() } ?: unavailable

private val dispatchTimeFormat = DateTimeFormatter.ofPattern("HH:mm")

/**
 * Lead-side compact card for a message dispatched to a Worker. It is independent from the
 * worker report card, never executes its body and remains visible when the tool group is closed.
 */
@Composable
internal fun WorkerDispatchPart(
    part: Part,
    dispatch: WorkerDispatch,
    overrides: Map<String, Boolean>,
    searchQuery: String?,
    onExpandedChange: (String, Boolean) -> Unit,
    showSelection: (MessageSelection, Revision?) -> Unit,
    controller: LiteModel?
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val cardId = part.key.substringBeforeLast('/')
    val recipient = dispatchRecipient(dispatch)
    val unavailable = tr(R.string.dispatch_body_unavailable)
    val body = dispatchBody(dispatch, unavailable)
    val hasBody = dispatch.body?.trim()?.isNotEmpty() == true
    val status = dispatchCardStatus(dispatch)
    val barColor = when (status) {
        DispatchCardStatus.FAILED -> colors.error
        DispatchCardStatus.UNKNOWN -> colors.onSurfaceVariant
        DispatchCardStatus.NORMAL -> colors.primary
    }
    val header = if (recipient != null) tr(R.string.dispatch_to_worker, recipient)
        else tr(R.string.dispatch_to_worker_generic)
    val cardDescription = if (recipient != null) tr(R.string.dispatch_card_description, recipient)
        else tr(R.string.dispatch_card_description_generic)
    val statusLabel = when (status) {
        DispatchCardStatus.FAILED -> tr(R.string.dispatch_failed)
        DispatchCardStatus.UNKNOWN -> tr(R.string.dispatch_unknown)
        DispatchCardStatus.NORMAL -> null
    }
    val statusColor = if (status == DispatchCardStatus.FAILED) colors.error else colors.onSurfaceVariant
    val stamp = if (part.createdAt > 0) remember(part.createdAt) {
        Instant.ofEpochMilli(part.createdAt).atZone(ZoneId.systemDefault()).format(dispatchTimeFormat)
    } else null
    var overflow by remember(cardId, body) { mutableStateOf(false) }
    val expanded = workerReportExpanded(overrides, cardId, searchQuery, body, overflow)
    val showToggle = workerCardCanToggle(overflow, overrides[cardId])
    val toggleLabel = tr(if (expanded) R.string.worker_report_collapse else R.string.worker_report_expand)
    fun snapshot() = MessageSelection(body, rowId = null, clientId = part.client, whole = true)
    val bodyStyle = MarkdownBodyTextStyle.copy(
        color = if (hasBody) colors.onSurface else colors.onSurfaceVariant
    )
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = if (part.last) 5.dp else 0.dp)
            .semantics { contentDescription = cardDescription },
        color = colors.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f))
    ) {
        Column(
            Modifier.fillMaxWidth()
                .drawBehind {
                    drawRect(color = barColor, topLeft = Offset.Zero, size = Size(3.dp.toPx(), size.height))
                }
                .padding(start = 12.dp, top = 6.dp, end = 8.dp, bottom = 4.dp)
                .semantics {
                    onLongClick(tr(R.string.selection_open)) { showSelection(snapshot(), null); true }
                    customActions = listOf(CustomAccessibilityAction(tr(R.string.chat_copy)) {
                        copyMessage(context, body)
                    })
                }
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Rounded.Send, null, Modifier.size(14.dp), tint = barColor)
                Spacer(Modifier.width(5.dp))
                Text(
                    header,
                    Modifier.weight(1f),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = barColor
                )
                if (statusLabel != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        statusLabel,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        color = statusColor
                    )
                }
                if (stamp != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stamp,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.heightIn(min = 3.dp))
            Box(
                Modifier.fillMaxWidth()
                    .workerCardTapToggle(showToggle, cardId to expanded) {
                        onExpandedChange(cardId, !expanded)
                    }
                    .semantics {
                        if (showToggle) onClick(toggleLabel) {
                            onExpandedChange(cardId, !expanded)
                            true
                        }
                    }
            ) {
                SelectableMessage(controller, ::snapshot, showSelection) {
                    if (expanded) {
                        if (hasBody) MarkdownBody(body, false, false)
                        else Text(body, style = bodyStyle)
                    } else if (hasBody) {
                        MarkdownPreviewBody(
                            source = body,
                            startsInCode = false,
                            maxLines = WORKER_REPORT_PREVIEW_LINES,
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.onSurface
                        ) { value ->
                            if (overflow != value) overflow = value
                        }
                    } else {
                        Text(
                            body,
                            modifier = Modifier.fillMaxWidth(),
                            style = bodyStyle,
                            maxLines = WORKER_REPORT_PREVIEW_LINES,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { layout ->
                                val value = layout.hasVisualOverflow ||
                                    layout.lineCount > WORKER_REPORT_PREVIEW_LINES
                                if (overflow != value) overflow = value
                            }
                        )
                    }
                }
            }
            if (showToggle) {
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(role = Role.Button, onClickLabel = toggleLabel) {
                            onExpandedChange(cardId, !expanded)
                        }
                        .semantics { onClick(toggleLabel) { onExpandedChange(cardId, !expanded); true } }
                        .heightIn(min = 36.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        toggleLabel,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.primary
                    )
                    Icon(
                        if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        null,
                        Modifier.size(17.dp),
                        tint = colors.primary
                    )
                }
            }
        }
    }
}
