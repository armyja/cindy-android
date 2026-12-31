package dev.armyja.cindylite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.icu.text.BreakIterator
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

// An immutable snapshot outlives both the pressed lazy item and the live reply.
internal class MessageSelection(val text: String, offset: Int, val rowId: String?, val clientId: String) {
    val range: TextRange = wordAt(text, offset)
}

private fun wordAt(text: String, offset: Int): TextRange {
    if (text.isEmpty()) return TextRange.Zero
    var at = offset.coerceIn(0, text.lastIndex)
    while (at > 0 && text[at].isWhitespace()) at--
    while (at < text.lastIndex && text[at].isWhitespace()) at++
    if (at > 0 && text[at].isLowSurrogate()) at--
    // Avoid handing a whole code block to the word breaker for a single press.
    val start = (at - 96).coerceAtLeast(0)
    val sample = text.substring(start, minOf(at + 96, text.length))
    val iterator = if (text[at].isLetterOrDigit()) BreakIterator.getWordInstance()
        else BreakIterator.getCharacterInstance()
    iterator.setText(sample)
    val end = iterator.following(at - start)
    val begin = iterator.previous()
    return if (begin >= 0 && end > begin) TextRange(start + begin, start + end)
        else TextRange(at, at + Character.charCount(text.codePointAt(at)))
}

// Short taps and scrolling belong to the existing links and scroll containers.
// Only intercept the release after a long press has actually succeeded.
@Composable
internal fun Modifier.messagePress(select: (Offset) -> Unit): Modifier {
    val action by rememberUpdatedState(select)
    val feedback = LocalHapticFeedback.current
    return pointerInput(feedback) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            press.consume()
            feedback.performHapticFeedback(HapticFeedbackType.LongPress)
            action(down.position)
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
}

// TextLayoutResult refers to displayed glyphs. Recover the source position on
// demand, without retaining an offset table for every paragraph in the list.
internal class MessageHit : (TextLayoutResult) -> Unit {
    private var layout: TextLayoutResult? = null
    override fun invoke(value: TextLayoutResult) { layout = value }

    fun offset(point: Offset, source: String): Int {
        val result = layout ?: return 0
        val shown = result.layoutInput.text.text
        if (shown.isEmpty()) return 0
        var index = result.getOffsetForPosition(point)
        if (index > 0 && result.getBoundingBox(index - 1).contains(point)) index--
        index = index.coerceIn(0, shown.lastIndex)
        if (shown == source) return index
        // Headings, list markers and inline Markdown can shift a word on its line.
        var line = 0
        var rawLine = 0
        for (i in 0 until index) if (shown[i] == '\n') {
            line = i + 1
            rawLine = source.indexOf('\n', rawLine).let { if (it < 0) source.length else it + 1 }
        }
        val guess = rawLine + index - line
        val limit = source.indexOf('\n', rawLine).let { if (it < 0) source.length else it }
        for (radius in intArrayOf(12, 5, 2, 0)) {
            val left = maxOf(index - radius, line)
            val needle = shown.substring(left, minOf(index + radius + 1, shown.length))
            val first = source.indexOf(needle, maxOf(rawLine, guess - (index - left)))
            if (first in rawLine until limit) return first + index - left
        }
        return guess.coerceAtMost(limit)
    }
}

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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageSelectionSheet(
    snapshot: MessageSelection, dismiss: () -> Unit, actions: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val field = remember(snapshot) { TextFieldState(snapshot.text, snapshot.range) }
        val focus = remember { FocusRequester() }
        val scroll = rememberScrollState()
        var viewport by remember { mutableIntStateOf(0) }
        var layout by remember { mutableStateOf<(() -> TextLayoutResult?)?>(null) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            val selected by remember(field) { derivedStateOf { !field.selection.collapsed } }
            Button(onClick = {
                val range = field.selection
                if (!range.collapsed && copyMessage(context, snapshot.text.substring(range.min, range.max))) dismiss()
            }, enabled = selected, modifier = Modifier.weight(1f, fill = false),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                Text(tr(R.string.selection_copy))
            }
            TextButton(onClick = { if (copyMessage(context, snapshot.text)) dismiss() },
                modifier = Modifier.weight(1f, fill = false)) {
                Text(tr(R.string.selection_copy_all))
            }
            IconButton(dismiss) { Icon(Icons.Rounded.Close, tr(R.string.selection_close)) }
        }
        actions()
        // One read-only field lets the system handles cross display chunks, code
        // fences and paragraphs. Its internal scroll follows a dragged handle.
        BasicTextField(
            state = field, readOnly = true, scrollState = scroll,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 34.dp)
                .onSizeChanged { viewport = it.height }
                .focusRequester(focus),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface,
                fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.sp),
            onTextLayout = { read -> layout = read }
        )
        LaunchedEffect(field) {
            val result = snapshotFlow { layout?.invoke()?.takeIf { viewport > 0 } }
                .filterNotNull().first()
            focus.requestFocus()
            val y = result.getCursorRect(snapshot.range.start).center.y.toInt()
            scroll.scrollTo((y - viewport / 2).coerceAtLeast(0))
        }
    }
}
