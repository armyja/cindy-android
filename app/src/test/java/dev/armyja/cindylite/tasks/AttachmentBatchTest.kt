package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentBatchTest {

    private fun file(name: String, size: Int, mime: String = "image/jpeg") =
        TaskAttachment(name, mime, ByteArray(size) { 1 })

    @Test fun pickCountClampsToZeroThroughMaxCount() {
        assertEquals(0, attachmentPickCount(-2))
        assertEquals(0, attachmentPickCount(0))
        assertEquals(1, attachmentPickCount(1))
        assertEquals(2, attachmentPickCount(2))
        assertEquals(3, attachmentPickCount(3))
        assertEquals(4, attachmentPickCount(4))
        assertEquals(4, attachmentPickCount(9))
    }

    @Test fun collectsInOrderDeduplicatesTruncatesToSlotsAndRespectsByteBudget() = runBlocking {
        val seen = mutableListOf<String>()
        val batch = collectAttachmentBatch(
            keys = listOf("a", "b", "a", "c", "d"),
            remainingSlots = 2,
            remainingBytes = 5_000,
            tooManyMessage = "too-many",
            oversizeMessage = { "max-$it" },
            readFailedMessage = "read-fail"
        ) { key, limit ->
            seen.add("$key:$limit")
            file("$key.jpg", 2_000)
        }
        assertEquals(listOf("a:5000", "b:3000"), seen)
        assertEquals(listOf("a.jpg", "b.jpg"), batch.accepted.map { it.name })
        assertEquals("too-many", batch.error)

        // Cancel returns empty with no error and zero reads.
        var reads = 0
        val empty = collectAttachmentBatch(
            keys = emptyList<String>(),
            remainingSlots = 4,
            remainingBytes = 10_000,
            tooManyMessage = "too-many",
            oversizeMessage = { "max-$it" },
            readFailedMessage = "read-fail"
        ) { key, _ -> reads++; file("$key.jpg", 10) }
        assertEquals(0, reads)
        assertTrue(empty.accepted.isEmpty())
        assertNull(empty.error)
    }

    @Test fun keepsValidFilesWhenAnotherItemFailsOrExceedsBudgetAndRethrowsCancellation() = runBlocking {
        val batch = collectAttachmentBatch(
            keys = listOf("bad", "big", "ok", "io"),
            remainingSlots = 4,
            remainingBytes = 3_000,
            tooManyMessage = "too-many",
            oversizeMessage = { "max-$it" },
            readFailedMessage = "read-fail"
        ) { key, limit ->
            when (key) {
                "bad" -> throw InvalidAttachment("bad-mime")
                "big" -> file("big.jpg", limit + 1)
                "ok" -> file("ok.jpg", 1_500)
                else -> throw IllegalStateException("boom")
            }
        }
        assertEquals(listOf("ok.jpg"), batch.accepted.map { it.name })
        assertEquals("bad-mime\nmax-3000\nread-fail", batch.error)

        val cancelled = runCatching {
            collectAttachmentBatch(
                keys = listOf("a", "b"),
                remainingSlots = 4,
                remainingBytes = 4_000,
                tooManyMessage = "too-many",
                oversizeMessage = { "max-$it" },
                readFailedMessage = "read-fail"
            ) { key, _ ->
                if (key == "b") throw CancellationException("stop")
                file("$key.jpg", 100)
            }
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
    }

    @Test fun fitAttachmentBatchEnforcesExistingQuotaOrderAndKeepsSmallerValidItems() {
        val existing = listOf(file("e1.jpg", 4 * 1024 * 1024), file("e2.jpg", 2 * 1024 * 1024))
        val incoming = listOf(
            file("too-big.jpg", 3 * 1024 * 1024),
            file("fits-1.jpg", 1024 * 1024),
            file("fits-2.jpg", 512 * 1024),
            file("extra.jpg", 128 * 1024)
        )
        val batch = fitAttachmentBatch(
            existing = existing,
            incoming = incoming,
            tooManyMessage = "too-many",
            oversizeMessage = { "max-$it" }
        )
        assertEquals(listOf("fits-1.jpg", "fits-2.jpg"), batch.accepted.map { it.name })
        assertNotNull(batch.error)
        assertTrue(batch.error!!.contains("max-${2 * 1024 * 1024}"))
        assertTrue(batch.error!!.contains("too-many"))
    }

    @Test fun acceptsThreeAndFourPhotosAndDeduplicatesErrorsOnPostReadQuotaShrink() = runBlocking {
        for (count in listOf(3, 4)) {
            val keys = (1..count).map { "p$it" }
            val batch = collectAttachmentBatch(
                keys = keys,
                remainingSlots = count,
                remainingBytes = TaskAttachment.MAX_BYTES,
                tooManyMessage = "too-many",
                oversizeMessage = { "max-$it" },
                readFailedMessage = "read-fail"
            ) { key, _ -> file("$key.jpg", 1_024) }
            assertEquals(keys.map { "$it.jpg" }, batch.accepted.map { it.name })
            assertNull(batch.error)
        }

        // Simulate post-read quota shrinking from 3 slots / 4096B to 2 slots / 2500B with prior too-many error.
        val readFiles = listOf(file("p1.jpg", 1_500), file("p2.jpg", 1_500), file("p3.jpg", 900))
        val refit = fitAttachmentBatch(
            incoming = readFiles,
            remainingSlots = 2,
            remainingBytes = 2_500,
            tooManyMessage = "too-many",
            oversizeMessage = { "max-$it" },
            priorError = "too-many"
        )
        assertEquals(listOf("p1.jpg", "p3.jpg"), refit.accepted.map { it.name })
        assertEquals(listOf("max-1000", "too-many"), refit.error?.split('\n'))

        // Invalid name and empty bytes are rejected safely via shared validateAttachmentFile without throwing.
        val invalid = fitAttachmentBatch(
            incoming = listOf(file("bad/name.jpg", 100), file("empty.jpg", 0), file("good.jpg", 100)),
            remainingSlots = 4,
            remainingBytes = 10_000,
            tooManyMessage = "too-many",
            oversizeMessage = { "max-$it" }
        )
        assertEquals(listOf("good.jpg"), invalid.accepted.map { it.name })
        assertNotNull(invalid.error)
    }
}
