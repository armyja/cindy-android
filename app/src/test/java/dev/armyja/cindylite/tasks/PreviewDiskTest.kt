package dev.armyja.cindylite.tasks

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator

class PreviewDiskTest {
    @get:Rule val temp = TemporaryFolder()
    private val secret = KeyGenerator.getInstance("AES").generateKey()
    private val room = RecentHistory.Key("first-account", "cloud", "group/team")
    private val now = 1_800_000_000_000L
    private val content = "synthetic-private-image".toByteArray()

    @Test fun restartRequiresSameAccountSourceRoomAndAttachment() {
        val dir = temp.newFolder()
        EncryptedCacheFiles(dir, { secret }).write(room, "attachment-77", content, now)
        val disk = EncryptedCacheFiles(dir, { secret })
        assertArrayEquals(content, disk.read(room, "attachment-77", now + 1000))
        val file = dir.listFiles()!!.single()
        assertFalse(file.name.contains("team") || file.name.contains("attachment"))
        assertFalse(file.readBytes().decodeToString().contains("synthetic-private-image"))
        assertNull(disk.read(room.copy(owner = "second-account"), "attachment-77", now))
        assertNull(disk.read(room.copy(source = "pc"), "attachment-77", now))
        assertNull(disk.read(room.copy(id = "buddy/team"), "attachment-77", now))
        assertNull(disk.read(room, "attachment-78", now))
        assertNull(disk.read(room, "attachment-77", now + 7L * 24 * 60 * 60 * 1000))
        assertEquals(0L, disk.size())
    }

    @Test fun renamedOrCorruptEntriesAreEvictedAndNoPlaintextFallbackIsWritten() {
        val dir = temp.newFolder()
        val disk = EncryptedCacheFiles(dir, { secret })
        disk.write(room, "one", content, now)
        val first = dir.listFiles()!!.single()
        disk.write(room, "two", content, now)
        val second = dir.listFiles()!!.single { it != first }
        first.copyTo(second, overwrite = true)
        second.setLastModified(now)
        assertNull(disk.read(room, "two", now))
        assertFalse(second.exists())
        first.writeBytes(byteArrayOf(1))
        first.setLastModified(now)
        assertNull(disk.read(room, "one", now))
        assertFalse(first.exists())
        assertTrue(runCatching { EncryptedCacheFiles(dir, { error("no key") }).write(room, "three", content, now) }.isFailure)
        assertEquals(0L, disk.size())
    }

    @Test fun boundedByBothBytesAndCountAndSelectiveRemovalLeavesOtherDataAlone() {
        val dir = temp.newFolder()
        val neighbor = temp.newFile()
        val disk = EncryptedCacheFiles(dir, { secret }, maxBytes = 110, maxFiles = 2)
        for (n in 1..3) disk.write(room, "img$n", content, now + n * 1000)
        assertNull(disk.read(room, "img1", now + 5000))
        assertEquals(2, dir.listFiles()!!.size)
        disk.write(room, "large", ByteArray(60), now + 6000)
        assertEquals(1, dir.listFiles()!!.size)
        assertTrue(disk.size() <= 110)
        disk.remove(room)
        val pc = room.copy(source = "pc")
        disk.write(room, "one", content, now)
        disk.write(pc, "two", content, now)
        disk.revoke(room.owner, listOf("pc"))
        assertNull(disk.read(pc, "two", now))
        assertArrayEquals(content, disk.read(room, "one", now))
        disk.remove(null)
        assertEquals(0L, disk.size())
        assertTrue(neighbor.exists())
    }

    @Test fun backgroundReleasesDownloadsWhileKeepingLocallySentImagesWithinBudget() {
        val memory = PreviewImages(maxBytes = content.size * 2)
        val file = TaskAttachment("photo.png", "image/png", content)
        memory.put(room, "sent/local", listOf(file))
        memory.put(room, "remote", listOf(file))
        memory.trimDownloads()
        assertSame(file, memory[room, "sent/local"].single())
        assertTrue(memory[room, "remote"].isEmpty())
        memory.clear()
        assertTrue(memory[room, "sent/local"].isEmpty())
    }
}
