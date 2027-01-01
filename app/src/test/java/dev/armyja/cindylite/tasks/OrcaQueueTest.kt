package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class OrcaQueueTest : LocalizedTest() {
    private fun labels(
        sender: String? = null, session: String? = null, display: String? = null,
        autoBridge: Boolean? = null, batch: Any? = null
    ) = JSONObject().put("kind", "orca").apply {
        if (sender != null) put("senderLabel", sender)
        if (session != null) put("senderSessionId", session)
        if (display != null) put("displayText", display)
        if (autoBridge != null) put("autoBridge", autoBridge)
        if (batch != null) put("autoBridgeBatchCount", batch)
    }

    private fun item(
        id: String, text: String = "HIDDEN ENGINE INSTRUCTIONS",
        chatContent: Any? = "安全聊天正文",
        persistedContent: Any? = JSONObject().put("text", "安全聊天正文").toString(),
        origin: JSONObject? = null, extra: JSONObject.() -> Unit = {}
    ) = JSONObject().put("clientId", id).put("text", text)
        .put("persistedContent", persistedContent)
        .put("model", "model").put("effort", "").put("workingDir", "/project").put("permissionMode", "ask")
        .put("createOpts", JSONObject().put("agentKind", "codex").put("model", "model"))
        .put("chatMessage", JSONObject().put("clientId", id).put("role", "user").put("content", chatContent))
        .apply { if (origin != null) put("origin", origin); extra() }

    private fun projection(
        vararg rows: JSONObject, seq: Long = 1L, holdCapable: Boolean = false,
        extra: JSONObject.() -> Unit = {}
    ) = JSONObject().put("sessionId", "s").put("queuePaused", false).put("turnInProgress", true)
        .put("pendingQueue", JSONArray(rows.toList()))
        .put("queueSnapshot", JSONObject().put("host", "host").put("sequence", seq))
        .put("clearBoundaryMs", 72L)
        .apply {
            if (holdCapable) put("queueHoldPerMessage", true)
            extra()
        }

    private fun entry(data: JSONObject, index: Int = 0) = TaskQueue.parse("s", data).entries[index]

    private fun member(
        id: String, sessionId: String, role: String = "developer", label: String = role,
        target: WorkerTarget = WorkerTarget.Local(sessionId)
    ) = WorkerMember(
        id = id, sessionId = sessionId, role = role, label = label, status = "idle", agent = "codex",
        model = "fast", title = null,
        deviceId = (target as? WorkerTarget.Remote)?.deviceId,
        remoteSessionId = (target as? WorkerTarget.Remote)?.remoteSessionId,
        deviceName = null, target = target
    )

    private suspend fun rejected(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected rejected queue operation, got $error", error is IOException)
    }

    @Test fun queueSourceUsesStructuredFieldsAndSafeVisibleTextOnly() {
        val persisted = JSONObject().put("orcaSource", "worker").put("content", "持久正文")
            .toString()
        val display = entry(projection(item("display", chatContent = "聊天正文", persistedContent = persisted,
            origin = labels(sender = "质量与门禁", session = "worker-session", display = "显示正文"))))
        assertEquals("Worker · 质量与门禁", display.orcaAuthor)
        assertEquals("worker-session", display.orcaSenderSessionId)
        assertEquals("显示正文", display.text)
        assertFalse(display.canEdit)
        assertTrue(display.canCancel && display.canSteer)

        val longBody = "第一段\n\n" + "详细报告。".repeat(5000)
        val saved = entry(projection(item("saved", text = "SECRET PROMPT",
            persistedContent = JSONObject().put("orcaSource", "worker").put("content", longBody),
            origin = labels(session = "saved-session"))))
        assertEquals("Worker", saved.orcaAuthor)
        assertEquals("saved-session", saved.orcaSenderSessionId)
        assertEquals(longBody, saved.text)
        assertFalse(saved.text.contains("SECRET PROMPT"))
        assertFalse(saved.canEdit)

        val lead = entry(projection(item("lead",
            persistedContent = JSONObject().put("orcaSource", "lead").put("content", "Lead 正文"),
            origin = labels(session = "lead-session"))))
        assertEquals("Lead", lead.orcaAuthor)
        assertEquals("Lead 正文", lead.text)
        assertEquals("lead-session", lead.orcaSenderSessionId)

        val batch = entry(projection(item("batch",
            origin = labels(sender = "质量与门禁", session = "batch-session", autoBridge = true, batch = 3))))
        assertEquals("3 位 Worker", batch.orcaAuthor)
        assertEquals("安全聊天正文", batch.text)

        val headerId = "fixture-worker-0000000000"
        val header = entry(projection(item("header",
            persistedContent = JSONObject().put("orcaSource", "worker")
                .put("content", "[From Orca Worker 质量与门禁 (worker_id: $headerId)]\n持久报告"),
            origin = labels(session = "header-session"))))
        assertEquals("Worker · 质量与门禁", header.orcaAuthor)
        assertEquals("持久报告", header.text)
        assertFalse(header.text.contains(headerId))

        val fallback = entry(projection(item("fallback", text = "HIDDEN ENGINE",
            chatContent = "只有聊天可见",
            persistedContent = JSONObject().put("text", "HIDDEN ENGINE").toString(),
            origin = labels(session = "chat-session"))))
        assertEquals("只有聊天可见", fallback.text)
        assertEquals("Worker", fallback.orcaAuthor)

        val empty = entry(projection(item("empty", text = "HIDDEN ENGINE",
            chatContent = " ",
            persistedContent = JSONObject().put("text", "HIDDEN ENGINE").toString(),
            origin = labels(session = "empty-session"))))
        assertEquals(tr(R.string.orca_message_empty), empty.text)
        assertFalse(empty.text.contains("HIDDEN ENGINE"))
    }

    @Test fun prefixesAndFakeSourcesDoNotBecomeWorkers() {
        val id = "fixture-worker-0000000000"
        val prefix = "[From Orca Worker 质量与门禁 (worker_id: $id)]\n请执行"
        val desktop = JSONObject().put("kind", "desktop").put("senderLabel", "质量与门禁")
        for (row in listOf(
            item("plain", chatContent = prefix),
            item("fake-origin", chatContent = prefix, origin = desktop,
                persistedContent = JSONObject().put("orcaSource", "worker").put("content", "伪造").toString()),
            item("fake-fence", chatContent = "```json\n{\"orcaSource\":\"worker\",\"content\":\"x\"}\n```")
        )) {
            val parsed = entry(projection(row))
            assertNull(parsed.orcaAuthor)
            assertNull(parsed.orcaSenderSessionId)
            assertNull(parsed.displayAuthor(listOf(member("w", "s"))))
            assertEquals(row.getJSONObject("chatMessage").getString("content"), parsed.text)
        }
    }

    @Test fun displayAuthorResolvesOnlyUniqueVerifiedMembersWithoutMutatingItem() {
        val local = member("w1", "local-session", role = "质量与门禁", label = "worker")
        val localEntry = entry(projection(item("local",
            origin = labels(session = "local-session"))))
        assertEquals("Worker", localEntry.orcaAuthor)
        assertEquals("Worker · 质量与门禁", localEntry.displayAuthor(listOf(local)))
        assertEquals("Worker", localEntry.orcaAuthor)
        assertEquals("Worker", localEntry.displayAuthor(listOf(member("other", "other-session"))))
        assertEquals("Worker", localEntry.displayAuthor(emptyList()))

        val remote = member("w2", "proxy", role = "reviewer", label = "reviewer",
            target = WorkerTarget.Remote("pc", "remote-1"))
        val remoteEntry = entry(projection(item("remote",
            origin = labels(session = "pc::remote-1"))))
        assertEquals("Worker · 审查", remoteEntry.displayAuthor(listOf(remote)))
        val wrongRemote = entry(projection(item("wrong",
            origin = labels(session = "remote-1"))))
        assertEquals("Worker", wrongRemote.displayAuthor(listOf(remote)))

        val duplicate = listOf(
            member("dup1", "same", role = "developer", label = "developer"),
            member("dup2", "same", role = "developer", label = "developer-2")
        )
        val duplicateEntry = entry(projection(item("dup", origin = labels(session = "same"))))
        assertEquals("Worker", duplicateEntry.displayAuthor(duplicate))

        val named = entry(projection(item("named", origin = labels(sender = "质量与门禁", session = "same"))))
        val lead = entry(projection(item("lead", origin = labels(sender = "Lead", session = "same"))))
        val batch = entry(projection(item("batch",
            origin = labels(session = "same", autoBridge = true, batch = 2))))
        assertEquals("Worker · 质量与门禁", named.displayAuthor(listOf(local)))
        assertEquals("Lead", lead.displayAuthor(listOf(local)))
        assertEquals("2 位 Worker", batch.displayAuthor(listOf(local)))
    }

    @Test fun toggleHoldPausesAndReleasesExactlyOneEntryWithExactArguments() = runTest {
        var current = projection(item("q"), item("other"), seq = 1L, holdCapable = true)
        val requests = mutableListOf<Pair<String, JSONArray>>()
        val queue = TaskQueue { channel, args ->
            requests += channel to JSONArray(args.toString())
            when (channel) {
                "maker:input:get-projection" -> current
                "maker:input:set-hold" -> {
                    if (args.length() == 2) {
                        current = projection(item("q").put("held", true), item("other"), seq = 2L, holdCapable = true)
                    } else {
                        assertEquals("q", args.getJSONObject(2).getString("releaseClientId"))
                        current = projection(item("q"), item("other"), seq = 3L, holdCapable = true)
                    }
                    current
                }
                else -> error("unexpected queue RPC $channel")
            }
        }
        val target = queue.read("s").entries.first()
        assertTrue(target.canToggleHold)
        assertFalse(target.held)
        val paused = queue.toggleHold("s", target)
        assertTrue(paused.entries.first().held)
        assertFalse(paused.entries[1].held)
        val pauseCall = requests.last { it.first == "maker:input:set-hold" }.second
        assertEquals(2, pauseCall.length())
        assertEquals("s", pauseCall.getString(0))
        assertEquals("q", pauseCall.getString(1))

        val heldItem = paused.entries.first()
        assertTrue(heldItem.canToggleHold)
        val released = queue.toggleHold("s", heldItem)
        assertFalse(released.entries.first().held)
        assertFalse(released.entries[1].held)
        val releaseCall = requests.last { it.first == "maker:input:set-hold" }.second
        assertEquals(3, releaseCall.length())
        assertEquals("s", releaseCall.getString(0))
        assertTrue(releaseCall.isNull(1))
        val releaseOptions = releaseCall.getJSONObject(2)
        assertEquals(1, releaseOptions.length())
        assertEquals("q", releaseOptions.getString("releaseClientId"))
    }

    @Test fun holdRequiresCapabilityAndRejectsUnsafeOrGlobalReplies() = runTest {
        val noCapability = projection(item("q"), seq = 1L)
        assertFalse(entry(noCapability).canToggleHold)
        var writes = 0
        val disabled = TaskQueue { channel, _ ->
            if (channel == "maker:input:get-projection") noCapability else {
                writes++
                error("hold must be disabled without capability")
            }
        }
        rejected { disabled.toggleHold("s", entry(noCapability)) }
        assertEquals(0, writes)

        for (state in listOf(
            projection(item("q"), holdCapable = true).put("steeringQueueClientIds", JSONArray().put("q")),
            projection(item("q"), holdCapable = true).put("queueEditLocks", JSONArray().put("q")),
            projection(item("q"), holdCapable = true).put("queueInteractionLocks", JSONArray().put("busy")),
            projection(item("q"), holdCapable = true).put("queueAbortPending", true)
        )) {
            assertFalse(entry(state).canToggleHold)
        }

        val globalPause = projection(item("q").put("held", false), item("other").put("held", false),
            seq = 1L, holdCapable = true)
        val globalPauseReply = projection(item("q").put("held", true), item("other").put("held", true),
            seq = 2L, holdCapable = true)
        rejected {
            TaskQueue { channel, _ ->
                if (channel == "maker:input:get-projection") globalPause else globalPauseReply
            }.toggleHold("s", entry(globalPause))
        }

        val globalRelease = projection(item("q").put("held", true), item("other").put("held", true),
            seq = 1L, holdCapable = true)
        val globalReleaseReply = projection(item("q"), item("other"),
            seq = 2L, holdCapable = true)
        rejected {
            TaskQueue { channel, _ ->
                if (channel == "maker:input:get-projection") globalRelease else globalReleaseReply
            }.toggleHold("s", entry(globalRelease))
        }

        for (reply in listOf(
            projection(item("q").put("held", true), item("other"), seq = 1L, holdCapable = true),
            projection(item("q"), item("other"), seq = 2L, holdCapable = true),
            projection(item("q").put("held", true), item("other"), seq = 2L, holdCapable = true)
                .apply { getJSONObject("queueSnapshot").put("host", "changed") },
            projection(item("q").put("held", true), item("other"), seq = 2L, holdCapable = true)
                .put("clearBoundaryMs", 99L)
        )) {
            rejected {
                TaskQueue { channel, _ ->
                    if (channel == "maker:input:get-projection") globalPause else reply
                }.toggleHold("s", entry(globalPause))
            }
        }

        val stale = entry(globalPause)
        val changed = projection(item("q").put("held", true), item("other"), seq = 1L, holdCapable = true)
        rejected {
            TaskQueue { channel, _ ->
                if (channel == "maker:input:get-projection") changed else error("stale item must not write")
            }.toggleHold("s", stale)
        }
    }

    @Test fun moveFirstUsesRawIndexAnchorAndRejectsUnexpectedOrStaleReplies() = runTest {
        val hidden = JSONObject().put("clientId", "question-reply:answered:hidden").put("text", "hidden")
        var current = projection(hidden, item("a"), item("b"), item("c"), seq = 1L)
        val moveCalls = mutableListOf<JSONArray>()
        val queue = TaskQueue { channel, args ->
            when (channel) {
                "maker:input:get-projection" -> current
                "maker:input:move" -> {
                    moveCalls += JSONArray(args.toString())
                    current = projection(hidden, item("c"), item("a"), item("b"), seq = 2L)
                    current
                }
                else -> error("unexpected RPC $channel")
            }
        }
        val before = queue.read("s")
        assertEquals(listOf("a", "b", "c"), before.entries.map { it.clientId })
        assertFalse(before.entries[0].canMoveFirst)
        assertTrue(before.entries[1].canMoveFirst)
        assertTrue(before.entries[2].canMoveFirst)
        assertEquals("a", before.entries[2].queueHeadId)
        assertEquals("b", before.entries[2].queuePredecessorId)

        val moved = queue.moveFirst("s", before.entries[2])
        assertEquals(listOf("c", "a", "b"), moved.entries.map { it.clientId })
        val call = moveCalls.single()
        assertEquals(4, call.length())
        assertEquals("s", call.getString(0))
        assertEquals("c", call.getString(1))
        assertEquals(1, call.getInt(2))
        val anchor = call.getJSONObject(3)
        assertEquals(1, anchor.length())
        assertEquals("a", anchor.getString("beforeClientId"))

        val firstBusy = projection(item("a"), item("b"), seq = 1L, extra = {
            put("queueEditLocks", JSONArray().put("a"))
        })
        assertFalse(entry(firstBusy).canMoveFirst)
        val only = projection(item("a"), seq = 1L)
        assertFalse(entry(only).canMoveFirst)
        rejected {
            TaskQueue { _, _ -> error("first item must not move") }.moveFirst("s", entry(only))
        }

        val stale = entry(projection(item("a"), item("b"), seq = 1L), 1)
        rejected {
            TaskQueue { channel, _ ->
                if (channel == "maker:input:get-projection") {
                    projection(item("a"), item("b", text = "changed"), seq = 1L)
                } else error("stale move must not write")
            }.moveFirst("s", stale)
        }

        val staleHead = entry(projection(item("a"), item("b"), item("c"), seq = 1L), 2)
        rejected {
            TaskQueue { channel, _ ->
                if (channel == "maker:input:get-projection") {
                    projection(item("x"), item("a"), item("b"), item("c"), seq = 1L)
                } else error("changed head must not move")
            }.moveFirst("s", staleHead)
        }

        val stalePredecessor = entry(projection(item("a"), item("b"), item("c"), seq = 1L), 2)
        rejected {
            TaskQueue { channel, _ ->
                if (channel == "maker:input:get-projection") {
                    projection(item("a"), item("x"), item("c"), seq = 1L)
                } else error("changed predecessor must not move")
            }.moveFirst("s", stalePredecessor)
        }

        val base = projection(item("a"), item("b"), item("c"), seq = 1L)
        val target = entry(base, 2)
        for (reply in listOf(
            projection(item("a"), item("c"), item("b"), seq = 2L),
            projection(item("c"), item("b"), item("a"), seq = 2L),
            projection(item("c"), item("a"), seq = 2L),
            projection(item("c"), item("a"), item("b"), seq = 1L),
            projection(item("c"), item("a"), item("b"), seq = 2L)
                .apply { getJSONObject("queueSnapshot").put("host", "changed") },
            projection(item("c"), item("a"), item("b"), seq = 2L).put("clearBoundaryMs", 99L)
        )) {
            rejected {
                TaskQueue { channel, _ ->
                    if (channel == "maker:input:get-projection") base else reply
                }.moveFirst("s", target)
            }
        }
    }

    @Test fun collaborativeRowsDisallowEditKeepSourceOnSteerAndNeverRestoreDraftOnCancel() = runTest {
        val origin = labels(sender = "质量与门禁", session = "worker-session", display = "协同正文")
        val row = item("orca", text = "HIDDEN ENGINE INSTRUCTIONS", chatContent = "安全聊天正文",
            persistedContent = """{"text":"安全聊天正文","orcaSource":"worker","content":"协同正文"}""",
            origin = origin)
        val data = projection(row, seq = 1L)
        val collaborative = entry(data)
        assertEquals("协同正文", collaborative.text)
        assertEquals("Worker · 质量与门禁", collaborative.orcaAuthor)
        assertFalse(collaborative.canEdit)
        assertTrue(collaborative.canSteer && collaborative.canCancel)

        val requests = mutableListOf<String>()
        val queue = TaskQueue { channel, args ->
            requests += channel
            when (channel) {
                "maker:input:get-projection" -> data
                "maker:input:steer" -> {
                    val stored = args.getJSONObject(1)
                    assertEquals("orca", stored.getString("clientId"))
                    assertEquals("orca", stored.getJSONObject("origin").getString("kind"))
                    assertEquals("质量与门禁", stored.getJSONObject("origin").getString("senderLabel"))
                    assertEquals(row.getString("persistedContent"), stored.getString("persistedContent"))
                    assertEquals("HIDDEN ENGINE INSTRUCTIONS", stored.getString("text"))
                    val options = args.getJSONObject(2)
                    assertTrue(options.getBoolean("removeFromQueue"))
                    assertTrue(options.getBoolean("touchUserSend"))
                    true
                }
                "maker:input:remove" -> {
                    assertEquals("orca", args.getString(1))
                    projection(seq = 2L).put("withdrawnQueueClientIds", JSONArray().put("orca"))
                }
                else -> error("unexpected queue RPC $channel")
            }
        }
        queue.steer("s", collaborative)
        rejected { queue.edit("s", collaborative) { "改后" } }
        assertTrue(requests.none { it == "maker:input:set-edit-lock" || it == "maker:input:update-text" })
        val withdrawn = queue.cancel("s", collaborative)
        assertEquals("", withdrawn.text)
        assertTrue(withdrawn.snapshot.entries.isEmpty())

        val normalRow = item("normal", text = "保留文字", chatContent = "保留文字",
            persistedContent = JSONObject().put("text", "保留文字").toString())
        val normalData = projection(normalRow, seq = 1L)
        val normal = entry(normalData)
        assertNull(normal.orcaAuthor)
        assertEquals("保留文字", normal.text)
        assertTrue(normal.canEdit && normal.canCancel)
        val normalQueue = TaskQueue { channel, args ->
            when (channel) {
                "maker:input:get-projection" -> normalData
                "maker:input:remove" -> {
                    assertEquals("normal", args.getString(1))
                    projection(seq = 2L).put("withdrawnQueueClientIds", JSONArray().put("normal"))
                }
                else -> error("unexpected normal queue RPC $channel")
            }
        }
        assertEquals("保留文字", normalQueue.cancel("s", normal).text)
    }
}
