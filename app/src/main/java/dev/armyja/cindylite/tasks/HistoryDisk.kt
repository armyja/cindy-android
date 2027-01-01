package dev.armyja.cindylite.tasks

import android.content.Context
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

private const val MAX_ROWS = 48
private const val MAX_BODY = 32_768
private const val MAX_TEXT = 80_000
private const val MAX_PAGE = 256 * 1024
internal const val HISTORY_AGE_MS = 24 * 60 * 60 * 1000L
private val textRoles = setOf("assistant", "user", "worker", "lead")

/** Deliberately not a serialized Message. Never restore actions, credentials, tool I/O,
 * media, queue entries, drafts, read receipts, interactive cards or database cursors. */
internal object HistoryText {
    private fun allowed(row: Message): Boolean {
        if (row.role !in textRoles || row.id.isBlank() || row.id.length > 256 || row.id.startsWith("pending/") ||
            row.text.length !in 1..MAX_BODY || row.text.isBlank() || row.tool != null || row.automation != null ||
            row.imageIds.isNotEmpty() || row.taskImages.isNotEmpty() || row.deliveredFiles.isNotEmpty() ||
            row.attachments.isNotEmpty()) return false
        return !row.text.contains("cindy-ui", ignoreCase = true) &&
            !row.text.contains("xdt-file:", ignoreCase = true) &&
            !row.text.contains(";base64,", ignoreCase = true)
    }

    fun encode(messages: List<Message>, clearedAt: Long): ByteArray? {
        val rows = ArrayList<JSONObject>()
        var remaining = MAX_TEXT
        for (row in messages.takeLast(MAX_ROWS).asReversed()) {
            if (!allowed(row) || clearedAt > 0 && row.createdAt <= clearedAt) continue
            if (row.text.length > remaining) break
            rows += JSONObject().put("id", row.id).put("role", row.role).put("text", row.text)
                .put("time", row.createdAt).put("author", row.author?.take(128))
            remaining -= row.text.length
        }
        if (rows.isEmpty()) return null
        val payload = JSONArray(rows.asReversed())
        return JSONObject().put("clear", clearedAt).put("rows", payload).toString().toByteArray()
            .takeIf { it.size <= MAX_PAGE - 28 }
    }

    fun decode(bytes: ByteArray, clearedAt: Long): List<Message> = try {
        val page = JSONObject(bytes.decodeToString())
        val rows = page.getJSONArray("rows")
        if (page.getLong("clear") != clearedAt || rows.length() !in 1..MAX_ROWS) emptyList()
        else List(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            Message(row.getString("id"), row.getString("role"), row.getString("text"), row.getLong("time"),
                author = row.string("author"))
        }.filter { allowed(it) && (clearedAt <= 0 || it.createdAt > clearedAt) }.distinctBy { it.id }
    } catch (_: Exception) {
        emptyList()
    }
}

internal data class HistoryAddress(val key: RecentHistory.Key, val agentNet: Boolean) {
    fun slot(): String {
        val worker = key.worker
        val fields = JSONArray().put(1).put(agentNet)
        if (worker != null) fields.put(worker.member).put(worker.session).put(worker.host).put(worker.executionSession)
        return fields.toString()
    }
}

/** Main-thread tickets, serial I/O. Losing a race to a clear or logout can only lose a cache hit. */
internal class HistoryDisk(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val deleteKey: () -> Unit,
    create: () -> EncryptedCacheFiles
) {
    companion object {
        fun create(context: Context, scope: CoroutineScope): HistoryDisk {
            val keys = CacheKey("cindylite.history.v1")
            return HistoryDisk(scope, Dispatchers.IO.limitedParallelism(1), keys::delete) {
                EncryptedCacheFiles(File(context.noBackupFilesDir, "history-v1"), keys::writingKey,
                    maxBytes = 4L * 1024 * 1024, maxFiles = 24, maxFile = MAX_PAGE, expiry = HISTORY_AGE_MS)
            }
        }
    }
    private val files by lazy(create)
    private val epoch = AtomicLong()
    private val pending = mutableMapOf<HistoryAddress, Job>()
    // Only fingerprints, confined to io. Repeated quiet refreshes should not rewrite the same page.
    private val fingerprints = LinkedHashMap<HistoryAddress, Pair<ByteArray, Long>>()

    fun ticket(key: RecentHistory.Key, agentNet: Boolean): Ticket? {
        if (key.owner.isBlank() || key.source.isBlank() || key.id.isBlank()) return null
        return Ticket(HistoryAddress(key, agentNet), epoch.get())
    }

    inner class Ticket(private val address: HistoryAddress, private val generation: Long) {
        fun valid() = epoch.get() == generation
        suspend fun restore(clearedAt: Long): List<Message> {
            val rows = withContext(io) {
                if (!valid()) return@withContext emptyList()
                try {
                    val bytes = files.read(address.key, address.slot(), System.currentTimeMillis())
                    if (bytes == null) emptyList() else HistoryText.decode(bytes, clearedAt)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyList() }
            }
            return if (valid()) rows else emptyList()
        }

        fun save(rows: List<Message>, clearedAt: Long): Job? {
            if (!valid()) return null
            pending.remove(address)?.cancel()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (rows.isNotEmpty()) delay(350)
                    withContext(io) {
                        if (!valid()) return@withContext
                        val data = HistoryText.encode(rows, clearedAt)
                        val slot = address.slot()
                        if (data == null) {
                            fingerprints.remove(address)
                            files.removeEntry(address.key, slot)
                            return@withContext
                        }
                        val now = System.currentTimeMillis()
                        val hash = MessageDigest.getInstance("SHA-256").digest(data)
                        val last = fingerprints[address]
                        if (last != null && hash.contentEquals(last.first) && now - last.second in 0..3_600_000L &&
                            files.contains(address.key, slot, now)) return@withContext
                        ensureActive()
                        if (!valid()) return@withContext
                        files.write(address.key, slot, data, now)
                        fingerprints[address] = hash to now
                        if (fingerprints.size > 24) fingerprints.remove(fingerprints.keys.first())
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* No plaintext fallback on encryption/storage failure. */ }
                finally {
                    if (pending[address] === coroutineContext.job) pending.remove(address)
                }
            }
            pending[address] = job
            job.start()
            return job
        }
    }

    suspend fun size(): Long = withContext(io) {
        try { files.trim(System.currentTimeMillis()); files.size() } catch (_: Exception) { 0L }
    }

    fun remove(key: RecentHistory.Key? = null, agentNet: Boolean = true): Job {
        epoch.incrementAndGet()
        pending.values.toList().forEach { it.cancel() }
        pending.clear()
        return scope.launch(io) {
            fingerprints.clear()
            if (key == null) try { deleteKey() } catch (_: Exception) { }
            try {
                if (key?.worker != null) files.removeEntry(key, HistoryAddress(key, agentNet).slot())
                else files.remove(key)
            } catch (_: Exception) { }
        }
    }
}
