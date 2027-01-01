package dev.armyja.cindylite.tasks

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val MAX_SIDE = 512
private const val MAX_FILE = 1152 * 1024
private const val EXPIRY = 7L * 24 * 60 * 60 * 1000
private const val IV = 12
private const val TAG = 16

/** No filenames, tickets, raw uploads or original media are persisted. */
internal class PreviewFiles(
    private val dir: File,
    private val key: () -> SecretKey,
    private val maxBytes: Long = 24L * 1024 * 1024,
    private val maxFiles: Int = 256
) {
    private fun hash(vararg fields: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in fields) {
            val data = field.toByteArray()
            digest.update(data.size.toString().toByteArray())
            digest.update(':'.code.toByte())
            digest.update(data)
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
    }

    private fun source(owner: String, source: String) = hash(owner, source) + "."
    private fun prefix(room: RecentHistory.Key) = source(room.owner, room.source) + hash(room.id) + "."
    private fun target(room: RecentHistory.Key, id: String) = File(dir, prefix(room) + hash(id))

    private fun valid(file: File, now: Long): Boolean =
        file.length() in (IV + TAG + 1L)..MAX_FILE.toLong() && now - file.lastModified() in 0L until EXPIRY

    fun read(room: RecentHistory.Key, id: String, now: Long): ByteArray? {
        val file = target(room, id)
        if (!file.isFile) return null
        if (!valid(file, now)) {
            file.delete()
            return null
        }
        val bytes = ByteArray(file.length().toInt())
        DataInputStream(file.inputStream()).use { it.readFully(bytes) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG * 8, bytes, 0, IV))
        cipher.updateAAD(file.name.toByteArray())
        return try {
            cipher.doFinal(bytes, IV, bytes.size - IV)
        } catch (_: java.security.GeneralSecurityException) {
            file.delete()
            null
        }
    }

    fun write(room: RecentHistory.Key, id: String, png: ByteArray, now: Long) {
        if (png.isEmpty() || png.size > MAX_FILE - IV - TAG || png.size + IV + TAG > maxBytes) return
        if (!dir.isDirectory && !dir.mkdirs()) return
        val file = target(room, id)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(file.name.toByteArray())
        val iv = cipher.iv
        check(iv.size == IV)
        val temp = File(dir, ".pending")
        try {
            temp.outputStream().use { out ->
                out.write(iv)
                out.write(cipher.doFinal(png))
            }
            temp.setLastModified(now)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        trim(now)
    }

    private fun trim(now: Long) {
        var used = 0L
        var count = 0
        val entries = dir.listFiles() ?: return
        for (entry in entries.map { it to it.lastModified() }.sortedByDescending { it.second }) {
            val file = entry.first
            val length = file.length()
            if (file.name == ".pending" || !valid(file, now) || count >= maxFiles || used + length > maxBytes) {
                file.delete()
            } else {
                used += length
                count++
            }
        }
    }

    fun size() = dir.listFiles()?.sumOf { it.length() } ?: 0L

    fun revoke(owner: String, sources: List<String>) {
        val prefixes = sources.mapTo(hashSetOf()) { source(owner, it) }
        dir.listFiles()?.forEach { if (it.name.substringBefore('.') + "." in prefixes) it.delete() }
    }

    fun remove(room: RecentHistory.Key?) {
        val start = room?.let { prefix(it) }
        dir.listFiles()?.forEach { if (start == null || it.name.startsWith(start)) it.delete() }
        if (start == null) dir.delete()
    }
}

/** All file operations are serialized. At most two already decoded thumbnails are kept for encoding. */
internal class PreviewDisk(context: Context, private val scope: CoroutineScope) {
    private val keys = CacheKey("cindylite.image-previews.v1")
    private var currentKey: SecretKey? = null
    private val files by lazy {
        PreviewFiles(File(context.cacheDir, "image-previews-v1"), {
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
