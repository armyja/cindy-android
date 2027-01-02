package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val sourceTimeFormat = DateTimeFormatter.ofPattern("HH:mm")
private val cardInset = 6.dp
internal val sourceHeaderHeight = 32.dp

/** One logical source message owns its header, selection, preview and full text.
 * Its neighbours and the list edge are spaced by the timeline, not by the card. */
@Composable
internal fun SourceMessageCard(
    part: Part,
    body: String,
    accent: Color,
    overrides: Map<String, Boolean>,
    searchQuery: String?,
    onExpandedChange: (String, Boolean) -> Unit,
    showSelection: (MessageSelection, Revision?) -> Unit,
    controller: LiteModel?,
    modifier: Modifier = Modifier,
    searchRevealed: Boolean = false,
    unavailable: Boolean = false,
    trailing: @Composable () -> Unit = {},
    title: @Composable RowScope.(String) -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val id = part.key.substringBeforeLast('/')
    val startsInCode = part.reportParts.firstOrNull()?.startsInCode == true
    val stamp = if (part.createdAt > 0) remember(part.createdAt) {
        Instant.ofEpochMilli(part.createdAt).atZone(ZoneId.systemDefault()).format(sourceTimeFormat)
    } else null
    var overflow by remember(id, body) { mutableStateOf(false) }
    val expanded = workerReportExpanded(overrides, id, searchQuery, body, overflow, searchRevealed)
    val showToggle = workerCardCanToggle(overflow, overrides[id])
    val label = tr(if (expanded) R.string.worker_report_collapse else R.string.worker_report_expand)
    fun toggle() = onExpandedChange(id, !expanded)
    fun snapshot() = MessageSelection(body, rowId = null, clientId = part.client, whole = true)
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = colors.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f))
    ) {
        Column(Modifier.fillMaxWidth()
            .drawBehind { drawRect(accent, size = Size(3.dp.toPx(), size.height)) }
            .padding(start = 12.dp, top = cardInset, end = 8.dp, bottom = cardInset)
            .semantics {
                onLongClick(tr(R.string.selection_open)) { showSelection(snapshot(), null); true }
                customActions = listOf(CustomAccessibilityAction(tr(R.string.chat_copy)) {
                    copyMessage(context, body)
                })
            }
        ) {
            // Overflow is known after text measurement. Toggle in place without inserting a footer.
            Row(Modifier.fillMaxWidth().heightIn(min = sourceHeaderHeight),
                verticalAlignment = Alignment.CenterVertically) {
                title(id)
                if (stamp != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(stamp, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1,
                        fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
                }
                if (showToggle) {
                    Box(Modifier.clickable(role = Role.Button, onClickLabel = label, onClick = ::toggle)
                        .heightIn(min = sourceHeaderHeight).padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center) {
                        Text(label, maxLines = 1, fontSize = 12.sp, lineHeight = 16.sp, color = colors.primary)
                    }
                }
                trailing()
            }
            Box(Modifier.fillMaxWidth()
                .workerCardTapToggle(showToggle, id to expanded, ::toggle)
                .semantics { if (showToggle) onClick(label) { toggle(); true } }
            ) {
                SelectableMessage(controller, ::snapshot, showSelection) {
                    when {
                        unavailable -> Text(body, style = MarkdownBodyTextStyle, color = colors.onSurfaceVariant)
                        expanded -> MarkdownBody(body, startsInCode, false)
                        else -> MarkdownPreviewBody(body, startsInCode = startsInCode,
                            maxLines = WORKER_REPORT_PREVIEW_LINES, modifier = Modifier.fillMaxWidth(),
                            color = colors.onSurface) { overflow = it }
                    }
                }
            }
        }
    }
}
