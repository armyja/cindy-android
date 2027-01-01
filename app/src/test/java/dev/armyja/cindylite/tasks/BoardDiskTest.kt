package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.KeyGenerator

class BoardDiskTest : LocalizedTest() {
    private fun newKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val key = newKey()
    private val now = 1_750_000_000_000L
    private val day = 86_400_000L
    private val owner = "fixture-account"
    private val pc = Computer("computer-1", "工作电脑", "darwin", true, true, true)
    private val task = Task("session-1", "整理文档", "/work", "codex", "example", now - 1, true,
        "正在\n整理", providerId = "vendor", effort = "high", needsInput = true,
        buddyId = "helper", buddyName = "小助手", avatar = "data:image/png;base64,fixture",
        pinnedAt = now - 10, inboxHandledAt = now - 9, activityAt = now - 8,
        clearedAt = now - 7, startedAt = now - 6)
    private val board = BoardSnapshot(pc, listOf(task),
        listOf(Attention("session-2", "等待确认", "needs-interaction")), inboxUnavailable = true)

    private fun seal(vararg boards: BoardSnapshot) = BoardArchive.seal(boards.toList(), key, owner, true, now)
    private fun open(bytes: ByteArray, time: Long = now) = BoardArchive.open(bytes, key, owner, true, time)

    @Test fun preservesBoardFieldsWithoutAvatarOrDevicePermissions() {
        val other = BoardSnapshot(pc.copy(id = "computer-2"), listOf(
            Task(task.id, "同编号的其他任务", null, "pi", "", now, false, "", completed = true)), emptyList())
        val result = open(seal(board, other))
        assertEquals(2, result.size)
        assertEquals(board.copy(computer = pc.copy(online = false, enabled = false, busy = false),
            tasks = listOf(task.copy(preview = "正在 整理", avatar = null))), result.first())
        assertEquals(other.tasks, result.last().tasks)
        assertEquals("computer-2", result.last().computer.id)
        // The cached session-2 alert has no task on this computer.
        assertEquals(1, result.first().pendingCount())
        assertEquals(0, result.first().copy(tasks = emptyList()).pendingCount())
        assertEquals(0, result.last().pendingCount())
    }

    @Test fun unreadRunsBelongOnlyToTheCachedTaskOnItsOwnComputer() {
        val first = UnreadRuns(listOf("newest", "older"), hasFailure = true)
        val second = UnreadRuns(listOf("another"))
        val alert = Attention(task.id, "已完成", "completed", completionToken = "manual:ephemeral")
        val cache = seal(
            board.copy(attention = listOf(alert), unreadRuns = mapOf(task.id to first, "session-2" to second)),
            board.copy(computer = pc.copy(id = "second"), unreadRuns = mapOf(task.id to second))
        )
        val restored = open(cache)
        assertEquals(mapOf(task.id to first), restored.first().unreadRuns)
        assertEquals(alert.copy(completionToken = null), restored.first().attention.single())
        assertEquals(mapOf(task.id to second), restored.last().unreadRuns)
        assertTrue(BoardArchive.open(cache, key, "other", true, now).isEmpty())
        assertTrue(BoardArchive.open(cache, key, owner, false, now).isEmpty())
        // The original v1 shape, with no optional per-task run fields, remains readable.
        assertTrue(open(seal(board)).single().unreadRuns.isEmpty())
    }

    @Test fun invalidAndOversizedRunGroupsAreOmittedWithoutLosingTasksOrSplittingFailures() {
        val malformed = listOf(emptyList(), listOf("ok", " "), listOf("dup", "dup"),
            listOf(" padded"), listOf("bad\nid"), listOf("x".repeat(257)),
            List(201) { "r-$it" }, List(100) { "文".repeat(100) + it })
        val valid = UnreadRuns(List(200) { "run-$it" }, hasFailure = true)
        val tasks = malformed.indices.map { task.copy(id = "row-$it") } + task
        val groups = malformed.indices.associate { "row-$it" to UnreadRuns(malformed[it], true) } +
            (task.id to valid)
        val result = open(seal(board.copy(tasks = tasks, unreadRuns = groups))).single()
        assertEquals(tasks.map { it.id }, result.tasks.map { it.id })
        assertEquals(mapOf(task.id to valid), result.unreadRuns)
    }

    @Test fun runBudgetIsPerComputerAndNeverCreatesRowsBeyondTheCacheWindow() {
        val tasks = List(105) { task.copy(id = "task-$it") }
        val groups = tasks.associate { row ->
            row.id to UnreadRuns(List(100) { row.id + "-" + it + "a".repeat(100) })
        }
        val first = board.copy(tasks = tasks, unreadRuns = groups)
        val second = first.copy(computer = pc.copy(id = "second"))
        val restored = open(seal(first, second))
        for (snapshot in restored) {
            assertEquals(96, snapshot.tasks.size)
            assertEquals(mapOf("task-0" to groups.getValue("task-0")), snapshot.unreadRuns)
        }
        val clipped = first.copy(unreadRuns = mapOf("task-104" to groups.getValue("task-104")))
        assertTrue(open(seal(clipped)).single().unreadRuns.isEmpty())
    }

    @Test fun expiresAtTwentyFourHoursAndRejectsFutureSnapshots() {
        val bytes = seal(board)
        assertEquals(1, open(bytes, now + day - 1).size)
        assertTrue(open(bytes, now + day).isEmpty())
        assertTrue(open(bytes, now - 1).isEmpty())
    }

    @Test fun authenticatedForExactlyOneAccountProtocolAndKey() {
        val bytes = seal(board)
        assertFalse(bytes.contentEquals(seal(board)))
        assertFalse(bytes.decodeToString().contains(owner))
        assertFalse(bytes.decodeToString().contains(task.title))
        assertTrue(BoardArchive.open(bytes, key, "other", true, now).isEmpty())
        assertTrue(BoardArchive.open(bytes, key, owner, false, now).isEmpty())
        assertTrue(BoardArchive.open(bytes, newKey(), owner, true, now).isEmpty())
        assertTrue(BoardArchive.open(bytes, key, "", true, now).isEmpty())
        val legacy = BoardArchive.seal(listOf(board), key, owner, false, now)
        assertEquals(1, BoardArchive.open(legacy, key, owner, false, now).size)
    }

    @Test fun corruptTruncatedAndExcessFilesAreCacheMisses() {
        val bytes = seal(board)
        for (index in listOf(0, bytes.size / 2, bytes.lastIndex)) {
            val changed = bytes.copyOf()
            changed[index] = (changed[index].toInt() xor 1).toByte()
            assertTrue(open(changed).isEmpty())
        }
        assertTrue(open(bytes.copyOf(bytes.size - 1)).isEmpty())
        assertTrue(open(ByteArray(0)).isEmpty())
        assertTrue(open(ByteArray(BoardArchive.MAX_BYTES + 1)).isEmpty())
    }

    @Test fun boundsPreviewAndOmitsEmbeddedImagesAndDuplicateIds() {
        val rows = listOf(task.copy(id = " "), task.copy(id = "x".repeat(600)),
            task.copy(preview = "第一行\n" + "字".repeat(5000)), task,
            task.copy(id = "image", preview = "![图片](data:image/png;base64,fixture)"))
        val cached = open(seal(board.copy(tasks = rows), board)).single().tasks
        assertEquals(listOf(task.id, "image"), cached.map { it.id })
        assertEquals(180, cached.first().preview.length)
        assertFalse(cached.first().preview.contains('\n'))
        assertEquals("", cached.last().preview)
    }

    @Test fun largeSnapshotsKeepAWindowForEachDeviceWithinTheByteBudget() {
        val rows = List(110) { task.copy(id = "row-$it", preview = "文".repeat(300),
            title = "题".repeat(180), workingDir = "/" + "path".repeat(220)) }
        val all = List(15) { board.copy(computer = pc.copy(id = "pc-$it"), tasks = rows) }
        val bytes = seal(*all.toTypedArray())
        assertTrue(bytes.size <= BoardArchive.MAX_BYTES)
        val restored = open(bytes)
        assertEquals(12, restored.size)
        assertTrue(restored.all { it.tasks.size in 1..96 && it.tasks.first().id == "row-0" })
    }
}
