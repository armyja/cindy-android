package dev.armyja.cindylite.ui

import android.content.Context
import android.util.AtomicFile
import dev.armyja.cindylite.core.board.MAX_FILTER_DAYS as CORE_MAX_FILTER_DAYS
import dev.armyja.cindylite.tasks.CacheKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface ViewFileStore {
    fun exists(file: File): Boolean
    fun read(file: File, maxBytes: Int): ByteArray?
    fun write(file: File, bytes: ByteArray): Boolean
    fun delete(file: File): Boolean
}

private class AndroidAtomicFileStore : ViewFileStore {
    override fun exists(file: File): Boolean =
        file.isFile || File(file.path + ".bak").isFile

    override fun read(file: File, maxBytes: Int): ByteArray? {
        val atomic = AtomicFile(file)
        return try {
            atomic.openRead().use { stream ->
                val length = stream.channel.size()
                if (length !in 1L..maxBytes.toLong()) return null
                ByteArray(length.toInt()).also { DataInputStream(stream).readFully(it) }
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun write(file: File, bytes: ByteArray): Boolean {
        val atomic = AtomicFile(file)
        var stream: FileOutputStream? = null
        return try {
            stream = atomic.startWrite()
            stream.write(bytes)
            atomic.finishWrite(stream)
            true
        } catch (_: Exception) {
            if (stream != null) {
                try { atomic.failWrite(stream) } catch (_: Exception) { }
            }
            false
        }
    }

    override fun delete(file: File): Boolean = try {
        AtomicFile(file).delete()
        !exists(file)
    } catch (_: Exception) {
        false
    }
}

/**
 * Encrypted, account- and scope-isolated persistence for saved task views.
 * All disk and Keystore operations run serially on a background IO dispatcher
 * with no plaintext fallback and no logging of names, paths, or filters.
 */
internal class SavedTaskViews internal constructor(
    private val dirProvider: () -> File,
    private val readKey: () -> SecretKey?,
    private val writeKey: () -> SecretKey,
    private val io: CoroutineDispatcher,
    private val store: ViewFileStore,
    private val maxFiles: Int = MAX_SCOPE_FILES
) {
    constructor(context: Context) : this(
        dirProvider = { File(context.noBackupFilesDir, DIR_NAME) },
        readKey = { CacheKey(KEY_ALIAS).existing() },
        writeKey = { CacheKey(KEY_ALIAS).writingKey() },
        io = Dispatchers.IO.limitedParallelism(1),
        store = AndroidAtomicFileStore()
    )

    companion object {
        private const val DIR_NAME = "saved-task-views-v1"
        private const val KEY_ALIAS = "cindylite.saved-task-views.v1"
        const val MAX_SCOPE_FILES = 64
    }

    private fun fileFor(dir: File, owner: String, scope: String): File =
        File(dir, "${SavedTaskViewsCodec.hash(owner)}.${SavedTaskViewsCodec.hash(scope)}")

    /** Returns an empty list when absent, or null on any read/decryption/format failure. */
    suspend fun read(owner: String, scope: String): List<TaskView>? = withContext(io) {
        if (!SavedTaskViewsCodec.validId(owner) || !SavedTaskViewsCodec.validId(scope)) {
            return@withContext null
        }
        try {
            val dir = dirProvider()
            if (dir.exists() && !dir.isDirectory) return@withContext null
            val file = fileFor(dir, owner, scope)
            if (!store.exists(file)) return@withContext emptyList()
            val bytes = store.read(file, SavedTaskViewsCodec.MAX_BYTES) ?: return@withContext null
            val key = readKey() ?: return@withContext null
            SavedTaskViewsCodec.open(bytes, key, owner, scope)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Atomically replaces saved views for one account/scope. Never falls back to plaintext. */
    suspend fun write(owner: String, scope: String, views: List<TaskView>): Boolean = withContext(io) {
        if (!SavedTaskViewsCodec.validId(owner) || !SavedTaskViewsCodec.validId(scope)) {
            return@withContext false
        }
        try {
            val dir = dirProvider()
            if (dir.exists() && !dir.isDirectory) return@withContext false
            val file = fileFor(dir, owner, scope)
            if (views.isEmpty()) return@withContext store.delete(file)
            if (!SavedTaskViewsCodec.validBatch(views)) return@withContext false
            if (!dir.isDirectory && !dir.mkdirs()) return@withContext false
            if (!store.exists(file)) {
                val entries = dir.listFiles() ?: return@withContext false
                val existing = entries.count {
                    it.isFile && !it.name.endsWith(".new") && !it.name.endsWith(".bak")
                }
                if (existing >= maxFiles) return@withContext false
            }
            val bytes = SavedTaskViewsCodec.seal(views, writeKey(), owner, scope)
                ?: return@withContext false
            store.write(file, bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /** Removes every saved view scope owned by this account without affecting other accounts. */
    suspend fun clear(owner: String) = withContext(io) {
        if (!SavedTaskViewsCodec.validId(owner)) return@withContext
        try {
            val dir = dirProvider()
            val prefix = "${SavedTaskViewsCodec.hash(owner)}."
            val entries = dir.listFiles() ?: return@withContext
            for (entry in entries) {
                if (entry.name.startsWith(prefix)) {
                    try { entry.delete() } catch (_: Exception) { }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort removal on logout/clear.
        }
    }
}

/** Authenticated codec shared with JVM tests. Never logs or leaks plaintext on failure. */
internal object SavedTaskViewsCodec {
    const val VERSION = 1
    const val MAX_VIEWS = 20
    const val MAX_NAME_CHARS = 32
    const val MAX_PROJECTS_PER_VIEW = 64
    const val MAX_PROJECT_CHARS = 1024
    const val MAX_FILTER_DAYS = CORE_MAX_FILTER_DAYS
    const val MAX_ID_CHARS = 512
    const val MAX_BYTES = 64 * 1024

    private const val IV = 12
    private const val TAG = 16
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val allowedViewKeys = setOf(
        "name", "statuses", "pinnedOnly", "projects", "days", "start", "end", "sort"
    )
    private val statusByName = filterableStatuses.associateBy { it.name }
    private val sortByName = BoardSort.entries.associateBy { it.name }

    fun validId(value: String): Boolean =
        value.isNotBlank() && value.length <= MAX_ID_CHARS && value.none(Char::isISOControl)

    fun hash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val data = value.toByteArray(Charsets.UTF_8)
        digest.update(data.size.toString().toByteArray(Charsets.UTF_8))
        digest.update(':'.code.toByte())
        digest.update(data)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
    }

    private fun aad(owner: String, scope: String): ByteArray =
        "cindylite/saved-task-views/v$VERSION/${owner.length}:$owner/${scope.length}:$scope"
            .toByteArray(Charsets.UTF_8)

    private fun normalizedName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length !in 1..MAX_NAME_CHARS || trimmed.any(Char::isISOControl)) return null
        return trimmed
    }

    private fun validProject(path: String): Boolean =
        path.length <= MAX_PROJECT_CHARS && path.none(Char::isISOControl)

    private fun validFilter(filter: TaskFilter): Boolean {
        if (!filter.hasValidStatuses() || !filter.hasValidDateRange()) return false
        if (filter.projects.size > MAX_PROJECTS_PER_VIEW) return false
        if (filter.projects.any { !validProject(it) }) return false
        return true
    }

    fun validBatch(views: List<TaskView>): Boolean {
        if (views.size > MAX_VIEWS) return false
        val names = HashSet<String>(views.size)
        for (view in views) {
            val name = normalizedName(view.name) ?: return false
            if (!names.add(name)) return false
            if (!validFilter(view.filter)) return false
        }
        return true
    }

    fun seal(views: List<TaskView>, key: SecretKey, owner: String, scope: String): ByteArray? {
        if (!validId(owner) || !validId(scope) || !validBatch(views)) return null
        val encoded = JSONArray()
        for (view in views) {
            val name = normalizedName(view.name) ?: return null
            val f = view.filter
            val obj = JSONObject()
                .put("name", name)
                .put("statuses", JSONArray().apply { f.statuses.forEach { put(it.name) } })
                .put("pinnedOnly", f.pinnedOnly)
                .put("projects", JSONArray().apply { f.projects.forEach { put(it) } })
                .put("days", f.days ?: JSONObject.NULL)
                .put("start", f.start?.toString() ?: JSONObject.NULL)
                .put("end", f.end?.toString() ?: JSONObject.NULL)
                .put("sort", f.sort.name)
            encoded.put(obj)
        }
        val payload = JSONObject()
            .put("v", VERSION)
            .put("views", encoded)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (payload.size > MAX_BYTES - IV - TAG) return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad(owner, scope))
        val iv = cipher.iv
        check(iv.size == IV)
        val out = iv + cipher.doFinal(payload)
        return out.takeIf { it.size <= MAX_BYTES }
    }

    fun open(bytes: ByteArray, key: SecretKey, owner: String, scope: String): List<TaskView>? {
        if (!validId(owner) || !validId(scope)) return null
        if (bytes.size !in (IV + TAG + 1)..MAX_BYTES) return null
        val root = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, bytes, 0, IV))
            cipher.updateAAD(aad(owner, scope))
            val plain = cipher.doFinal(bytes, IV, bytes.size - IV).decodeToString()
            JSONObject(plain)
        } catch (_: Exception) {
            return null
        }
        if ((root.opt("v") as? Number)?.toDouble() != VERSION.toDouble()) return null
        val array = root.optJSONArray("views") ?: return null
        if (array.length() > MAX_VIEWS) return null
        val result = ArrayList<TaskView>(array.length())
        val seenNames = HashSet<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: return null
            val view = decodeView(item) ?: return null
            if (!seenNames.add(view.name)) return null
            result.add(view)
        }
        return result
    }

    private fun decodeView(obj: JSONObject): TaskView? {
        // Require the exact schema: missing keys must never widen filters, and unknown
        // or corrupted conditions must never be mixed into valid saved views.
        val keys = obj.keys().asSequence().toSet()
        if (keys != allowedViewKeys) return null
        val name = (obj.opt("name") as? String)?.let(::normalizedName) ?: return null

        val statusesRaw = obj.optJSONArray("statuses") ?: return null
        val statuses = linkedSetOf<Group>()
        for (i in 0 until statusesRaw.length()) {
            val token = statusesRaw.opt(i) as? String ?: return null
            val status = statusByName[token] ?: return null
            statuses.add(status)
        }

        val pinnedOnly = obj.opt("pinnedOnly") as? Boolean ?: return null

        val projectsRaw = obj.optJSONArray("projects") ?: return null
        if (projectsRaw.length() > MAX_PROJECTS_PER_VIEW) return null
        val projects = linkedSetOf<String>()
        for (i in 0 until projectsRaw.length()) {
            val path = projectsRaw.opt(i) as? String ?: return null
            if (!validProject(path)) return null
            projects.add(path)
        }

        val daysRaw = obj.opt("days")
        val days = when {
            daysRaw === JSONObject.NULL -> null
            daysRaw is Int -> daysRaw
            daysRaw is Long -> if (daysRaw in 1L..MAX_FILTER_DAYS.toLong()) daysRaw.toInt() else return null
            daysRaw is Double -> if (daysRaw % 1.0 == 0.0 && daysRaw in 1.0..MAX_FILTER_DAYS.toDouble()) daysRaw.toInt() else return null
            else -> return null
        }

        val start = obj.dateOrInvalid("start") { return null }
        val end = obj.dateOrInvalid("end") { return null }

        val sortToken = obj.opt("sort") as? String ?: return null
        val sort = sortByName[sortToken] ?: return null

        val filter = TaskFilter(
            statuses = statuses,
            pinnedOnly = pinnedOnly,
            projects = projects,
            days = days,
            start = start,
            end = end,
            sort = sort
        )
        if (!validFilter(filter)) return null
        return TaskView(name, filter)
    }

    private inline fun JSONObject.dateOrInvalid(key: String, invalid: () -> Nothing): LocalDate? {
        val raw = opt(key)
        if (raw === JSONObject.NULL) return null
        val text = raw as? String ?: invalid()
        if (text.length != 10) invalid()
        return try { LocalDate.parse(text) } catch (_: Exception) { invalid() }
    }
}
