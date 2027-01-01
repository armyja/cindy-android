package dev.armyja.cindylite.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RefreshGestureTest {
    private fun RefreshGesture.pull(y: Float, x: Float = 0f) =
        onPostScroll(Offset.Zero, Offset(x, y), NestedScrollSource.UserInput)

    @Test fun onlyUnconsumedVerticalUserPullsCountAndPullingBackDisarms() = runTest {
        val gesture = RefreshGesture(this, 82f, { false }) { fail("short drag triggered refresh") }
        assertEquals(Offset.Zero, gesture.onPostScroll(Offset.Zero, Offset(0f, 100f), NestedScrollSource.SideEffect))
        assertEquals(Offset.Zero, gesture.pull(86f, 100f))
        assertEquals(Offset.Zero, gesture.pull(-20f))
        assertEquals(Velocity.Zero, gesture.onPreFling(Velocity(4f, 500f)))
        gesture.pull(91f)
        assertEquals(1f, gesture.progress, 0f)
        gesture.onPreScroll(Offset(0f, -11f), NestedScrollSource.UserInput)
        assertTrue(gesture.progress < 1f)
        assertEquals(Velocity.Zero, gesture.onPreFling(Velocity(0f, -100f)))
        advanceUntilIdle()
        assertEquals(0f, gesture.progress, 0f)
        assertFalse(gesture.syncing)
    }

    @Test fun draggedAndAccessibleRefreshJoinOneRequestUntilBothSourcesFinish() = runTest {
        val cloud = CompletableDeferred<Unit>()
        val local = CompletableDeferred<Unit>()
        var calls = 0
        val gesture = RefreshGesture(this, 82f, { false }) {
            calls++
            coroutineScope {
                launch { local.await() }
                cloud.await()
            }
        }
        gesture.pull(82f)
        assertEquals(Velocity(0f, 300f), gesture.onPreFling(Velocity(200f, 300f)))
        assertTrue(gesture.syncing)
        assertFalse(gesture.start())
        assertEquals(Offset.Zero, gesture.pull(100f))
        runCurrent()
        assertEquals(.72f, gesture.progress, .001f)
        cloud.complete(Unit)
        advanceTimeBy(4_000)
        assertEquals(1, calls)
        assertTrue(gesture.syncing)
        local.complete(Unit)
        advanceUntilIdle()
        assertFalse(gesture.syncing)
        assertEquals(0f, gesture.progress, 0f)
        assertTrue(gesture.start())
        advanceUntilIdle()
        assertEquals(2, calls)
    }

    @Test fun accessibleRefreshHoldsBrieflyForCachedResponse() = runTest {
        val gesture = RefreshGesture(this, 82f, { false }) { }
        assertTrue(gesture.start())
        advanceTimeBy(299)
        assertTrue(gesture.syncing)
        advanceUntilIdle()
        assertEquals(300L, currentTime)
        assertFalse(gesture.syncing)
    }

    @Test fun disposingIndicatorDoesNotCancelTheSharedViewModelRead() = runTest {
        val boardRead = launch { delay(8_000) }
        val gesture = RefreshGesture(this, 82f, { false }) { boardRead.join() }
        gesture.start()
        runCurrent()
        gesture.dispose()
        runCurrent()
        assertFalse(gesture.syncing)
        assertEquals(0f, gesture.progress, 0f)
        assertTrue(boardRead.isActive)
        boardRead.cancelAndJoin()
    }

    @Test fun cancelledReadReleasesGestureForNextAttempt() = runTest {
        var calls = 0
        val gesture = RefreshGesture(this, 82f, { false }) {
            if (calls++ == 0) throw CancellationException("scope changed")
        }
        gesture.start()
        advanceUntilIdle()
        assertFalse(gesture.syncing)
        assertTrue(gesture.start())
        advanceUntilIdle()
        assertEquals(2, calls)
    }
}
