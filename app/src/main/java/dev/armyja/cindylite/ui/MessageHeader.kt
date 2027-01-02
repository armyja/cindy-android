package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val messageTime = DateTimeFormatter.ofPattern("HH:mm")
internal val messageHeaderGap = 6.dp

internal enum class MessageHeaderKind { INCOMING, OUTGOING, CARD }

internal fun foldLabel(expanded: Boolean) = tr(if (expanded) R.string.wb_collapse else R.string.wb_expand)

@Composable
internal fun InlineFold(
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    actionLabel: String = foldLabel(expanded),
    endPadding: Dp = 8.dp
) {
    Box(modifier.clickable(interactionSource = null, indication = null, enabled = enabled,
        role = Role.Button, onClickLabel = actionLabel, onClick = onToggle)
        .padding(start = 8.dp, end = endPadding), contentAlignment = Alignment.Center) {
        Text(foldLabel(expanded), maxLines = 1, fontSize = 12.sp, lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else .38f))
    }
}

@Composable
private fun MessageTime(createdAt: Long, outgoing: Boolean = false) {
    if (createdAt <= 0) return
    val stamp = remember(createdAt) {
        Instant.ofEpochMilli(createdAt).atZone(ZoneId.systemDefault()).format(messageTime)
    }
    // Alignment signals ownership visually. Keep the author accessible to screen readers.
    val clock = if (outgoing) Modifier.semantics { contentDescription = "${tr(R.string.chat_me)} $stamp" }
        else Modifier
    Text(stamp, Modifier.padding(start = if (outgoing) 5.dp else messageHeaderGap).then(clock),
        fontSize = 11.sp, lineHeight = 16.sp,
        fontFamily = FontFamily.Monospace, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun MessageMoreButton(open: () -> Unit) {
    // The 18dp MoreHoriz glyph has 3dp of space on both sides. Count it
    // toward the leading gap and keep it at the rounded end of the bubble.
    Box(Modifier.height(22.dp).clickable(role = Role.Button, onClick = open)
        .padding(start = messageHeaderGap - 3.dp), contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.MoreHoriz, tr(R.string.group_actions), Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Incoming times follow the author. Outgoing times and card times hug their own
 * end edge. Only a present action takes space after the clock. */
@Composable
internal fun MessageHeader(
    kind: MessageHeaderKind,
    createdAt: Long,
    expanded: Boolean?,
    onToggle: (() -> Unit)?,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
    title: @Composable RowScope.() -> Unit
) {
    val outgoing = kind == MessageHeaderKind.OUTGOING
    val incoming = kind == MessageHeaderKind.INCOMING
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start) {
        title()
        if (incoming) MessageTime(createdAt)
        if (expanded != null && onToggle != null) {
            // The following clock already supplies the gap.
            InlineFold(expanded, onToggle, endPadding = if (incoming) 8.dp else 0.dp)
        }
        if (!incoming) MessageTime(createdAt, outgoing)
        action?.invoke()
    }
}
