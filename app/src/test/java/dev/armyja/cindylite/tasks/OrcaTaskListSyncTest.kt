package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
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

    @Test fun lightBoardMergeAppliesAuthoritativeAlertsClearsEmptyAndPreservesOnFailure() {
        val mac = Computer("mac", "Studio", "darwin", true, true, false)
        val old = BoardSnapshot(
            mac, listOf(task("a")),
            listOf(Attention("a", "old", "completed", "v1")),
            inboxUnavailable = false,
            unreadRuns = mapOf("a" to UnreadRuns(listOf("r1")))
        )
        // Fresh alerts with extra verified task replace attention and unreadRuns.
        val freshAlerts = TaskAlerts(
            items = listOf(Attention("a", "等待", "needs-interaction"), Attention("extra", "确认", "needs-interaction")),
            extraTasks = listOf(task("extra"), task("a", running = true)),
            incomplete = false,
            unreadRuns = mapOf("a" to UnreadRuns(listOf("r2"))),
            runsAuthoritative = true
        )
        val updated = mergeLightBoardSnapshot(old, mac, listOf(task("a", running = false)), freshAlerts)
        assertEquals(listOf("a", "extra"), updated.tasks.map { it.id })
        assertFalse(updated.tasks.first().running)
        assertEquals(listOf("a", "extra"), updated.attention.map { it.taskId })
        assertEquals(listOf("r2"), updated.unreadRuns.getValue("a").ids)
        assertFalse(updated.inboxUnavailable)

        // Authoritative empty clears both attention and unreadRuns.
        val emptyAlerts = TaskAlerts(emptyList(), emptyList(), incomplete = false, unreadRuns = emptyMap(), runsAuthoritative = true)
        val cleared = mergeLightBoardSnapshot(updated, mac, listOf(task("a")), emptyAlerts)
        assertTrue(cleared.attention.isEmpty())
        assertTrue(cleared.unreadRuns.isEmpty())
        assertFalse(cleared.inboxUnavailable)

        // Null alerts (transient failure) keeps valid cached alerts and unreadRuns.
        val preserved = mergeLightBoardSnapshot(updated, mac, listOf(task("a")), alerts = null)
        assertEquals(updated.attention, preserved.attention)
        assertEquals(updated.unreadRuns, preserved.unreadRuns)
    }

    @Test fun boardAlertsTracksRunsAuthorityAndClearsEmptyWhilePreservingFailures() = runTest {
        val mac = Computer("mac", "Studio", "darwin", true, true, false)
        val previous = BoardSnapshot(
            mac, listOf(task("a")),
            listOf(Attention("a", "old", "completed", "v1")),
            inboxUnavailable = false,
            unreadRuns = mapOf("a" to UnreadRuns(listOf("r1")))
        )
        val calls = mutableListOf<String>()
        val emptyOk = WorkspaceApi { channel, _ ->
            calls.add(channel)
            when (channel) {
                "maker:list-active" -> JSONObject().put("format", "active-sessions-v2").put("sessions", JSONArray())
                "maker:schedule:list-sidebar-index-runs" -> JSONObject().put("runs", JSONArray())
                else -> fail("unexpected RPC $channel")
            }
        }
        val cleared = emptyOk.boardAlerts(previous.tasks, emptyList(), previous)
        assertEquals(listOf("maker:list-active", "maker:schedule:list-sidebar-index-runs"), calls.sorted())
        assertFalse(cleared.incomplete)
        assertTrue(cleared.runsAuthoritative)
        assertTrue(cleared.items.isEmpty())
        assertTrue(cleared.unreadRuns.isEmpty())

        val runsFail = WorkspaceApi { channel, _ ->
            when (channel) {
                "maker:list-active" -> JSONObject().put("format", "active-sessions-v2").put("sessions", JSONArray())
                "maker:schedule:list-sidebar-index-runs" -> throw IOException("down")
                else -> fail("unexpected RPC $channel")
            }
        }
        val partialRuns = runsFail.boardAlerts(previous.tasks, emptyList(), previous)
        assertFalse(partialRuns.incomplete)
        assertFalse(partialRuns.runsAuthoritative)
        assertTrue(partialRuns.items.isEmpty())
        assertEquals(previous.unreadRuns, partialRuns.unreadRuns)

        val activeFail = WorkspaceApi { channel, _ ->
            when (channel) {
                "maker:list-active" -> throw IOException("down")
                "maker:schedule:list-sidebar-index-runs" -> JSONObject().put("runs", JSONArray())
                else -> fail("unexpected RPC $channel")
            }
        }
        val partialActive = activeFail.boardAlerts(previous.tasks, emptyList(), previous)
        assertTrue(partialActive.incomplete)
        assertTrue(partialActive.runsAuthoritative)
        assertEquals(previous.attention, partialActive.items)
        assertTrue(partialActive.unreadRuns.isEmpty())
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

    @Test fun pushRefreshPullsNormalDeadlineEarlierAndNeverStarvesUrgentBursts() {
        val idleNormal = decidePushRefresh(active = false, urgent = false, currentUrgent = false, currentDeadlineMs = 0L, nowMs = 1_000L)
        assertEquals(PushRefreshDecision(reschedule = true, delayMs = 1_500L, deadlineMs = 2_500L), idleNormal)

        // Repeated normal pushes never push the deadline further out.
        val repeatNormal = decidePushRefresh(active = true, urgent = false, currentUrgent = false, currentDeadlineMs = 2_500L, nowMs = 1_600L)
        assertFalse(repeatNormal.reschedule)

        // Urgent push pulls a distant normal deadline earlier to 300 ms.
        val pulled = decidePushRefresh(active = true, urgent = true, currentUrgent = false, currentDeadlineMs = 2_500L, nowMs = 1_200L)
        assertEquals(PushRefreshDecision(reschedule = true, delayMs = 300L, deadlineMs = 1_500L), pulled)

        // Urgent push arriving when normal refresh is already due within 300 ms does not extend it.
        val imminent = decidePushRefresh(active = true, urgent = true, currentUrgent = false, currentDeadlineMs = 2_500L, nowMs = 2_350L)
        assertFalse(imminent.reschedule)

        // Repeated urgent/interaction pushes never cancel and reset an active urgent deadline.
        val repeatUrgent = decidePushRefresh(active = true, urgent = true, currentUrgent = true, currentDeadlineMs = 1_500L, nowMs = 1_450L)
        assertFalse(repeatUrgent.reschedule)

        val idleUrgent = decidePushRefresh(active = false, urgent = true, currentUrgent = false, currentDeadlineMs = 0L, nowMs = 5_000L)
        assertEquals(PushRefreshDecision(reschedule = true, delayMs = 300L, deadlineMs = 5_300L), idleUrgent)
    }

    @Test fun boardAlertsExcludesPrivateRoomsAndNeverFansOutForCompletedRuns() = runTest {
        val mac = Computer("mac", "Studio", "darwin", true, true, false)
        val buddy = Buddy("b1", "Buddy", "detail", sessionId = "dm-room")
        val calls = mutableListOf<String>()
        val api = WorkspaceApi { channel, _ ->
            calls.add(channel)
            when (channel) {
                "maker:list-active" -> JSONObject().put("format", "active-sessions-v2").put("sessions", JSONArray()
                    .put(JSONObject().put("sessionId", "a").put("activityPhase", "completed").put("activityAttention", true))
                    .put(JSONObject().put("sessionId", "dm-room").put("activityPhase", "needs-interaction"))
                    .put(JSONObject().put("sessionId", "other-done").put("activityPhase", "completed").put("activityAttention", true)))
                "maker:schedule:list-sidebar-index-runs" -> JSONObject().put("runs", JSONArray()
                    .put(JSONObject().put("runId", "r-task").put("scheduleId", "s1").put("sessionId", "a").put("status", "success"))
                    .put(JSONObject().put("runId", "r-dm").put("scheduleId", "s2").put("sessionId", "dm-room").put("status", "success"))
                    .put(JSONObject().put("runId", "r-offpage").put("scheduleId", "s3").put("sessionId", "other-done").put("status", "success")))
                else -> fail("unexpected fan-out RPC $channel")
            }
        }
        val alerts = api.boardAlerts(listOf(task("a")), listOf(buddy), BoardSnapshot(mac, listOf(task("a")), emptyList()))
        assertEquals(listOf("maker:list-active", "maker:schedule:list-sidebar-index-runs"), calls.sorted())
        assertTrue(alerts.runsAuthoritative)
        assertFalse(alerts.incomplete)
        assertEquals(listOf("a"), alerts.items.map { it.taskId })
        assertEquals(setOf("a"), alerts.unreadRuns.keys)
    }

    @Test fun bufferedAttentionGuardRejectsRevokedSessionMismatchOrBackgroundFrames() {
        assertTrue(
            shouldAcceptBufferedAttentionPush(
                pushValid = true, sameSession = false, sameAccountAndProtocol = true,
                sameGeneration = true, deviceAvailable = true, foreground = true,
                allDevices = true, signingOut = false
            )
        )
        assertFalse(
            shouldAcceptBufferedAttentionPush(
                pushValid = false, sameSession = false, sameAccountAndProtocol = true,
                sameGeneration = true, deviceAvailable = true, foreground = true,
                allDevices = true, signingOut = false
            )
        )
        assertFalse(
            shouldAcceptBufferedAttentionPush(
                pushValid = true, sameSession = true, sameAccountAndProtocol = true,
                sameGeneration = true, deviceAvailable = true, foreground = true,
                allDevices = true, signingOut = false
            )
        )
        assertFalse(
            shouldAcceptBufferedAttentionPush(
                pushValid = true, sameSession = false, sameAccountAndProtocol = false,
                sameGeneration = true, deviceAvailable = true, foreground = true,
                allDevices = true, signingOut = false
            )
        )
        assertFalse(
            shouldAcceptBufferedAttentionPush(
                pushValid = true, sameSession = false, sameAccountAndProtocol = true,
                sameGeneration = false, deviceAvailable = true, foreground = true,
                allDevices = true, signingOut = false
            )
        )
        assertFalse(
            shouldAcceptBufferedAttentionPush(
                pushValid = true, sameSession = false, sameAccountAndProtocol = true,
                sameGeneration = true, deviceAvailable = false, foreground = true,
                allDevices = true, signingOut = false
            )
        )
        assertFalse(
            shouldAcceptBufferedAttentionPush(
                pushValid = true, sameSession = false, sameAccountAndProtocol = true,
                sameGeneration = true, deviceAvailable = true, foreground = false,
                allDevices = true, signingOut = false
            )
        )
    }

    @Test fun skippedLightSyncAppliesBoundedCooldownWithoutClearingFailuresOrUpdatingLastChecked() {
        val planner = OrcaBoardSyncPlanner()
        val peer = OrcaBoardSyncPeer("mac", hasSnapshot = true, active = false)
        planner.noteCollected("mac", 1_000L)
        planner.noteChanged("mac", 2_000L)

        // First skip backs off 5s, keeps RECENT mode (changedAt preserved), never hot-loops.
        val first = plannerDecision(planner, listOf(peer), 2_000L)
        assertEquals(OrcaBoardSyncMode.RECENT, first.mode)
        assertEquals(0L, first.delayMs)
        planner.markStarted(first, 2_000L)
        planner.applyOutcome(first, 2_000L, BoardLightSyncOutcome.SKIPPED)
        val afterSkip1 = plannerDecision(planner, listOf(peer), 2_000L)
        assertEquals(OrcaBoardSyncMode.RECENT, afterSkip1.mode)
        assertEquals(5_000L, afterSkip1.delayMs)

        // Repeated skips grow boundedly (5s -> 10s -> 20s -> 40s cap).
        planner.applyOutcome(afterSkip1, 7_000L, BoardLightSyncOutcome.SKIPPED)
        assertEquals(10_000L, plannerDecision(planner, listOf(peer), 7_000L).delayMs)
        planner.applyOutcome(afterSkip1, 17_000L, BoardLightSyncOutcome.SKIPPED)
        assertEquals(20_000L, plannerDecision(planner, listOf(peer), 17_000L).delayMs)
        planner.applyOutcome(afterSkip1, 37_000L, BoardLightSyncOutcome.SKIPPED)
        assertEquals(40_000L, plannerDecision(planner, listOf(peer), 37_000L).delayMs)
        planner.applyOutcome(afterSkip1, 77_000L, BoardLightSyncOutcome.SKIPPED)
        assertEquals(40_000L, plannerDecision(planner, listOf(peer), 77_000L).delayMs)

        // A real change wakes it immediately and resets skip cooldown.
        planner.noteChanged("mac", 80_000L)
        val woken = plannerDecision(planner, listOf(peer), 80_000L)
        assertEquals(0L, woken.delayMs)
        planner.applyOutcome(woken, 80_000L, BoardLightSyncOutcome.MERGED)
        assertEquals(15_000L, plannerDecision(planner, listOf(peer), 80_000L).delayMs)

        // Failed outcome still backs off geometrically instead of hot-looping.
        val missing = OrcaBoardSyncPeer("win", hasSnapshot = false, active = false)
        val snap = plannerDecision(planner, listOf(missing), 1_000L)
        planner.markStarted(snap, 1_000L)
        planner.applyOutcome(snap, 1_000L, BoardLightSyncOutcome.FAILED)
        val afterFail = plannerDecision(planner, listOf(missing), 1_000L)
        assertEquals(OrcaBoardSyncMode.IDLE, afterFail.mode)
        assertEquals(30_000L, afterFail.delayMs)
    }

    @Test fun wakeSignalInterruptsIdleSleepWithoutCancellingInFlightRpc() = runTest {
        val planner = OrcaBoardSyncPlanner()
        val mac = OrcaBoardSyncPeer("mac", hasSnapshot = true, active = false)
        val win = OrcaBoardSyncPeer("win", hasSnapshot = true, active = false)
        planner.noteCollected("mac", 0L)
        planner.noteCollected("win", 0L)

        // Sleeping 30s on awaitBoardSyncDelay wakes immediately on wake.trySend(Unit).
        val wake = Channel<Unit>(Channel.CONFLATED)
        val idlePlan = plannerDecision(planner, listOf(mac, win), 0L)
        assertEquals(OrcaBoardSyncMode.IDLE, idlePlan.mode)
        assertEquals(30_000L, idlePlan.delayMs)
        var wokeEarly: Boolean? = null
        val sleeper = launch { wokeEarly = awaitBoardSyncDelay(idlePlan.delayMs!!, wake) }
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(wokeEarly)
        planner.noteChanged("win", 1_000L)
        wake.trySend(Unit)
        runCurrent()
        assertEquals(true, wokeEarly)
        assertTrue(sleeper.isCompleted)

        val woken = plannerDecision(planner, listOf(mac, win), 1_000L)
        assertEquals("win", woken.deviceId)
        assertEquals(OrcaBoardSyncMode.RECENT, woken.mode)
        assertEquals(0L, woken.delayMs)

        // A change arriving while mac's RPC is in flight leaves mac uncancelled and queues win next.
        val macGate = CompletableDeferred<Unit>()
        var macCancelled = false
        val inFlight = launch {
            try {
                macGate.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                macCancelled = true
                throw e
            }
        }
        runCurrent()
        planner.noteChanged("win", 2_000L)
        wake.trySend(Unit)
        runCurrent()
        assertFalse(macCancelled)
        assertTrue(inFlight.isActive)
        macGate.complete(Unit)
        runCurrent()
        assertTrue(inFlight.isCompleted)
        assertEquals("win", plannerDecision(planner, listOf(mac, win), 2_000L).deviceId)
    }
}
