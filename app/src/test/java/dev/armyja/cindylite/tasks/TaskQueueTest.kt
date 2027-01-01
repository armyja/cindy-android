package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskQueueTest : LocalizedTest() {
    private fun item(id: String = "q", text: String = "保留这段文字") = JSONObject()
        .put("clientId", id).put("text", "[engine context] $text")
        .put("persistedContent", JSONObject().put("text", text).toString())
        .put("model", "model").put("effort", "").put("workingDir", "/project").put("permissionMode", "ask")
        .put("createOpts", JSONObject().put("agentKind", "codex").put("model", "model"))
        .put("chatMessage", JSONObject().put("clientId", id).put("role", "user").put("content", text))

    private fun projection(vararg rows: JSONObject, seq: Long = 1L) = JSONObject()
        .put("sessionId", "s").put("queuePaused", false).put("turnInProgress", true)
        .put("pendingQueue", JSONArray(rows.toList()))
        .put("queueSnapshot", JSONObject().put("host", "host").put("sequence", seq))
        .put("clearBoundaryMs", 72L)

    private fun entry(data: JSONObject) = TaskQueue.parse("s", data).entries.single()

    private fun editable(text: String = "原文") = item(text = text).put("text", text)
        .put("files", JSONArray().put(JSONObject().put("id", "photo")))

    @Test fun editingLocksOneRowAndKeepsPositionIdAndFiles() = runTest {
        val first = projection(item("first"), editable(), item("last"))
        var current = first
        val calls = mutableListOf<String>()
        var holder: String? = null
        val queue = TaskQueue { channel, args ->
            calls += channel
            assertEquals("s", args.getString(0))
            if (channel != "maker:input:get-projection") assertEquals("q", args.getString(1))
            when (channel) {
                "maker:input:get-projection" -> current
                "maker:input:set-edit-lock" -> {
                    val options = args.getJSONObject(3)
                    assertEquals(72L, options.getLong("expectedClearBoundaryMs"))
                    if (args.getBoolean(2)) {
                        holder = options.getString("editLockId")
                        current = projection(item("first"), editable(), item("last"), seq = 2)
                            .put("queueEditLocks", JSONArray().put("q")).put("editLockId", holder)
                    } else {
                        assertEquals(holder, options.getString("editLockId"))
                        current = projection(item("first"), editable("改后"), item("last"), seq = 4)
                    }
                    current
                }
                "maker:input:update-text" -> {
                    assertEquals("改后", args.getString(2))
                    assertEquals(0, args.getJSONArray(3).length())
                    assertEquals(0, args.getJSONArray(4).length())
                    assertEquals(72L, args.getJSONObject(5).getLong("expectedClearBoundaryMs"))
                    projection(item("first"), editable("改后"), item("last"), seq = 3)
                }
                else -> error("Edit must never enqueue or remove a message")
            }
        }
        val target = TaskQueue.parse("s", first).entries[1]
        assertTrue(target.canEdit && target.hasAttachments)
        assertEquals("改后", queue.edit("s", target) {
            assertFalse(TaskQueue.parse("s", current).entries[1].canEdit)
            " 改后 "
        })
        assertEquals(listOf("maker:input:get-projection", "maker:input:set-edit-lock",
            "maker:input:get-projection", "maker:input:update-text", "maker:input:set-edit-lock"), calls)
    }

    @Test fun dismissedEditsAndConcurrentChangesAlwaysReleaseOurOwnLock() = runTest {
        for (mode in listOf("dismiss", "dispatch", "edit", "cleared", "rejected", "wrongLock", "cancel", "lostFile")) {
            var current = projection(editable())
            var unlocked = false
            var holder = ""
            var writes = 0
            val queue = TaskQueue { channel, args ->
                when (channel) {
                    "maker:input:get-projection" -> current
                    "maker:input:set-edit-lock" -> {
                        val lockId = args.getJSONObject(3).getString("editLockId")
                        if (args.getBoolean(2)) {
                            holder = lockId
                            current = projection(editable(), seq = 2).put("queueEditLocks", JSONArray().put("q"))
                                .put("editLockId", if (mode == "wrongLock") "other" else holder)
                        } else {
                            assertEquals(holder, lockId)
                            unlocked = true
                        }
                        current
                    }
                    "maker:input:update-text" -> {
                        writes++
                        if (mode == "lostFile") projection(editable("改后").put("files", JSONArray().put("other")), seq = 3)
                        else projection(editable(), seq = 3)
                    }
                    else -> error("unexpected write")
                }
            }
            val result = runCatching {
                queue.edit("s", entry(current)) {
                    when (mode) {
                        "dismiss" -> return@edit null
                        "dispatch" -> current = projection(seq = 3)
                        "edit" -> current.put("pendingQueue", JSONArray().put(editable("在别处修改")))
                        "cleared" -> current.put("clearBoundaryMs", 99L)
                        "cancel" -> throw kotlinx.coroutines.CancellationException()
                    }
                    "改后"
                }
            }
            assertEquals(mode, mode == "dismiss", result.isSuccess)
            assertEquals(mode, if (mode in listOf("rejected", "lostFile")) 1 else 0, writes)
            assertTrue(mode, unlocked)
        }
    }

    @Test fun textEditingRejectsExpandedPromptsAndStructuredReferences() {
        assertFalse(entry(projection(item())).canEdit)
        for (field in listOf("agentReferences", "slashCommandRanges", "pastedTextRanges", "sessionRefs")) {
            assertFalse(entry(projection(editable().put(field, JSONArray().put("ref")))).canEdit)
        }
        assertFalse(entry(projection(editable()).put("queueEditLocks", JSONArray().put("q"))).canEdit)
    }

    private suspend fun rejected(block: suspend () -> Unit) {
        val cause = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected a rejected queue operation, got $cause", cause is IOException)
    }

    @Test fun acceptedEnqueueCanStillBePendingAndDispatchIsNotPending() = runTest {
        val data = projection(item(), item("dispatch"), item("withdrawn"),
            item("remote-exec-bg:internal"), item("question-reply:answered:x"))
            .put("accepted", true)
            .put("withdrawnQueueClientIds", JSONArray().put("withdrawn"))
            .put("unsentInputs", JSONArray().put(JSONObject().put("item", item("retained"))))
        data.getJSONObject("queueSnapshot").put("dispatchClientId", "dispatch")
        val queue = TaskQueue { channel, args ->
            assertEquals("maker:input:get-projection", channel)
            assertEquals(1, args.length())
            assertEquals("s", args.getString(0))
            data
        }
        val snapshot = queue.read("s")
        assertEquals(true, snapshot.accepted)
        assertEquals(true, snapshot.running)
        assertEquals("host", snapshot.host)
        assertEquals(1L, snapshot.sequence)
        val user = snapshot.entries.single()
        assertEquals("q", user.clientId)
        assertEquals("保留这段文字", user.text)
        assertTrue(user.canSteer && user.canCancel)
        assertFalse(snapshot.toString().contains(user.text))
    }

    @Test fun onlyVisibleTextIsUsedForCompactAndAutomatedItems() {
        val compact = JSONObject().put("clientId", "a").put("text", "internal")
            .put("persistedContent", """{"text":"草稿","images":[{"url":"ref"}]}""")
        val first = entry(projection(compact))
        assertEquals("草稿", first.text)
        assertTrue(first.hasAttachments)
        assertFalse(first.canSteer)
        val opaque = entry(projection(JSONObject().put("clientId", "x").put("text", "internal")))
        assertTrue(opaque.text.isEmpty())
        assertFalse(opaque.canSteer || opaque.canCancel)
        val automatic = entry(projection(item().put("origin", JSONObject().put("kind", "scheduler"))))
        assertTrue(automatic.text.isEmpty())
        assertFalse(automatic.canSteer || automatic.canCancel)
        val chat = item().put("persistedContent", """{"text":"different"}""")
        assertEquals("保留这段文字", entry(projection(chat)).text)
    }

    @Test fun malformedOrCrossSessionProjectionsCannotDriveTheQueue() = runTest {
        for (invalid in listOf(null, JSONArray(), JSONObject().put("sessionId", "s"),
            projection(item()).put("sessionId", "other"), projection(item(), item()))) {
            rejected { TaskQueue.parse("s", invalid) }
        }
        val other = item("other").put("sessionId", "other")
        val mismatched = item("mismatch").apply { getJSONObject("chatMessage").put("clientId", "wrong") }
        val data = projection(item(), other, mismatched)
        assertEquals("q", entry(data).clientId)
        val queue = TaskQueue { _, _ -> error("foreign item must be rejected locally") }
        rejected { queue.cancel("other", entry(data)) }
        rejected { queue.steer("other", entry(data)) }
    }

    @Test fun steerRechecksTheServerRowAndNeverCreatesAnotherMessage() = runTest {
        val row = item().put("files", JSONArray().put(JSONObject().put("id", "file")))
        val data = projection(row)
        val channels = mutableListOf<String>()
        val queue = TaskQueue { channel, args ->
            channels.add(channel)
            assertEquals("s", args.getString(0))
            when (channel) {
                "maker:input:get-projection" -> data
                "maker:input:steer" -> {
                    val stored = args.getJSONObject(1)
                    assertEquals("q", stored.getString("clientId"))
                    assertEquals("file", stored.getJSONArray("files").getJSONObject(0).getString("id"))
                    assertEquals("model", stored.getJSONObject("createOpts").getString("model"))
                    val options = args.getJSONObject(2)
                    assertTrue(options.getBoolean("removeFromQueue"))
                    assertTrue(options.getBoolean("touchUserSend"))
                    assertEquals(72L, options.getLong("expectedClearBoundaryMs"))
                    true
                }
                else -> error("unexpected RPC")
            }
        }
        queue.steer("s", entry(data))
        assertEquals(listOf("maker:input:get-projection", "maker:input:steer"), channels)
    }

    @Test fun readOnlyAndLockedRowsAreNeverSteered() = runTest {
        val data = listOf(
            projection(item()).put("steerUnsupported", true),
            projection(item()).put("turnInProgress", false),
            projection(item()).put("queuePaused", true),
            projection(item()).put("queueEditLocks", JSONArray().put("q")),
            projection(item()).put("steeringQueueClientIds", JSONArray().put("q")),
            projection(item()).put("queueInteractionLocks", JSONArray().put("approval")),
            projection(item()).put("queueAbortPending", true),
            projection(item().put("held", true))
        )
        val queue = TaskQueue { _, _ -> error("disabled row sent a request") }
        for (state in data) {
            val row = entry(state)
            assertFalse(row.canSteer)
            rejected { queue.steer("s", row) }
        }
    }

    @Test fun disappearanceEditsAndDispatchBetweenRenderAndTapStopWrites() = runTest {
        fun file(id: String) = item().put("files", JSONArray().put(JSONObject().put("id", id)))
        val prior = entry(projection(file("one")))
        for (fresh in listOf(
            projection(), projection(file("two")), projection(item(text = "edited")),
            projection(file("one")).put("queueEditLocks", JSONArray().put("q")),
            projection(file("one")).put("clearBoundaryMs", 80L),
            projection(file("one")).apply { getJSONObject("queueSnapshot").put("dispatchClientId", "q") }
        )) {
            val queue = TaskQueue { channel, _ ->
                assertEquals("maker:input:get-projection", channel)
                fresh
            }
            rejected { queue.steer("s", prior) }
            rejected { queue.cancel("s", prior) }
        }
    }

    @Test fun explicitBuddyCanBeSteeredOrRestoredOnWithdrawalWithoutDroppingItsId() = runTest {
        val tags = listOf(BuddyReference(0, 4, "bot_2", "Mia"))
        val wire = buddyPrompt("@Mia help", tags, listOf(Buddy("bot_2", "Mia", "")))
        val row = item(text = wire.text).put("agentReferences", wire.references)
            .put("persistedContent", JSONObject().put("text", wire.text).put("agentReferences", wire.references).toString())
        val data = projection(row)
        var steered = false
        val queue = TaskQueue { channel, args ->
            when (channel) {
                "maker:input:get-projection" -> data
                "maker:input:steer" -> {
                    assertEquals("bot_2", args.getJSONObject(1).getJSONArray("agentReferences").getJSONObject(0).getString("botId"))
                    steered = true
                    true
                }
                "maker:input:remove" -> projection(seq = 2).put("withdrawnQueueClientIds", JSONArray().put("q"))
                else -> error("unexpected RPC")
            }
        }
        queue.steer("s", entry(data))
        assertTrue(steered)
        val result = queue.cancel("s", entry(data))
        assertEquals("@Mia help", result.text)
        assertEquals(tags, result.buddyReferences)
        row.put("sessionRefs", JSONArray().put("task"))
        assertFalse(entry(data).canSteer)
        assertFalse(entry(data).canCancel)
    }

    @Test fun withdrawalNeedsPositiveEvidenceAndReturnsOnlyVisibleText() = runTest {
        val data = projection(item().put("files", JSONArray().put("file")))
        val queue = TaskQueue { channel, args ->
            when (channel) {
                "maker:input:get-projection" -> data
                "maker:input:remove" -> {
                    assertEquals("s", args.getString(0))
                    assertEquals("q", args.getString(1))
                    assertEquals(72L, args.getJSONObject(2).getLong("expectedClearBoundaryMs"))
                    projection(item("rest"), seq = 2L).put("withdrawnQueueClientIds", JSONArray().put("q"))
                }
                else -> error("unexpected RPC")
            }
        }
        val result = queue.cancel("s", entry(data))
        assertEquals("保留这段文字", result.text)
        assertEquals("rest", result.snapshot.entries.single().clientId)
        assertFalse(result.toString().contains(result.text))
    }

    @Test fun racingOrStaleWithdrawalReceiptsDoNotRestoreTheDraft() = runTest {
        fun removed() = projection(seq = 2L).put("withdrawnQueueClientIds", JSONArray().put("q"))
        val data = projection(item())
        for (receipt in listOf(
            projection(seq = 2L), removed().put("sessionId", "other"),
            removed().put("inputDeliveryCancelled", false),
            removed().put("pendingQueue", JSONArray().put(item())),
            removed().apply { getJSONObject("queueSnapshot").put("host", "changed") },
            removed().apply { getJSONObject("queueSnapshot").put("sequence", 1L) },
            removed().apply { getJSONObject("queueSnapshot").put("dispatchClientId", "q") }
        )) {
            var writes = 0
            val queue = TaskQueue { channel, _ ->
                if (channel == "maker:input:get-projection") data else {
                    assertEquals("maker:input:remove", channel)
                    writes++
                    receipt
                }
            }
            rejected { queue.cancel("s", entry(data)) }
            assertEquals(1, writes)
        }
    }

    @Test fun resumeRequiresAnExplicitCurrentPauseAndConfirmedReply() = runTest {
        var current = projection(item())
        var writes = 0
        val queue = TaskQueue { channel, args ->
            if (channel == "maker:input:get-projection") current else {
                assertEquals("maker:input:resume", channel)
                assertEquals("s", args.getString(0))
                assertTrue(args.getJSONObject(1).getBoolean("resumeExecution"))
                writes++
                projection(seq = 2L)
            }
        }
        rejected { queue.resume("s") }
        current = projection(item().put("held", true))
        rejected { queue.resume("s") }
        assertEquals(0, writes)
        current = projection(item()).put("queuePaused", true)
        queue.resume("s")
        current = projection(item()).put("queueInteractionLocks", JSONArray().put("execution-pause"))
        queue.resume("s")
        assertEquals(2, writes)
    }

    @Test fun concurrentTapsAndUnconfirmedSteerNeverRetryOrEnqueue() = runTest {
        val data = projection(item())
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var writes = 0
        val queue = TaskQueue { channel, _ ->
            if (channel == "maker:input:get-projection") data else {
                assertEquals("maker:input:steer", channel)
                writes++
                started.complete(Unit)
                finish.await()
                false
            }
        }
        val prior = entry(data)
        val first = async { rejected { queue.steer("s", prior) } }
        started.await()
        try { rejected { queue.cancel("s", prior) } } finally { finish.complete(Unit) }
        first.await()
        assertEquals(1, writes)
    }
}
