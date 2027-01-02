package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

private val cardInset = 6.dp
private val titleGap = 4.dp

/** The icon and label share a target. Leave the spare title width and clock inert. */
@Composable
internal fun RowScope.SourceHeading(
    icon: ImageVector, label: String, color: Color,
    clickLabel: String? = null, onClick: (() -> Unit)? = null
) {
    val slot = Modifier.weight(1f).wrapContentWidth(Alignment.Start)
    val target = if (onClick == null) slot else slot.clickable(
        role = Role.Button, onClickLabel = clickLabel, onClick = onClick
    )
    Row(target, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(15.dp), tint = color)
        Spacer(Modifier.width(5.dp))
        Text(label, Modifier.weight(1f, fill = false), fontSize = 12.sp, lineHeight = 16.sp,
            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, color = color)
    }
}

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
    title: @Composable RowScope.(String) -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val id = part.key.substringBeforeLast('/')
    val startsInCode = part.reportParts.firstOrNull()?.startsInCode == true
    var overflow by remember(id, body) { mutableStateOf(false) }
    val expanded = workerReportExpanded(overrides, id, searchQuery, body, overflow, searchRevealed)
    val showToggle = workerCardCanToggle(overflow, overrides[id])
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
            // Size to one title line or the icon. Put the separation *between* title and
            // body, so centring a short label can't add half a button above the title.
            val titleLine = with(LocalDensity.current) { 16.sp.toDp() }.coerceAtLeast(16.dp)
            MessageHeader(MessageHeaderKind.CARD, part.createdAt, expanded.takeIf { showToggle }, ::toggle,
                Modifier.heightIn(min = titleLine)) {
                title(id)
            }
            Box(Modifier.fillMaxWidth().padding(top = titleGap)
                .workerCardTapToggle(showToggle, id to expanded, ::toggle)
                .semantics { if (showToggle) onClick(foldLabel(expanded)) { toggle(); true } }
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
