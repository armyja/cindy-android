package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.UnreadRuns
import dev.armyja.cindylite.tasks.WorkspaceApi
import dev.armyja.cindylite.tasks.enrichBoard
import dev.armyja.cindylite.tasks.pendingCount
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class TaskBoardTest : LocalizedTest() {
    private val mac = Computer("host", "Studio Mac", "darwin", true, true, false)
    private val pc = Computer("host/team", "Office PC", "win32", true, true, false)
    private val today = LocalDate.of(2027, 1, 2)

    @Test fun taskAndRosterLabelsShareYesterdayAcrossNewYearAndIgnoreMissingTime() {
        val dates = BoardDates("zh-CN")
        val day = LocalDate.of(2027, 1, 1)
        val morning = day.atTime(9, 41).atZone(ZoneId.of("UTC"))
        assertEquals("", dates.stamp(null, day))
        assertEquals("09:41", dates.stamp(morning, day))
        assertEquals("昨天", dates.stamp(morning.minusDays(1), day))
        assertEquals("2026/12/30", dates.stamp(morning.minusDays(2), day))
        assertEquals("1月1日", dates.stamp(morning, day.plusDays(2)))
    }

    private fun daysAgo(days: Long) = today.minusDays(days).atTime(12, 0)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val task = Task("a", "整理报告", "/work/Android", "codex", "Example-5",
        daysAgo(0), false, "核对周报附件")
    private val waiting = Attention(task.id, "等待确认", "needs-interaction")

    @Test fun ringUsesBothVisibleCopiesButSkipsCollapsedOrInactiveRows() {
        val lead = BoardEntry(mac, task.copy(orcaRole = "lead", workerRunning = true, pinnedAt = 1), null)
        val idle = BoardEntry(pc, task, null)
        val groups = boardSections(listOf(lead, idle), today).groups
        val pinned = 1 shl Group.PINNED.ordinal
        val active = 1 shl Group.RUNNING.ordinal
        assertEquals(setOf(lead.rowKey(Group.PINNED), lead.rowKey(Group.RUNNING)), runningRowKeys(groups, 0))
        assertEquals(setOf(lead.rowKey(Group.RUNNING)), runningRowKeys(groups, pinned))
        assertEquals(setOf(lead.rowKey(Group.PINNED)), runningRowKeys(groups, active))
        assertTrue(runningRowKeys(groups, active or pinned).isEmpty())
        assertTrue(runningRowKeys(boardSections(listOf(idle), today).groups, 0).isEmpty())
    }

    @Test fun ringSpeedFollowsTimeWithoutReplayingSkippedFrames() {
        assertEquals(0f, ringDegrees(0L), 0.01f)
        assertEquals(90f, ringDegrees(600_000_000L), 0.01f)
        assertEquals(180f, ringDegrees(1_200_000_000L), 0.01f)
        assertEquals(90f, ringDegrees(2_400_000_000L * 90_000 + 600_000_000L), 0.01f)
    }

    private fun BoardEntry.accepts(
        query: String = "", project: String? = null, status: Group? = null, period: Period? = null
    ) = matches(query, project, status, period, today)

    @Test fun sameTaskAndRunIdsOnTwoHostsRegroupOnlyAfterEachHostsLastUnreadSignalClears() = runBlocking {
        suspend fun snapshot(host: Computer, attention: Boolean, read: Boolean): BoardSnapshot {
            val api = WorkspaceApi { channel, _ ->
                when (channel) {
                    "maker:remote-resources:list" -> JSONObject("""{"collectionId":"teammates","items":[]}""")
                    "maker:list-active" -> JSONArray().put(JSONObject().put("sessionId", task.id)
                        .put("activityPhase", "completed").put("activityAttention", attention)
                        .put("activityCompletionToken", "turn:3"))
                    "maker:schedule:list-sidebar-index-runs" -> {
                        val run = JSONObject().put("runId", "run").put("scheduleId", "daily")
                            .put("sessionId", task.id).put("status", "success")
                        if (read) run.put("readAt", 42)
                        JSONObject().put("runs", JSONArray().put(run).put(run))
                    }
                    else -> fail("unexpected request $channel")
                }
            }
            val item = if (host == mac) task.copy(inboxHandledAt = 30, activityAt = 20) else task
            return api.enrichBoard(host, listOf(item, item), emptyList()) {}
        }
        val local = snapshot(mac, attention = true, read = false)
        val remote = snapshot(pc, attention = false, read = false)
        val initial = boardEntries(listOf(local, remote, local))
        val action = boardSections(initial, today, status = Group.ACTION)
        assertEquals(2, action.count)
        assertEquals(action.count, local.pendingCount() + remote.pendingCount())
        assertTrue(action.groups.getValue(Group.ACTION).all { it.unread && it.runs?.ids == listOf("run") })
        assertEquals("turn:3", initial.single { it.computer == mac }.alert?.completionToken)
        assertEquals(1, snapshot(mac, attention = false, read = false).pendingCount())

        val localRead = snapshot(mac, attention = false, read = true)
        val next = boardSections(boardEntries(listOf(localRead, remote)), today)
        assertEquals(0, localRead.pendingCount())
        assertEquals(mac, next.groups.getValue(Group.DONE).single().computer)
        assertEquals(pc, next.groups.getValue(Group.ACTION).single().computer)
        val bothRead = boardEntries(listOf(localRead, snapshot(pc, attention = false, read = true)))
        assertEquals(setOf(Group.DONE, Group.RECENT), boardSections(bothRead, today).groups.keys)
        assertTrue(bothRead.none { it.unread })
    }

    @Test fun approvalAndFailureIndicatorsOutrankUnreadDotsEvenWithOverlappingResults() {
        val rows = listOf(task, task.copy(id = "failed"), task.copy(id = "failed-run"),
            task.copy(id = "input", needsInput = true), task.copy(id = "running", running = true))
        val runs = rows.associate { it.id to UnreadRuns(listOf("daily-${it.id}"), hasFailure = it.id == "failed-run") }
        val board = BoardSnapshot(mac, rows, listOf(waiting, Attention("failed", "", "error"),
            Attention("failed-run", "", "completed"), Attention("input", "", "completed")), unreadRuns = runs)
        val entries = boardEntries(listOf(board))
        val groups = boardSections(entries, today).groups
        assertEquals(4, board.pendingCount())
        assertEquals(setOf("a", "failed", "failed-run", "input"), groups.getValue(Group.ACTION).map { it.id }.toSet())
        assertTrue(entries.none { it.unread })
        assertEquals(setOf("failed", "failed-run"), entries.filter { it.error }.map { it.id }.toSet())
        assertEquals("running", groups.getValue(Group.RUNNING).single().id)
    }

    @Test fun attentionRemainsFirstEvenWhenTheTaskIsAlsoPinnedRunningOrMarkedDone() {
        val tasks = listOf(
            task.copy(running = true, pinnedAt = 1),
            task.copy(id = "pin", pinnedAt = 99),
            task.copy(id = "error", inboxHandledAt = 20, activityAt = 10),
            task.copy(id = "input", needsInput = true, running = true)
        )
        val board = BoardSnapshot(mac, tasks, listOf(waiting, Attention("error", "执行出错", "error")))
        val entries = boardEntries(listOf(board))
        val (count, bySection) = boardSections(entries, today)
        assertEquals(tasks.size, count)
        assertEquals(listOf(Group.ACTION, Group.PINNED, Group.RUNNING), Group.entries.filter { it in bySection })
        assertEquals(setOf("a", "input", "error"), bySection.getValue(Group.ACTION).map { it.id }.toSet())
        assertEquals(board.pendingCount(), bySection.getValue(Group.ACTION).size)
        assertEquals(listOf("pin", "a"), bySection.getValue(Group.PINNED).map { it.id })
        assertEquals(listOf("a", "input"), bySection.getValue(Group.RUNNING).map { it.id })
        val pinnedAlert = entries.single { it.id == "a" }
        assertTrue(pinnedAlert.accepts(status = Group.PINNED))
        assertTrue(pinnedAlert.accepts(status = Group.ACTION))
        assertTrue(pinnedAlert.accepts(status = Group.RUNNING))
        for (section in listOf(Group.PINNED, Group.RUNNING, Group.ACTION)) {
            val filtered = boardSections(entries, today, status = section)
            assertEquals(setOf(section), filtered.groups.keys)
            assertEquals(bySection.getValue(section), filtered.groups[section])
            assertEquals(bySection.getValue(section).size, filtered.count)
        }
        assertEquals(tasks.size, entries.size)
    }

    @Test fun runningPinHasIndependentSwipeKeysAndKeepsEachSurvivingRowStable() {
        val active = task.copy(running = true, pinnedAt = 12)
        fun show(item: Task): BoardSections {
            val board = BoardSnapshot(mac, listOf(item, item), emptyList())
            return boardSections(boardEntries(listOf(board)), today)
        }
        val (count, groups) = show(active)
        assertEquals(1, count)
        assertEquals(setOf(Group.PINNED, Group.RUNNING), groups.keys)
        val pinned = groups.getValue(Group.PINNED).single()
        val running = groups.getValue(Group.RUNNING).single()
        assertSame(pinned, running)
        assertNotEquals(pinned.rowKey(Group.PINNED), running.rowKey(Group.RUNNING))

        val unpinned = show(active.copy(pinnedAt = null, title = "Revised")).groups
        assertEquals(setOf(Group.RUNNING), unpinned.keys)
        assertEquals(running.rowKey(Group.RUNNING), unpinned.getValue(Group.RUNNING).single().rowKey(Group.RUNNING))
        val stopped = show(active.copy(running = false)).groups
        assertEquals(setOf(Group.PINNED), stopped.keys)
        assertEquals(pinned.rowKey(Group.PINNED), stopped.getValue(Group.PINNED).single().rowKey(Group.PINNED))
    }

    @Test fun allDevicesAndSearchCountTasksOnceAndKeepRowKeysUniqueAcrossSections() {
        val active = task.copy(running = true, pinnedAt = 9)
        val local = BoardSnapshot(mac, listOf(active, active.copy(id = "team/b")), emptyList())
        val remote = BoardSnapshot(pc, listOf(active, active.copy(id = "b")), emptyList())
        val entries = boardEntries(listOf(local, remote, remote))
        val (count, groups) = boardSections(entries, today)
        assertEquals(4, count)
        assertEquals(4, groups.getValue(Group.PINNED).size)
        assertEquals(4, groups.getValue(Group.RUNNING).size)
        val keys = groups.flatMap { (section, rows) -> rows.map { it.rowKey(section) } }
        assertEquals(8, keys.toSet().size)

        val hit = BoardSearchHit(pc, active, "Earlier message", "message-1")
        val extra = BoardSearchHit(mac, active.copy(id = "outside"), "Earlier message", "message-2")
        val matches = boardSearchRows(entries, "message", listOf(hit, hit, extra), listOf(mac, pc), BoardSource.LIVE)
        val search = boardSections(matches, today, project = task.workingDir, period = Period.TODAY)
        assertEquals(2, search.count)
        for (section in listOf(Group.PINNED, Group.RUNNING)) {
            val results = search.groups.getValue(section)
            assertEquals(listOf("message-1", "message-2"), results.map { it.hit?.clientId })
            assertEquals(listOf(true, false), results.map { it.listed })
            assertEquals(2, boardSections(matches, today, status = section).count)
        }
        assertEquals(0, boardSections(matches, today, period = Period.YESTERDAY).count)
        assertTrue(boardSections(matches, today, project = "/else").groups.isEmpty())
    }

    @Test fun deduplicatesPerDeviceWithoutJoiningAlertsAcrossDevicesOrInventingTasks() {
        val first = BoardSnapshot(mac, listOf(task, task, task.copy(id = "team/b")),
            listOf(waiting, waiting, Attention("b", "仅另一台有此任务", "error")))
        val second = BoardSnapshot(pc, listOf(task, task.copy(id = "b")),
            listOf(Attention("orphan", "没有任务", "needs-interaction")))
        val entries = boardEntries(listOf(first, second))
        assertEquals(4, entries.size)
        // host/team + b and host + team/b would collide if separated only by a slash.
        assertEquals(4, entries.map { it.key }.distinct().size)
        assertEquals(2, entries.count { it.id == task.id })
        assertEquals(mac, entries.single { it.group == Group.ACTION }.computer)
        assertTrue(entries.filter { it.computer == pc }.all { it.alert == null })
        assertTrue(boardEntries(listOf(first.copy(tasks = emptyList()))).isEmpty())
    }

    @Test fun pinnedTasksKeepTheirUnderlyingStatusForFiltersAndOrderByPinTime() {
        val board = BoardSnapshot(mac, listOf(
            task.copy(id = "done", pinnedAt = 5, inboxHandledAt = 20, activityAt = 20),
            task.copy(id = "active", pinnedAt = 10, running = true, updatedAt = daysAgo(6)),
            task.copy(id = "old", updatedAt = daysAgo(4), inboxHandledAt = 20, activityAt = 21),
            task.copy(id = "finished", completed = true)
        ), listOf(Attention("finished", "执行完成", "completed")))
        val entries = boardEntries(listOf(board))
        assertEquals(listOf("active", "done"), entries.filter { it.section == Group.PINNED }.map { it.id })
        fun ids(group: Group) = entries.filter { it.accepts(status = group) }.map { it.id }
        assertEquals(listOf("active", "done"), ids(Group.PINNED))
        assertEquals(listOf("active"), ids(Group.RUNNING))
        assertEquals(listOf("done"), ids(Group.DONE))
        assertEquals(listOf("old"), ids(Group.RECENT))
        assertEquals(listOf("finished"), ids(Group.ACTION))
        assertTrue(entries.single { it.id == "finished" }.unread)
    }

    @Test fun leadWorkerActivityIsListOnlyRunningAndKeepsPinnedErrorRowsAndCountsOnce() {
        val lead = task.copy(id = "lead", title = "Lead", orcaRole = "lead", running = false,
            workerRunning = true, pinnedAt = 7, startedAt = null)
        val ordinary = task.copy(id = "ordinary", title = "Ordinary", running = true)
        val idle = task.copy(id = "idle", title = "Static", running = false)
        val waitingLead = task.copy(id = "waiting", title = "Waiting", orcaRole = "lead",
            running = false, workerRunning = true, needsInput = true, pinnedAt = 8)
        val board = BoardSnapshot(mac, listOf(lead, ordinary, idle, waitingLead),
            listOf(Attention("waiting", "执行出错", "error")))
        val entries = boardEntries(listOf(board))

        assertTrue(taskListRunning(lead))
        assertTrue(taskListRunning(ordinary))
        assertTrue(taskListRunning(waitingLead))
        assertFalse(taskListRunning(idle))
        assertFalse(taskListRunning(lead.copy(archived = true)))
        assertFalse(taskListRunning(lead.copy(orcaRole = "worker")))
        // The list predicate never mutates the Lead's own running fields.
        assertFalse(lead.running)
        assertNull(lead.startedAt)

        val (count, groups) = boardSections(entries, today)
        assertEquals(4, count)
        assertEquals(listOf("waiting", "lead"), groups.getValue(Group.PINNED).map { it.id })
        assertEquals(setOf("waiting", "lead", "ordinary"), groups.getValue(Group.RUNNING).map { it.id }.toSet())
        assertEquals(listOf("waiting"), groups.getValue(Group.ACTION).map { it.id })
        assertEquals(listOf("idle"), groups.getValue(Group.RECENT).map { it.id })
        // The same pinned Lead appears in both sections with one count and its list-only active state.
        val pinned = groups.getValue(Group.PINNED).single { it.id == "lead" }
        val running = groups.getValue(Group.RUNNING).single { it.id == "lead" }
        assertSame(pinned, running)
        assertTrue(pinned.active)
        assertTrue(pinned.rowKey(Group.PINNED) != running.rowKey(Group.RUNNING))
        assertEquals(3, boardSections(entries, today, status = Group.RUNNING).count)
        assertEquals(2, boardSections(entries, today, status = Group.PINNED).count)
        assertEquals(1, boardSections(entries, today, status = Group.ACTION).count)
        assertTrue(entries.single { it.id == "waiting" }.accepts(status = Group.ACTION))
        assertTrue(entries.single { it.id == "waiting" }.accepts(status = Group.RUNNING))
    }

    @Test fun searchMatchesVisibleTaskMetadataAndCombinesWithExactProjectAndStatus() {
        val row = BoardEntry(mac, task, waiting)
        for (query in listOf("STUDIO", "报告", "android", "附件", "CODEX", "example-5")) {
            assertTrue(query, row.accepts(query, "/work/Android", Group.ACTION, Period.TODAY))
        }
        assertFalse(row.accepts("不匹配"))
        assertFalse(row.accepts("报告", project = "/else/Android"))
        assertFalse(row.accepts("报告", status = Group.DONE))
        assertFalse(row.accepts("报告", period = Period.YESTERDAY))
        assertFalse(row.accepts(project = ""))
        val dialogue = BoardEntry(mac, task.copy(workingDir = null), null)
        assertTrue(dialogue.accepts(project = ""))
        assertFalse(dialogue.accepts(project = "/work/Android"))
    }

    @Test fun dateFiltersUseLocalCalendarBoundariesAndRejectUnknownTimes() {
        val sample = listOf(-1L, 0L, 1L, 6L, 7L)
        fun matching(period: Period) = sample.filter { days ->
            BoardEntry(mac, task.copy(updatedAt = daysAgo(days)), null).accepts(period = period)
        }
        assertEquals(listOf(0L), matching(Period.TODAY))
        assertEquals(listOf(1L), matching(Period.YESTERDAY))
        assertEquals(listOf(0L, 1L, 6L), matching(Period.WEEK))
        val undated = BoardEntry(mac, task.copy(updatedAt = 0), null)
        assertTrue(undated.accepts())
        assertTrue(Period.entries.none { undated.accepts(period = it) })
    }
}
