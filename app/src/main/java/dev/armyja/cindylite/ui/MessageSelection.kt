package dev.armyja.cindylite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlin.math.roundToInt

internal class MessageSelection(val text: String, val rowId: String?, val clientId: String, val whole: Boolean)

internal fun copyMessage(context: Context, text: String): Boolean {
    val result = runCatching {
        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        clipboard.setPrimaryClip(ClipData.newPlainText(tr(R.string.chat_message), text))
    }
    if (result.isFailure || Build.VERSION.SDK_INT < 33) {
        val message = if (result.isSuccess) R.string.chat_copied else R.string.chat_copy_error
        Toast.makeText(context, tr(message), Toast.LENGTH_SHORT).show()
    }
    return result.isSuccess
}

// Selection and dragging stay with Compose. Use Android's contextual toolbar at the
// actual selection bounds, including font scaling, multi-window offsets and scrolling.
private class MessageToolbar(
    private val view: View,
    private val snapshot: () -> MessageSelection,
    private val actions: (MessageSelection) -> Set<Revision>,
    private val open: (MessageSelection, Revision?) -> Unit,
    private val extra: () -> Map<Int, () -> Unit>,
    private val clear: () -> Unit
) : TextToolbar {
    private var mode: ActionMode? = null
    private var bounds = Rect.Zero
    private var copySelection: (() -> Unit)? = null
    private var selectAll: (() -> Unit)? = null
    override val status get() = if (mode == null) TextToolbarStatus.Hidden else TextToolbarStatus.Shown

    override fun showMenu(rect: Rect, onCopyRequested: (() -> Unit)?, onPasteRequested: (() -> Unit)?,
                          onCutRequested: (() -> Unit)?, onSelectAllRequested: (() -> Unit)?) {
        bounds = rect
        copySelection = onCopyRequested
        selectAll = onSelectAllRequested
        val current = mode
        if (current != null) {
            current.invalidate()
            current.invalidateContentRect()
            return
        }
        if (!view.isAttachedToWindow || onCopyRequested == null) return
        val message = snapshot()
        val callback = object : ActionMode.Callback2() {
            override fun onGetContentRect(mode: ActionMode, view: View, out: android.graphics.Rect) {
                out.set(bounds.left.roundToInt(), bounds.top.roundToInt(),
                    bounds.right.roundToInt(), bounds.bottom.roundToInt())
            }

            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                fun add(id: Int, priority: Int, overflow: Boolean = false) {
                    menu.add(Menu.NONE, id, priority, tr(id)).setShowAsAction(
                        if (overflow) MenuItem.SHOW_AS_ACTION_NEVER else MenuItem.SHOW_AS_ACTION_IF_ROOM)
                }
                add(R.string.selection_copy, 1)
                add(R.string.selection_all, 2)
                extra().keys.forEachIndexed { index, id -> add(id, 3 + index) }
                val available = actions(message)
                if (Revision.FORK in available) add(R.string.selection_fork, 3, true)
                if (Revision.EDIT in available) add(R.string.selection_edit, 4, true)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                val all = menu.findItem(R.string.selection_all) ?: return false
                val visible = !message.whole || selectAll != null
                if (all.isVisible == visible) return false
                all.isVisible = visible
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    R.string.selection_copy -> copySelection?.invoke()
                    R.string.selection_all -> {
                        if (!message.whole) open(message, null)
                        else {
                            selectAll?.invoke()
                            selectAll = null
                            mode.invalidate()
                            return true
                        }
                    }
                    R.string.selection_fork -> open(message, Revision.FORK)
                    R.string.selection_edit -> open(message, Revision.EDIT)
                    else -> extra()[item.itemId]?.invoke() ?: return false
                }
                mode.finish()
                clear()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (this@MessageToolbar.mode === mode) this@MessageToolbar.mode = null
            }
        }
        mode = view.startActionMode(callback, ActionMode.TYPE_FLOATING)
    }

    override fun hide() {
        mode?.finish()
        mode = null
        copySelection = null
        selectAll = null
    }
}

@Composable
internal fun SelectableMessage(
    vm: LiteModel?, snapshot: () -> MessageSelection, open: (MessageSelection, Revision?) -> Unit,
    extra: Map<Int, () -> Unit> = emptyMap(),
    content: @Composable () -> Unit
) {
    val view = LocalView.current
    val focus = LocalFocusManager.current
    val additional by rememberUpdatedState(extra)
    val latest by rememberUpdatedState(snapshot)
    val toolbar = remember(view, vm) {
        MessageToolbar(view, { latest() },
            { message -> if (vm == null || message.rowId == null) emptySet()
                else revisionOptions(vm, message, vm.hasOlder) }, open, { additional }, { focus.clearFocus() })
    }
    DisposableEffect(toolbar) { onDispose { toolbar.hide() } }
    CompositionLocalProvider(LocalTextToolbar provides toolbar) {
        SelectionContainer(content = content)
    }
}

// Optional full-text view for selections spanning multiple independently recycled
// message chunks. It never opens on the initial long press.
@Composable
internal fun FullMessageSelection(snapshot: MessageSelection, dismiss: () -> Unit) {
    val context = LocalContext.current
    LiteDialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            val field = remember(snapshot) { TextFieldState(snapshot.text, TextRange(0, snapshot.text.length)) }
            val focus = remember { FocusRequester() }
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(dismiss) { Icon(Icons.Rounded.Close, tr(R.string.selection_close)) }
                    Text(tr(R.string.selection_open), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = {
                        val range = field.selection
                        if (!range.collapsed && copyMessage(context, snapshot.text.substring(range.min, range.max))) dismiss()
                    }, enabled = !field.selection.collapsed) { Text(tr(R.string.selection_copy)) }
                }
                BasicTextField(state = field, readOnly = true,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(16.dp).focusRequester(focus),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface))
            }
            LaunchedEffect(field) { focus.requestFocus() }
        }
    }
}
