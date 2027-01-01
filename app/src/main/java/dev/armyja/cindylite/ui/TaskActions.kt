package dev.armyja.cindylite.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskAction
import kotlin.math.roundToInt

internal enum class TaskPanel { PIN, COMPLETE, MENU }

private val TaskAction.label get() = when (this) {
    TaskAction.PIN -> tr(R.string.wb_pin)
    TaskAction.UNPIN -> tr(R.string.wb_unpin)
    TaskAction.COMPLETE -> tr(R.string.wb_mark_done)
    TaskAction.REOPEN -> tr(R.string.wb_reopen)
}

private val TaskAction.icon get() = when (this) {
    TaskAction.PIN, TaskAction.UNPIN -> Icons.Rounded.PushPin
    TaskAction.COMPLETE -> Icons.Rounded.CheckCircle
    TaskAction.REOPEN -> Icons.AutoMirrored.Rounded.Undo
}

/** Dragging only moves the foreground. A separate tap on a revealed action commits it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TaskActionRow(
    task: Task?,
    panel: TaskPanel?,
    modifier: Modifier,
    background: Color,
    reveal: (TaskPanel?) -> Unit,
    open: () -> Unit,
    change: (TaskAction) -> Unit,
    content: @Composable () -> Unit
) {
    if (task == null) {
        Box(modifier.background(background).clickable(onClick = open)) { content() }
        return
    }
    val pin = if (task.pinnedAt == null) TaskAction.PIN else TaskAction.UNPIN
    val complete = if (task.manuallyCompleted) TaskAction.REOPEN else TaskAction.COMPLETE
    val width = 92.dp
    val distance = with(LocalDensity.current) { width.toPx() }
    val motion = LocalMotion.current
    val position = remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var release by remember { mutableIntStateOf(0) }
    val drag = rememberDraggableState { delta ->
        position.floatValue = (position.floatValue + delta).coerceIn(-distance, distance)
    }
    val direction by remember { derivedStateOf { position.floatValue.compareTo(0f) } }
    LaunchedEffect(dragging, release, panel, distance, motion) {
        if (dragging) return@LaunchedEffect
        val target = when (panel) {
            TaskPanel.PIN -> distance
            TaskPanel.COMPLETE -> -distance
            else -> 0f
        }
        if (motion && target != position.floatValue) {
            Animatable(position.floatValue).animateTo(target, tween(135)) {
                if (!dragging) position.floatValue = value
            }
        } else position.floatValue = target
    }
    fun commit(action: TaskAction) {
        reveal(null)
        change(action)
    }
    Box(modifier.fillMaxWidth().clipToBounds()) {
        if (direction != 0) {
            val leading = direction > 0
            val action = if (leading) pin else complete
            val active = !dragging && panel == (if (leading) TaskPanel.PIN else TaskPanel.COMPLETE)
            val colors = MaterialTheme.colorScheme
            val tint = if (leading) colors.onSecondaryContainer else colors.onPrimaryContainer
            Box(Modifier.matchParentSize()) {
                Column(Modifier.align(if (leading) Alignment.CenterStart else Alignment.CenterEnd)
                    .width(width).fillMaxHeight().padding(3.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (leading) colors.secondaryContainer else colors.primaryContainer)
                    .clickable(enabled = active, role = Role.Button) { commit(action) },
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(action.icon, null, Modifier.size(19.dp), tint = tint)
                    Text(action.label, color = tint, style = MaterialTheme.typography.labelMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Box(Modifier.fillMaxWidth().offset { IntOffset(position.floatValue.roundToInt(), 0) }
            .background(background)
            .draggable(drag, Orientation.Horizontal,
                reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
                onDragStarted = {
                    dragging = true
                    reveal(null)
                },
                onDragStopped = {
                    val x = position.floatValue
                    reveal(when {
                        x > distance * .42f -> TaskPanel.PIN
                        x < -distance * .42f -> TaskPanel.COMPLETE
                        else -> null
                    })
                    dragging = false
                    release++
                })
            .combinedClickable(onLongClickLabel = tr(R.string.wb_task_actions), onLongClick = { reveal(TaskPanel.MENU) },
                onClick = open)) { content() }
        if (panel == TaskPanel.MENU) {
            LiteDropdownMenu(expanded = true, onDismissRequest = { reveal(null) }, shape = RoundedCornerShape(16.dp)) {
                for (action in listOf(pin, complete)) {
                    DropdownMenuItem(text = { Text(action.label) },
                        leadingIcon = { Icon(action.icon, null) }, onClick = { commit(action) })
                }
            }
        }
    }
}
