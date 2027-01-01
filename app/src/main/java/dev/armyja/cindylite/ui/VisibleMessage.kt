package dev.armyja.cindylite.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.tasks.TASK_READ_DWELL_MS
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

// A Worker preview hides the Lead even though they share a focused Android window.
internal val LocalConversationCovered = compositionLocalOf { false }

/** Only the rendered end of a foreground conversation owns read receipts. A cached
 * page, search anchor, transient fling or a hidden window cannot acknowledge messages. */
@Composable
internal fun VisibleMessage(
    list: LazyListState, rowKey: String, messageId: String?, controller: LiteModel?, room: Conversations?
) {
    if (LocalConversationCovered.current || messageId == null || messageId.startsWith("pending/")) return
    val synced = controller?.syncedTail
    if (room == null && (synced == null || synced.message != messageId)) return
    if (room != null && !room.ready) return
    val owner = LocalLifecycleOwner.current
    val window = LocalWindowInfo.current
    LaunchedEffect(owner, list, rowKey, messageId, synced, room?.target?.key, room?.thread?.id) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                window.isWindowFocused && !list.isScrollInProgress &&
                    list.layoutInfo.visibleItemsInfo.any { it.index == 0 && it.key == rowKey && it.size > 0 }
            }.collectLatest { visible ->
                if (visible) {
                    delay(TASK_READ_DWELL_MS)
                    if (room != null) room.markVisible(messageId)
                    else if (synced != null) controller?.markVisible(synced)
                }
            }
        }
    }
}
