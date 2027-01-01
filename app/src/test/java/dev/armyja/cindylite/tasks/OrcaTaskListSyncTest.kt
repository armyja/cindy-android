package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import org.junit.Assert.*
import org.junit.Test

class OrcaTaskListSyncTest : LocalizedTest() {
    private fun task(id: String, running: Boolean = false, startedAt: Long? = null) = Task(
        id, "Task", null, "codex", "model", 1L, running, "",
        orcaRole = "lead", startedAt = startedAt
    )

    @Test fun newerRunningPushesWinOverOlderListReadsWithoutCrossDeviceMix() {
        val overlay = OrcaTaskRunningOverlay()
        val readMac = overlay.revision("mac")
        val readWin = overlay.revision("win")
        val mac = task("same")
        val win = task("same")
        val p1 = overlay.record("mac", "same", true, 100L, 999L)
        assertEquals(1L, p1.revision)
        assertTrue(overlay.revision("mac") > readMac)
        assertEquals(readWin, overlay.revision("win"))

        // A list response from the read started before the push is overlaid only on mac.
        val appliedMac = overlay.overlay("mac", listOf(mac), readMac).single()
        assertEquals(true, appliedMac.running)
        assertEquals(100L, appliedMac.startedAt)
        assertFalse(appliedMac.estimatedStart)
        val appliedWin = overlay.overlay("win", listOf(win), readWin).single()
        assertEquals(win, appliedWin)

        // A read that began after the push already contains it and is not overlaid.
        val readLater = overlay.revision("mac")
        val serverStopped = task("same", running = false, startedAt = null)
        assertEquals(serverStopped, overlay.overlay("mac", listOf(serverStopped), readLater).single())

        // Later stop push overrides an older running response and clears timing fields.
        val p2 = overlay.record("mac", "same", false, null, 2_000L)
        assertTrue(p2.revision > readLater)
        val stopped = overlay.overlay("mac", listOf(task("same", running = true, startedAt = 50L)), readLater).single()
        assertEquals(false, stopped.running)
        assertNull(stopped.startedAt)
        assertFalse(stopped.estimatedStart)
        // Patches before the successful read revision can be pruned; newer remain.
        overlay.pruneThrough("mac", p1.revision)
        assertEquals(stopped, overlay.overlay("mac", listOf(task("same", running = true)), p1.revision).single())
    }

    @Test fun estimatedStartKeepsExistingConcreteStartAndFallbackIsStable() {
        val overlay = OrcaTaskRunningOverlay()
        val existing = task("a", running = true, startedAt = 123L).copy(estimatedStart = false)
        val r = overlay.revision("mac")
        overlay.record("mac", "a", true, null, 555L)
        val still = overlay.overlay("mac", listOf(existing), r).single()
        assertEquals(123L, still.startedAt)
        assertFalse(still.estimatedStart)

        val fresh = task("b", running = false)
        val r2 = overlay.revision("mac")
        overlay.record("mac", "b", true, null, 555L)
        val started = overlay.overlay("mac", listOf(fresh), r2).single()
        assertEquals(555L, started.startedAt)
        assertTrue(started.estimatedStart)
    }

    @Test fun overlayIsBoundedDeviceScopedAndCanBeCleared() {
        val overlay = OrcaTaskRunningOverlay(limit = 2)
        val rMac = overlay.revision("mac")
        val rWin = overlay.revision("win")
        overlay.record("mac", "one", true, 1L, 10L)
        overlay.record("mac", "two", true, 2L, 11L)
        overlay.record("mac", "three", true, 3L, 12L)
        val over = overlay.overlay("mac", listOf(task("one"), task("two"), task("three")), rMac)
        assertFalse(over.single { it.id == "one" }.running)
        assertTrue(over.single { it.id == "two" }.running)
        assertTrue(over.single { it.id == "three" }.running)
        assertTrue(overlay.overlay("win", listOf(task("one")), rWin).single().running.not())

        overlay.retainDevices(setOf("mac"))
        overlay.clearDevice("mac")
        assertTrue(overlay.overlay("mac", listOf(task("two")), rMac).single().running.not())
        overlay.record("mac", "two", true, 2L, 11L)
        overlay.clear()
        assertTrue(overlay.overlay("mac", listOf(task("two")), rMac).single().running.not())
    }

    @Test fun lightBoardMergeKeepsAlertsOnlyForVisibleTasksAndOldComputerMetadata() {
        val mac = Computer("mac", "Studio", "darwin", true, true, false)
        val oldTask = task("a", running = true).copy(buddyId = "buddy", buddyName = "Buddy")
        val old = BoardSnapshot(
            mac, listOf(oldTask, task("gone")),
            listOf(Attention("a", "waiting", "needs-interaction"), Attention("gone", "old", "error")),
            inboxUnavailable = false,
            unreadRuns = mapOf("a" to UnreadRuns(listOf("run")), "gone" to UnreadRuns(emptyList()))
        )
        val fresh = listOf(task("a", running = false), task("new"))
        val merged = mergeLightBoardSnapshot(old, mac, fresh)
        // A light page read updates matching rows but never drops cached rows outside
        // the page or alerts that belong to them; full collection owns authoritative removal.
        assertEquals(listOf("a", "new", "gone"), merged.tasks.map { it.id })
        assertEquals("buddy", merged.tasks.first().buddyId)
        assertEquals(false, merged.tasks.first().running)
        assertEquals(listOf("a", "gone"), merged.attention.map { it.taskId })
        assertEquals(setOf("a", "gone"), merged.unreadRuns.keys)
        assertFalse(merged.inboxUnavailable)
        // Worker state is applied independently later, never lost by the light merge.
        val withWorker = merged.copy(tasks = merged.tasks.map { if (it.id == "a") it.copy(workerRunning = true) else it })
        assertEquals(merged.attention, withWorker.attention)
    }

    private val macPeer = OrcaBoardSyncPeer("mac", hasSnapshot = true, active = false)
    private val winPeer = OrcaBoardSyncPeer("win", hasSnapshot = true, active = false)

    private fun plannerDecision(
        planner: OrcaBoardSyncPlanner, peers: List<OrcaBoardSyncPeer>, now: Long,
        visible: Boolean = true, foreground: Boolean = true, collectionActive: Boolean = false
    ) = planner.decide(visible, foreground, collectionActive, peers, now)

    @Test fun plannerStopsForHiddenBackgroundCollectionOrNoUsablePeer() {
        val planner = OrcaBoardSyncPlanner()
        assertTrue(plannerDecision(planner, listOf(macPeer), 0, visible = false).mode == OrcaBoardSyncMode.STOPPED)
        assertTrue(plannerDecision(planner, listOf(macPeer), 0, foreground = false).mode == OrcaBoardSyncMode.STOPPED)
        assertTrue(plannerDecision(planner, listOf(macPeer), 0, collectionActive = true).mode == OrcaBoardSyncMode.STOPPED)
        assertTrue(plannerDecision(planner, emptyList(), 0).mode == OrcaBoardSyncMode.STOPPED)
        // Only the already connected dual-pane host has live pushes: no extra link.
        val current = OrcaBoardSyncPeer("mac", hasSnapshot = true, active = true, pushConnected = true)
        assertTrue(plannerDecision(planner, listOf(current), 0).mode == OrcaBoardSyncMode.STOPPED)
        assertNull(plannerDecision(planner, listOf(current), 0).deviceId)
    }

    @Test fun idlePeersBackOffAndResumeOrRecentChangeWakesThemWithoutLosingFairness() {
        val planner = OrcaBoardSyncPlanner()
        planner.noteCollected("mac", 1_000L)
        planner.noteCollected("win", 1_000L)
        val first = plannerDecision(planner, listOf(macPeer, winPeer), 1_000L)
        assertEquals(OrcaBoardSyncMode.IDLE, first.mode)
        assertEquals(30_000L, first.delayMs)
        assertEquals("mac", first.deviceId)
        planner.markStarted(first, 1_000L)
        planner.markFinished(first, 1_000L)
        // The next idle peer rotates, and idle backoff grows while idle.
        val second = plannerDecision(planner, listOf(macPeer, winPeer), 1_000L)
        assertEquals("win", second.deviceId)
        assertEquals(60_000L, second.delayMs)
        planner.markStarted(second, 1_000L)
        planner.markFinished(second, 1_000L)
        val third = plannerDecision(planner, listOf(macPeer, winPeer), 1_000L)
        assertEquals(120_000L, third.delayMs)
        planner.markStarted(third, 1_000L)
        planner.markFinished(third, 1_000L)
        assertEquals(300_000L, plannerDecision(planner, listOf(macPeer, winPeer), 1_000L).delayMs)

        // Resume requests one immediate bounded check even when idle; the next idle wait restarts at 30s.
        planner.requestImmediate()
        val resumed = plannerDecision(planner, listOf(macPeer), 5_000L)
        assertTrue(resumed.immediate)
        assertEquals(0L, resumed.delayMs)
        planner.markStarted(resumed, 5_000L)
        planner.markFinished(resumed, 5_500L)
        val afterResume = plannerDecision(planner, listOf(macPeer), 5_500L)
        assertEquals(OrcaBoardSyncMode.IDLE, afterResume.mode)
        assertEquals(30_000L, afterResume.delayMs)

        // A local board change wakes that device immediately, then keeps recent checks bounded.
        planner.noteChanged("win", 20_000L)
        val changed = plannerDecision(planner, listOf(macPeer, winPeer), 20_000L)
        assertEquals("win", changed.deviceId)
        assertEquals(OrcaBoardSyncMode.RECENT, changed.mode)
        assertEquals(0L, changed.delayMs)
        planner.markStarted(changed, 20_000L)
        planner.markFinished(changed, 21_000L)
        val recent = plannerDecision(planner, listOf(winPeer), 21_000L)
        assertEquals(OrcaBoardSyncMode.RECENT, recent.mode)
        assertEquals(15_000L, recent.delayMs)
    }

    @Test fun activeWorkerOrTaskPollsDeadlinesQuicklyWhileIdlePeersStillGetTurnsAndDualPeerSkipsCurrent() {
        val planner = OrcaBoardSyncPlanner()
        planner.noteCollected("mac", 1_000L)
        planner.noteCollected("win", 1_000L)
        val activeMac = OrcaBoardSyncPeer("mac", hasSnapshot = true, active = true)
        // A second host already connected in the dual-pane chat is skipped, not read concurrently.
        val connectedWin = OrcaBoardSyncPeer("win", hasSnapshot = true, active = true, pushConnected = true)
        val first = plannerDecision(planner, listOf(activeMac, connectedWin), 1_000L)
        assertEquals("mac", first.deviceId)
        assertEquals(OrcaBoardSyncMode.ACTIVE, first.mode)
        assertEquals(5_000L, first.delayMs)
        planner.markStarted(first, 1_000L)
        planner.markFinished(first, 1_000L)

        // Active board gets an immediate deadline 5s later; an idle peer due earlier is checked first.
        val idleWin = OrcaBoardSyncPeer("win", hasSnapshot = true, active = false)
        val activeAgain = plannerDecision(planner, listOf(activeMac, idleWin), 1_000L)
        assertEquals("mac", activeAgain.deviceId)
        assertEquals(5_000L, activeAgain.delayMs)
        planner.markStarted(activeAgain, 1_000L)
        planner.markFinished(activeAgain, 30_000L)
        planner.noteCollected("win", 1_000L)
        // With active mac fresh until 35s, idle win's 30s deadline comes first at 31s.
        val dueIdle = plannerDecision(planner, listOf(activeMac, idleWin), 31_000L)
        assertEquals("win", dueIdle.deviceId)
        assertEquals(OrcaBoardSyncMode.IDLE, dueIdle.mode)
        assertEquals(0L, dueIdle.delayMs)
    }

    @Test fun staleRunningOnAnUnreachableHostBacksOffWithoutSlowingOtherHosts() {
        val planner = OrcaBoardSyncPlanner()
        val slow = macPeer.copy(active = true)
        var now = 1_000L
        for (delay in listOf(30_000L, 60_000L, 120_000L, 300_000L, 300_000L)) {
            val plan = plannerDecision(planner, listOf(slow), now)
            planner.markFinished(plan, now, success = false)
            assertEquals(delay, plannerDecision(planner, listOf(slow), now).delayMs)
            val other = plannerDecision(planner, listOf(slow, winPeer.copy(active = true)), now)
            assertEquals(winPeer.deviceId, other.deviceId)
            now += delay
        }
        planner.noteCollected(slow.deviceId, now)
        assertEquals(5_000L, plannerDecision(planner, listOf(slow), now).delayMs)
    }

    @Test fun missingSnapshotRetriesOnceThenBacksOffUntilForegroundOrCollection() {
        val planner = OrcaBoardSyncPlanner()
        val missing = OrcaBoardSyncPeer("mac", hasSnapshot = false, active = false)
        val first = plannerDecision(planner, listOf(missing), 0L)
        assertEquals(OrcaBoardSyncMode.SNAPSHOT, first.mode)
        assertEquals(0L, first.delayMs)
        planner.markStarted(first, 0L)
        planner.markFinished(first, 100L)
        // Failed snapshot does not become a tight connection loop.
        val afterFailure = plannerDecision(planner, listOf(missing), 100L)
        assertEquals(OrcaBoardSyncMode.IDLE, afterFailure.mode)
        assertTrue(afterFailure.delayMs!! >= 30_000L)
        // Resuming foreground allows one snapshot retry.
        planner.requestImmediate()
        val resumed = plannerDecision(planner, listOf(missing), 1_000L)
        assertEquals(OrcaBoardSyncMode.SNAPSHOT, resumed.mode)
        assertEquals(0L, resumed.delayMs)
        planner.markStarted(resumed, 1_000L)
        planner.markFinished(resumed, 1_100L)
        // Once the snapshot arrives, normal idle scheduling continues with no immediate retry.
        val present = missing.copy(hasSnapshot = true)
        val normal = plannerDecision(planner, listOf(present), 1_100L)
        assertEquals(OrcaBoardSyncMode.IDLE, normal.mode)
        assertEquals(30_000L, normal.delayMs)
    }
}
