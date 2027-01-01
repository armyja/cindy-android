package dev.armyja.cindylite.tasks

import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val IV = 12
private const val TAG = 16

/** Opaque names, authenticated scope and atomic replacement. Call only from a serial I/O queue. */
internal class EncryptedCacheFiles(
    private val dir: File,
    private val key: () -> SecretKey,
    private val maxBytes: Long = 24L * 1024 * 1024,
    private val maxFiles: Int = 256,
    private val maxFile: Int = 1152 * 1024,
    private val expiry: Long = 7L * 24 * 60 * 60 * 1000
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
        file.length() in (IV + TAG + 1L)..maxFile.toLong() && now - file.lastModified() in 0L until expiry

    fun contains(room: RecentHistory.Key, id: String, now: Long): Boolean =
        valid(target(room, id), now)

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

    fun write(room: RecentHistory.Key, id: String, content: ByteArray, now: Long) {
        if (content.isEmpty() || content.size > maxFile - IV - TAG || content.size + IV + TAG > maxBytes) return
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
                out.write(cipher.doFinal(content))
            }
            temp.setLastModified(now)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        trim(now)
    }

    fun trim(now: Long) {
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

    fun removeEntry(room: RecentHistory.Key, id: String) {
        target(room, id).delete()
    }

    fun remove(room: RecentHistory.Key?) {
        val start = room?.let { prefix(it) }
        dir.listFiles()?.forEach { if (start == null || it.name.startsWith(start)) it.delete() }
        if (start == null) dir.delete()
    }
}
