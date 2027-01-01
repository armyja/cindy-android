package dev.armyja.cindylite.tasks

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryDiskTest {
    @get:Rule val temp = TemporaryFolder()
    private val secret = KeyGenerator.getInstance("AES").generateKey()
    private val task = RecentHistory.Key("account", "desktop", "task")
    private val binding = WorkerBinding("sample", "proxy", "execution", "worker")
    private val worker = task.copy(worker = binding)
    private val row = Message("test", "assistant", "synthetic private text", 110)
    private fun TestScope.disk(dir: File) = HistoryDisk(this, StandardTestDispatcher(testScheduler), {}) {
        EncryptedCacheFiles(dir, { secret }, expiry = HISTORY_AGE_MS)
    }

    @Test fun ciphertextSurvivesRestartAndIsBoundToEveryIdentityField() = runTest {
        val dir = temp.newFolder()
        val first = disk(dir)
        first.ticket(worker, true)!!.save(listOf(row), 90)?.join()
        val file = dir.listFiles()!!.single()
        assertFalse(file.readBytes().decodeToString().contains(row.text))
        assertFalse(file.name.contains("desktop"))
        val disk = disk(dir)
        assertEquals(listOf(row), disk.ticket(worker, true)!!.restore(90))
        assertTrue(disk.ticket(worker, true)!!.restore(100).isEmpty())
        assertTrue(disk.ticket(worker, false)!!.restore(90).isEmpty())
        val others = listOf(task, worker.copy(owner = "other"), worker.copy(source = "other"),
            worker.copy(id = "other"), worker.copy(worker = binding.copy(member = "other")),
            worker.copy(worker = binding.copy(session = "other")), worker.copy(worker = binding.copy(host = "other")),
            worker.copy(worker = binding.copy(executionSession = "other")))
        for (key in others) assertTrue(disk.ticket(key, true)!!.restore(90).isEmpty())
        assertNull(disk.ticket(task.copy(owner = ""), true))
        assertNull(disk.ticket(task.copy(id = ""), true))
        assertNull(disk.ticket(task.copy(source = ""), true))
        assertTrue(file.setLastModified(System.currentTimeMillis() - HISTORY_AGE_MS - 1000))
        assertTrue(disk.ticket(worker, true)!!.restore(90).isEmpty())
        assertEquals(0L, disk.size())
    }

    @Test fun onlyCommittedTextCanBeRestoredAndActionsStayDisabled() {
        val messages = listOf(
            row.copy(clientId = "do-not-retain", canEdit = true, canFork = true, orcaSenderSessionId = "omit"),
            row.copy(id = "pending/item"), row.copy(id = "prior", createdAt = 70),
            row.copy(id = "code", text = "~~~cindy-ui"),
            row.copy(id = "tool", tool = ToolCall("tool", null, "cmd", "do-not-retain")),
            row.copy(id = "attachment", imageIds = listOf("do-not-retain")),
            row.copy(id = "blob", text = "data:image/png;base64,do-not-retain"),
            row.copy(id = "file", deliveredFiles = listOf(DeliveredFile("do-not-retain", "local", 2))),
            row.copy(id = "picture", taskImages = listOf("do-not-retain")),
            row.copy(id = "system", role = "system"),
            row.copy(id = "too-big", text = "x".repeat(40_000))
        )
        val bytes = HistoryText.encode(messages, 70)!!
        assertFalse(bytes.decodeToString().contains("do-not-retain"))
        assertEquals(listOf(row), HistoryText.decode(bytes, 70))
        assertNull(HistoryText.encode(messages.drop(1), 70))
        assertTrue(HistoryText.decode("{}".toByteArray(), 0).isEmpty())
        val large = List(90) { row.copy(id = it.toString()) }
        val restored = HistoryText.decode(HistoryText.encode(large, 0)!!, 0)
        assertEquals(large.takeLast(48), restored)
    }

    @Test fun clearCancelsDelayedWritesAndInvalidatesOldTickets() = runTest {
        val dir = temp.newFolder()
        val disk = disk(dir)
        val ticket = disk.ticket(worker, true)!!
        ticket.save(listOf(row), 0)
        disk.remove().join()
        advanceUntilIdle()
        assertFalse(ticket.valid())
        assertNull(ticket.save(listOf(row), 0))
        assertTrue(ticket.restore(0).isEmpty())
        assertEquals(0L, disk.size())
        val next = disk.ticket(worker, true)!!
        next.save(listOf(row), 0)?.join()
        assertEquals(listOf(row), next.restore(0))
        next.save(emptyList(), 0)?.join()
        assertTrue(next.restore(0).isEmpty())
    }

    @Test fun invalidatingOneWorkerPreservesLeadAndDeletingLeadRemovesAllChildren() = runTest {
        val disk = disk(temp.newFolder())
        disk.ticket(task, true)!!.save(listOf(row), 0)?.join()
        disk.ticket(worker, true)!!.save(listOf(row), 0)?.join()
        disk.remove(worker).join()
        assertTrue(disk.ticket(worker, true)!!.restore(0).isEmpty())
        assertEquals(listOf(row), disk.ticket(task, true)!!.restore(0))
        disk.ticket(worker, true)!!.save(listOf(row), 0)?.join()
        disk.remove(task).join()
        assertEquals(0L, disk.size())
    }

    @Test fun mostRecentWinsAndRepeatedReadsDoNotRewriteTheFile() = runTest {
        val dir = temp.newFolder()
        val disk = disk(dir)
        val ticket = disk.ticket(task, true)!!
        ticket.save(listOf(row.copy(text = "old")), 0)
        ticket.save(listOf(row), 0)?.join()
        val file = dir.listFiles()!!.single()
        val first = file.readBytes()
        assertEquals(listOf(row), ticket.restore(0))
        ticket.save(listOf(row), 0)?.join()
        assertArrayEquals(first, file.readBytes())
        file.writeBytes(first.also { it[it.lastIndex] = (it.last() + 1).toByte() })
        assertTrue(ticket.restore(0).isEmpty())
        assertFalse(file.exists())
        ticket.save(listOf(row), 0)?.join()
        assertEquals(listOf(row), ticket.restore(0))
    }
}
