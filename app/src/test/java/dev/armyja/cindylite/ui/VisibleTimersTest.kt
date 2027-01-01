package dev.armyja.cindylite.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VisibleTimersTest {
    @Test fun stoppedClocksSkipMissedTicksAndRecheckDeadlinesOnResume() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val ticks = mutableListOf<Long>()
        val deadlineChecks = mutableListOf<Long>()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val timer = launch {
                owner.lifecycle.visibleTimer(Lifecycle.State.STARTED) {
                    ticks += testScheduler.currentTime
                    1000L
                }
            }
            val expiry = launch {
                owner.lifecycle.visibleTimer(Lifecycle.State.RESUMED) {
                    deadlineChecks += testScheduler.currentTime
                    (5000L - testScheduler.currentTime).takeIf { it > 0 }
                }
            }
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            advanceTimeBy(1200L)
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            advanceTimeBy(60_000L)
            assertEquals(listOf(0L, 1000L), ticks)
            assertEquals(listOf(0L), deadlineChecks)

            owner.lifecycle.currentState = Lifecycle.State.STARTED
            runCurrent()
            assertEquals(listOf(0L, 1000L, 61_200L), ticks)
            assertEquals(listOf(0L), deadlineChecks)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            advanceTimeBy(1500L)
            assertEquals(listOf(0L, 1000L, 61_200L, 62_200L), ticks)
            assertEquals(listOf(0L, 61_200L), deadlineChecks)
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            runCurrent()
            assertTrue(timer.isCompleted)
            assertTrue(expiry.isCompleted)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
