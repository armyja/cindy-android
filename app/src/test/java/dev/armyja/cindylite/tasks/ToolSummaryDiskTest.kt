package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import javax.crypto.KeyGenerator

class ToolSummaryDiskTest : LocalizedTest() {
    private val pc = Computer("computer", "Fixture", "darwin", true, true, false)
    private val key = RecentHistory.Key("account", pc.id, "session")
    private val cipherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val task = Task(key.id, "Fixture", null, "agent", "model", 10, true, "")
    private val action = "查看待办"
    private val call = ToolCall("row", "use", "ghost_call", """{"args":{"toolSummary":"查看待办"}}""")

    private fun restored(item: Task): String {
        val board = BoardSnapshot(pc, listOf(item), emptyList())
        val bytes = BoardArchive.seal(listOf(board), cipherKey, key.owner, true, 100L)
        return BoardArchive.open(bytes, cipherKey, key.owner, true, 101L).single().tasks.single().preview
    }

    @Test fun resolvedToolLabelStaysInMemoryThroughEvictionAndSnapshotReuse() {
        val previews = TaskPreviews()
        val row = Message("row", "tool_use", "", 20, tool = call)
        val resolved = previews.resolve(key, task.copy(preview = action), listOf(row))
        assertEquals(action, resolved.preview)
        assertFalse(resolved.toString().contains(action))
        assertEquals("", restored(resolved))
        assertEquals("", restored(previews.resolve(key, task)))
        previews.clear()
        assertEquals("", restored(previews.resolve(key, resolved.copy(running = false))))
        val cached = previews.resolve(key, task)
        assertEquals(action, cached.preview)
        assertEquals("", restored(cached))
        val reply = Message("reply", "assistant", "完成", 30)
        assertEquals("完成", restored(previews.resolve(key, cached, listOf(row, reply))))
    }

    @Test fun pushedSummaryAndPairedResultStayOffDisk() {
        val previews = TaskPreviews()
        previews.push(key, task, listOf(TaskChange(task.id, previewTool = call)))
        val pending = previews.resolve(key, task)
        assertEquals(action, pending.preview)
        assertEquals("", restored(pending))
        val paired = call.copy(result = ToolResult("output", "sample", createdAt = 20))
        val row = Message("row", "tool_use", "", 15, tool = paired)
        val confirmed = previews.resolve(key, pending, listOf(row))
        assertEquals(action, confirmed.preview)
        assertEquals("", restored(confirmed))
        assertEquals(action.length, row.retainedChars() - row.copy(tool = paired.copy(toolSummary = null)).retainedChars())
    }
}
