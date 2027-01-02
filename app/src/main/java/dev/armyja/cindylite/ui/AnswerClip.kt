package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.AnswerMedia
import dev.armyja.cindylite.tasks.answerClipDisplayName
import dev.armyja.cindylite.tasks.answerClipSourceValid
import dev.armyja.cindylite.tr

/**
 * Click-to-load audio/video card for cindy-ui answer nodes.
 * Never auto-downloads or auto-plays. Dismisses immediately when the bound answer,
 * media handle, node ID, kind or source changes. Caption rendering is owned by InlineAnswer.
 */
@Composable
internal fun AnswerClip(
    media: AnswerMedia?,
    nodeId: String,
    kind: String,
    src: String,
    alt: String
) {
    val audio = kind == "audio"
    val validSource = remember(kind, src) { answerClipSourceValid(kind, src) }
    val playable = media != null && validSource && (kind == "audio" || kind == "video")
    val label = remember(kind, src, alt) {
        alt.trim().ifBlank {
            answerClipDisplayName(kind, src)
                ?: tr(if (audio) R.string.answer_clip_audio else R.string.task_video)
        }
    }
    val colors = MaterialTheme.colorScheme
    key(media, nodeId, kind, src) {
        var playing by remember { mutableStateOf(false) }
        val statusText = when {
            playable -> tr(if (audio) R.string.answer_clip_tap_audio else R.string.answer_clip_tap_video)
            !validSource -> tr(if (audio) R.string.answer_clip_invalid_audio else R.string.answer_clip_invalid_video)
            else -> tr(if (audio) R.string.answer_clip_unavailable_audio else R.string.answer_clip_unavailable_video)
        }
        Surface(
            onClick = { if (playable) playing = true },
            enabled = playable,
            shape = RoundedCornerShape(12.dp),
            color = if (playable) colors.surfaceContainerLow else colors.surfaceContainer,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.7f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .background(
                            if (playable) colors.primaryContainer else colors.surfaceVariant,
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            playable && audio -> Icons.Rounded.Headphones
                            playable -> Icons.Rounded.PlayArrow
                            audio -> Icons.Rounded.AudioFile
                            else -> Icons.Rounded.VideocamOff
                        },
                        contentDescription = null,
                        tint = if (playable) colors.primary else colors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (playable) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (playable) colors.primary else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (playing && media != null && playable) {
            TaskVideoDialog(
                name = label,
                dismiss = { playing = false },
                download = { sink, progress -> media.play(nodeId, kind, src, sink, progress) },
                audioOnly = audio
            )
        }
    }
}
