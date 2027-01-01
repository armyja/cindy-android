package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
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
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tr
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val WORKER_REPORT_PREVIEW_LINES = 3

/** Worker reports and Lead task briefs share the same collapsible presentation. */
internal fun isCollapsibleReportRole(role: String): Boolean = role == "worker" || role == "lead"

/** Resolve a search-targeted report/Lead message without ever promoting ordinary user text. */
internal fun workerReportRevealId(row: Message?, searchQuery: String?): String? {
    if (row == null || searchQuery.isNullOrBlank() ||
        (!isCollapsibleReportRole(row.role) && row.automation == null)) return null
    return row.id.takeIf { row.text.contains(searchQuery, ignoreCase = true) }
}

internal data class WorkerReportFragment(val text: String, val startsInCode: Boolean)

/**
 * Rebuild the exact original body from split fragments using their offsets. splitMessage can
 * consume the newline at a split boundary; that separator belongs to the following fragment
 * when displaying so expanded text and line breaks stay complete without changing ordinary splitting.
 */
internal fun workerReportFragments(fullText: String, parts: List<Part>): List<WorkerReportFragment> {
    if (parts.isEmpty()) return listOf(WorkerReportFragment(fullText, false))
    val result = ArrayList<WorkerReportFragment>(parts.size)
    var cursor = 0
    for (part in parts) {
        val start = part.offset.coerceIn(0, fullText.length)
        val end = (start + part.text.length).coerceIn(start, fullText.length)
        val prefix = if (start > cursor) fullText.substring(cursor, start) else ""
        result += WorkerReportFragment(prefix + fullText.substring(start, end), part.startsInCode)
        cursor = maxOf(cursor, end)
    }
    if (cursor < fullText.length && result.isNotEmpty()) {
        val last = result.removeAt(result.lastIndex)
        result += last.copy(text = last.text + fullText.substring(cursor))
    }
    return result
}

internal fun workerReportJoinedText(fullText: String, parts: List<Part>): String =
    workerReportFragments(fullText, parts).joinToString("") { it.text }

/** Search opens a matching report once, while an explicit user toggle always wins. */
internal fun workerReportExpanded(
    overrides: Map<String, Boolean>,
    messageId: String,
    searchQuery: String?,
    text: String,
    overflow: Boolean,
    revealed: Boolean = false
): Boolean {
    overrides[messageId]?.let { return it }
    if (!overflow) return false
    return revealed || (!searchQuery.isNullOrBlank() && text.contains(searchQuery, ignoreCase = true))
}

/** Expansion is keyed only by the stable message row ID, not by scroll or list position. */
internal fun setWorkerReportExpanded(
    overrides: Map<String, Boolean>,
    messageId: String,
    expanded: Boolean
): Map<String, Boolean> = overrides + (messageId to expanded)

internal fun workerCardCanToggle(overflow: Boolean, override: Boolean?): Boolean =
    overflow || override == true

/**
 * Observe a plain tap without consuming any pointer event: links, table gestures, scrolling
 * and long-press selection keep priority; a consumed, dragged or long-held touch never toggles.
 */
internal fun Modifier.workerCardTapToggle(
    enabled: Boolean,
    key: Any?,
    onTap: () -> Unit
): Modifier {
    if (!enabled) return this
    return pointerInput(key, enabled) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            if (down.isConsumed) return@awaitEachGesture
            val start = down.position
            val released = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                var result = false
                var active = true
                while (active) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    if (event.changes.size != 1) break
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || change.isConsumed) {
                        active = false
                    } else if ((change.position - start).getDistance() > viewConfiguration.touchSlop) {
                        active = false
                    } else if (!change.pressed) {
                        result = true
                        active = false
                    }
                }
                result
            }
            if (released == true) onTap()
        }
    }
}

private val reportTimeFormat = DateTimeFormatter.ofPattern("HH:mm")

/**
 * Delivered Worker report or Lead task brief: left-aligned, one author header, a narrow accent
 * bar and at most three preview lines. Collapsed hides every split child part; expanded renders
 * them once. The logical author identity (including Lead) is never replaced by a fallback.
 */
@Composable
internal fun WorkerReportPart(
    part: Part,
    overrides: Map<String, Boolean>,
    searchQuery: String?,
    searchRevealed: Boolean,
    onExpandedChange: (String, Boolean) -> Unit,
    showSelection: (MessageSelection, Revision?) -> Unit,
    controller: LiteModel?,
    openAutomation: ((Part) -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val reportId = part.key.substringBeforeLast('/')
    var overflow by remember(reportId, part.fullText) { mutableStateOf(false) }
    val expanded = workerReportExpanded(overrides, reportId, searchQuery, part.fullText, overflow, searchRevealed)
    val showToggle = workerCardCanToggle(overflow, overrides[reportId])
    val toggleLabel = tr(if (expanded) R.string.worker_report_collapse else R.string.worker_report_expand)
    val automation = part.automation
    val author = if (automation != null) {
        automation.name?.let { tr(R.string.automation_source, it) } ?: tr(R.string.automation_title)
    } else part.author?.takeIf { it.isNotBlank() }
        ?: tr(if (part.role == "lead") R.string.orca_sender_lead else R.string.orca_sender_worker)
    val stamp = if (part.createdAt > 0) remember(part.createdAt) {
        Instant.ofEpochMilli(part.createdAt).atZone(ZoneId.systemDefault()).format(reportTimeFormat)
    } else null
    fun snapshot() = MessageSelection(part.fullText, rowId = null, clientId = part.client, whole = true)
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp
    )
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = if (part.last) 5.dp else 0.dp),
        color = colors.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f))
    ) {
        val bar = if (automation == null) colors.secondary else colors.primary
        Column(
            Modifier.fillMaxWidth()
                .drawBehind {
                    drawRect(color = bar, topLeft = Offset.Zero, size = Size(3.dp.toPx(), size.height))
                }
                .padding(start = 12.dp, top = 6.dp, end = 8.dp, bottom = 4.dp)
                .semantics {
                        onLongClick(tr(R.string.selection_open)) { showSelection(snapshot(), null); true }
                        customActions = listOf(CustomAccessibilityAction(tr(R.string.chat_copy)) {
                            copyMessage(context, part.fullText)
                        })
                    }
        ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (automation == null) Icons.Rounded.Groups else Icons.Rounded.Schedule,
                        null, Modifier.size(15.dp), tint = bar)
                    Spacer(Modifier.width(5.dp))
                    Text(
                        author,
                        Modifier.weight(1f),
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = bar
                    )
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
                    if (automation?.id != null && openAutomation != null) {
                        Row(Modifier.padding(start = 4.dp)
                            .clickable(role = Role.Button, onClickLabel = tr(R.string.automation_open)) {
                                openAutomation(part)
                            }.heightIn(min = 40.dp).padding(start = 8.dp, end = 2.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(tr(R.string.automation_details), style = MaterialTheme.typography.labelMedium, color = bar)
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(16.dp), tint = bar)
                        }
                    }
                }
                Spacer(Modifier.height(3.dp))
                Box(
                    Modifier.fillMaxWidth()
                        .workerCardTapToggle(showToggle, reportId to expanded) {
                            onExpandedChange(reportId, !expanded)
                        }
                        .semantics {
                            if (showToggle) onClick(toggleLabel) {
                                onExpandedChange(reportId, !expanded)
                                true
                            }
                        }
                ) {
                    SelectableMessage(controller, ::snapshot, showSelection) {
                        if (expanded) {
                            val fragments = remember(part.fullText, part.reportParts) {
                                workerReportFragments(part.fullText, part.reportParts)
                            }
                            Column(Modifier.fillMaxWidth()) {
                                for (fragment in fragments) {
                                    if (fragment.text.isNotEmpty())
                                        MarkdownBody(fragment.text, fragment.startsInCode, false)
                                }
                            }
                        } else {
                            Text(
                                part.fullText,
                                modifier = Modifier.fillMaxWidth(),
                                style = bodyStyle,
                                color = colors.onSurface,
                                maxLines = WORKER_REPORT_PREVIEW_LINES,
                                overflow = TextOverflow.Ellipsis,
                                onTextLayout = { layout ->
                                    overflow = layout.hasVisualOverflow ||
                                        layout.lineCount > WORKER_REPORT_PREVIEW_LINES
                                }
                            )
                        }
                    }
                }
                if (showToggle) {
                    val label = toggleLabel
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(role = Role.Button, onClickLabel = label) {
                                onExpandedChange(reportId, !expanded)
                            }
                            .semantics { onClick(label) { onExpandedChange(reportId, !expanded); true } }
                            .heightIn(min = 36.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            label,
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
