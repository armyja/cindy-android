package dev.armyja.cindylite.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.armyja.cindylite.tasks.ComputerFiles
import dev.armyja.cindylite.tasks.PathChecks
import dev.armyja.cindylite.tasks.PathSpan
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class TaskPaths(val workdir: String?, val files: ComputerFiles?) {
    val checks = files?.let { PathChecks(it::active, it::exists) }
}

internal val LocalTaskPaths = compositionLocalOf<TaskPaths?> { null }

internal class PathRow(val scope: TaskPaths, val state: LazyListState, val key: String) {
    fun visible() = !state.isScrollInProgress && state.layoutInfo.visibleItemsInfo.any { it.key == key }
}

internal val LocalPathRow = compositionLocalOf<PathRow?> { null }

internal class PathText(val text: AnnotatedString, val spans: List<PathSpan>)

private const val PATH_TAG = "computer"

/** No effect or layout observer for ordinary prose. Only paint a link after a visit-scoped stat.
 * Cached links stay painted while scrolling. No change to the original text, style metrics or selection. */
@Composable
internal fun PathText.linked(): AnnotatedString {
    if (spans.isEmpty()) return text
    val row = LocalPathRow.current ?: return text
    val checks = row.scope.checks ?: return text
    val open = rememberUpdatedState(LocalOpenFolder.current)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val covered = LocalConversationCovered.current
    val visible by remember(row) { derivedStateOf { row.visible() } }
    val resumed = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val enabled = visible && !covered && resumed && open.value != null
    val targets = remember(spans) { spans.map { it.path }.distinct() }
    var confirmed by remember(targets, checks) {
        mutableStateOf(targets.filter { checks.cached(it) == true }.toSet())
    }
    LaunchedEffect(enabled, targets, checks) {
        if (!enabled) return@LaunchedEffect
        delay(125)
        for (path in targets) launch {
            val valid = checks.check(path, row::visible)
            if (!row.visible()) return@launch
            if (valid != (path in confirmed)) confirmed = if (valid) confirmed + path else confirmed - path
        }
    }
    if (confirmed.isEmpty()) return text
    val primary = MaterialTheme.colorScheme.primary
    val ready = rememberUpdatedState(enabled)
    return remember(this, row, confirmed, primary) {
        val style = TextLinkStyles(SpanStyle(color = primary, textDecoration = TextDecoration.Underline))
        AnnotatedString.Builder(text).apply {
            for (span in spans) if (span.path in confirmed) {
                addLink(LinkAnnotation.Clickable(PATH_TAG, style) {
                    if (ready.value && row.visible() && row.scope.files?.active() == true) open.value?.invoke(span.path)
                }, span.start, span.end)
            }
        }.toAnnotatedString()
    }
}

private fun Any.isPath() = this is LinkAnnotation.Clickable && tag == PATH_TAG

internal fun AnnotatedString.selectablePaths(): AnnotatedString = mapAnnotations { span ->
    val item = span.item
    if (item is LinkAnnotation.Clickable && item.isPath()) {
        AnnotatedString.Range(item.styles?.style ?: SpanStyle(), span.start, span.end)
    } else span
}

private typealias PathRange = AnnotatedString.Range<LinkAnnotation>

private fun TextLayoutResult.pathAt(touch: Offset, links: List<PathRange>): LinkAnnotation? {
    val offset = getOffsetForPosition(touch)
    // getOffsetForPosition rounds to the nearest caret. Test the actual glyph on either side.
    for (index in offset downTo offset - 1) {
        if (index !in layoutInput.text.indices) continue
        val line = getLineForOffset(index)
        if (index >= getLineEnd(line, visibleEnd = true) || !getBoundingBox(index).contains(touch)) continue
        return links.firstOrNull { index in it.start until it.end }?.item
    }
    return null
}

/** Compose's inline clickable consumes the initial down, including a long press. In touch mode
 * leave selection and scrolling in charge and consume only a completed short tap on a path. */
@Composable
internal fun MessageText(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip
) {
    val links = if (LocalPathRow.current != null && text.hasLinkAnnotations(0, text.length) &&
        LocalInputModeManager.current.inputMode == InputMode.Touch) {
        remember(text) { text.getLinkAnnotations(0, text.length).filter { it.item.isPath() } }
    } else emptyList()
    if (links.isEmpty()) {
        Text(text, modifier, color = color, style = style, maxLines = maxLines, overflow = overflow)
        return
    }
    val selectable = remember(text) { text.selectablePaths() }
    var layout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    val label = tr(R.string.permission_link_open)
    val actions = remember(links, label) {
        links.map { link ->
            CustomAccessibilityAction(label + " " + text.text.substring(link.start, link.end)) {
                link.item.linkInteractionListener?.onClick(link.item)
                true
            }
        }
    }
    Text(selectable, modifier.semantics { customActions = actions }.pointerInput(links) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val link = layout?.pathAt(down.position, links) ?: return@awaitEachGesture
            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                waitForUpOrCancellation()
            } ?: return@awaitEachGesture
            if (up.id != down.id || up.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis ||
                (up.position - down.position).getDistance() > viewConfiguration.touchSlop ||
                layout?.pathAt(up.position, links) !== link) return@awaitEachGesture
            up.consume()
            link.linkInteractionListener?.onClick(link)
        }
    }, color = color, style = style, maxLines = maxLines, overflow = overflow, onTextLayout = { layout = it })
}
