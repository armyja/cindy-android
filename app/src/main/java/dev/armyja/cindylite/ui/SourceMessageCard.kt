package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

private val cardInset = 6.dp
private val titleGap = 4.dp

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
    trailing: (@Composable () -> Unit)? = null,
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
            .padding(start = 12.dp, top = cardInset, bottom = cardInset)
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
            MessageHeader(part.createdAt, expanded.takeIf { showToggle }, ::toggle,
                Modifier.heightIn(min = titleLine), action = trailing) {
                title(id)
            }
            Box(Modifier.fillMaxWidth().padding(end = 8.dp, top = titleGap)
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
