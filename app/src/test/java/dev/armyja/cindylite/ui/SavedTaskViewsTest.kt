package dev.armyja.cindylite.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SavedTaskViewsTest {
    @Rule @JvmField val temp = TemporaryFolder()

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").run {
        init(256)
        generateKey()
    }

    private fun testFileStore(failDelete: Boolean = false) = object : ViewFileStore {
        override fun exists(file: File) = file.isFile
        override fun read(file: File, maxBytes: Int): ByteArray? = try {
            val len = file.length()
            if (len !in 1L..maxBytes.toLong()) null
            else ByteArray(len.toInt()).also { DataInputStream(file.inputStream()).use { d -> d.readFully(it) } }
        } catch (_: Exception) { null }

        override fun write(file: File, bytes: ByteArray): Boolean {
            val tmp = File(file.parentFile, file.name + ".tmp")
            return try {
                tmp.writeBytes(bytes)
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: Exception) {
                tmp.delete()
                false
            }
        }

        override fun delete(file: File): Boolean = if (failDelete) false else {
            file.delete()
            !file.isFile
        }
    }

    private fun viewsStore(
        dir: File = temp.root,
        readKey: () -> SecretKey?,
        writeKey: () -> SecretKey = { readKey() ?: error("no key") },
        maxFiles: Int = SavedTaskViews.MAX_SCOPE_FILES,
        failDelete: Boolean = false
    ) = SavedTaskViews(
        dirProvider = { dir },
        readKey = readKey,
        writeKey = writeKey,
        io = Dispatchers.IO.limitedParallelism(1),
        store = testFileStore(failDelete),
        maxFiles = maxFiles
    )

    private fun sampleViews(): List<TaskView> = listOf(
        TaskView(
            "  Active work  ",
            TaskFilter(
                statuses = setOf(Group.ACTION, Group.RUNNING),
                pinnedOnly = true,
                projects = setOf("/work/app", ""),
                days = 7,
                sort = BoardSort.UPDATED_DESC
            )
        ),
        TaskView(
            "Custom range",
            TaskFilter(
                statuses = setOf(Group.ARCHIVED),
                start = LocalDate.of(2026, 12, 1),
                end = LocalDate.of(2026, 12, 31),
                sort = BoardSort.UPDATED_ASC
            )
        )
    )

    @Test fun temporarySelectionAndNamesStayScopedAndDeletionKeepsCriteria() = runBlocking {
        val key = newKey()
        val storage = viewsStore(readKey = { key })
        val state = BoardFilterState(storage)
        val filter = TaskFilter(statuses = setOf(Group.RUNNING), projects = setOf("/work/app"))
        val view = TaskView("Running", filter)
        state.apply("alice", "all", filter, null)
        assertEquals(filter, state.filter("alice", "all"))
        assertEquals(TaskFilter(), state.filter("bob", "all"))
        assertEquals(TaskFilter(), state.filter("alice", "device"))
        assertEquals(emptyList<TaskView>(), state.load("alice", "all"))
        assertEquals(TaskFilter(), BoardFilterState(storage).filter("alice", "all"))

        assertEquals(ViewReplaceResult.Applied(listOf(view)), state.replace("alice", "all", emptyList(), listOf(view)) { true })
        state.apply("alice", "all", filter, view.name)
        assertEquals(view.name, state.name("alice", "all"))
        assertNull(state.name("bob", "all"))
        assertEquals(listOf(view), BoardFilterState(storage).load("alice", "all"))
        assertEquals(ViewReplaceResult.Applied(emptyList()), state.replace("alice", "all", listOf(view), emptyList()) { true })
        assertNull(state.name("alice", "all"))
        assertEquals(filter, state.filter("alice", "all"))
        state.reset()
        assertEquals(TaskFilter(), state.filter("alice", "all"))
    }

    @Test fun staleOrRevokedEditorCannotOverwriteViewsAndLogoutClearsOnlyOneOwner() = runBlocking {
        val key = newKey()
        val state = BoardFilterState(viewsStore(readKey = { key }))
        val view = TaskView("Pinned", TaskFilter(pinnedOnly = true))
        val saved = listOf(view)
        for ((owner, scope) in listOf("alice" to "all", "alice" to "device", "bob" to "all")) {
            assertEquals(ViewReplaceResult.Applied(saved), state.replace(owner, scope, emptyList(), saved) { true })
        }
        state.apply("alice", "all", view.filter, view.name)
        assertEquals(
            ViewReplaceResult.Conflict(saved),
            state.replace("alice", "all", emptyList(), listOf(view.copy(name = "Stale"))) { true }
        )
        var checks = 0
        assertEquals(ViewReplaceResult.Inactive, state.replace("alice", "all", saved, emptyList()) { ++checks == 1 })
        assertEquals(saved, state.load("alice", "all"))
        assertEquals(view.name, state.name("alice", "all"))
        state.forget("alice")
        assertEquals(TaskFilter(), state.filter("alice", "all"))
        assertEquals(emptyList<TaskView>(), state.load("alice", "all"))
        assertEquals(emptyList<TaskView>(), state.load("alice", "device"))
        assertEquals(saved, state.load("bob", "all"))
    }

    @Test fun roundTripsEncryptedViewsAndHidesPlaintextOnDisk() = runBlocking {
        val key = newKey()
        val store = viewsStore(readKey = { key })
        assertEquals(emptyList<TaskView>(), store.read("owner-a", "all"))
        assertTrue(store.write("owner-a", "all", sampleViews()))

        val restored = requireNotNull(store.read("owner-a", "all"))
        assertEquals(2, restored.size)
        assertEquals("Active work", restored[0].name)
        assertEquals(setOf(Group.ACTION, Group.RUNNING), restored[0].filter.statuses)
        assertTrue(restored[0].filter.pinnedOnly)
        assertEquals(setOf("/work/app", ""), restored[0].filter.projects)
        assertEquals(7, restored[0].filter.days)
        assertEquals(BoardSort.UPDATED_DESC, restored[0].filter.sort)
        assertEquals("Custom range", restored[1].name)
        assertEquals(LocalDate.of(2026, 12, 1), restored[1].filter.start)
        assertEquals(LocalDate.of(2026, 12, 31), restored[1].filter.end)
        assertEquals(BoardSort.UPDATED_ASC, restored[1].filter.sort)

        val files = temp.root.listFiles().orEmpty()
        assertEquals(1, files.size)
        val raw = files.single().readBytes().decodeToString()
        assertFalse("owner-a" in files.single().name || "all" in files.single().name)
        assertFalse("Active work" in raw || "/work/app" in raw || "owner-a" in raw)

        assertTrue(store.write("owner-a", "all", emptyList()))
        assertEquals(emptyList<TaskView>(), store.read("owner-a", "all"))
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun isolatesAccountsAndScopesAndClearsOnlyTargetOwner() = runBlocking {
        val key = newKey()
        val store = viewsStore(readKey = { key })
        assertTrue(store.write("a/b", "c", listOf(TaskView("AB", TaskFilter()))))
        assertTrue(store.write("a", "b/c", listOf(TaskView("ABC", TaskFilter()))))
        assertTrue(store.write("a/b", "other", listOf(TaskView("AB2", TaskFilter()))))
        assertTrue(store.write("owner-2", "c", listOf(TaskView("O2", TaskFilter()))))

        assertEquals(listOf("AB"), store.read("a/b", "c")?.map { it.name })
        assertEquals(listOf("ABC"), store.read("a", "b/c")?.map { it.name })

        // Swapping ciphertext across accounts/scopes must fail AAD authentication.
        val bytes = SavedTaskViewsCodec.seal(sampleViews(), key, "owner-1", "device/1")!!
        assertNull(SavedTaskViewsCodec.open(bytes, key, "owner-2", "device/1"))
        assertNull(SavedTaskViewsCodec.open(bytes, key, "owner-1", "device/2"))
        assertNull(SavedTaskViewsCodec.open(bytes, newKey(), "owner-1", "device/1"))

        store.clear("a/b")
        assertEquals(emptyList<TaskView>(), store.read("a/b", "c"))
        assertEquals(emptyList<TaskView>(), store.read("a/b", "other"))
        assertEquals(listOf("ABC"), store.read("a", "b/c")?.map { it.name })
        assertEquals(listOf("O2"), store.read("owner-2", "c")?.map { it.name })
    }

    @Test fun returnsNullOnMissingKeyCorruptionOrTamperingAndSkipsUnknownConditions() = runBlocking {
        val key = newKey()
        val store = viewsStore(readKey = { key })
        assertTrue(store.write("owner", "all", sampleViews()))

        // Missing keystore key for existing file must be reported as failure (null), not empty.
        assertNull(viewsStore(readKey = { null }).read("owner", "all"))
        assertNull(viewsStore(readKey = { newKey() }).read("owner", "all"))

        // Tamper one ciphertext byte.
        val file = temp.root.listFiles()!!.single()
        val tampered = file.readBytes().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        file.writeBytes(tampered)
        assertNull(store.read("owner", "all"))

        // Oversized blob rejected.
        assertNull(SavedTaskViewsCodec.open(ByteArray(SavedTaskViewsCodec.MAX_BYTES + 1), key, "owner", "all"))

        // Encrypted payloads with unknown keys, missing required date keys, invalid status,
        // bad date, duplicates, or oversized arrays must fail closed (null), never widen or mix.
        fun sealRaw(viewsJson: JSONArray): ByteArray {
            val payload = JSONObject().put("v", 1).put("views", viewsJson).toString().toByteArray()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key)
                updateAAD("cindylite/saved-task-views/v1/5:owner/3:all".toByteArray())
            }
            return cipher.iv + cipher.doFinal(payload)
        }
        val good = JSONObject().put("name", "Valid").put("statuses", JSONArray().put("DONE"))
            .put("pinnedOnly", false).put("projects", JSONArray()).put("days", JSONObject.NULL)
            .put("start", JSONObject.NULL).put("end", JSONObject.NULL).put("sort", "UPDATED_DESC")
        assertEquals(listOf("Valid"), SavedTaskViewsCodec.open(sealRaw(JSONArray().put(good)), key, "owner", "all")?.map { it.name })
        assertEquals(emptyList<TaskView>(), SavedTaskViewsCodec.open(sealRaw(JSONArray()), key, "owner", "all"))
        val badArrays = listOf(
            JSONArray().put(good).put(JSONObject(good.toString()).put("name", "Future").put("tag", "secret")),
            JSONArray().put(JSONObject(good.toString()).apply { remove("days") }),
            JSONArray().put(JSONObject(good.toString()).apply { remove("start") }),
            JSONArray().put(JSONObject(good.toString()).apply { remove("end") }),
            JSONArray().put(JSONObject(good.toString()).put("statuses", JSONArray().put("PINNED"))),
            JSONArray().put(JSONObject(good.toString()).put("days", 7).put("start", "2027-01-01")),
            JSONArray().put(good).put(JSONObject(good.toString())),
            JSONArray().put("not-an-object"),
            JSONArray().apply { repeat(SavedTaskViewsCodec.MAX_VIEWS + 1) { put(JSONObject(good.toString()).put("name", "V$it")) } }
        )
        for (bad in badArrays) {
            assertNull(bad.toString(), SavedTaskViewsCodec.open(sealRaw(bad), key, "owner", "all"))
        }

        // Delete failure on empty write must report false instead of succeeding.
        val failingDelete = viewsStore(readKey = { key }, failDelete = true)
        assertFalse(failingDelete.write("owner", "all", emptyList()))

        // Corrupted directory path (regular file instead of directory) must fail with null/false.
        val badDir = temp.newFile("not-a-dir")
        val brokenDirStore = viewsStore(dir = badDir, readKey = { key })
        assertNull(brokenDirStore.read("owner", "all"))
        assertFalse(brokenDirStore.write("owner", "all", sampleViews()))
    }

    @Test fun enforcesViewCountNameUniquenessValidationAndScopeLimits() = runBlocking {
        val key = newKey()
        val store = viewsStore(readKey = { key }, maxFiles = 2)

        val twenty = (1..20).map { TaskView("View $it", TaskFilter(days = it)) }
        assertTrue(store.write("owner", "s1", twenty))
        assertEquals(20, store.read("owner", "s1")?.size)
        assertFalse(store.write("owner", "s1", twenty + TaskView("View 21", TaskFilter())))
        assertFalse(store.write("owner", "s1", listOf(TaskView("  ", TaskFilter()))))
        assertFalse(store.write("owner", "s1", listOf(TaskView("a".repeat(33), TaskFilter()))))
        assertFalse(store.write("owner", "s1", listOf(TaskView("Dup", TaskFilter()), TaskView(" Dup ", TaskFilter()))))
        assertFalse(store.write("owner", "s1", listOf(TaskView("Bad", TaskFilter(days = 0)))))
        assertFalse(store.write("owner", "s1", listOf(TaskView("Bad", TaskFilter(statuses = setOf(Group.PINNED))))))
        assertNull(store.read("", "all"))
        assertFalse(store.write("owner", "", twenty))

        // Scope cap blocks new scope while allowing overwrite of existing scope.
        assertTrue(store.write("owner", "s2", listOf(TaskView("Two", TaskFilter()))))
        assertFalse(store.write("owner", "s3", listOf(TaskView("Three", TaskFilter()))))
        assertTrue(store.write("owner", "s1", listOf(TaskView("OneUpdated", TaskFilter()))))
        assertEquals(listOf("OneUpdated"), store.read("owner", "s1")?.map { it.name })

        // Concurrent writes remain valid and readable.
        val jobs = (1..10).map { i ->
            async { store.write("owner", "s1", listOf(TaskView("C$i", TaskFilter(days = i)))) }
        }
        assertTrue(jobs.awaitAll().all { it })
        assertNotNull(store.read("owner", "s1"))
    }

    @Test fun staleSessionSyncsLatestWithoutReplayAndReturnsExactOutcomes() = runBlocking {
        val key = newKey()
        val store = viewsStore(readKey = { key })
        val state = BoardFilterState(store)
        val first = TaskView("First", TaskFilter(pinnedOnly = true))
        val other = TaskView("Other", TaskFilter(days = 7))
        val mine = TaskView("Mine", TaskFilter(statuses = setOf(Group.RUNNING)))
        val firstNewer = TaskView("First", TaskFilter(statuses = setOf(Group.DONE)))

        assertTrue(store.write("alice", "all", listOf(first)))
        var active = true
        val session = BoardViewSession(state, "alice", "all") { active }
        session.load()
        assertEquals(listOf(first), session.views)

        // Another operation adds "Other" after this sheet loaded.
        assertTrue(store.write("alice", "all", listOf(first, other)))
        // Direct return value is CONFLICT without needing Compose recomposition; no auto-replay.
        assertEquals(TaskViewWriteResult.CONFLICT, session.update { it + mine })
        assertEquals(listOf(first, other), session.views)
        assertEquals(listOf(first, other), store.read("alice", "all"))
        // Explicit user retry now succeeds against the refreshed snapshot.
        assertEquals(TaskViewWriteResult.SAVED, session.update { it + mine })
        assertEquals(listOf(first, other, mine), session.views)
        assertEquals(listOf(first, other, mine), store.read("alice", "all"))

        // Another operation replaces "First" with a newer same-named version.
        assertTrue(store.write("alice", "all", listOf(firstNewer, other, mine)))
        assertEquals(TaskViewWriteResult.CONFLICT, session.update { list -> list.filterNot { it.name == "First" } })
        assertEquals(listOf(firstNewer, other, mine), session.views)
        assertEquals(listOf(firstNewer, other, mine), store.read("alice", "all"))
        // Explicit delete retry removes the newer version only after user reviews it.
        assertEquals(TaskViewWriteResult.SAVED, session.update { list -> list.filterNot { it.name == "First" } })
        assertEquals(listOf(other, mine), session.views)
        assertEquals(listOf(other, mine), store.read("alice", "all"))

        // Saving a duplicate name against the refreshed snapshot refuses to overwrite.
        val dupAttempt = session.update { list ->
            if (list.any { it.name.trim() == "Other" }) list else list + TaskView("Other", TaskFilter(pinnedOnly = true))
        }
        assertEquals(TaskViewWriteResult.FAILED, dupAttempt)
        assertEquals(listOf(other, mine), store.read("alice", "all"))
    }

    @Test fun corruptedStoreReturnsUnavailableAndAccountSwitchReturnsInactive() = runBlocking {
        val key = newKey()
        val store = viewsStore(readKey = { key })
        val state = BoardFilterState(store)
        val initial = TaskView("Initial", TaskFilter(pinnedOnly = true))
        val newer = TaskView("Newer", TaskFilter(days = 14))
        val extra = TaskView("Extra", TaskFilter(statuses = setOf(Group.ACTION)))

        assertTrue(store.write("alice", "all", listOf(initial)))
        assertTrue(store.write("bob", "all", listOf(newer)))

        var active = true
        val session = BoardViewSession(state, "alice", "all") { active }
        session.load()
        assertEquals(listOf(initial), session.views)

        // Account switches before the stale write completes: returns INACTIVE and NEVER overwrites session.views.
        assertTrue(store.write("alice", "all", listOf(initial, newer)))
        active = false
        assertEquals(
            ViewReplaceResult.Inactive,
            state.replace("alice", "all", listOf(initial), listOf(initial, extra)) { active }
        )
        assertEquals(TaskViewWriteResult.INACTIVE, session.update { it + extra })
        assertEquals(listOf(initial), session.views)
        assertEquals(listOf(initial, newer), store.read("alice", "all"))
        assertEquals(listOf(newer), store.read("bob", "all"))

        // Account switches mid-flight (after authoritative read): returns Inactive, no refresh or write.
        var checksAfterRead = 0
        assertEquals(
            ViewReplaceResult.Inactive,
            state.replace("alice", "all", listOf(initial), listOf(initial, extra)) { ++checksAfterRead == 1 }
        )
        assertEquals(listOf(initial, newer), store.read("alice", "all"))

        // Account switches after write succeeds: returns Inactive and does not clear selection.
        state.apply("alice", "all", initial.filter, initial.name)
        var checksAfterWrite = 0
        assertEquals(
            ViewReplaceResult.Inactive,
            state.replace("alice", "all", listOf(initial, newer), listOf(newer)) { ++checksAfterWrite <= 2 }
        )
        assertEquals(initial.name, state.name("alice", "all"))

        // Delete write failure returns FAILED without clearing session.views.
        val failDeleteStore = viewsStore(readKey = { key }, failDelete = true)
        val failState = BoardFilterState(failDeleteStore)
        assertTrue(failDeleteStore.write("alice", "single", listOf(initial)))
        val failSession = BoardViewSession(failState, "alice", "single") { true }
        failSession.load()
        assertEquals(TaskViewWriteResult.FAILED, failSession.update { emptyList() })
        assertEquals(listOf(initial), failSession.views)

        // While active, tampering corrupts the file: returns UNAVAILABLE directly without recomposition.
        active = true
        val activeSession = BoardViewSession(state, "alice", "all") { active }
        activeSession.load()
        assertEquals(listOf(newer), activeSession.views)
        val aliceFile = File(temp.root, SavedTaskViewsCodec.hash("alice") + "." + SavedTaskViewsCodec.hash("all"))
        val tampered = aliceFile.readBytes().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        aliceFile.writeBytes(tampered)
        assertEquals(TaskViewWriteResult.UNAVAILABLE, activeSession.update { it + extra })
        assertNull(activeSession.views)
        assertNull(store.read("alice", "all"))
        // Temporary selection remains usable even when persisted views are corrupted.
        val tempFilter = TaskFilter(statuses = setOf(Group.RUNNING))
        state.apply("alice", "all", tempFilter, null)
        assertEquals(tempFilter, state.filter("alice", "all"))
    }

    @Test fun normalUpdateDoesOneReadAndOneWriteWithNoExtraIo() = runBlocking {
        val key = newKey()
        var reads = 0
        var writes = 0
        val backing = testFileStore()
        val countingStore = object : ViewFileStore {
            override fun exists(file: File) = backing.exists(file)
            override fun read(file: File, maxBytes: Int): ByteArray? {
                reads++
                return backing.read(file, maxBytes)
            }
            override fun write(file: File, bytes: ByteArray): Boolean {
                writes++
                return backing.write(file, bytes)
            }
            override fun delete(file: File) = backing.delete(file)
        }
        val storage = SavedTaskViews(
            dirProvider = { temp.root },
            readKey = { key },
            writeKey = { key },
            io = Dispatchers.IO.limitedParallelism(1),
            store = countingStore
        )
        val state = BoardFilterState(storage)
        val v1 = TaskView("One", TaskFilter(pinnedOnly = true))
        val v2 = TaskView("Two", TaskFilter(days = 7))
        assertTrue(storage.write("alice", "all", listOf(v1)))
        reads = 0; writes = 0

        val session = BoardViewSession(state, "alice", "all") { true }
        session.load()
        assertEquals(1, reads)
        assertEquals(0, writes)

        reads = 0; writes = 0
        assertEquals(TaskViewWriteResult.SAVED, session.update { it + v2 })
        assertEquals(1, reads)
        assertEquals(1, writes)
        assertEquals(listOf(v1, v2), session.views)
    }
}
