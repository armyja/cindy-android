package dev.armyja.cindylite.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.SessionOrigin
import dev.armyja.cindylite.tasks.fromBuddy
import dev.armyja.cindylite.tr

/** Search excerpts and offline previews can render an attribution without exposing navigation. */
internal typealias LetterActions = (String, SessionOrigin) -> (() -> Unit)?
internal val LocalLetterActions = staticCompositionLocalOf<LetterActions?> { null }

internal fun SessionOrigin.letterLabel(): String = when {
    fromBuddy -> senderBotName?.let { tr(R.string.letter_buddy, it) } ?: tr(R.string.letter_other_buddy)
    else -> senderSessionTitle?.let { tr(R.string.letter_task, it) } ?: tr(R.string.letter_other_task)
}

@Composable
internal fun SessionLetterHeading(
    origin: SessionOrigin, messageId: String, color: Color, modifier: Modifier = Modifier
) {
    val action = LocalLetterActions.current?.invoke(messageId, origin)
    val title = origin.letterLabel()
    val openLabel = tr(if (origin.fromBuddy) R.string.letter_open_buddy else R.string.letter_open_task)
    val info = remember(origin) {
        listOfNotNull(
            origin.senderBotId?.let { tr(R.string.letter_buddy_id, it) },
            origin.target()?.let { tr(R.string.letter_session_id, origin.senderSessionId) }
        ).joinToString("\n")
    }
    var showInfo by remember(origin, messageId) { mutableStateOf(false) }
    if (showInfo) {
        LiteAlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(title) },
            text = { SelectionContainer { Text(info) } },
            confirmButton = {
                TextButton(onClick = { showInfo = false }) { Text(tr(R.string.wb_close)) }
            }
        )
    }
    val openInfo = if (info.isEmpty()) null else ({ showInfo = true })
    val click = action ?: openInfo
    val interactive = if (click == null) modifier else modifier.combinedClickable(
        role = Role.Button,
        onClickLabel = if (action != null) openLabel else tr(R.string.letter_info),
        onLongClickLabel = if (openInfo != null) tr(R.string.letter_info) else null,
        onLongClick = openInfo,
        onClick = click
    )
    Row(interactive.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Rounded.Send, null, Modifier.size(14.dp), tint = color)
        Spacer(Modifier.width(5.dp))
        Text(title, Modifier.weight(1f, fill = false), fontSize = 12.sp, lineHeight = 16.sp,
            fontWeight = FontWeight.Medium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(6.dp))
        Text(if (action != null) openLabel else tr(R.string.letter_unavailable),
            style = MaterialTheme.typography.labelSmall,
            color = if (action != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
