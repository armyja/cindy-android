package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RecentHistoryTest : LocalizedTest() {
    private val lead = RecentHistory.Key("owner", "host", "lead")
    private val local = WorkerMember("member", "session", "developer", "test", "idle", "sample", null,
        null, null, null, null, WorkerTarget.Local("session"))
    private val key = checkNotNull(lead.forWorker(local))
    private val row = Message("message", "assistant", "sample text", 100)
    private val open = WorkerPreview(12L, "lead", local, local.target, "Task", messages = listOf(row))

    @Test fun partialHistoryAndLiveDeltasShowOneBubbleWithoutLosingTheCommittedPrefix() {
        val preview = open.copy(liveId = row.id, live = row.text + " more")
        assertEquals(emptyList<Message>(), preview.visibleWorkerHistory())
        assertEquals(row.text, preview.persistedPrefix(row.id))
        assertNull(preview.persistedPrefix("unrelated"))
        assertEquals(listOf(row), preview.copy(live = "").visibleWorkerHistory())
        assertEquals(listOf(row), preview.copy(liveId = null).visibleWorkerHistory())
        assertEquals(emptyList<Message>(), preview.copy(liveId = "cc",
            messages = listOf(row.copy(clientId = "cc"))).visibleWorkerHistory())
        val other = row.copy(role = "lead")
        assertEquals(listOf(other), preview.copy(messages = listOf(other)).visibleWorkerHistory())
    }

    @Test fun previewSurvivesReturnButCannotCrossWorkersHostsOrLeadTasks() {
        val memory = RecentHistory()
        memory.put(lead, listOf(row.copy(id = "parent")), null)
        memory.put(key, listOf(row, row.copy(id = "pending/new")), "cursor", 9)
        assertEquals(listOf(row), memory.get(key)?.rows)
        assertEquals("parent", memory.get(lead)?.rows?.single()?.id)
        assertNull(memory.get(key, 10))
        for (different in listOf(key.copy(owner = "owner2"), key.copy(source = "host2"),
            key.copy(id = "new-lead"), lead.forWorker(local.copy(id = "another"))!!,
            lead.forWorker(local.copy(target = WorkerTarget.Remote("peer", "another")))!!)) {
            assertNull(memory.get(different))
        }
        assertNull(lead.forWorker(local.copy(target = WorkerTarget.Unavailable(R.string.worker_missing))))
        assertNull(lead.forWorker(local.copy(target = WorkerTarget.Local("wrong"))))
        memory.remove(lead)
        assertNull(memory.get(key))
        assertNull(memory.get(lead))
    }

    @Test fun sharedLruAndPagingKeepOnlyBoundedHistoryWithOriginalCursor() {
        val memory = RecentHistory()
        memory.put(key, listOf(row), "raw-id")
        memory.put(key, List(360) { row.copy(id = "old$it") } + row, "older", paging = true)
        assertEquals("raw-id", memory.get(key)?.cursor)
        val newest = row.copy(text = "refreshed")
        memory.put(key, List(360) { row.copy(id = "old$it") } + newest, "older",
            latest = TaskApi.HistoryPage(listOf(newest), "new-id"))
        assertEquals(RecentHistory.Window(listOf(newest), "new-id"), memory.get(key))
        repeat(12) { memory.put(lead.copy(id = it.toString()), listOf(row), null) }
        assertNull(memory.get(key))
        assertNotNull(memory.get(lead.copy(id = "11")))
    }

    @Test fun quietRefreshKeepsEarlierPagesButHonorsEmptyAndFinalPages() {
        val old = row.copy(id = "old", createdAt = 12)
        val extended = open.copy(messages = listOf(old, row), cursor = "cursor")
        val fresh = row.copy(text = "updated")
        val page = TaskApi.HistoryPage(listOf(fresh), "before")
        assertEquals(RecentHistory.Window(listOf(old, fresh), "cursor"),
            extended.mergeWorkerPage(page, null, 0))
        assertEquals(listOf(fresh), extended.mergeWorkerPage(page, null, 50).rows)
        assertTrue(extended.mergeWorkerPage(TaskApi.HistoryPage(emptyList(), null), null, 0).rows.isEmpty())
        assertNull(extended.mergeWorkerPage(page.copy(before = null), "cursor", 0).cursor)
        assertNull(extended.mergeWorkerPage(page.copy(before = "cursor"), "cursor", 0).cursor)
        val overlapOnly = extended.mergeWorkerPage(page.copy(before = "older"), "cursor", 0)
        assertEquals("older", overlapOnly.cursor)
        assertSame(extended.messages, overlapOnly.rows)
    }

    @Test fun missingOrRevokedMembersLoseTheirSnapshotButTemporaryTimeoutsCanRetry() = runTest {
        assertTrue(WorkerIssue(R.string.worker_missing).invalidatesWorkerHistory())
        assertTrue(WorkerIssue(R.string.worker_changed).invalidatesWorkerHistory())
        assertFalse(WorkerIssue(R.string.worker_load_error).invalidatesWorkerHistory())
        val revoked = LinkError("ACCESS_REVOKED")
        val api = WorkerApi(TaskRpc { _, _ -> throw revoked })
        val failure = runCatching { api.members("lead") }.exceptionOrNull()
        assertSame(revoked, failure)
        assertTrue(revoked.invalidatesWorkerHistory())
    }

    @Test fun historyCannotEraseNewerLiveOutputOrConfirmItByUnrelatedText() {
        val preview = open.copy(live = row.text, liveId = "reply")
        assertEquals(row.text, preview.unconfirmedText(listOf(row)))
        assertEquals(row.text, preview.unconfirmedText(listOf(row.copy(id = "reply", text = "short"))))
        assertEquals("", preview.unconfirmedText(listOf(row.copy(id = "reply"))))
    }
}
