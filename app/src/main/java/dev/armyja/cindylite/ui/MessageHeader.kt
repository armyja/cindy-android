package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val messageTime = DateTimeFormatter.ofPattern("HH:mm")
internal val messageActionWidth = 36.dp

internal fun foldLabel(expanded: Boolean) = tr(if (expanded) R.string.wb_collapse else R.string.wb_expand)

@Composable
internal fun InlineFold(
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    actionLabel: String = foldLabel(expanded)
) {
    Box(modifier.clickable(interactionSource = null, indication = null, enabled = enabled,
        role = Role.Button, onClickLabel = actionLabel, onClick = onToggle)
        .padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
        Text(foldLabel(expanded), maxLines = 1, fontSize = 12.sp, lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else .38f))
    }
}

/**
 * The time and menu take their width first. Overflow, thread counts and the fold
 * action all live in the remaining space. A late preview measurement can't move
 * the clock or add a second row. Keep the outgoing action just before “Me”.
 */
@Composable
internal fun MessageHeader(
    createdAt: Long,
    expanded: Boolean?,
    onToggle: (() -> Unit)?,
    modifier: Modifier = Modifier,
    outgoing: Boolean = false,
    action: (@Composable () -> Unit)? = null,
    title: @Composable RowScope.() -> Unit
) {
    // Allow for CJK fallback glyphs when a live reply replaces the Latin author.
    val line = with(LocalDensity.current) { 18.sp.toDp() }
    val header = modifier.fillMaxWidth().heightIn(min = line)
    if (!outgoing && createdAt <= 0 && expanded == null && action == null) {
        Row(header, verticalAlignment = Alignment.CenterVertically, content = title)
        return
    }
    Row(header, verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start) {
            if (outgoing && expanded != null && onToggle != null) InlineFold(expanded, onToggle)
            title()
            if (!outgoing && expanded != null && onToggle != null) InlineFold(expanded, onToggle)
        }
        if (createdAt > 0) {
            val stamp = remember(createdAt) {
                Instant.ofEpochMilli(createdAt).atZone(ZoneId.systemDefault()).format(messageTime)
            }
            Text(stamp, Modifier.padding(start = 6.dp, end = if (action == null) messageActionWidth else 0.dp),
                fontSize = 11.sp, lineHeight = 16.sp,
                fontFamily = FontFamily.Monospace, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (action != null) Box(Modifier.width(messageActionWidth), contentAlignment = Alignment.Center) { action() }
    }
}
