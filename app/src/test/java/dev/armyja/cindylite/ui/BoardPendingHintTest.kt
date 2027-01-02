package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.Task
import org.junit.Assert.*
import org.junit.Test

class BoardPendingHintTest : LocalizedTest() {
    private val host = Computer("host", "Studio Mac", "darwin", true, true, false)

    private fun entry(id: String, pinnedAt: Long? = null, running: Boolean = false): BoardEntry {
        val task = Task(
            id = id, title = "Task $id", workingDir = "/work", agent = "codex",
            model = "model", updatedAt = 1_000L, running = running, preview = "preview",
            pinnedAt = pinnedAt, needsInput = true
        )
        return BoardEntry(host, task, Attention(id, "Needs input", "needs-interaction"))
    }

    @Test fun emptyPendingNeverShowsHintEvenWhenCollapsedOrOffscreen() {
        assertTrue(pendingHintEntries(emptyList()).isEmpty())
        assertFalse(shouldShowPendingHint(pendingCount = 0, collapsed = true, hasLayout = false, sectionVisible = false))
        assertFalse(shouldShowPendingHint(pendingCount = 0, collapsed = true, hasLayout = true, sectionVisible = false))
        assertFalse(shouldShowPendingHint(pendingCount = 0, collapsed = false, hasLayout = true, sectionVisible = false))
        assertFalse(canAcceptPendingJump(showHint = false, jumpActive = false, pendingCount = 0, sectionIndex = 0, userDragging = false))
        assertNull(resolvePendingJumpTarget(pendingCount = 0, sectionIndex = 0, totalItemsCount = 10, userDragging = false))
    }

    @Test fun unmeasuredLayoutDoesNotFlashHintUntilValidLayoutArrivesUnlessCollapsed() {
        // Before LazyColumn has a valid measured viewport, do not flash the offscreen hint.
        assertFalse(shouldShowPendingHint(pendingCount = 2, collapsed = false, hasLayout = false, sectionVisible = false))
        // Collapsed state still shows immediately without waiting for layout.
        assertTrue(shouldShowPendingHint(pendingCount = 2, collapsed = true, hasLayout = false, sectionVisible = false))
        assertTrue(shouldShowPendingHint(pendingCount = 2, collapsed = true, hasLayout = true, sectionVisible = true))
        // Once valid layout arrives, offscreen shows and visible hides.
        assertTrue(shouldShowPendingHint(pendingCount = 2, collapsed = false, hasLayout = true, sectionVisible = false))
        assertFalse(shouldShowPendingHint(pendingCount = 2, collapsed = false, hasLayout = true, sectionVisible = true))
        // Degenerate viewport bounds never mark items visible.
        assertFalse(isPendingItemVisible(PENDING_HEADER_KEY, offset = 0, size = 40, viewportStart = 0, viewportEnd = 0))
        assertFalse(isPendingItemVisible(PENDING_HEADER_KEY, offset = 0, size = 0, viewportStart = 0, viewportEnd = 500))
    }

    @Test fun rowKeyPredicateMatchesOnlyActionHeaderAndActionTaskRows() {
        val pending = entry("a")
        val actionKey = pending.rowKey(Group.ACTION)
        assertTrue(actionKey.startsWith(PENDING_ROW_KEY_PREFIX))

        // Header visible (even partially).
        assertTrue(isPendingItemVisible(PENDING_HEADER_KEY, offset = -10, size = 40, viewportStart = 0, viewportEnd = 500))
        // Only tail row partially visible (1 px inside viewport).
        assertTrue(isPendingItemVisible(actionKey, offset = -39, size = 40, viewportStart = 0, viewportEnd = 500))
        assertTrue(isPendingItemVisible(actionKey, offset = 499, size = 40, viewportStart = 0, viewportEnd = 500))
        // Prefetched above/below viewport or zero-height -> not visible.
        assertFalse(isPendingItemVisible(PENDING_HEADER_KEY, offset = -40, size = 40, viewportStart = 0, viewportEnd = 500))
        assertFalse(isPendingItemVisible(actionKey, offset = 500, size = 40, viewportStart = 0, viewportEnd = 500))
        assertFalse(isPendingItemVisible(actionKey, offset = 100, size = 0, viewportStart = 0, viewportEnd = 500))
    }

    @Test fun duplicateTaskKeysInPinnedOrRunningGroupsNeverHidePendingHint() {
        val dual = entry("dup", pinnedAt = 50L, running = true)
        val otherKeys = listOf(
            "section/PINNED",
            dual.rowKey(Group.PINNED),
            "section/RUNNING",
            dual.rowKey(Group.RUNNING),
            "section/RECENT",
            dual.rowKey(Group.RECENT),
            "section/DONE",
            dual.rowKey(Group.DONE),
            "section/ARCHIVED",
            dual.rowKey(Group.ARCHIVED),
            "ACTION/other",
            "search-summary",
            null
        )
        assertTrue(otherKeys.none { isPendingItemVisible(it, offset = 20, size = 60, viewportStart = 0, viewportEnd = 500) })
        assertTrue(shouldShowPendingHint(pendingCount = 1, collapsed = false, hasLayout = true, sectionVisible = false))
    }

    @Test fun avatarListIsStrictlyCappedAtThreeAndPreservesOrder() {
        val entries = (1..5).map { entry("t$it") }
        assertEquals(listOf("t1", "t2", "t3"), pendingHintEntries(entries).map { it.id })
        assertEquals(listOf("t1", "t2"), pendingHintEntries(entries.take(2)).map { it.id })
        assertEquals(listOf("t1"), pendingHintEntries(entries.take(1)).map { it.id })
    }

    @Test fun jumpGatingPreventsDuplicateClicksExitsStaleStateAndUserDrag() {
        // Ready to jump with two preceding rows (e.g. archive-issue + search-summary).
        assertTrue(canAcceptPendingJump(showHint = true, jumpActive = false, pendingCount = 3, sectionIndex = 2, userDragging = false))
        assertEquals(2, resolvePendingJumpTarget(pendingCount = 3, sectionIndex = 2, totalItemsCount = 10, userDragging = false))
        assertEquals(0, resolvePendingJumpTarget(pendingCount = 1, sectionIndex = 0, totalItemsCount = 1, userDragging = false))

        // Exiting/hidden pill rejects clicks.
        assertFalse(canAcceptPendingJump(showHint = false, jumpActive = false, pendingCount = 3, sectionIndex = 2, userDragging = false))
        // Repeated click while jump is active is ignored.
        assertFalse(canAcceptPendingJump(showHint = true, jumpActive = true, pendingCount = 3, sectionIndex = 2, userDragging = false))
        // Pending became empty or section invalid.
        assertFalse(canAcceptPendingJump(showHint = true, jumpActive = false, pendingCount = 0, sectionIndex = 2, userDragging = false))
        assertFalse(canAcceptPendingJump(showHint = true, jumpActive = false, pendingCount = 3, sectionIndex = -1, userDragging = false))
        assertNull(resolvePendingJumpTarget(pendingCount = 3, sectionIndex = -1, totalItemsCount = 10, userDragging = false))
        assertNull(resolvePendingJumpTarget(pendingCount = 3, sectionIndex = 10, totalItemsCount = 10, userDragging = false))
        assertNull(resolvePendingJumpTarget(pendingCount = 3, sectionIndex = 0, totalItemsCount = 0, userDragging = false))
        // Active user drag blocks both starting and completing a jump.
        assertFalse(canAcceptPendingJump(showHint = true, jumpActive = false, pendingCount = 3, sectionIndex = 2, userDragging = true))
        assertNull(resolvePendingJumpTarget(pendingCount = 3, sectionIndex = 2, totalItemsCount = 10, userDragging = true))
    }

    @Test fun precedingRowsDoNotHideHintUnlessActionHeaderOrRowEntersViewport() {
        val visibleOnlyPreceding = listOf("archive-issue" to 0, "search-summary" to 48)
        assertTrue(visibleOnlyPreceding.none { (key, offset) ->
            isPendingItemVisible(key, offset, size = 30, viewportStart = 0, viewportEnd = 500)
        })
        assertTrue(isPendingItemVisible(PENDING_HEADER_KEY, offset = 78, size = 40, viewportStart = 0, viewportEnd = 500))
    }
}
