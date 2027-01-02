package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Pure-logic fault injection tests for three-computer lightweight board sync. */
class BoardSyncFaultTest : LocalizedTest() {
    private fun task(id: String, running: Boolean = false, startedAt: Long? = null) = Task(
        id, "Task $id", null, "codex", "model", 1L, running, "",
        orcaRole = "lead", startedAt = startedAt
    )

    private val mac = Computer("mac-sim", "Mac", "macos", true, true, false)
    private val win = Computer("win-sim", "Win", "windows", true, true, false)

    @Test fun threeDeviceFailureInjectionBacksOffFaultyHostWithoutStallingOthers() {
        val planner = OrcaBoardSyncPlanner()
        val macPeer = OrcaBoardSyncPeer("mac-sim", hasSnapshot = false, active = true)
        val winPeer = OrcaBoardSyncPeer("win-sim", hasSnapshot = true, active = true)
        val linuxPeer = OrcaBoardSyncPeer("linux-sim", hasSnapshot = true, active = false)
        planner.noteCollected("win-sim", 0L)
        planner.noteCollected("linux-sim", 0L)

        // Missing snapshot on mac-sim goes first; once it fails, it backs off geometrically.
        val first = planner.decide(true, true, false, listOf(macPeer, winPeer, linuxPeer), 0L)
        assertEquals("mac-sim", first.deviceId)
        assertEquals(OrcaBoardSyncMode.SNAPSHOT, first.mode)
        planner.markStarted(first, 0L)
        planner.applyOutcome(first, 0L, BoardLightSyncOutcome.FAILED)

        val macAfterFail = planner.decide(true, true, false, listOf(macPeer), 0L)
        assertEquals(30_000L, macAfterFail.delayMs)
        // Healthy active win-sim still runs on its 5s cadence ahead of failed mac-sim.
        val winNext = planner.decide(true, true, false, listOf(macPeer, winPeer, linuxPeer), 5_000L)
        assertEquals("win-sim", winNext.deviceId)
        assertEquals(OrcaBoardSyncMode.ACTIVE, winNext.mode)
        assertEquals(0L, winNext.delayMs)

        // Consecutive failures on mac-sim grow 60s -> 120s -> 300s cap.
        var now = 30_000L
        for (expected in listOf(60_000L, 120_000L, 300_000L, 300_000L)) {
            val plan = planner.decide(true, true, false, listOf(macPeer), now)
            planner.applyOutcome(plan, now, BoardLightSyncOutcome.FAILED)
            assertEquals(expected, planner.decide(true, true, false, listOf(macPeer), now).delayMs)
            now += expected
        }
    }

    @Test fun staleOutOfOrderResponseCannotOverrideLiveStopOrConfirmedReceiptAcrossDevices() {
        val runningOverlay = OrcaTaskRunningOverlay()
        val attentionOverlay = BoardAttentionOverlay()

        val macReadRun = runningOverlay.revision(mac.id)
        val macReadAttn = attentionOverlay.revision(mac.id)
        val winReadRun = runningOverlay.revision(win.id)
        val winReadAttn = attentionOverlay.revision(win.id)

        // Live updates happen on mac-sim while the old response is still in flight.
        runningOverlay.record(mac.id, "shared-run", running = false, startedAt = null, fallbackStart = 100L)
        attentionOverlay.record(mac.id, BoardAttentionOp.LivePhase("shared-done", "completed", true, "t2", "Done"))
        attentionOverlay.record(
            mac.id,
            BoardAttentionOp.ReadReceipt(TaskReadState("shared-done", Attention("shared-done", "Done", "completed", "t2"), null))
        )
        // Late conditional clear for older token t1 must be harmless.
        attentionOverlay.record(mac.id, BoardAttentionOp.LivePhase("shared-done", "completed", false, "t1"))

        val staleMac = mergeLightBoardSnapshot(
            old = null,
            computer = mac,
            freshTasks = listOf(task("shared-run", running = true), task("shared-done")),
            alerts = TaskAlerts(
                items = listOf(Attention("shared-done", "Old alert", "needs-interaction")),
                extraTasks = emptyList(), incomplete = false, unreadRuns = emptyMap(), runsAuthoritative = true
            )
        )
        val replayedMac = attentionOverlay.overlay(
            mac.id,
            staleMac.copy(tasks = runningOverlay.overlay(mac.id, staleMac.tasks, macReadRun)),
            macReadAttn
        )
        assertFalse(replayedMac.tasks.single { it.id == "shared-run" }.running)
        assertTrue(replayedMac.attention.none { it.taskId == "shared-done" })

        // Same task IDs on win-sim must remain untouched.
        val winBoard = BoardSnapshot(
            win,
            listOf(task("shared-run", running = true), task("shared-done")),
            listOf(Attention("shared-done", "Win alert", "needs-interaction")),
            inboxUnavailable = false
        )
        val replayedWin = attentionOverlay.overlay(
            win.id,
            winBoard.copy(tasks = runningOverlay.overlay(win.id, winBoard.tasks, winReadRun)),
            winReadAttn
        )
        assertTrue(replayedWin.tasks.single { it.id == "shared-run" }.running)
        assertEquals(listOf("shared-done"), replayedWin.attention.map { it.taskId })
    }

    @Test fun boardAlertsFaultInBothOrEitherSubReadPreservesUnconfirmedCache() = runTest {
        val cached = BoardSnapshot(
            mac,
            listOf(task("t1")),
            listOf(Attention("t1", "Cached", "completed", "v1")),
            inboxUnavailable = false,
            unreadRuns = mapOf("t1" to UnreadRuns(listOf("r1")))
        )
        val bothDown = WorkspaceApi { _, _ -> throw IOException("link lost") }
        val preserved = bothDown.boardAlerts(cached.tasks, emptyList(), cached)
        assertTrue(preserved.incomplete)
        assertFalse(preserved.runsAuthoritative)
        assertEquals(cached.attention, preserved.items)
        assertEquals(cached.unreadRuns, preserved.unreadRuns)

        val merged = mergeLightBoardSnapshot(cached, mac, cached.tasks, alerts = null)
        assertEquals(cached.attention, merged.attention)
        assertEquals(cached.unreadRuns, merged.unreadRuns)
    }

    @Test fun readReceiptPartialFailureAndScopeLossNeverClearUnconfirmedItems() = runTest {
        val baseBoard = BoardSnapshot(
            win,
            listOf(task("w1")),
            listOf(Attention("w1", "Done", "completed", "v1")),
            inboxUnavailable = false,
            unreadRuns = mapOf("w1" to UnreadRuns(listOf("run-1", "run-2")))
        )
        val target = TaskReadState(
            "w1",
            Attention("w1", "Done", "completed", "v1"),
            UnreadRuns(listOf("run-1", "run-2"))
        )

        // Alert and run-1 succeed; run-2 fails -> run-2 MUST stay unread.
        val partialRpc = TaskRpc { channel, args ->
            when (channel) {
                "notification:clear-session-attention" -> JSONObject.NULL
                "maker:schedule:mark-run-read" -> {
                    if (args.getString(0) == "run-2") throw IOException("timeout")
                    JSONObject.NULL
                }
                else -> error("unexpected $channel")
            }
        }
        val partial = target.send(partialRpc, sameAccountAndDevice = { true }, current = { true })
        assertNotNull(partial.alert)
        assertEquals(listOf("run-1"), partial.runs?.ids)
        val afterPartial = partial.applyTo(baseBoard)
        assertTrue(afterPartial.attention.isEmpty())
        assertEquals(listOf("run-2"), afterPartial.unreadRuns["w1"]?.ids)

        // Leaving before a non-tokenized error receipt completes drops the local clear.
        var visible = true
        val errorTarget = TaskReadState("w1", Attention("w1", "Err", "error"), null)
        val leaveRpc = TaskRpc { _, _ ->
            visible = false
            JSONObject.NULL
        }
        val dropped = errorTarget.send(leaveRpc, sameAccountAndDevice = { true }, current = { visible })
        assertNull(dropped.alert)

        // Switching account/device mid-receipt rejects even a tokenized completed receipt.
        var sameScope = true
        val switchedRpc = TaskRpc { _, _ ->
            sameScope = false
            JSONObject.NULL
        }
        val rejected = target.send(switchedRpc, sameAccountAndDevice = { sameScope }, current = { false })
        assertNull(rejected.alert)
        assertNull(rejected.runs)
    }

    @Test fun highFrequencyEventsOnOneDeviceCannotEvictAnotherDevicesReceiptAndPartialPruneKeepsLiveOps() {
        val overlay = BoardAttentionOverlay(limit = 256)
        val macRev = overlay.revision(mac.id)
        val winRev = overlay.revision(win.id)

        val winReceipt = TaskReadState("w1", Attention("w1", "Done", "completed", "v1"), UnreadRuns(listOf("r1")))
        overlay.record(win.id, BoardAttentionOp.ReadReceipt(winReceipt))
        overlay.record(win.id, BoardAttentionOp.LivePhase("w2", "needs-interaction", true, null, "Reply"))
        // 300 repeated running/completed churn events on mac-sim must compact and leave win-sim intact.
        repeat(300) { i ->
            overlay.record(mac.id, BoardAttentionOp.LivePhase("noisy", "running", null, null))
            overlay.record(mac.id, BoardAttentionOp.LivePhase("noisy", "completed", true, "t$i", "Result $i"))
        }

        val winBoard = BoardSnapshot(
            win,
            listOf(task("w1"), task("w2")),
            listOf(Attention("w1", "Done", "completed", "v1")),
            inboxUnavailable = false,
            unreadRuns = mapOf("w1" to UnreadRuns(listOf("r1")))
        )
        val replayedWin = overlay.overlay(win.id, winBoard, winRev)
        assertTrue(replayedWin.attention.none { it.taskId == "w1" })
        assertTrue(replayedWin.unreadRuns.isEmpty())
        assertTrue(replayedWin.attention.any { it.taskId == "w2" && it.kind == "needs-interaction" })

        // Partial prune with pruneAlerts=false, pruneRuns=true drops only the run receipt.
        val winReceiptRev = overlay.revision(win.id)
        overlay.pruneThrough(win.id, winReceiptRev, pruneAlerts = false, pruneRuns = true)
        val afterPrune = overlay.overlay(win.id, winBoard, winRev)
        assertTrue(afterPrune.attention.none { it.taskId == "w1" })
        assertEquals(mapOf("w1" to UnreadRuns(listOf("r1"))), afterPrune.unreadRuns)

        // Mac board sees only the latest compacted state from revision macRev.
        val macBoard = BoardSnapshot(mac, listOf(task("noisy")), emptyList(), inboxUnavailable = false)
        val replayedMac = overlay.overlay(mac.id, macBoard, macRev)
        assertEquals("t299", replayedMac.attention.single().completionToken)
    }

    @Test fun plannerStopsOnLeaveOrCollectionAndUrgentPushNeverStarvesDeadline() {
        val planner = OrcaBoardSyncPlanner()
        val peer = OrcaBoardSyncPeer("mac-sim", hasSnapshot = true, active = true)
        assertEquals(OrcaBoardSyncMode.STOPPED, planner.decide(false, true, false, listOf(peer), 0L).mode)
        assertEquals(OrcaBoardSyncMode.STOPPED, planner.decide(true, false, false, listOf(peer), 0L).mode)
        assertEquals(OrcaBoardSyncMode.STOPPED, planner.decide(true, true, true, listOf(peer), 0L).mode)

        val d1 = decidePushRefresh(false, urgent = false, currentUrgent = false, 0L, 1_000L)
        assertEquals(1_500L, d1.delayMs)
        val d2 = decidePushRefresh(true, urgent = true, currentUrgent = false, d1.deadlineMs, 1_100L)
        assertTrue(d2.reschedule)
        assertEquals(300L, d2.delayMs)
        val d3 = decidePushRefresh(true, urgent = true, currentUrgent = true, d2.deadlineMs, 1_350L)
        assertFalse(d3.reschedule)

        assertFalse(
            shouldAcceptBufferedAttentionPush(
                pushValid = true, sameSession = false, sameAccountAndProtocol = true,
                sameGeneration = true, deviceAvailable = true, foreground = true,
                allDevices = true, signingOut = true
            )
        )
    }
}
