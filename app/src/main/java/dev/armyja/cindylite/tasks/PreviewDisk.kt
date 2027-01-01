package dev.armyja.cindylite.tasks

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.SecretKey

private const val MAX_SIDE = 512

/** All file operations are serialized. At most two already decoded thumbnails are kept for encoding. */
internal class PreviewDisk(context: Context, private val scope: CoroutineScope) {
    private val keys = CacheKey("cindylite.image-previews.v1")
    private var currentKey: SecretKey? = null
    private val files by lazy {
        EncryptedCacheFiles(File(context.cacheDir, "image-previews-v1"), {
            currentKey ?: keys.writingKey().also { currentKey = it }
        })
    }
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val slots = Semaphore(2)
    private val generation = AtomicLong()

    fun ticket(room: RecentHistory.Key, id: String): Ticket? {
        if (room.owner.isBlank() || room.source.isBlank() || room.id.isBlank() || id.isBlank()) return null
        return Ticket(room, id, generation.get())
    }

    inner class Ticket(private val room: RecentHistory.Key, private val id: String, private val epoch: Long) {
        suspend fun read(): TaskAttachment? {
            val hit = withContext(io) {
                if (generation.get() != epoch) return@withContext null
                try {
                    val bytes = files.read(room, id, System.currentTimeMillis()) ?: return@withContext null
                    val size = readPictureBounds(bytes) ?: return@withContext null
                    if (maxOf(size.width, size.height) > MAX_SIDE) return@withContext null
                    TaskAttachment("preview.png", "image/png", bytes).also { it.pictureSize = size }
                } catch (_: Exception) {
                    null
                }
            }
            return hit.takeIf { generation.get() == epoch }
        }

        fun save(bitmap: Bitmap): Job? {
            if (epoch != generation.get() || maxOf(bitmap.width, bitmap.height) > MAX_SIDE || !slots.tryAcquire())
                return null
            val job = scope.launch(io) {
                if (epoch != generation.get()) return@launch
                try {
                    val output = ByteArrayOutputStream()
                    if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) && epoch == generation.get())
                        files.write(room, id, output.toByteArray(), System.currentTimeMillis())
                } catch (_: Exception) {
                    // A storage or Keystore failure must never affect the message.
                }
            }
            job.invokeOnCompletion { slots.release() }
            return job
        }
    }

    suspend fun bytes(): Long = withContext(io) { files.size() }

    fun revoke(owner: String, sources: List<String>) {
        generation.incrementAndGet()
        scope.launch(io) {
            try { files.revoke(owner, sources) } catch (_: Exception) { }
        }
    }

    fun remove(room: RecentHistory.Key? = null): Job {
        // Invalidate outstanding decodes before waiting for the writer queue. An old preview
        // cannot repopulate the directory after clearing, switching accounts or losing access.
        generation.incrementAndGet()
        return scope.launch(io) {
            if (room == null) {
                currentKey = null
                try { keys.delete() } catch (_: Exception) { }
            }
            try { files.remove(room) } catch (_: Exception) { }
        }
    }
}
