package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskReadStateTest : LocalizedTest() {
    private val task = Task("job", "Task", null, "pi", "", 1L, false, "")
    private val completed = Attention("job", "message", "completed", "v1")
    private val board = BoardSnapshot(Computer("one", "one", "linux", true, true, false),
        listOf(task), listOf(completed), unreadRuns = mapOf("job" to UnreadRuns(listOf("a", "b"))))

    @Test fun seenResultNeverApprovesAnythingOrClearsNewerResults() = runTest {
        val original = checkNotNull(board.readTarget(task))
        val calls = mutableListOf<String>()
        val receipt = original.send({ channel, _ -> calls.add(channel); null }) { true }
        assertEquals(3, calls.size)
        assertEquals(0, receipt.applyTo(board).pendingCount())
        val later = board.copy(attention = listOf(completed.copy(completionToken = "v2")),
            unreadRuns = mapOf("job" to UnreadRuns(listOf("a", "b", "c"))))
        val remaining = receipt.applyTo(later)
        assertEquals("v2", remaining.attention.single().completionToken)
        assertEquals(listOf("c"), remaining.unreadRuns.getValue("job").ids)
        val approval = board.copy(attention = listOf(completed.copy(kind = "needs-interaction")))
        assertNull(approval.readTarget(task))
        assertEquals(1, receipt.applyTo(approval).pendingCount())
        assertNull(board.readTarget(task.copy(needsInput = true)))
        assertNull(board.readTarget(task.copy(running = true)))
        assertNull(board.readTarget(task.copy(archived = true)))
    }

    @Test fun returningToListRetainsAnAcknowledgedRevisionWithoutStartingAnotherWrite() = runTest {
        val original = checkNotNull(board.readTarget(task))
        var visible = true
        val calls = mutableListOf<String>()
        val receipt = original.send(TaskRpc { channel, _ ->
            calls.add(channel)
            visible = false
            null
        }, sameAccountAndDevice = { true }) { visible }
        assertEquals(listOf("notification:clear-session-attention"), calls)
        assertNull(receipt.runs)
        val replay = BoardAttentionOverlay()
        val before = replay.revision("one")
        replay.record("one", BoardAttentionOp.ReadReceipt(receipt))
        assertTrue(replay.overlay("one", board, before).attention.isEmpty())
        val newer = board.copy(attention = listOf(completed.copy(completionToken = "v2")))
        assertEquals(newer, replay.overlay("one", newer, before))
        assertEquals(board, replay.overlay("other", board, before))
    }

    @Test fun lateConfirmationRequiresTheSameScopeAndAnExactResultOrRunId() = runTest {
        val original = checkNotNull(board.readTarget(task))
        var visible = true
        val late = TaskRpc { _, _ -> visible = false; null }
        val revoked = original.send(late, sameAccountAndDevice = { visible }) { visible }
        assertEquals(board, revoked.applyTo(board))
        for (old in listOf(completed.copy(completionToken = null), completed.copy(kind = "error"))) {
            visible = true
            val legacy = original.copy(alert = old).send(late, sameAccountAndDevice = { true }) { visible }
            assertNull(legacy.alert)
            assertNull(legacy.runs)
        }
        visible = true
        val run = original.copy(alert = null).send(late, sameAccountAndDevice = { true }) { visible }
        assertEquals(listOf("a"), run.runs?.ids)
        assertEquals(listOf("b"), run.applyTo(board).unreadRuns.getValue(task.id).ids)
        val hidden = original.send(TaskRpc { _, _ -> throw AssertionError("offscreen write") }, { true }) { false }
        assertEquals(board, hidden.applyTo(board))
    }

    @Test fun scheduleErrorDoesNotHideUnconfirmedReadOrRetry() = runTest {
        val target = checkNotNull(board.readTarget(task))
        var calls = 0
        val receipt = target.send({ _, args ->
            calls++
            if (args.getString(0) != "a") throw IOException()
            null
        }) { true }
        val remaining = receipt.applyTo(board)
        assertEquals(3, calls)
        assertEquals(listOf(completed), remaining.attention)
        assertEquals(listOf("b"), remaining.unreadRuns.getValue("job").ids)
    }

    @Test fun liveCompletionRespectsVersionAndDesktopAcknowledgement() {
        fun event(token: String, unread: Boolean) = JSONObject().put("sessionId", task.id)
            .put("phase", "completed").put("completionToken", token).put("attention", unread)
        val new = board.withLiveAttention(event("v2", true))
        assertEquals("v2", new.attention.single().completionToken)
        assertSame(new, new.withLiveAttention(event("v1", false)))
        assertTrue(new.withLiveAttention(event("v2", false)).attention.isEmpty())
        assertSame(new, new.withLiveAttention(event("v2", false).put("sessionId", "other")))
    }

    @Test fun liveAttentionPreservesUnreadOnOmittedFlagKeepsSummaryAndIgnoresArchived() {
        val waitingWithSummary = board.copy(attention = listOf(Attention(task.id, "请选择方案", "needs-interaction")))
        val followUpInteraction = JSONObject().put("sessionId", task.id).put("phase", "needs-interaction")
        assertEquals("请选择方案", waitingWithSummary.withLiveAttention(followUpInteraction).attention.single().text)

        val omittedCompleted = JSONObject().put("sessionId", task.id).put("phase", "completed")
        assertSame(board, board.withLiveAttention(omittedCompleted))

        val archivedBoard = board.copy(tasks = listOf(task.copy(archived = true)), attention = emptyList())
        assertSame(archivedBoard, archivedBoard.withLiveAttention(followUpInteraction))

        val badScope = JSONObject().put("sessionId", task.id)
            .put("request", JSONObject().put("deviceId", "other-pc"))
        assertFalse(badScope.interactionScopeValid(task.id, "one"))
        val badMetaScope = JSONObject().put("sessionId", task.id)
            .put("request", JSONObject().put("metadata", JSONObject().put("deviceId", "other-pc")))
        assertFalse(badMetaScope.interactionScopeValid(task.id, "one"))
        val goodScope = JSONObject().put("sessionId", task.id)
            .put("request", JSONObject().put("metadata", JSONObject().put("deviceId", "one")))
        assertTrue(goodScope.interactionScopeValid(task.id, "one"))
    }

    @Test fun overlayPreventsStaleReadsFromUndoingLiveInteractionsOrRelightingReadItems() {
        val overlay = BoardAttentionOverlay()
        val readMac = overlay.revision("mac")
        val readWin = overlay.revision("win")

        // Live interaction arrives on mac while its read is in flight; win is untouched.
        overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null, "请确认"))
        val macBoard = board.copy(computer = Computer("mac", "Mac", "darwin", true, true, false), attention = emptyList())
        val winBoard = board.copy(computer = Computer("win", "Win", "win32", true, true, false), attention = emptyList())
        assertEquals("needs-interaction", overlay.overlay("mac", macBoard, readMac).attention.single().kind)
        assertTrue(overlay.overlay("win", winBoard, readWin).attention.isEmpty())

        // Read receipt clears completed v1 + run "a", while stale snapshot still carries v1 + runs ["a","b"].
        val readAfterInteraction = overlay.revision("mac")
        val receipt = TaskReadState(task.id, completed, UnreadRuns(listOf("a")))
        overlay.record("mac", BoardAttentionOp.ReadReceipt(receipt))
        val staleMac = macBoard.copy(
            attention = listOf(completed),
            unreadRuns = mapOf(task.id to UnreadRuns(listOf("a", "b")))
        )
        val overlaidStale = overlay.overlay("mac", staleMac, readAfterInteraction)
        assertTrue(overlaidStale.attention.isEmpty())
        assertEquals(listOf("b"), overlaidStale.unreadRuns.getValue(task.id).ids)

        // Same receipt must not clear a newer completion token v2 or a needs-interaction alert.
        val newerToken = staleMac.copy(attention = listOf(completed.copy(completionToken = "v2")))
        assertEquals("v2", overlay.overlay("mac", newerToken, readAfterInteraction).attention.single().completionToken)
        val pendingInput = staleMac.copy(attention = listOf(Attention(task.id, "请确认", "needs-interaction")))
        assertEquals("needs-interaction", overlay.overlay("mac", pendingInput, readAfterInteraction).attention.single().kind)

        // Partial prune: alert succeeded but runs read failed -> runs receipt stays protected.
        val beforePrune = overlay.revision("mac")
        overlay.pruneThrough("mac", beforePrune, pruneAlerts = true, pruneRuns = false)
        val stillStaleRuns = overlay.overlay("mac", staleMac, readAfterInteraction)
        assertEquals(listOf(completed), stillStaleRuns.attention)
        assertEquals(listOf("b"), stillStaleRuns.unreadRuns.getValue(task.id).ids)

        // Authoritative runs read clears remaining receipt.
        overlay.pruneThrough("mac", beforePrune, pruneAlerts = false, pruneRuns = true)
        val afterFullPrune = overlay.overlay("mac", staleMac.copy(attention = emptyList(), unreadRuns = emptyMap()), readAfterInteraction)
        assertTrue(afterFullPrune.attention.isEmpty() && afterFullPrune.unreadRuns.isEmpty())
    }

    @Test fun overlayMatchesReadReceiptByIdentityAndHonorsDeviceIsolationAndCap() {
        val overlay = BoardAttentionOverlay(limit = 2)
        val rMac = overlay.revision("mac")
        // Same task/kind/token matches even if display summary text differs.
        val receipt = TaskReadState(task.id, completed.copy(text = "old summary"), null)
        overlay.record("mac", BoardAttentionOp.ReadReceipt(receipt))
        assertTrue(overlay.overlay("mac", board, rMac).attention.isEmpty())

        overlay.record("win", BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null))
        overlay.record("linux", BoardAttentionOp.LivePhase(task.id, "error", true, null))
        // Cap=2 evicts oldest mac receipt; win and linux remain.
        assertEquals(listOf(completed), overlay.overlay("mac", board, rMac).attention)
        overlay.retainDevices(setOf("win"))
        assertTrue(overlay.overlay("linux", board.copy(attention = emptyList()), 0L).attention.isEmpty())
        assertEquals("needs-interaction", overlay.overlay("win", board.copy(attention = emptyList()), 0L).attention.single().kind)
        overlay.clearDevice("win")
        assertTrue(overlay.overlay("win", board.copy(attention = emptyList()), 0L).attention.isEmpty())
        overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null))
        overlay.clear()
        assertTrue(overlay.overlay("mac", board.copy(attention = emptyList()), 0L).attention.isEmpty())
    }

    @Test fun highFrequencySameTaskLivePhasesCompactWithoutEvictingOtherDevices() {
        val overlay = BoardAttentionOverlay() // default limit = 256
        val winReceipt = TaskReadState("win-job", Attention("win-job", "done", "completed", "w1"), UnreadRuns(listOf("r1")))
        overlay.record("win", BoardAttentionOp.ReadReceipt(winReceipt))
        overlay.record("win", BoardAttentionOp.LivePhase("win-wait", "needs-interaction", null, null, "请确认"))

        val winBoard = BoardSnapshot(
            Computer("win", "Win", "win32", true, true, false),
            listOf(task.copy(id = "win-job"), task.copy(id = "win-wait")),
            listOf(Attention("win-job", "done", "completed", "w1")),
            unreadRuns = mapOf("win-job" to UnreadRuns(listOf("r1")))
        )
        val macBoard = BoardSnapshot(
            Computer("mac", "Mac", "darwin", true, true, false),
            listOf(task),
            emptyList()
        )

        // 300 high-frequency events on mac for the same task must compress in place.
        repeat(300) { i ->
            when (i % 5) {
                0 -> overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "running", null, null))
                1 -> overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null, "步骤 $i"))
                2 -> overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null, null))
                3 -> overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "completed", null, "t$i"))
                else -> overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "completed", true, "v$i", "完成 $i"))
            }
        }
        // Final effective mac event is i=299 -> completed(true, "v299", "完成 299").
        val overlaidWin = overlay.overlay("win", winBoard, 0L)
        assertTrue(overlaidWin.attention.none { it.taskId == "win-job" })
        assertTrue(overlaidWin.unreadRuns.isEmpty())
        assertEquals("请确认", overlaidWin.attention.single { it.taskId == "win-wait" }.text)
        assertEquals("v299", overlay.overlay("mac", macBoard, 0L).attention.single().completionToken)
        assertEquals("完成 299", overlay.overlay("mac", macBoard, 0L).attention.single().text)

        // Repeated needs-interaction without summary preserves earlier summary.
        overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null, "保留摘要"))
        repeat(5) {
            overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null, null))
        }
        assertEquals("保留摘要", overlay.overlay("mac", macBoard, 0L).attention.single().text)

        // Omitted attention flag on completed/error is a no-op and must not erase active state.
        overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "completed", null, "v300"))
        overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "error", null, null))
        val stillWaiting = overlay.overlay("mac", macBoard, 0L).attention.single()
        assertEquals("needs-interaction", stillWaiting.kind)
        assertEquals("保留摘要", stillWaiting.text)

        // Stale ack with different token must not erase newer active completion token.
        val readRev = overlay.revision("mac")
        overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "completed", true, "v2"))
        repeat(20) {
            overlay.record("mac", BoardAttentionOp.LivePhase(task.id, "completed", false, "v1"))
        }
        assertEquals("v2", overlay.overlay("mac", macBoard.copy(attention = listOf(completed.copy(completionToken = "v1"))), readRev)
            .attention.single().completionToken)

        // Distinct tasks still respect normal FIFO capacity eviction.
        val small = BoardAttentionOverlay(limit = 2)
        small.record("mac", BoardAttentionOp.LivePhase("t1", "needs-interaction", null, null))
        small.record("mac", BoardAttentionOp.LivePhase("t2", "needs-interaction", null, null))
        small.record("mac", BoardAttentionOp.LivePhase("t3", "needs-interaction", null, null))
        val many = macBoard.copy(tasks = listOf(task.copy(id = "t1"), task.copy(id = "t2"), task.copy(id = "t3")))
        assertEquals(setOf("t2", "t3"), small.overlay("mac", many, 0L).attention.map { it.taskId }.toSet())
    }

    @Test fun compactionMatchesUncompactedSequentialReplayAcrossAllReadCuts() {
        val macBoard = BoardSnapshot(
            Computer("mac", "Mac", "darwin", true, true, false),
            listOf(task),
            emptyList()
        )
        val snapshots = listOf(
            macBoard,
            macBoard.copy(attention = listOf(Attention(task.id, "done-1", "completed", "v1"))),
            macBoard.copy(attention = listOf(Attention(task.id, "done-2", "completed", "v2"))),
            macBoard.copy(attention = listOf(Attention(task.id, "wait", "needs-interaction"))),
            macBoard.copy(attention = listOf(Attention(task.id, "err", "error")))
        )
        val sequences = listOf(
            // A newer snapshot may already have a different prompt summary.
            listOf(
                BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null, "之前的提示"),
                BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null),
                BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null)
            ),
            listOf(
                BoardAttentionOp.LivePhase(task.id, "running", null, null),
                BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null)
            ),
            // Exact repro: stale completed(v2) must NOT resurrect after running -> completed(false, v1).
            listOf(
                BoardAttentionOp.LivePhase(task.id, "running", null, null),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v1")
            ),
            // Exact repro: needs-interaction -> completed(false, v1) must match sequential replay.
            listOf(
                BoardAttentionOp.LivePhase(task.id, "needs-interaction", null, null, "请确认"),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v1")
            ),
            // Conditional acks with different tokens, repeated stale acks, and interleaved ReadReceipt.
            listOf(
                BoardAttentionOp.LivePhase(task.id, "completed", true, "v2", "完成 v2"),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v1"),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v3"),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v1"),
                BoardAttentionOp.LivePhase(task.id, "completed", null, "v4"),
                BoardAttentionOp.ReadReceipt(TaskReadState(task.id, Attention(task.id, "done-2", "completed", "v2"), null)),
                BoardAttentionOp.LivePhase(task.id, "running", null, null),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v1"),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v1")
            ),
            // Set-then-clear and repeated no-ops.
            listOf(
                BoardAttentionOp.LivePhase(task.id, "completed", true, "v1", "结果"),
                BoardAttentionOp.LivePhase(task.id, "error", null, null),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v1"),
                BoardAttentionOp.LivePhase(task.id, "completed", false, "v2"),
                BoardAttentionOp.LivePhase(task.id, "error", true, null, "失败")
            )
        )
        for (ops in sequences) {
            val overlay = BoardAttentionOverlay()
            val recorded = ops.map { op -> op to overlay.record("mac", op) }
            val cuts = listOf(0L) + recorded.map { it.second }
            for (cut in cuts) {
                for (base in snapshots) {
                    val expected = recorded.fold(base) { acc, (op, rev) ->
                        if (rev > cut) acc.applyAttentionOp(op) else acc
                    }
                    val actual = overlay.overlay("mac", base, cut)
                    assertEquals("cut=$cut base=${base.attention} ops=$ops", expected, actual)
                }
            }
        }

        // Explicit check for the repro at cut=0 over stale completed(v2).
        val repro = BoardAttentionOverlay()
        val cut0 = repro.revision("mac")
        repro.record("mac", BoardAttentionOp.LivePhase(task.id, "running", null, null))
        repro.record("mac", BoardAttentionOp.LivePhase(task.id, "completed", false, "v1"))
        val staleV2 = macBoard.copy(attention = listOf(Attention(task.id, "done-2", "completed", "v2")))
        assertTrue(repro.overlay("mac", staleV2, cut0).attention.isEmpty())
    }

    @Test fun archiveReadAllowedChecksAllLifecycleAndIsolationGuards() {
        fun allowed(
            currentOwner: String? = "u1",
            currentProtocol: Boolean = true,
            currentGeneration: Long = 3L,
            currentScope: String = "all",
            onTasksTab: Boolean = true,
            sourceWantsArchive: Boolean = true,
            hasTarget: Boolean = true,
            signingOut: Boolean = false
        ) = archiveReadAllowed(
            expectedOwner = "u1",
            currentOwner = currentOwner,
            expectedProtocol = true,
            currentProtocol = currentProtocol,
            expectedGeneration = 3L,
            currentGeneration = currentGeneration,
            expectedScope = "all",
            currentScope = currentScope,
            onTasksTab = onTasksTab,
            sourceWantsArchive = sourceWantsArchive,
            hasTarget = hasTarget,
            signingOut = signingOut
        )
        assertTrue(allowed())
        assertFalse(allowed(currentOwner = "u2"))
        assertFalse(allowed(currentOwner = null))
        assertFalse(allowed(currentProtocol = false))
        assertFalse(allowed(currentGeneration = 2L))
        assertFalse(allowed(currentScope = "device/mac"))
        assertFalse(allowed(onTasksTab = false))
        assertFalse(allowed(sourceWantsArchive = false))
        assertFalse(allowed(hasTarget = false))
        assertFalse(allowed(signingOut = true))
    }
}
