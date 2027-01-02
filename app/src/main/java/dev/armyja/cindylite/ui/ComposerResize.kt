package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** Vertical space kept free for the conversation above the composer when it is expanded. */
internal const val COMPOSER_RESIZE_TOP_RESERVED_HEIGHT = 220f
internal const val COMPOSER_RESIZE_AUTO_SNAP_THRESHOLD = 24f
internal const val COMPOSER_RESIZE_AUTO_MAX_LINES = 5
internal const val COMPOSER_RESIZE_HANDLE_LAYOUT_HEIGHT = 12f
internal const val COMPOSER_RESIZE_HANDLE_HEIGHT = 24f
internal const val COMPOSER_RESIZE_HANDLE_WIDTH = 48f
internal const val COMPOSER_RESIZE_HANDLE_BAR_WIDTH = 38f
internal const val COMPOSER_RESIZE_HANDLE_BAR_HEIGHT = 4f

internal fun shouldResetComposerDraftHeight(draft: String): Boolean = draft.isEmpty()

internal enum class ComposerResizeMode { AUTO, MANUAL }

internal data class ComposerResizeBounds(
    val minContentHeight: Float,
    val maxContentHeight: Float
)

internal data class ComposerResizeSpec(
    val lineHeight: Float,
    val verticalPadding: Float,
    val minContentHeight: Float,
    val autoMaxContentHeight: Float,
    val autoMaxLines: Int
)

internal data class ComposerResizeResolution(
    val mode: ComposerResizeMode,
    val contentHeight: Float,
    val scrollEnabled: Boolean
)

internal data class ComposerLineAdjustment(
    val manualHeight: Float?,
    val auto: Boolean,
    val changed: Boolean
)

internal fun composerResizeSpec(
    lineHeight: Float,
    verticalPadding: Float,
    minimumRowHeight: Float = 0f,
    autoMaxLines: Int = COMPOSER_RESIZE_AUTO_MAX_LINES
): ComposerResizeSpec {
    val line = lineHeight.takeIf { it.isFinite() && it > 0f } ?: 1f
    val padding = verticalPadding.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val rowMin = minimumRowHeight.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val lines = autoMaxLines.coerceAtLeast(1)
    val minimum = max(1f, max(rowMin, padding + line))
    val autoMax = max(minimum, padding + line * lines)
    return ComposerResizeSpec(
        lineHeight = line,
        verticalPadding = padding,
        minContentHeight = minimum,
        autoMaxContentHeight = autoMax,
        autoMaxLines = lines
    )
}

internal fun normalizeComposerResizeBounds(bounds: ComposerResizeBounds): ComposerResizeBounds {
    val rawMin = bounds.minContentHeight.takeIf { it.isFinite() } ?: 1f
    val rawMax = bounds.maxContentHeight.takeIf { it.isFinite() } ?: rawMin
    val minimum = max(1f, ceil(rawMin).toFloat())
    val maximum = max(minimum, ceil(rawMax).toFloat())
    return ComposerResizeBounds(minimum, maximum)
}

/**
 * `availableHeight` is the composer's own remaining height after the window, IME, header and
 * panels above it have already been applied by the layout constraints. Do not subtract IME a
 * second time here. `chromeHeight` includes the handle and fixed rows outside the text viewport.
 */
internal fun composerResizeBounds(
    availableHeight: Float,
    chromeHeight: Float,
    spec: ComposerResizeSpec,
    topReservedHeight: Float = COMPOSER_RESIZE_TOP_RESERVED_HEIGHT
): ComposerResizeBounds {
    val minimum = max(1f, ceil(spec.minContentHeight).toFloat())
    val auto = max(minimum, ceil(spec.autoMaxContentHeight).toFloat())
    val available = availableHeight.takeIf { it.isFinite() && it > 0f } ?: 0f
    val chrome = chromeHeight.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val top = topReservedHeight.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val containerFit = floor(available - chrome).coerceAtLeast(minimum)
    val preferred = floor(available - chrome - top)
    val maximum = when {
        preferred >= auto -> preferred
        containerFit >= auto -> auto
        else -> containerFit
    }
    return normalizeComposerResizeBounds(ComposerResizeBounds(minimum, maximum))
}

internal fun resolveComposerResizeHeight(
    naturalContentHeight: Float,
    autoMaxContentHeight: Float,
    manualHeight: Float?,
    bounds: ComposerResizeBounds
): ComposerResizeResolution {
    val normalized = normalizeComposerResizeBounds(bounds)
    val minimum = normalized.minContentHeight
    val maximum = normalized.maxContentHeight
    val natural = naturalContentHeight.takeIf { it.isFinite() && it > 0f } ?: minimum
    val manual = manualHeight?.takeIf { it.isFinite() }
    val visible = if (manual != null) {
        manual.coerceIn(minimum, maximum)
    } else {
        val autoMax = autoMaxContentHeight.takeIf { it.isFinite() && it > 0f } ?: maximum
        val autoLimit = autoMax.coerceAtLeast(minimum).coerceAtMost(maximum)
        natural.coerceIn(minimum, autoLimit)
    }
    return ComposerResizeResolution(
        mode = if (manual != null) ComposerResizeMode.MANUAL else ComposerResizeMode.AUTO,
        contentHeight = visible,
        scrollEnabled = natural > visible + 0.5f
    )
}

internal fun applyComposerResizeDrag(
    startHeight: Float,
    translationY: Float,
    bounds: ComposerResizeBounds
): Float {
    val normalized = normalizeComposerResizeBounds(bounds)
    val start = startHeight.takeIf { it.isFinite() && it > 0f } ?: normalized.minContentHeight
    val translation = translationY.takeIf { it.isFinite() } ?: 0f
    return (start - translation).coerceIn(normalized.minContentHeight, normalized.maxContentHeight)
}

internal fun settleComposerManualHeight(
    draggedHeight: Float,
    naturalContentHeight: Float,
    bounds: ComposerResizeBounds,
    threshold: Float = COMPOSER_RESIZE_AUTO_SNAP_THRESHOLD
): Float? {
    val normalized = normalizeComposerResizeBounds(bounds)
    val minimum = normalized.minContentHeight
    val settled = (draggedHeight.takeIf { it.isFinite() } ?: minimum)
        .coerceIn(minimum, normalized.maxContentHeight)
    val snap = threshold.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    if (settled > minimum + snap) return settled
    val natural = naturalContentHeight.takeIf { it.isFinite() && it > 0f } ?: minimum
    return if (natural <= minimum + snap) null else minimum
}

internal fun adjustComposerHeightByLine(
    currentHeight: Float,
    autoMode: Boolean,
    direction: Int,
    lineHeight: Float,
    naturalContentHeight: Float,
    bounds: ComposerResizeBounds,
    threshold: Float = COMPOSER_RESIZE_AUTO_SNAP_THRESHOLD
): ComposerLineAdjustment {
    val normalized = normalizeComposerResizeBounds(bounds)
    val minimum = normalized.minContentHeight
    val maximum = normalized.maxContentHeight
    val current = (currentHeight.takeIf { it.isFinite() } ?: minimum).coerceIn(minimum, maximum)
    val step = lineHeight.takeIf { it.isFinite() && it > 0f } ?: 1f
    val fixedManual = if (autoMode) null else current
    when (direction.coerceIn(-1, 1)) {
        0 -> return ComposerLineAdjustment(fixedManual, autoMode, changed = false)
        1 -> {
            val target = (current + step).coerceIn(minimum, maximum)
            if (target <= current + 0.01f) {
                return ComposerLineAdjustment(fixedManual, autoMode, changed = false)
            }
            return ComposerLineAdjustment(target, auto = false, changed = true)
        }
        else -> {
            val target = (current - step).coerceIn(minimum, maximum)
            if (target >= current - 0.01f) {
                if (!autoMode && current <= minimum + 0.01f) {
                    return ComposerLineAdjustment(null, auto = true, changed = true)
                }
                return ComposerLineAdjustment(fixedManual, autoMode, changed = false)
            }
            if (autoMode) {
                // Collapse auto-grown content into an explicit smaller viewport immediately.
                return ComposerLineAdjustment(target, auto = false, changed = true)
            }
            val next = if (target <= minimum + (threshold.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f)) {
                settleComposerManualHeight(target, naturalContentHeight, normalized, threshold)
            } else {
                target
            }
            return ComposerLineAdjustment(
                manualHeight = next,
                auto = next == null,
                changed = next == null || abs(next - current) > 0.01f
            )
        }
    }
}

internal fun composerFieldMaxLines(
    height: Float,
    spec: ComposerResizeSpec
): Int {
    val lines = if (height.isFinite() && spec.lineHeight > 0f) {
        floor((height - spec.verticalPadding).coerceAtLeast(0f) / spec.lineHeight).toInt()
    } else {
        1
    }
    return max(spec.autoMaxLines.coerceAtLeast(1), lines.coerceAtLeast(1))
}

internal data class ComposerResizeSnapshot(
    val bounds: ComposerResizeBounds = ComposerResizeBounds(1f, 1f),
    val autoMaxContentHeight: Float = 1f,
    val manualHeight: Float? = null,
    val dragging: Boolean = false,
    val dragStartHeight: Float = 0f,
    val dragTranslation: Float = 0f,
    val measuredContentHeight: Float = 0f
) {
    val auto: Boolean get() = manualHeight == null

    fun withEnvironment(bounds: ComposerResizeBounds, autoMaxContentHeight: Float): ComposerResizeSnapshot {
        val normalized = normalizeComposerResizeBounds(bounds)
        val autoMax = autoMaxContentHeight
            .takeIf { it.isFinite() && it > 0f }
            ?: normalized.maxContentHeight
        val autoClamped = max(normalized.minContentHeight, autoMax)
        return if (this.bounds == normalized && this.autoMaxContentHeight == autoClamped) {
            this
        } else {
            copy(bounds = normalized, autoMaxContentHeight = autoClamped)
        }
    }

    fun resolved(): ComposerResizeResolution = resolveComposerResizeHeight(
        naturalContentHeight = measuredContentHeight,
        autoMaxContentHeight = autoMaxContentHeight,
        manualHeight = manualHeight,
        bounds = bounds
    )

    fun dragHeight(): Float = applyComposerResizeDrag(dragStartHeight, dragTranslation, bounds)

    fun visibleHeight(): Float =
        if (dragging) dragHeight() else resolved().contentHeight

    fun beginDrag(currentHeight: Float? = null): ComposerResizeSnapshot {
        if (dragging) return this
        val start = currentHeight?.takeIf { it.isFinite() && it > 0f } ?: visibleHeight()
        return copy(
            dragging = true,
            dragStartHeight = start.coerceIn(bounds.minContentHeight, bounds.maxContentHeight),
            dragTranslation = 0f
        )
    }

    fun dragBy(deltaY: Float): ComposerResizeSnapshot {
        if (!dragging || !deltaY.isFinite()) return this
        return copy(dragTranslation = dragTranslation + deltaY)
    }

    fun endDrag(threshold: Float = COMPOSER_RESIZE_AUTO_SNAP_THRESHOLD): ComposerResizeSnapshot {
        if (!dragging) return this
        val natural = measuredContentHeight.takeIf { it.isFinite() && it > 0f } ?: bounds.minContentHeight
        val settled = settleComposerManualHeight(dragHeight(), natural, bounds, threshold)
        return copy(
            manualHeight = settled,
            dragging = false,
            dragStartHeight = 0f,
            dragTranslation = 0f
        )
    }

    fun cancelDrag(): ComposerResizeSnapshot =
        if (!dragging) this else copy(dragging = false, dragStartHeight = 0f, dragTranslation = 0f)

    fun adjustByLine(
        direction: Int,
        lineHeight: Float,
        threshold: Float = COMPOSER_RESIZE_AUTO_SNAP_THRESHOLD
    ): ComposerResizeSnapshot {
        if (dragging) return this
        val natural = measuredContentHeight.takeIf { it.isFinite() && it > 0f } ?: bounds.minContentHeight
        val adjustment = adjustComposerHeightByLine(
            currentHeight = visibleHeight(),
            autoMode = auto,
            direction = direction,
            lineHeight = lineHeight,
            naturalContentHeight = natural,
            bounds = bounds,
            threshold = threshold
        )
        return if (adjustment.changed) copy(manualHeight = adjustment.manualHeight) else this
    }

    fun recordMeasuredHeight(height: Float): ComposerResizeSnapshot {
        if (dragging || manualHeight != null || !height.isFinite() || height <= 0f) return this
        if (abs(measuredContentHeight - height) < 0.01f) return this
        return copy(measuredContentHeight = height)
    }

    fun reset(): ComposerResizeSnapshot = ComposerResizeSnapshot(
        bounds = bounds,
        autoMaxContentHeight = autoMaxContentHeight
    )
}

internal data class ComposerResizeField(
    val modifier: Modifier,
    val maxLines: Int,
    val contentHeight: Dp,
    val mode: ComposerResizeMode,
    val dragging: Boolean
)

@Composable
internal fun rememberComposerResizeSpec(
    lineHeight: TextUnit,
    verticalPadding: Dp,
    minimumRowHeight: Dp,
    autoMaxLines: Int = COMPOSER_RESIZE_AUTO_MAX_LINES
): ComposerResizeSpec {
    val density = LocalDensity.current
    return remember(lineHeight, verticalPadding, minimumRowHeight, autoMaxLines, density) {
        composerResizeSpec(
            lineHeight = with(density) { lineHeight.toDp().value },
            verticalPadding = verticalPadding.value,
            minimumRowHeight = minimumRowHeight.value,
            autoMaxLines = autoMaxLines
        )
    }
}

/**
 * Shared resizable composer text viewport. The handle is its own pointer target; the field keeps
 * its original editor state, selection and mention callbacks while only height/maxLines change.
 */
@Composable
internal fun ResizableComposerInput(
    spec: ComposerResizeSpec,
    draft: String,
    sending: Boolean,
    modifier: Modifier = Modifier,
    resetTick: Int = 0,
    topReservedHeight: Dp = COMPOSER_RESIZE_TOP_RESERVED_HEIGHT.dp,
    fixedChromeHeight: Dp = 0.dp,
    content: @Composable (ComposerResizeField) -> Unit
) {
    val density = LocalDensity.current
    var snapshot by remember { mutableStateOf(ComposerResizeSnapshot()) }

    val emptyDraft = shouldResetComposerDraftHeight(draft)
    LaunchedEffect(emptyDraft) {
        if (emptyDraft) snapshot = snapshot.reset()
    }
    LaunchedEffect(resetTick) {
        if (resetTick > 0) snapshot = snapshot.reset()
    }
    LaunchedEffect(sending) {
        if (sending) snapshot = snapshot.reset()
    }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val availableHeight = if (constraints.hasBoundedHeight && constraints.maxHeight > 0) {
            constraints.maxHeight / density.density
        } else {
            val containerHeightPx = LocalWindowInfo.current.containerSize.height
            if (containerHeightPx > 0) containerHeightPx / density.density else 0f
        }
        val bounds = composerResizeBounds(
            availableHeight = availableHeight,
            chromeHeight = fixedChromeHeight.value + COMPOSER_RESIZE_HANDLE_LAYOUT_HEIGHT,
            spec = spec,
            topReservedHeight = topReservedHeight.value
        )
        val effective = snapshot.withEnvironment(bounds, spec.autoMaxContentHeight)
        val visibleHeight = effective.visibleHeight()
        val resolved = effective.resolved()
        val draggingOrManual = effective.dragging || effective.manualHeight != null
        val minimumDp = bounds.minContentHeight.dp
        val maximumDp = bounds.maxContentHeight.dp
        val visibleDp = visibleHeight.dp

        val applyEnvironment: () -> ComposerResizeSnapshot = {
            snapshot.withEnvironment(bounds, spec.autoMaxContentHeight)
        }
        val startDrag = { snapshot = applyEnvironment().beginDrag() }
        val dragBy = { deltaPx: Float ->
            snapshot = applyEnvironment().dragBy(deltaPx / density.density)
        }
        val endDrag = { snapshot = applyEnvironment().endDrag() }
        val cancelDrag = { snapshot = applyEnvironment().cancelDrag() }
        val adjust = { direction: Int ->
            snapshot = applyEnvironment().adjustByLine(direction, spec.lineHeight)
        }
        val latestStart = rememberUpdatedState(startDrag)
        val latestDrag = rememberUpdatedState(dragBy)
        val latestEnd = rememberUpdatedState(endDrag)
        val latestCancel = rememberUpdatedState(cancelDrag)

        val fieldModifier = Modifier
            .onSizeChanged { size ->
                if (size.height > 0) {
                    val heightDp = size.height / density.density
                    snapshot = snapshot
                        .withEnvironment(bounds, spec.autoMaxContentHeight)
                        .recordMeasuredHeight(heightDp)
                }
            }
            .then(
                if (draggingOrManual) {
                    Modifier.height(visibleDp)
                } else {
                    Modifier.heightIn(min = minimumDp, max = maximumDp)
                }
            )
        val maxLines = if (draggingOrManual) {
            composerFieldMaxLines(visibleHeight, spec)
        } else {
            spec.autoMaxLines.coerceAtLeast(1)
        }
        val field = ComposerResizeField(
            modifier = fieldModifier,
            maxLines = maxLines,
            contentHeight = visibleDp,
            mode = resolved.mode,
            dragging = effective.dragging
        )

        Box(Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().padding(top = COMPOSER_RESIZE_HANDLE_LAYOUT_HEIGHT.dp)
            ) {
                content(field)
            }
            ComposerResizeHandle(
                modifier = Modifier.align(Alignment.TopCenter),
                currentHeight = visibleHeight,
                bounds = bounds,
                dragging = effective.dragging,
                onStart = { latestStart.value() },
                onDrag = { delta -> latestDrag.value(delta) },
                onEnd = { latestEnd.value() },
                onCancel = { latestCancel.value() },
                onAdjust = adjust
            )
        }
    }
}

@Composable
private fun ComposerResizeHandle(
    currentHeight: Float,
    bounds: ComposerResizeBounds,
    dragging: Boolean,
    onStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onEnd: () -> Unit,
    onCancel: () -> Unit,
    onAdjust: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val minimum = bounds.minContentHeight
    val maximum = bounds.maxContentHeight
    val rangeEnd = if (maximum > minimum) maximum else minimum + 1f
    val current = currentHeight.coerceIn(minimum, rangeEnd)
    val label = tr(R.string.composer_resize_label)
    val hint = tr(R.string.composer_resize_hint)
    val increase = tr(R.string.composer_resize_increase)
    val decrease = tr(R.string.composer_resize_decrease)
    val latestAdjust = rememberUpdatedState(onAdjust)
    val latestStart = rememberUpdatedState(onStart)
    val latestDrag = rememberUpdatedState(onDrag)
    val latestEnd = rememberUpdatedState(onEnd)
    val latestCancel = rememberUpdatedState(onCancel)

    Box(
        modifier
            .width(COMPOSER_RESIZE_HANDLE_WIDTH.dp)
            .height(COMPOSER_RESIZE_HANDLE_HEIGHT.dp)
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = { latestStart.value() },
                    onDragEnd = { latestEnd.value() },
                    onDragCancel = { latestCancel.value() },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        latestDrag.value(dragAmount)
                    }
                )
            }
            .semantics(mergeDescendants = true) {
                contentDescription = label
                stateDescription = hint
                progressBarRangeInfo = ProgressBarRangeInfo(current, minimum..rangeEnd)
                customActions = listOf(
                    CustomAccessibilityAction(increase) {
                        latestAdjust.value(1)
                        true
                    },
                    CustomAccessibilityAction(decrease) {
                        latestAdjust.value(-1)
                        true
                    }
                )
            },
        contentAlignment = Alignment.TopCenter
    ) {
        Box(
            Modifier
                .padding(top = 4.dp)
                .width(COMPOSER_RESIZE_HANDLE_BAR_WIDTH.dp)
                .height(COMPOSER_RESIZE_HANDLE_BAR_HEIGHT.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(
                    colors.onSurfaceVariant.copy(alpha = if (dragging) 0.62f else 0.42f)
                )
        )
    }
}
