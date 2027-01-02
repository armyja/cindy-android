package dev.armyja.cindylite.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal const val PENDING_HEADER_KEY = "section/ACTION"
internal const val PENDING_ROW_KEY_PREFIX = "ACTION/task/"
internal const val PENDING_HINT_AVATAR_LIMIT = 3

internal fun pendingHintEntries(pending: List<BoardEntry>): List<BoardEntry> =
    if (pending.size <= PENDING_HINT_AVATAR_LIMIT) pending else pending.take(PENDING_HINT_AVATAR_LIMIT)

internal fun isPendingItemVisible(
    key: Any?,
    offset: Int,
    size: Int,
    viewportStart: Int,
    viewportEnd: Int
): Boolean {
    if (size <= 0 || viewportEnd <= viewportStart) return false
    if (offset >= viewportEnd || offset + size <= viewportStart) return false
    return key == PENDING_HEADER_KEY || (key is String && key.startsWith(PENDING_ROW_KEY_PREFIX))
}

internal fun shouldShowPendingHint(
    pendingCount: Int,
    collapsed: Boolean,
    hasLayout: Boolean,
    sectionVisible: Boolean
): Boolean = pendingCount > 0 && (collapsed || hasLayout && !sectionVisible)

internal fun canAcceptPendingJump(
    showHint: Boolean,
    jumpActive: Boolean,
    pendingCount: Int,
    sectionIndex: Int,
    userDragging: Boolean
): Boolean = showHint && !jumpActive && pendingCount > 0 && sectionIndex >= 0 && !userDragging

internal fun resolvePendingJumpTarget(
    pendingCount: Int,
    sectionIndex: Int,
    totalItemsCount: Int,
    userDragging: Boolean
): Int? {
    if (pendingCount <= 0 || userDragging) return null
    if (sectionIndex < 0 || sectionIndex >= totalItemsCount) return null
    return sectionIndex
}

private data class PendingJump(val id: Int, val needsExpand: Boolean)

/** Lightweight floating pill anchored near the top of the task list. Shows only an upward
 * arrow and up to three overlapping circular avatars whenever pending tasks exist and are
 * either collapsed or scrolled completely out of the viewport. */
@Composable
internal fun BoxScope.BoardPendingHint(
    scroll: LazyListState,
    pending: List<BoardEntry>,
    collapsed: Boolean,
    sectionIndex: Int,
    onExpand: () -> Unit,
    avatar: @Composable (BoardEntry, Dp) -> Unit
) {
    val avatarEntries = remember(pending) { pendingHintEntries(pending) }
    val isEmpty = pending.isEmpty()
    val showHint by remember(scroll, collapsed, isEmpty) {
        derivedStateOf {
            if (isEmpty) false
            else if (collapsed) true
            else {
                val layout = scroll.layoutInfo
                val start = layout.viewportStartOffset
                val end = layout.viewportEndOffset
                val hasLayout = layout.totalItemsCount > 0 && end > start && layout.visibleItemsInfo.isNotEmpty()
                val visible = hasLayout && layout.visibleItemsInfo.any { item ->
                    isPendingItemVisible(item.key, item.offset, item.size, start, end)
                }
                shouldShowPendingHint(1, false, hasLayout, visible)
            }
        }
    }
    val dragged by scroll.interactionSource.collectIsDraggedAsState()
    val currentShowHint by rememberUpdatedState(showHint)
    val currentPendingCount by rememberUpdatedState(pending.size)
    val currentCollapsed by rememberUpdatedState(collapsed)
    val currentSectionIndex by rememberUpdatedState(sectionIndex)
    val currentDragged by rememberUpdatedState(dragged)
    val currentOnExpand by rememberUpdatedState(onExpand)
    val motion = LocalMotion.current
    var jumpSeq by remember { mutableIntStateOf(0) }
    var jump by remember { mutableStateOf<PendingJump?>(null) }

    LaunchedEffect(jump) {
        val request = jump ?: return@LaunchedEffect
        try {
            if (request.needsExpand) {
                val settled = withTimeoutOrNull(500L) {
                    snapshotFlow {
                        !currentCollapsed || currentPendingCount <= 0 || currentSectionIndex < 0 || currentDragged
                    }.first { it }
                } ?: false
                if (!settled || currentCollapsed) return@LaunchedEffect
                // Wait one frame for LazyColumn to compose expanded rows before checking bounds.
                withFrameNanos { }
            }
            val target = resolvePendingJumpTarget(
                pendingCount = currentPendingCount,
                sectionIndex = currentSectionIndex,
                totalItemsCount = scroll.layoutInfo.totalItemsCount,
                userDragging = currentDragged
            ) ?: return@LaunchedEffect
            if (motion) scroll.animateScrollToItem(target)
            else scroll.scrollToItem(target)
        } finally {
            if (jump?.id == request.id) jump = null
        }
    }

    val colors = MaterialTheme.colorScheme
    val pillColor = colors.surface
    val enter = if (motion) fadeIn(tween(150)) + slideInVertically(tween(150)) { -it / 3 } else EnterTransition.None
    val exit = if (motion && !isEmpty) fadeOut(tween(120)) + slideOutVertically(tween(120)) { -it / 3 }
        else ExitTransition.None
    val description = tr(R.string.board_pending_hint_cd)

    AnimatedVisibility(
        visible = showHint,
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
        enter = enter,
        exit = exit
    ) {
        Surface(
            enabled = showHint && jump == null,
            onClick = {
                if (!canAcceptPendingJump(
                        showHint = currentShowHint,
                        jumpActive = jump != null,
                        pendingCount = currentPendingCount,
                        sectionIndex = currentSectionIndex,
                        userDragging = currentDragged
                    )
                ) return@Surface
                val needsExpand = currentCollapsed
                jump = PendingJump(++jumpSeq, needsExpand)
                if (needsExpand) currentOnExpand()
            },
            shape = CircleShape,
            color = pillColor,
            contentColor = colors.primary,
            border = BorderStroke(1.dp, colors.outlineVariant),
            modifier = Modifier.semantics(mergeDescendants = true) {
                contentDescription = description
            }
        ) {
            Row(
                modifier = Modifier.height(40.dp).padding(start = 12.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.ArrowUpward,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = colors.primary
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy((-7).dp)
                ) {
                    avatarEntries.forEachIndexed { index, entry ->
                        Box(
                            modifier = Modifier
                                .size(27.dp)
                                .zIndex(index.toFloat())
                                .background(pillColor, CircleShape)
                                .border(1.5.dp, pillColor, CircleShape)
                                .padding(1.5.dp)
                                .clip(CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            avatar(entry, 24.dp)
                        }
                    }
                }
            }
        }
    }
}
