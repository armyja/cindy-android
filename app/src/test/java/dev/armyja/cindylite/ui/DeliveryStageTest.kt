package dev.armyja.cindylite.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class DeliveryStageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun unlinksBeforeTheFirstByteAndPublishesExactlyOnceFromTheBeginning() = runTest {
        val dir = temp.newFolder()
        val neighbor = dir.resolve("existing.part").apply { writeText("keep") }
        fun checkDirectory() = assertEquals(listOf(neighbor), dir.listFiles()!!.toList())
        val caller = Thread.currentThread()
        val bytes = ByteArray(256 * 1024 + 19) { (it * 31).toByte() }
        lateinit var output: OutputStream
        lateinit var input: InputStream
        var published = 0
        stageDelivery({
            assertNotSame(caller, Thread.currentThread())
            dir
        }, bytes.size.toLong(), { sink ->
            assertSame(caller, Thread.currentThread())
            output = sink
            checkDirectory()
            sink.write(bytes, 0, 19)
            sink.flush()
            checkDirectory()
            sink.write(bytes, 19, bytes.size - 19)
            assertEquals(0, published)
        }) { source ->
            assertSame(caller, Thread.currentThread())
            input = source
            published++
            checkDirectory()
            assertThrows(IOException::class.java) { output.write(0) }
            assertArrayEquals(bytes, source.readBytes())
            assertEquals(-1, source.read())
        }
        assertEquals(1, published)
        assertThrows(IOException::class.java) { input.read() }
        checkDirectory()
        assertEquals("keep", neighbor.readText())
    }

    @Test fun rejectsShortAndOversizedTransfersBeforeOpeningTheDestination() = runTest {
        val dir = temp.newFolder()
        for (actual in listOf(0, 1, 3)) {
            lateinit var output: OutputStream
            val failure = runCatching {
                stageDelivery({ dir }, 2L, {
                    output = it
                    it.write(ByteArray(actual))
                }) { fail("Incorrect size must never reach the destination") }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertThrows(IOException::class.java) { output.write(0) }
            assertTrue(dir.listFiles()!!.isEmpty())
        }
    }

    @Test fun failedFinalVerificationDiscardsEvenAFullLengthFile() = runTest {
        val dir = temp.newFolder()
        lateinit var output: OutputStream
        val failure = runCatching {
            stageDelivery({ dir }, 1L, {
                output = it
                it.write(1)
                throw IOException("changed at EOF")
            }) { fail("Failed transfer must not publish") }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("changed at EOF", failure?.message)
        assertThrows(IOException::class.java) { output.write(0) }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun cancellingWhileReceivingClosesTheWriterAndNeverPublishes() = runTest {
        val dir = temp.newFolder()
        val started = CompletableDeferred<OutputStream>()
        val job = launch {
            stageDelivery({ dir }, 2L, {
                it.write(1)
                started.complete(it)
                awaitCancellation()
            }) { fail("Cancelled transfer must not publish") }
        }
        val output = started.await()
        assertTrue(dir.listFiles()!!.isEmpty())
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertThrows(IOException::class.java) { output.write(0) }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun cancellingWhileChoosingADestinationReleasesTheUnlinkedFile() = runTest {
        val dir = temp.newFolder()
        val choosing = CompletableDeferred<InputStream>()
        val job = launch {
            stageDelivery({ dir }, 1L, { it.write(7) }) {
                choosing.complete(it)
                awaitCancellation()
            }
        }
        val input = choosing.await()
        assertTrue(dir.listFiles()!!.isEmpty())
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertThrows(IOException::class.java) { input.read() }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun destinationFailureClosesTheSourceWithoutRetrying() = runTest {
        val dir = temp.newFolder()
        lateinit var input: InputStream
        var attempts = 0
        val failure = runCatching {
            stageDelivery({ dir }, 2L, { it.write(byteArrayOf(4, 9)) }) {
                attempts++
                input = it
                assertEquals(4, it.read())
                throw IOException("destination full")
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("destination full", failure?.message)
        assertEquals(1, attempts)
        assertThrows(IOException::class.java) { input.read() }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun destinationCopyClosesTheStreamAndNeverRetriesTheExternalTarget() = runTest {
        val bytes = ByteArray(70_000) { it.toByte() }
        val saved = ByteArrayOutputStream()
        saveDeliveryStream(ByteArrayInputStream(bytes), { saved })
        assertArrayEquals(bytes, saved.toByteArray())

        var closed = 0
        val failing = object : OutputStream() {
            override fun write(b: Int) { throw IOException("full") }
            override fun write(b: ByteArray, off: Int, len: Int) { throw IOException("full") }
            override fun close() { closed++ }
        }
        val failed = runCatching { saveDeliveryStream(ByteArrayInputStream(bytes), { failing }) }.exceptionOrNull()
        assertTrue(failed is IOException)
        assertEquals(1, closed)

        var opened = 0
        val missing = runCatching {
            saveDeliveryStream(ByteArrayInputStream(bytes), { opened++; null })
        }.exceptionOrNull()
        assertTrue(missing is IOException)
        assertEquals(1, opened)

        var cancelClosed = 0
        val cancelled = runCatching {
            val input = object : InputStream() {
                override fun read(): Int = throw CancellationException("cancelled")
                override fun read(b: ByteArray, off: Int, len: Int): Int = throw CancellationException("cancelled")
            }
            saveDeliveryStream(input, { object : OutputStream() {
                override fun write(b: Int) = Unit
                override fun close() { cancelClosed++ }
            } })
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals(1, cancelClosed)
    }

    @Test fun systemSaveUrisMustBeContentDocuments() {
        assertTrue(validDeliverySaveUri("content://com.android.externalstorage.documents/document/primary%3ADownload%2Freport.pdf"))
        for (bad in listOf("", "file:///sdcard/report.pdf", "content://", "content:///report.pdf",
            "content://authority", "https://example.invalid/report.pdf",
            "content://authority/report.pdf\n", "content://authority/\u202ereport.pdf")) {
            assertFalse(bad, validDeliverySaveUri(bad))
        }
    }
}
