package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.WorkerDispatch
import dev.armyja.cindylite.tr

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

/** Dispatches stay visible even when the surrounding tool group is closed. */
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
    SourceMessageCard(part, body, barColor, overrides, searchQuery, onExpandedChange,
        showSelection, controller, Modifier.semantics { contentDescription = cardDescription },
        unavailable = !hasBody
    ) {
        Icon(Icons.AutoMirrored.Rounded.Send, null, Modifier.size(15.dp), tint = barColor)
        Spacer(Modifier.width(5.dp))
        Text(header, Modifier.weight(1f), fontSize = 12.sp, lineHeight = 16.sp,
            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, color = barColor)
        if (statusLabel != null) {
            Spacer(Modifier.width(6.dp))
            Text(statusLabel, fontSize = 11.sp, lineHeight = 16.sp,
                fontWeight = FontWeight.Medium, maxLines = 1, color = statusColor)
        }
    }
}
