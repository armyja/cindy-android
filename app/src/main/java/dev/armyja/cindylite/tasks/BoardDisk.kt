package dev.armyja.cindylite.tasks

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dev.armyja.cindylite.net.Computer
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One independent alias per cache. Use only on the cache's serial I/O dispatcher. */
internal class CacheKey(private val alias: String) {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun existing() = store().getKey(alias, null) as? SecretKey
    fun delete() = store().deleteEntry(alias)
    fun writingKey(): SecretKey {
        existing()?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }
}

/** Called serially on the board I/O queue. A cache failure must never block a remote read. */
internal class BoardDisk(context: Context) {
    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, "task-boards")) }
    private val keys = CacheKey("cindylite.task-boards.v1")

    fun read(owner: String, agentNet: Boolean): List<BoardSnapshot> {
        if (owner.isBlank()) return emptyList()
        return try {
            val bytes = file.openRead().use { stream ->
                val length = stream.channel.size()
                if (length !in 1L..BoardArchive.MAX_BYTES.toLong()) return emptyList()
                ByteArray(length.toInt()).also { DataInputStream(stream).readFully(it) }
            }
            val key = keys.existing() ?: return emptyList()
            BoardArchive.open(bytes, key, owner, agentNet, System.currentTimeMillis())
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun write(owner: String, agentNet: Boolean, boards: List<BoardSnapshot>) {
        if (owner.isBlank()) return
        if (boards.isEmpty()) return clear()
        try {
            val bytes = BoardArchive.seal(boards, keys.writingKey(), owner, agentNet, System.currentTimeMillis())
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (_: Exception) {
                file.failWrite(stream)
            }
        } catch (_: Exception) {
            // No plaintext fallback if Keystore or storage is temporarily unavailable.
        }
    }

    fun clear() {
        try { file.delete() } catch (_: Exception) { }
        try { keys.delete() } catch (_: Exception) { }
    }
}

/** Authenticated format shared with host-side tests. Only explicit board fields can enter the file. */
internal object BoardArchive {
    const val MAX_BYTES = 1024 * 1024
    private const val EXPIRY = 24 * 60 * 60 * 1000L
    private const val IV = 12
    private const val TAG = 16
    private const val MAX_DEVICES = 12
    private const val MAX_ROWS = 96
    private const val MAX_RUNS_PER_TASK = 200
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun aad(owner: String, agentNet: Boolean): ByteArray {
        require(owner.isNotBlank())
        return "cindylite/task-boards/v1/$agentNet/$owner".toByteArray()
    }

    fun seal(boards: List<BoardSnapshot>, key: SecretKey, owner: String, agentNet: Boolean, now: Long): ByteArray {
        val selected = boards.asSequence().filter { validId(it.computer.id) }
            .distinctBy { it.computer.id }.take(MAX_DEVICES).toList()
        // Large titles or paths can otherwise crowd later computers out of the cache.
        var limit = MAX_ROWS
        var data: ByteArray
        do {
            val rows = JSONArray()
            selected.forEach { rows.put(encode(it, limit)) }
            data = JSONObject().put("saved", now).put("boards", rows).toString().toByteArray()
            if (data.size <= MAX_BYTES - IV - TAG) break
            check(limit > 1)
            limit /= 2
        } while (true)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad(owner, agentNet))
        val iv = cipher.iv
        check(iv.size == IV)
        return iv + cipher.doFinal(data)
    }

    fun open(bytes: ByteArray, key: SecretKey, owner: String, agentNet: Boolean, now: Long): List<BoardSnapshot> {
        if (bytes.size !in (IV + TAG + 1)..MAX_BYTES) return emptyList()
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, bytes, 0, IV))
            cipher.updateAAD(aad(owner, agentNet))
            val root = JSONObject(cipher.doFinal(bytes, IV, bytes.size - IV).decodeToString())
            val saved = root.getLong("saved")
            if (saved < 0 || saved > now || now - saved >= EXPIRY) return emptyList()
            root.getJSONArray("boards").objects().take(MAX_DEVICES).map(::decode).toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun validId(id: String) = id.length in 1..512 && id.isNotBlank()

    private fun line(text: String, limit: Int): String {
        val value = previewLine(text.take(1200))
        if (value.contains("data:", ignoreCase = true) && value.contains("base64", ignoreCase = true)) return ""
        return value.take(limit).dropLastWhile { it.isHighSurrogate() }
    }

    // A failure flag describes the entire group. Omit an invalid or oversized group
    // instead of keeping a partial list with a possibly misleading status.
    private class RunBudget {
        private var remaining = 16 * 1024

        fun accept(ids: List<String>): Boolean {
            if (ids.size !in 1..MAX_RUNS_PER_TASK || ids.size * 4 > remaining) return false
            val seen = hashSetOf<String>()
            var size = 2
            for (id in ids) {
                if (!validUnreadRunId(id) || !seen.add(id)) return false
                size += JSONObject.quote(id).toByteArray().size + 1
                if (size > remaining) return false
            }
            remaining -= size
            return true
        }

        fun read(task: JSONObject): UnreadRuns? {
            val array = task.optJSONArray("runs") ?: return null
            val failed = task.opt("runFailure") as? Boolean ?: return null
            if (array.length() !in 1..MAX_RUNS_PER_TASK) return null
            val ids = List(array.length()) { array.opt(it) as? String ?: return null }
            return if (accept(ids)) UnreadRuns(ids, failed) else null
        }
    }

    private fun encode(board: BoardSnapshot, limit: Int): JSONObject {
        val tasks = JSONArray()
        val runBudget = RunBudget()
        board.tasks.asSequence().filter { validId(it.id) }.distinctBy { it.id }.take(limit).forEach { task ->
            val item = JSONObject()
                .put("id", task.id).put("title", line(task.title, 160))
                .put("dir", task.workingDir?.takeIf { it.length <= 1024 })
                .put("agent", task.agent.take(64)).put("model", task.model.take(256))
                .put("updated", task.updatedAt).put("running", task.running)
                .put("preview", if (task.transientToolPreview) "" else line(task.preview, 180))
                .put("provider", task.providerId?.takeIf(::validId)).put("effort", task.effort?.take(64))
                .put("input", task.needsInput).put("done", task.completed)
                .put("buddy", task.buddyId?.takeIf(::validId)).put("name", task.buddyName?.let { line(it, 80) })
                .put("pinned", task.pinnedAt).put("handled", task.inboxHandledAt)
                .put("activity", task.activityAt).put("cleared", task.clearedAt).put("started", task.startedAt)
            board.unreadRuns[task.id]?.let { runs ->
                if (runBudget.accept(runs.ids)) {
                    item.put("runs", JSONArray(runs.ids)).put("runFailure", runs.hasFailure)
                }
            }
            tasks.put(item)
        }
        val alerts = JSONArray()
        board.attention.asSequence().filter { validId(it.taskId) }.distinctBy { it.taskId }.take(limit).forEach {
            alerts.put(JSONObject().put("id", it.taskId).put("kind", it.kind.take(48)).put("text", line(it.text, 120)))
        }
        val pc = board.computer
        return JSONObject().put("id", pc.id).put("name", line(pc.name, 96)).put("platform", pc.platform.take(48))
            .put("tasks", tasks).put("alerts", alerts).put("unavailable", board.inboxUnavailable)
    }

    private fun decode(row: JSONObject): BoardSnapshot {
        // Authorization and reachability must come from a fresh device directory.
        val pc = Computer(row.getString("id"), row.getString("name"), row.getString("platform"),
            online = false, enabled = false, busy = false)
        val unread = linkedMapOf<String, UnreadRuns>()
        val runBudget = RunBudget()
        val tasks = row.getJSONArray("tasks").objects().take(MAX_ROWS).map {
            val id = it.getString("id")
            if (validId(id)) runBudget.read(it)?.let { runs -> unread[id] = runs }
            Task(id = id, title = it.getString("title"), workingDir = it.string("dir"),
                agent = it.getString("agent"), model = it.getString("model"), updatedAt = it.getLong("updated"),
                running = it.getBoolean("running"), preview = previewLine(it.getString("preview")),
                providerId = it.string("provider"), effort = it.string("effort"),
                needsInput = it.getBoolean("input"), completed = it.getBoolean("done"),
                buddyId = it.string("buddy"), buddyName = it.string("name"), pinnedAt = it.millis("pinned"),
                inboxHandledAt = it.millis("handled"), activityAt = it.millis("activity"),
                clearedAt = it.getLong("cleared"), startedAt = it.millis("started"))
        }.toList()
        val attention = row.getJSONArray("alerts").objects().take(MAX_ROWS).map {
            Attention(it.getString("id"), it.getString("text"), it.getString("kind"))
        }.toList()
        return BoardSnapshot(pc, tasks, attention, row.getBoolean("unavailable"), unreadRuns = unread)
    }
}
