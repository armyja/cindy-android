package dev.armyja.cindylite.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerResizeTest {
    private fun assertClose(expected: Float, actual: Float) {
        assertEquals(expected, actual, 0.01f)
    }

    @Test fun specKeepsCompactSingleLineAndFiveLineAutoLimitAcrossFontScales() {
        val model = composerResizeSpec(lineHeight = 21f, verticalPadding = 16f, minimumRowHeight = 40f)
        assertClose(40f, model.minContentHeight)
        assertClose(121f, model.autoMaxContentHeight)
        assertEquals(5, model.autoMaxLines)

        val chat = composerResizeSpec(lineHeight = 22f, verticalPadding = 20f, minimumRowHeight = 48f)
        assertClose(48f, chat.minContentHeight)
        assertClose(130f, chat.autoMaxContentHeight)

        val large = composerResizeSpec(lineHeight = 42f, verticalPadding = 16f, minimumRowHeight = 40f)
        assertClose(58f, large.minContentHeight)
        assertClose(226f, large.autoMaxContentHeight)

        val sanitized = composerResizeSpec(
            lineHeight = 0f,
            verticalPadding = -4f,
            minimumRowHeight = -1f,
            autoMaxLines = 0
        )
        assertClose(1f, sanitized.minContentHeight)
        assertClose(1f, sanitized.autoMaxContentHeight)
        assertEquals(1, sanitized.autoMaxLines)

        val notFinite = composerResizeSpec(Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, 5)
        assertEquals(5, notFinite.autoMaxLines)
        assertTrue(notFinite.minContentHeight >= 1f)
    }

    @Test fun boundsReserveMessagesAndChromeButAlwaysFitTheContainer() {
        val spec = composerResizeSpec(lineHeight = 22f, verticalPadding = 20f, minimumRowHeight = 48f)
        val wide = composerResizeBounds(availableHeight = 700f, chromeHeight = 74f, spec = spec)
        assertClose(48f, wide.minContentHeight)
        assertClose(406f, wide.maxContentHeight) // 700 - 74 chrome - 220 reserved
        assertTrue(wide.maxContentHeight >= spec.autoMaxContentHeight)

        // When the full message reserve would drop below the five-line auto limit, keep five lines
        // and only give up the extra top reserve.
        val medium = composerResizeBounds(availableHeight = 300f, chromeHeight = 74f, spec = spec)
        assertClose(130f, medium.maxContentHeight)
        assertTrue(74f + medium.maxContentHeight <= 300f)

        // Landscape / split-screen: the auto limit no longer fits with a 220 reserve, so the
        // maximum caps at the real remaining viewport rather than pushing the page off-screen.
        val compact = composerResizeBounds(availableHeight = 180f, chromeHeight = 74f, spec = spec)
        assertClose(106f, compact.maxContentHeight)
        assertTrue(74f + compact.maxContentHeight <= 180f)

        // Impossible tiny height still preserves the single-line minimum.
        val tiny = composerResizeBounds(availableHeight = 100f, chromeHeight = 74f, spec = spec)
        assertClose(48f, tiny.minContentHeight)
        assertClose(48f, tiny.maxContentHeight)

        val noReserve = composerResizeBounds(160f, 100f, spec, topReservedHeight = 0f)
        assertClose(60f, noReserve.maxContentHeight)
        assertTrue(100f + noReserve.maxContentHeight <= 160f)
    }

    @Test fun availableHeightAlreadyExcludesImeSoKeyboardShrinkIsCountedOnce() {
        val spec = composerResizeSpec(lineHeight = 22f, verticalPadding = 20f, minimumRowHeight = 48f)
        // 700dp available vs 600dp after the keyboard already consumed 100dp at the window/root.
        val beforeKeyboard = composerResizeBounds(700f, 74f, spec)
        val afterKeyboard = composerResizeBounds(600f, 74f, spec)
        assertClose(406f, beforeKeyboard.maxContentHeight)
        assertClose(306f, afterKeyboard.maxContentHeight)
        // Double-subtracting the same 100dp IME inset would have produced 206 instead of 306.
        assertTrue(afterKeyboard.maxContentHeight > 206f)
    }

    @Test fun autoModeGrowsToFiveLinesThenScrollsAndClampsToBounds() {
        val bounds = ComposerResizeBounds(40f, 406f)
        val single = resolveComposerResizeHeight(40f, 121f, null, bounds)
        assertEquals(ComposerResizeMode.AUTO, single.mode)
        assertClose(40f, single.contentHeight)
        assertFalse(single.scrollEnabled)

        assertClose(100f, resolveComposerResizeHeight(100f, 121f, null, bounds).contentHeight)
        assertClose(121f, resolveComposerResizeHeight(121f, 121f, null, bounds).contentHeight)
        val overflow = resolveComposerResizeHeight(300f, 121f, null, bounds)
        assertEquals(ComposerResizeMode.AUTO, overflow.mode)
        assertClose(121f, overflow.contentHeight)
        assertTrue(overflow.scrollEnabled)

        val cramped = resolveComposerResizeHeight(300f, 121f, null, ComposerResizeBounds(40f, 80f))
        assertClose(80f, cramped.contentHeight)
        assertTrue(cramped.scrollEnabled)

        val manual = resolveComposerResizeHeight(300f, 121f, 200f, bounds)
        assertEquals(ComposerResizeMode.MANUAL, manual.mode)
        assertClose(200f, manual.contentHeight)
        assertTrue(manual.scrollEnabled)
        assertClose(40f, resolveComposerResizeHeight(300f, 121f, 10f, bounds).contentHeight)
        assertClose(406f, resolveComposerResizeHeight(300f, 121f, 9999f, bounds).contentHeight)

        val sanitized = resolveComposerResizeHeight(Float.NaN, 121f, Float.NaN, ComposerResizeBounds(-5f, 0f))
        assertEquals(ComposerResizeMode.AUTO, sanitized.mode)
        assertClose(1f, sanitized.contentHeight)
    }

    @Test fun dragFollowsFingerAndClampsMinMax() {
        val bounds = ComposerResizeBounds(48f, 400f)
        assertClose(221f, applyComposerResizeDrag(121f, -100f, bounds))
        assertClose(71f, applyComposerResizeDrag(121f, 50f, bounds))
        assertClose(400f, applyComposerResizeDrag(121f, -1000f, bounds))
        assertClose(48f, applyComposerResizeDrag(121f, 1000f, bounds))
        assertClose(121f, applyComposerResizeDrag(121f, Float.NaN, bounds))
        assertClose(48f, applyComposerResizeDrag(Float.NaN, 0f, bounds))
        assertClose(400f, applyComposerResizeDrag(999f, 0f, bounds))
    }

    @Test fun releaseNearMinimumRestoresAutoForCompactContentAndClampsLongContentToMin() {
        val bounds = ComposerResizeBounds(48f, 400f)
        assertClose(80f, settleComposerManualHeight(80f, 60f, bounds)!!)
        assertClose(73f, settleComposerManualHeight(73f, 130f, bounds)!!)
        assertNull(settleComposerManualHeight(72f, 60f, bounds)) // threshold inclusive
        assertNull(settleComposerManualHeight(48f, 40f, bounds))
        assertNull(settleComposerManualHeight(70f, 72f, bounds))
        assertClose(48f, settleComposerManualHeight(70f, 130f, bounds)!!)
        assertClose(48f, settleComposerManualHeight(10f, 130f, bounds)!!)
        assertClose(400f, settleComposerManualHeight(999f, 130f, bounds)!!)
        assertClose(100f, settleComposerManualHeight(100f, 130f, bounds, threshold = 0f)!!)
    }

    @Test fun accessibilityLineAdjustmentStepsByLineEntersManualAndRestoresAuto() {
        val bounds = ComposerResizeBounds(48f, 400f)
        val up = adjustComposerHeightByLine(48f, autoMode = true, direction = 1, lineHeight = 22f, naturalContentHeight = 48f, bounds = bounds)
        assertTrue(up.changed)
        assertFalse(up.auto)
        assertClose(70f, up.manualHeight!!)

        val upAgain = adjustComposerHeightByLine(70f, autoMode = false, direction = 1, lineHeight = 22f, naturalContentHeight = 48f, bounds = bounds)
        assertClose(92f, upAgain.manualHeight!!)
        assertFalse(upAgain.auto)

        val down = adjustComposerHeightByLine(92f, autoMode = false, direction = -1, lineHeight = 22f, naturalContentHeight = 48f, bounds = bounds)
        assertTrue(down.changed)
        assertTrue(down.auto)
        assertNull(down.manualHeight)

        val longDown = adjustComposerHeightByLine(80f, autoMode = false, direction = -1, lineHeight = 22f, naturalContentHeight = 130f, bounds = bounds)
        assertTrue(longDown.changed)
        assertFalse(longDown.auto)
        assertClose(48f, longDown.manualHeight!!)

        val shrinkAuto = adjustComposerHeightByLine(130f, autoMode = true, direction = -1, lineHeight = 22f, naturalContentHeight = 130f, bounds = bounds)
        assertTrue(shrinkAuto.changed)
        assertFalse(shrinkAuto.auto)
        assertClose(108f, shrinkAuto.manualHeight!!)

        val autoMin = adjustComposerHeightByLine(48f, autoMode = true, direction = -1, lineHeight = 22f, naturalContentHeight = 48f, bounds = bounds)
        assertFalse(autoMin.changed)
        assertTrue(autoMin.auto)

        val manualMin = adjustComposerHeightByLine(48f, autoMode = false, direction = -1, lineHeight = 22f, naturalContentHeight = 130f, bounds = bounds)
        assertTrue(manualMin.changed)
        assertTrue(manualMin.auto)
        assertNull(manualMin.manualHeight)

        val atMax = adjustComposerHeightByLine(400f, autoMode = false, direction = 1, lineHeight = 22f, naturalContentHeight = 48f, bounds = bounds)
        assertFalse(atMax.changed)
        assertFalse(atMax.auto)
        assertClose(400f, atMax.manualHeight!!)

        val noDirection = adjustComposerHeightByLine(100f, autoMode = false, direction = 0, lineHeight = 22f, naturalContentHeight = 48f, bounds = bounds)
        assertFalse(noDirection.changed)
        assertFalse(noDirection.auto)
        assertClose(100f, noDirection.manualHeight!!)

        val tinyStep = adjustComposerHeightByLine(48f, autoMode = true, direction = 1, lineHeight = 0f, naturalContentHeight = 48f, bounds = bounds)
        assertTrue(tinyStep.changed)
        assertClose(49f, tinyStep.manualHeight!!)
    }

    @Test fun fieldMaxLinesCoversVisibleLinesWithFiveLineFloor() {
        val chat = composerResizeSpec(lineHeight = 22f, verticalPadding = 20f, minimumRowHeight = 48f)
        assertEquals(5, composerFieldMaxLines(48f, chat))
        assertEquals(5, composerFieldMaxLines(130f, chat))
        assertEquals(8, composerFieldMaxLines(200f, chat))
        assertEquals(12, composerFieldMaxLines(300f, chat))
        assertEquals(5, composerFieldMaxLines(Float.NaN, chat))
        assertEquals(5, composerFieldMaxLines(0f, chat))

        val model = composerResizeSpec(lineHeight = 21f, verticalPadding = 16f, minimumRowHeight = 40f)
        assertEquals(5, composerFieldMaxLines(121f, model))
        assertEquals(10, composerFieldMaxLines(226f, model))
    }

    @Test fun snapshotSeparatesAutoDragManualClampResetAndCancel() {
        val spec = composerResizeSpec(lineHeight = 22f, verticalPadding = 20f, minimumRowHeight = 48f)
        val bounds = composerResizeBounds(700f, 74f, spec)
        val base = ComposerResizeSnapshot().withEnvironment(bounds, spec.autoMaxContentHeight)
        assertTrue(base.auto)
        assertClose(48f, base.visibleHeight())

        val measured = base.recordMeasuredHeight(130f)
        assertClose(130f, measured.visibleHeight())
        assertEquals(ComposerResizeMode.AUTO, measured.resolved().mode)

        val dragging = measured.beginDrag()
        assertTrue(dragging.dragging)
        assertClose(130f, dragging.dragStartHeight)
        val moved = dragging.dragBy(-100f)
        assertClose(230f, moved.visibleHeight())

        val manual = moved.endDrag()
        assertFalse(manual.dragging)
        assertClose(230f, manual.manualHeight!!)
        assertClose(230f, manual.visibleHeight())
        assertEquals(ComposerResizeMode.MANUAL, manual.resolved().mode)

        // Explicit height ignores measured layout changes until reset.
        val unchanged = manual.recordMeasuredHeight(60f)
        assertClose(230f, unchanged.visibleHeight())
        assertClose(130f, unchanged.measuredContentHeight)

        // Keyboard/rotation bounds only clamp the visible height; the manual request is kept.
        val narrowed = unchanged.withEnvironment(ComposerResizeBounds(48f, 200f), spec.autoMaxContentHeight)
        assertClose(200f, narrowed.visibleHeight())
        val restored = narrowed.withEnvironment(bounds, spec.autoMaxContentHeight)
        assertClose(230f, restored.visibleHeight())

        // Dragging state itself is clamped live by updated bounds.
        val narrowDrag = measured.beginDrag().dragBy(-500f)
        assertClose(bounds.maxContentHeight, narrowDrag.visibleHeight())
        assertClose(200f, narrowDrag.withEnvironment(ComposerResizeBounds(48f, 200f), spec.autoMaxContentHeight).visibleHeight())

        // Reset clears manual and measured state so nothing leaks to the next/sent/empty draft.
        val reset = restored.reset()
        assertNull(reset.manualHeight)
        assertFalse(reset.dragging)
        assertClose(0f, reset.measuredContentHeight)
        assertClose(48f, reset.visibleHeight())
        assertClose(90f, reset.recordMeasuredHeight(90f).visibleHeight())

        // Cancel restores the previous mode without committing drag height.
        val autoCancel = reset.recordMeasuredHeight(90f).beginDrag().dragBy(-30f)
        assertClose(120f, autoCancel.visibleHeight())
        val cancelled = autoCancel.cancelDrag()
        assertFalse(cancelled.dragging)
        assertNull(cancelled.manualHeight)
        assertClose(90f, cancelled.visibleHeight())

        val manualCancel = manual.beginDrag().dragBy(80f).cancelDrag()
        assertFalse(manualCancel.dragging)
        assertClose(230f, manualCancel.manualHeight!!)
        assertClose(230f, manualCancel.visibleHeight())
    }

    @Test fun nearMinDragReleaseAutoRestoresShortDraftAndClampsLongDraft() {
        val spec = composerResizeSpec(lineHeight = 22f, verticalPadding = 20f, minimumRowHeight = 48f)
        val bounds = composerResizeBounds(700f, 74f, spec)
        val reset = ComposerResizeSnapshot().withEnvironment(bounds, spec.autoMaxContentHeight).reset()

        val shortAuto = reset.recordMeasuredHeight(60f).beginDrag().dragBy(5f)
        assertClose(55f, shortAuto.visibleHeight())
        val shortReleased = shortAuto.endDrag()
        assertNull(shortReleased.manualHeight)
        assertTrue(shortReleased.auto)
        assertClose(60f, shortReleased.visibleHeight())

        val longAuto = reset.recordMeasuredHeight(130f).beginDrag().dragBy(60f)
        assertClose(70f, longAuto.visibleHeight())
        val longReleased = longAuto.endDrag()
        assertClose(48f, longReleased.manualHeight!!)
        assertFalse(longReleased.auto)
        assertClose(48f, longReleased.visibleHeight())
    }

    @Test fun snapshotAccessibilityAndResetDoNotLoseNaturalMeasurement() {
        val spec = composerResizeSpec(lineHeight = 22f, verticalPadding = 20f, minimumRowHeight = 48f)
        val bounds = composerResizeBounds(700f, 74f, spec)
        val base = ComposerResizeSnapshot().withEnvironment(bounds, spec.autoMaxContentHeight)

        val tall = base.recordMeasuredHeight(130f).adjustByLine(1, spec.lineHeight)
        assertClose(152f, tall.manualHeight!!)
        assertFalse(tall.auto)
        // Natural height stays available for near-min settle decisions while manual.
        assertClose(130f, tall.measuredContentHeight)

        val shrunk = tall.adjustByLine(-1, spec.lineHeight)
        assertClose(130f, shrunk.manualHeight!!)
        assertFalse(shrunk.auto)

        val reset = tall.reset()
        assertTrue(reset.auto)
        assertNull(reset.manualHeight)
        assertClose(0f, reset.measuredContentHeight)
    }

    @Test fun draftHeightResetOnlyTriggersForAnActuallyEmptyDraft() {
        assertTrue(shouldResetComposerDraftHeight(""))
        assertFalse(shouldResetComposerDraftHeight(" "))
        assertFalse(shouldResetComposerDraftHeight(" \n\t "))
        assertFalse(shouldResetComposerDraftHeight("hello "))
    }

    @Test fun handleGeometryIsCompactAndReachableAndConstantsMatchDefaultPolicy() {
        assertTrue(COMPOSER_RESIZE_HANDLE_LAYOUT_HEIGHT in 10f..12f)
        assertTrue(COMPOSER_RESIZE_HANDLE_HEIGHT in 24f..28f)
        assertTrue(COMPOSER_RESIZE_HANDLE_HEIGHT > COMPOSER_RESIZE_HANDLE_LAYOUT_HEIGHT)
        assertTrue(COMPOSER_RESIZE_HANDLE_WIDTH >= 48f)
        assertTrue(COMPOSER_RESIZE_HANDLE_BAR_WIDTH in 36f..40f)
        assertTrue(COMPOSER_RESIZE_HANDLE_BAR_HEIGHT in 3.5f..5f)
        assertEquals(220f, COMPOSER_RESIZE_TOP_RESERVED_HEIGHT, 0.01f)
        assertEquals(24f, COMPOSER_RESIZE_AUTO_SNAP_THRESHOLD, 0.01f)
        assertEquals(5, COMPOSER_RESIZE_AUTO_MAX_LINES)
    }
}
