package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.TaskAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class ShareFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun imageUsesRealTypeWithAnExplicitPreviewSuffixAndNoSourcePaths() {
        fun image(name: String, mime: String) = TaskAttachment(name, mime, byteArrayOf(1))
        assertEquals(ImageExport("shot.jpg", "image/jpeg"), imageExport(image("shot.jpeg", "image/jpeg"), false))
        assertEquals(ImageExport("shot-preview.webp", "image/webp"), imageExport(image("shot.png", "image/webp"), true))
        assertEquals(ImageExport("image.png", "image/png"), imageExport(image("../hidden.png", "image/png"), false))
        assertNull(imageExport(image("readme.md", "text/markdown"), false))
        assertFalse(outgoingName("a/b.pdf"))
        assertFalse(outgoingName("a\\b.pdf"))
        assertFalse(outgoingName("a\u202Etxt.apk"))
    }

    @Test fun publishesOnlyCompleteStreamsAndCleansUpOnErrorOrCancellation() = runTest {
        val dir = temp.newFolder()
        var count = 0
        for (size in listOf(1L, 3L)) {
            val result = runCatching { stageShare(dir, "note.txt", size, { it.write(byteArrayOf(1,2)) }) { count++ } }
            assertTrue(result.exceptionOrNull() is IOException)
        }
        assertTrue(runCatching {
            stageShare(dir, "note.txt", 1, { it.write(1); throw CancellationException() }) { count++ }
        }.isFailure)
        assertTrue(runCatching {
            stageShare(dir, "note.txt", 1, { it.write(1) }) { throw IOException("no chooser") }
        }.isFailure)
        assertEquals(0, count)
        assertEquals(0, dir.listFiles()!!.size)
        stageShare(dir, "private-name.apk", 2, { it.write(byteArrayOf(1,2)) }) {
            count++
            assertFalse(it.name.contains("private-name"))
            assertArrayEquals(byteArrayOf(1,2), it.readBytes())
        }
        assertEquals(1, count)
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun temporaryCopiesAreBoundedAndExpireWithoutTouchingSiblingDownloads() {
        val dir = temp.newFolder()
        val keep = temp.newFile()
        val now = 1_800_000_000_000L
        repeat(10) { n -> dir.resolve("out-$n").apply { writeText("x"); setLastModified(now - 1000L * n) } }
        assertEquals(6L, pruneShares(dir, now))
        assertEquals(6, dir.listFiles()!!.size)
        assertEquals(0L, pruneShares(dir, now + 60 * 60 * 1000L))
        assertEquals(0, dir.listFiles()!!.size)
        assertTrue(keep.exists())
    }
}
