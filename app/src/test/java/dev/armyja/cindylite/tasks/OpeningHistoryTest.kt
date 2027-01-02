package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class OpeningHistoryTest : LocalizedTest() {
    private val work = HistoryWork("s", "group", "first", "last", 1L, 6_001L, false, 1, "v1",
        null, null, emptyList(), null)
    private val answer = Message("answer", "assistant", "Sample answer", 30_000L)
    private val initial = TaskApi.HistoryPage(listOf(
        Message("trigger", "user", "Example", 1L, automation = AutomationOrigin("test", "Example")),
        Message("first", "work", "", 2L, work = work), answer
    ), "before")
    private val change = TaskChange("s", historyOnly = true)
    private fun update(from: String, to: String, end: Long) = change.copy(
        workPatch = WorkPatch(from, work.copy(end = end, revision = to)))

    @Test fun firstScreenCombinesWorkPatchesWithTheAnswerAndAutomationInOneRead() = runTest {
        val pending = OpeningHistory("s")
        var reads = 0
        val page = pending.read({ true }, { error("unexpected scheduled refresh") }) {
            reads++
            assertFalse(pending.receive(change.copy(sessionId = "elsewhere")))
            assertFalse(pending.receive(TaskChange("s", text = "stream")))
            assertTrue(pending.receive(update("v1", "v2", 11_001L)))
            assertTrue(pending.receive(update("v2", "v3", 22_001L)))
            initial
        }
        assertEquals(1, reads)
        assertSame(initial.messages.first(), page.messages.first())
        assertEquals(22_001L, page.messages[1].work?.end)
        assertSame(answer, page.messages.last())
        assertEquals("before", page.before)
    }

    @Test fun invalidationDuringOpeningHasAtMostOneCatchupAndOneDelayedRefresh() = runTest {
        val pending = OpeningHistory("s")
        var reads = 0
        var later = 0
        val page = pending.read({ true }, { later++ }) {
            reads++
            repeat(30) { pending.receive(change) }
            if (reads == 1) initial else TaskApi.HistoryPage(emptyList(), null)
        }
        assertEquals(2, reads)
        assertEquals(1, later)
        assertTrue(page.messages.isEmpty())
        assertNull(page.before)
    }

    @Test fun slowCatchupKeepsTheFirstCompletePageAndDefersRecheck() = runTest {
        val pending = OpeningHistory("s")
        var reads = 0
        var later = 0
        val page = pending.read({ true }, { later++ }) {
            if (++reads == 1) pending.receive(change) else {
                delay(1_000)
                error("should be cancelled before a slow device blocks opening")
            }
            initial
        }
        assertSame(initial, page)
        assertEquals(2, reads)
        assertEquals(1, later)
    }

    @Test fun changedSourceCannotStartAnotherReadAndRevocationCannotExposeTheFirstPage() = runTest {
        val pending = OpeningHistory("s")
        var reads = 0
        pending.read({ false }, { error("left conversation") }) {
            reads++
            pending.receive(change)
            initial
        }
        assertEquals(1, reads)
        val revoked = OpeningHistory("s")
        val result = runCatching {
            revoked.read({ true }, { error("not a transient failure") }) {
                if (++reads == 3) throw LinkError("ACCESS_REVOKED")
                revoked.receive(change)
                initial
            }
        }
        assertTrue(result.exceptionOrNull() is LinkError)
    }

    @Test fun textOnlyPreviewIsNotAPageAndRequiresAuthorizationBeforeAndAfterDiskRead() = runTest {
        val text = HistoryText.decode(checkNotNull(HistoryText.encode(initial.messages, 0)), 0)
        assertEquals(listOf(answer), text)
        var allowed = true
        assertEquals(text, historyFailurePreview(SocketTimeoutException(), { allowed }) { text })
        assertTrue(historyFailurePreview(SocketTimeoutException(), { allowed }) {
            allowed = false
            text
        }.isEmpty())
        assertTrue(historyFailurePreview(SocketTimeoutException(), { allowed }) { error("wrong scope") }.isEmpty())
        for (error in listOf(LinkError("DEVICE_REVOKED"), LinkError("CHANNEL_NOT_ALLOWED"), CancellationException())) {
            assertTrue(historyFailurePreview(error, { true }) { error("prohibited") }.isEmpty())
        }
    }

    @Test fun workerFallbackIsInvisibleDuringLoadingLiveOutputAndSuccessfulEmptyReads() {
        val target = WorkerTarget.Local("s")
        val worker = WorkerMember("member", "s", "developer", "test", "idle", "Example", null,
            null, null, null, null, target)
        val failed = WorkerPreview(1L, "lead", worker, target, "Example", loading = false,
            issue = "sample", failurePreview = listOf(answer))
        assertEquals(listOf(answer), failed.visibleWorkerHistory())
        assertTrue(failed.messages.isEmpty())
        assertTrue(failed.copy(loading = true).visibleWorkerHistory().isEmpty())
        assertTrue(failed.copy(issue = null).visibleWorkerHistory().isEmpty())
        assertTrue(failed.copy(suspended = true).visibleWorkerHistory().isEmpty())
        assertTrue(failed.copy(live = "live").visibleWorkerHistory().isEmpty())
    }
}
