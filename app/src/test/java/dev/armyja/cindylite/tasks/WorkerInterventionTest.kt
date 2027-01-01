package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class WorkerInterventionTest : LocalizedTest() {
    private val lead = "lead-session"
    private val leadDevice = "lead-device"
    private val owner = "account-owner"

    private class FakeRpc(private val handler: suspend (String, JSONArray) -> Any?) : TaskRpc {
        val channels = CopyOnWriteArrayList<String>()
        override suspend fun invoke(channel: String, args: JSONArray): Any? {
            channels += channel
            return handler(channel, args)
        }
    }

    private suspend fun until(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) {
                yield()
                delay(1)
            }
        }
    }

    private fun localMember(id: String = "w1", sessionId: String = "worker-local", status: String = "idle"): JSONObject =
        JSONObject().put("id", id).put("sessionId", sessionId).put("role", "developer").put("label", "dev")
            .put("status", status).put("leadSessionId", lead)
            .put("session", JSONObject().put("id", sessionId).put("orcaLeadSessionId", lead)
                .put("agentKind", "acp").put("model", "default").put("title", "Worker task"))

    private fun remoteMember(): JSONObject = JSONObject()
        .put("id", "w2").put("sessionId", "proxy-remote").put("role", "reviewer").put("label", "rev")
        .put("status", "running").put("leadSessionId", lead)
        .put("session", JSONObject().put("id", "proxy-remote").put("orcaLeadSessionId", lead))
        .put("executionDevice", JSONObject().put("deviceId", "pc2").put("deviceName", "Other")
            .put("remoteSessionId", "worker-remote"))

    private fun localSessionRow(
        sessionId: String = "worker-local",
        status: String = "active",
        agent: String = "acp",
        provider: String? = "acp-plugin:gemini:cli",
        role: String? = "worker",
        leadSession: String? = lead,
        device: String? = leadDevice,
        running: Boolean = false
    ): JSONObject = JSONObject().put("id", sessionId).put("status", status).put("source", "desktop")
        .put("agentKind", agent).put("model", "default").put("workingDir", "/work")
        .apply {
            if (provider != null) put("providerId", provider)
            if (role != null) put("orcaRole", role)
            if (leadSession != null) put("orcaLeadSessionId", leadSession)
            if (device != null) put("deviceLinkDeviceId", device)
            if (running) put("activeTurnStartedAt", 1000L).put("lastTurnEndedAt", 0L).put("clearedAt", 0L)
        }

    private fun remoteSessionRow(
        role: String? = "worker",
        agent: String = "codex",
        provider: String? = null,
        status: String = "active"
    ): JSONObject = JSONObject().put("id", "worker-remote").put("status", status).put("source", "desktop")
        .put("agentKind", agent).put("model", "sample").put("workingDir", "/work")
        .put("orcaRemoteLead", JSONObject().put("leadDeviceId", leadDevice).put("leadSessionId", lead))
        .apply {
            if (role != null) put("orcaRole", role)
            if (provider != null) put("providerId", provider)
        }

    private fun projection(
        sessionId: String,
        entries: JSONArray = JSONArray(),
        paused: Boolean = false,
        running: Boolean = false,
        sequence: Long = 1
    ): JSONObject = JSONObject().put("sessionId", sessionId)
        .put("pendingQueue", entries)
        .put("queuePaused", paused)
        .put("turnInProgress", running)
        .put("queueSnapshot", JSONObject().put("host", "host").put("sequence", sequence))

    private fun queuedRow(clientId: String = "q1", text: String = "queued text"): JSONObject =
        JSONObject().put("clientId", clientId).put("sessionId", "worker-local").put("text", text)
            .put("persistedContent", JSONObject().put("text", text).put("images", JSONArray())
                .put("files", JSONArray()).toString())
            .put("chatMessage", JSONObject().put("clientId", clientId).put("role", "user").put("content", text))
            .put("createOpts", JSONObject()).put("model", "default").put("workingDir", "/work")

    private val localWorker = WorkerMember(
        "w1", "worker-local", "developer", "dev", "idle", "acp", "default", "Worker task",
        null, null, null, WorkerTarget.Local("worker-local")
    )
    private val remoteWorker = WorkerMember(
        "w2", "proxy-remote", "reviewer", "rev", "running", "codex", "sample", null,
        "pc2", "worker-remote", "Other", WorkerTarget.Remote("pc2", "worker-remote")
    )

    private fun preview(token: Long, worker: WorkerMember, leadSession: String = lead): WorkerPreview =
        WorkerPreview(token, leadSession, worker, worker.target, "Worker task",
            connected = true, loading = false, suspended = false)

    private fun key(workerId: String, workerSessionId: String, target: WorkerTarget): String =
        workerInputDraftKey(owner, leadDevice, lead, workerId, workerSessionId, target)

    @Test fun pureDraftKeysAndStoreAreScopedByAccountHostMemberAndTarget() {
        val localKey = key("w1", "s1", WorkerTarget.Local("worker-local"))
        val otherOwner = workerInputDraftKey("other-account", leadDevice, lead, "w1", "s1", WorkerTarget.Local("worker-local"))
        val otherHost = workerInputDraftKey(owner, "other-pc", lead, "w1", "s1", WorkerTarget.Local("worker-local"))
        val otherTarget = key("w1", "s1", WorkerTarget.Remote("pc2", "worker-remote"))
        assertEquals(4, setOf(localKey, otherOwner, otherHost, otherTarget).size)
        assertEquals("worker-remote", WorkerTarget.Remote("pc2", "worker-remote").executionSessionId())
        assertNull(WorkerTarget.Unavailable(R.string.worker_unavailable_remote_device).executionSessionId())

        val store = WorkerDraftStore(limit = 2)
        store.write("a", "first")
        store.write("b", "second")
        assertEquals("first", store.read("a"))
        store.write("c", "third")
        assertTrue(store.read("b").isEmpty())
        assertEquals("first", store.read("a"))
        store.write("a", "  ")
        assertTrue(store.read("a").isEmpty())
        store.write("b", "second")
        store.clear()
        assertTrue(store.read("b").isEmpty())
    }

    @Test fun localAcpWorkerSendUsesVerifiedUserInputProtocolAndClearsOnlyAfterReceipt() = runBlocking {
        val enqueues = AtomicInteger()
        var enqueuedSession: String? = null
        var enqueuedAgentKind: String? = null
        var enqueuedText: String? = null
        var seq = 0L
        val rpc = FakeRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> {
                    assertEquals(lead, args.getString(0))
                    JSONArray().put(localMember())
                }
                "local-db:sessions:get" -> {
                    assertEquals("worker-local", args.getString(0))
                    localSessionRow()
                }
                "maker:input:get-projection" -> {
                    assertEquals("worker-local", args.getString(0))
                    projection("worker-local", sequence = ++seq)
                }
                "maker:input:enqueue" -> {
                    enqueues.incrementAndGet()
                    enqueuedSession = args.getString(0)
                    val item = args.getJSONObject(1)
                    enqueuedText = item.getString("text")
                    enqueuedAgentKind = item.getJSONObject("createOpts").getString("agentKind")
                    val opts = args.getJSONObject(2)
                    assertTrue(opts.getLong("sendAtMs") > 0)
                    JSONObject().put("sessionId", "worker-local").put("accepted", true)
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(1, localWorker)
        var accepted = 0
        engine.selectPreview(p, key("w1", "worker-local", p.target))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { null }
        until { engine.queue != null }
        engine.updateDraft(p, "  hello worker  ")
        engine.send(p) { accepted++ }
        until { accepted == 1 && !engine.busy }
        assertEquals("", engine.draft)
        assertNull(engine.issue)
        assertEquals(1, enqueues.get())
        assertEquals("worker-local", enqueuedSession)
        assertEquals("hello worker", enqueuedText)
        // Mobile human input uses claude-code for ACP; the desktop resolves the session's engine.
        assertEquals("claude-code", enqueuedAgentKind)
        assertFalse(rpc.channels.any { it.contains("dispatch-ui-assignment") })
        assertTrue(rpc.channels.contains("local-db:orca-workflows:list-workers-by-lead"))
        assertTrue(rpc.channels.count { it == "local-db:sessions:get" } >= 2)
        engine.closePreview(clearDrafts = true)
    }

    @Test fun remoteWorkerSendOnlyUsesTargetRpcAndRemoteSession() = runBlocking {
        var enqueuedSession: String? = null
        val leadRpc = FakeRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(remoteMember())
                else -> error("Lead RPC must not receive $channel")
            }
        }
        val targetRpc = FakeRpc { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> {
                    assertEquals("worker-remote", args.getString(0))
                    remoteSessionRow()
                }
                "maker:input:get-projection" -> projection("worker-remote", sequence = 1)
                "maker:input:enqueue" -> {
                    enqueuedSession = args.getString(0)
                    JSONObject().put("sessionId", "worker-remote").put("accepted", true)
                }
                else -> error("Unexpected remote RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(9, remoteWorker)
        var accepted = 0
        engine.selectPreview(p, key("w2", "proxy-remote", p.target))
        engine.bind(p, key("w2", "proxy-remote", p.target), owner, leadDevice, leadRpc, targetRpc) { null }
        until { engine.queue != null }
        engine.updateDraft(p, "remote help")
        engine.send(p) { accepted++ }
        until { accepted == 1 && !engine.busy }
        assertEquals("worker-remote", enqueuedSession)
        assertEquals("", engine.draft)
        assertEquals(listOf("local-db:orca-workflows:list-workers-by-lead"), leadRpc.channels)
        assertFalse(targetRpc.channels.contains("local-db:orca-workflows:list-workers-by-lead"))
        assertEquals(1, targetRpc.channels.count { it == "maker:input:enqueue" })
        engine.closePreview(clearDrafts = true)
    }

    @Test fun remoteBuddyAndAttachmentUseTheWorkersPeerEvenAfterResume() = runBlocking {
        val host = AttachmentTest.Desktop()
        val leadRpc = FakeRpc { channel, _ ->
            assertEquals("local-db:orca-workflows:list-workers-by-lead", channel)
            JSONArray().put(remoteMember())
        }
        val written = mutableListOf<JSONObject>()
        val targetRpc = FakeRpc { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> remoteSessionRow()
                "maker:remote-resources:list" -> mentionRoster()
                "device-link:file-peer" -> host.invoke(channel, args)
                "maker:input:get-projection" -> projection("worker-remote")
                "maker:input:enqueue" -> {
                    assertEquals("worker-remote", args.getString(0))
                    written += args.getJSONObject(1)
                    JSONObject().put("sessionId", "worker-remote").put("accepted", true)
                }
                else -> error("Unexpected remote RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this, fileTransferAllowed = { true })
        val p = preview(9, remoteWorker)
        val key = key("w2", "proxy-remote", p.target)
        val tag = BuddyReference(0, 4, "bot_2", "Mia")
        val file = TaskAttachment("note.md", "text/markdown", "example".toByteArray())
        engine.bind(p, key, owner, leadDevice, leadRpc, targetRpc) { null }
        assertEquals("bot_2", engine.mentionBuddies(p).single().id)
        engine.updateDraft(p, "@Mia help", listOf(tag))
        engine.addFile(p, file)
        engine.suspendActive()
        val resumed = p.copy(token = 12)
        engine.bind(resumed, key, owner, leadDevice, leadRpc, targetRpc) { null }
        assertEquals(listOf(tag), engine.references)
        assertSame(file, engine.files.single())
        engine.send(resumed) {}
        until { !engine.busy }
        assertNull(engine.issue)
        val row = written.single()
        assertEquals("[Mia](cindy://bot/bot_2) help", row.getString("text"))
        val persisted = JSONObject(row.getString("persistedContent"))
        assertEquals("bot_2", persisted.getJSONArray("agentReferences").getJSONObject(0).getString("botId"))
        assertEquals("note.md", persisted.getJSONArray("files").getJSONObject(0).getString("name"))
        assertTrue(engine.references.isEmpty() && engine.files.isEmpty() && engine.draft.isEmpty())
        assertEquals(listOf("caps", "stream-open", "begin", "write", "finish", "close"), host.events)
        engine.addFile(resumed, file)
        engine.send(resumed) {}
        until { !engine.busy }
        assertEquals("", written[1].getString("text"))
        assertFalse(written[1].has("agentReferences"))
        engine.closePreview(true)
    }

    @Test fun workerUploadRequiresEncryptionAndAStableTargetUntilEnqueue() = runBlocking {
        var encrypted = false
        var reachable = true
        val host = AttachmentTest.Desktop().apply { beforeWrite = { reachable = false } }
        val leadRpc = FakeRpc { channel, _ ->
            assertEquals("local-db:orca-workflows:list-workers-by-lead", channel)
            if (reachable) JSONArray().put(remoteMember()) else JSONArray()
        }
        val targetRpc = FakeRpc { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> remoteSessionRow()
                "device-link:file-peer" -> host.invoke(channel, args)
                "maker:input:get-projection" -> projection("worker-remote")
                else -> error("unexpected write $channel")
            }
        }
        val engine = WorkerInterventionEngine(this, fileTransferAllowed = { encrypted })
        val p = preview(4, remoteWorker)
        val file = TaskAttachment("note.md", "text/markdown", "sample".toByteArray())
        engine.bind(p, key("w2", "proxy-remote", p.target), owner, leadDevice, leadRpc, targetRpc) { null }
        engine.addFile(p, file)
        assertTrue(engine.files.isEmpty())
        encrypted = true
        engine.addFile(p, file)
        engine.send(p) { fail("stale member accepted") }
        until { !engine.busy }
        assertNotNull(engine.issue)
        assertEquals(host.uploads.keys.toList(), host.cancelled)
        assertEquals("close", host.events.last())
        assertFalse("maker:input:enqueue" in targetRpc.channels)
        assertSame(file, engine.files.single())
        engine.selectPreview(preview(5, localWorker), key("w1", "worker-local", localWorker.target))
        assertTrue(engine.files.isEmpty())
        engine.addFile(p, file)
        assertTrue(engine.files.isEmpty())
        engine.closePreview(true)
    }

    @Test fun switchingMembersKeepsDraftsAndRejectsLateQueueOrActions() = runBlocking {
        val gate = CompletableDeferred<JSONObject>()
        val oldQueueRead = AtomicInteger()
        val enqueueA = AtomicInteger()
        val rpc = FakeRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(localMember())
                "local-db:sessions:get" -> localSessionRow()
                "maker:input:get-projection" -> {
                    val session = args.getString(0)
                    if (session == "worker-a") {
                        oldQueueRead.incrementAndGet()
                        gate.await()
                    } else projection("worker-b", sequence = 7)
                }
                "maker:input:enqueue" -> {
                    enqueueA.incrementAndGet()
                    JSONObject().put("sessionId", "worker-a").put("accepted", true)
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val a = localWorker.copy(sessionId = "worker-a", target = WorkerTarget.Local("worker-a"))
        val b = localWorker.copy(id = "w-b", sessionId = "worker-b", target = WorkerTarget.Local("worker-b"))
        val pA = preview(1, a).copy(leadSessionId = lead)
        val pB = preview(2, b)
        val keyA = key("w1", "worker-a", pA.target)
        val keyB = key("w-b", "worker-b", pB.target)
        engine.selectPreview(pA, keyA)
        engine.bind(pA, keyA, owner, leadDevice, rpc, rpc) { null }
        engine.updateDraft(pA, "draft A")
        engine.selectPreview(pB, keyB)
        engine.bind(pB, keyB, owner, leadDevice, rpc, rpc) { null }
        until { engine.queue?.sessionId == "worker-b" }
        engine.updateDraft(pB, "draft B")
        gate.complete(projection("worker-a", sequence = 1))
        repeat(5) { yield() }
        assertEquals("worker-b", engine.queue?.sessionId)

        // A callback/action for the old preview cannot write or overwrite the new draft.
        val before = rpc.channels.count { it == "maker:input:enqueue" }
        engine.send(pA) {}
        repeat(5) { yield() }
        assertEquals(before, rpc.channels.count { it == "maker:input:enqueue" })
        assertEquals("draft B", engine.draft)
        assertEquals(0, enqueueA.get())

        val pA2 = preview(3, a)
        engine.selectPreview(pA2, keyA)
        assertEquals("draft A", engine.draft)
        engine.selectPreview(pB.copy(token = 4), keyB)
        assertEquals("draft B", engine.draft)
        engine.closePreview(clearDrafts = true)
    }

    @Test fun foregroundLossOnFinalSessionReadCannotEnqueue() = runBlocking {
        var reads = 0
        var blocked: String? = null
        val rpc = FakeRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(localMember())
                "local-db:sessions:get" -> localSessionRow().also {
                    if (++reads == 2) blocked = "foreground lost"
                }
                "maker:input:get-projection" -> projection("worker-local", sequence = 1)
                "maker:input:enqueue" -> error("Stale scope at enqueue")
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(6, localWorker)
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { blocked }
        try {
            engine.updateDraft(p, "keep me")
            engine.send(p)
            until { !engine.busy }
            assertEquals(2, reads)
            assertFalse("Enqueued after losing foreground", "maker:input:enqueue" in rpc.channels)
            assertEquals("keep me", engine.draft)
            assertEquals("foreground lost", engine.issue)
        } finally {
            engine.closePreview()
        }
    }

    @Test fun immediateVerificationFailureReleasesBusyFlag() = runBlocking {
        val rpc = FakeRpc { channel, _ -> when (channel) {
            "maker:input:get-projection" -> projection("worker-local", sequence = 1)
            "local-db:orca-workflows:list-workers-by-lead" -> JSONArray()
            else -> error("Unexpected RPC $channel")
        } }
        val p = preview(7, localWorker)
        val engine = WorkerInterventionEngine(CoroutineScope(coroutineContext + Dispatchers.Unconfined))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { null }
        try {
            engine.updateDraft(p, "retry later")
            engine.send(p)
            until { engine.issue != null }
            assertFalse("Failure finished before publication of the action job", engine.busy)
            assertEquals("retry later", engine.draft)
            assertFalse("maker:input:enqueue" in rpc.channels)
        } finally {
            engine.closePreview()
        }
    }

    @Test fun blockedOrRejectedVerificationNeverWritesAndKeepsDraft() = runBlocking {
        var guard: String? = null
        val rpc = FakeRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(localMember())
                "local-db:sessions:get" -> localSessionRow()
                "maker:input:get-projection" -> projection("worker-local", sequence = 1)
                "maker:input:enqueue" -> error("No write should be attempted")
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(5, localWorker)
        engine.selectPreview(p, key("w1", "worker-local", p.target))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { guard }
        until { engine.queue != null }
        engine.updateDraft(p, "keep me")
        guard = "foreground required"
        engine.send(p) {}
        assertEquals("keep me", engine.draft)
        assertEquals("foreground required", engine.issue)
        assertTrue(rpc.channels.none { it == "local-db:orca-workflows:list-workers-by-lead" })

        guard = null
        val rejected = FakeRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(localMember())
                "local-db:sessions:get" -> localSessionRow(status = "archived")
                else -> error("Unexpected RPC $channel")
            }
        }
        engine.closePreview()
        engine.selectPreview(p, key("w1", "worker-local", p.target))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rejected, rejected) { null }
        until { engine.queue == null } // queue read is allowed; target verification happens on write
        engine.updateDraft(p, "keep me")
        engine.send(p) {}
        until { !engine.busy && engine.issue != null }
        assertEquals("keep me", engine.draft)
        assertNotNull(engine.issue)
        assertFalse(rejected.channels.contains("maker:input:enqueue"))
        engine.closePreview(clearDrafts = true)
    }

    @Test fun failedSendIsNotRetriedAndFailedStopDoesNotClaimSuccess() = runBlocking {
        val enqueues = AtomicInteger()
        val stops = AtomicInteger()
        val rpc = FakeRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(localMember())
                "local-db:sessions:get" -> localSessionRow(running = true)
                "maker:input:get-projection" -> projection("worker-local", running = true, sequence = 1)
                "maker:input:enqueue" -> {
                    enqueues.incrementAndGet()
                    throw IOException("timeout")
                }
                "maker:input:stop" -> {
                    stops.incrementAndGet()
                    throw IOException("timeout")
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(6, localWorker)
        engine.selectPreview(p, key("w1", "worker-local", p.target))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { null }
        until { engine.queue != null }
        engine.updateDraft(p, "preserve on failure")
        engine.send(p) {}
        until { !engine.busy && engine.issue != null }
        assertEquals("preserve on failure", engine.draft)
        assertEquals(1, enqueues.get())
        assertEquals(0, stops.get())

        var stopped = 0
        engine.stop(p) { stopped++ }
        until { !engine.busy && stops.get() == 1 }
        assertEquals(1, stops.get())
        assertEquals(0, stopped)
        assertEquals("preserve on failure", engine.draft)
        assertNotNull(engine.issue)
        engine.closePreview(clearDrafts = true)
    }

    @Test fun stopOnlyWritesAfterVerifyingRunningTarget() = runBlocking {
        var running = true
        var stopCalls = 0
        var stopSession: String? = null
        val rpc = FakeRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(
                    localMember(status = if (running) "running" else "idle")
                )
                "local-db:sessions:get" -> localSessionRow(running = running)
                "maker:input:get-projection" -> projection("worker-local", running = running, sequence = 1)
                "maker:input:stop" -> {
                    stopCalls++
                    stopSession = args.getString(0)
                    assertTrue(args.getJSONObject(1).getBoolean("keepQueue"))
                    assertTrue(args.getJSONObject(1).getBoolean("pauseQueue"))
                    JSONObject()
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(7, localWorker)
        engine.selectPreview(p, key("w1", "worker-local", p.target))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { null }
        until { engine.queue != null }
        engine.updateDraft(p, "stop draft")
        var stopped = 0
        engine.stop(p) { stopped++ }
        until { stopped == 1 && !engine.busy }
        assertEquals("worker-local", stopSession)
        assertEquals(1, stopCalls)
        assertEquals("stop draft", engine.draft)

        running = false
        engine.stop(p) { stopped++ }
        until { !engine.busy }
        repeat(5) { yield() }
        assertEquals(1, stopCalls)
        assertEquals(1, stopped)
        assertNotNull(engine.issue)
        assertEquals("stop draft", engine.draft)
        engine.closePreview(clearDrafts = true)
    }

    @Test fun queueCancelRestoresOwnDraftOnlyAndStaleItemCannotWrite() = runBlocking {
        var seq = 0L
        var entries = JSONArray().put(queuedRow())
        var removeCalls = 0
        val rpc = FakeRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(localMember())
                "local-db:sessions:get" -> localSessionRow()
                "maker:input:get-projection" ->
                    projection("worker-local", entries = entries, running = true, sequence = ++seq)
                "maker:input:remove" -> {
                    removeCalls++
                    assertEquals("worker-local", args.getString(0))
                    assertEquals("q1", args.getString(1))
                    entries = JSONArray()
                    JSONObject().put("sessionId", "worker-local").put("pendingQueue", entries)
                        .put("withdrawnQueueClientIds", JSONArray().put("q1"))
                        .put("turnInProgress", true)
                        .put("queueSnapshot", JSONObject().put("host", "host").put("sequence", ++seq))
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(8, localWorker)
        engine.selectPreview(p, key("w1", "worker-local", p.target))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { null }
        until { engine.queue?.entries?.singleOrNull()?.clientId == "q1" }
        val item = engine.queue!!.entries.single()
        engine.updateDraft(p, "draft before cancel")
        engine.cancel(p, item)
        until { removeCalls == 1 && !engine.busy }
        assertEquals("draft before cancel\nqueued text", engine.draft)
        assertEquals(1, removeCalls)
        assertTrue(engine.queue?.entries.orEmpty().isEmpty())

        // A stale queue item from the old snapshot must not be sent to the host.
        engine.cancel(p, item)
        assertEquals(1, removeCalls)
        assertNotNull(engine.issue)
        assertEquals("draft before cancel\nqueued text", engine.draft)
        engine.closePreview(clearDrafts = true)
    }

    @Test fun queueSteerUsesVerifiedTargetRowAndDoesNotCallLeadInput() = runBlocking {
        var seq = 0L
        var entries = JSONArray().put(queuedRow())
        var steerCalls = 0
        val rpc = FakeRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(localMember())
                "local-db:sessions:get" -> localSessionRow()
                "maker:input:get-projection" -> {
                    val running = steerCalls == 0
                    projection("worker-local", entries = entries, running = running, sequence = ++seq)
                }
                "maker:input:steer" -> {
                    steerCalls++
                    assertEquals("worker-local", args.getString(0))
                    assertEquals("q1", args.getJSONObject(1).getString("clientId"))
                    val opts = args.getJSONObject(2)
                    assertTrue(opts.getBoolean("removeFromQueue"))
                    assertTrue(opts.getBoolean("touchUserSend"))
                    entries = JSONArray()
                    true
                }
                "maker:worker:dispatch-ui-assignment" -> error("Must not dispatch as Lead")
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(10, localWorker)
        engine.selectPreview(p, key("w1", "worker-local", p.target))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { null }
        until { engine.queue?.entries?.singleOrNull()?.clientId == "q1" }
        val item = engine.queue!!.entries.single()
        engine.updateDraft(p, "keep steering draft")
        var accepted = 0
        engine.steer(p, item) { accepted++ }
        until { accepted == 1 && !engine.busy }
        assertEquals(1, steerCalls)
        assertEquals("keep steering draft", engine.draft)
        assertFalse(rpc.channels.contains("maker:worker:dispatch-ui-assignment"))
        engine.closePreview(clearDrafts = true)
    }

    @Test fun queueOperationBlockedDuringFinalProjectionCannotWrite() = runBlocking {
        var projections = 0
        val blocked = java.util.concurrent.atomic.AtomicReference<String?>(null)
        var steerCalls = 0
        val rpc = FakeRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(localMember())
                "local-db:sessions:get" -> localSessionRow()
                "maker:input:get-projection" -> {
                    projections++
                    if (projections >= 2) blocked.set("lost during final projection")
                    projection("worker-local", entries = JSONArray().put(queuedRow()),
                        running = true, sequence = projections.toLong())
                }
                "maker:input:steer" -> {
                    steerCalls++
                    error("Stale queue projection write")
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val engine = WorkerInterventionEngine(this)
        val p = preview(11, localWorker)
        engine.selectPreview(p, key("w1", "worker-local", p.target))
        engine.bind(p, key("w1", "worker-local", p.target), owner, leadDevice, rpc, rpc) { blocked.get() }
        try {
            until { engine.queue?.entries?.singleOrNull()?.clientId == "q1" }
            val item = engine.queue!!.entries.single()
            engine.updateDraft(p, "keep on projection failure")
            var accepted = 0
            engine.steer(p, item) { accepted++ }
            until { !engine.busy && engine.issue != null }
            assertTrue(projections >= 2)
            assertEquals(0, steerCalls)
            assertFalse("maker:input:steer" in rpc.channels)
            assertEquals("keep on projection failure", engine.draft)
            assertEquals(0, accepted)
            assertEquals("lost during final projection", engine.issue)
        } finally {
            engine.closePreview(clearDrafts = true)
        }
    }

    @Test fun ordinarySendStillRejectsWorkersWhileVerifiedWorkerPathRejectsMislabelledRows() = runBlocking {
        val verified = VerifiedWorker(localWorker, Task("worker-local", "Worker task", "/work", "acp",
            "default", 0, false, ""))

        val ordinary = FakeRpc { channel, _ ->
            when (channel) {
                "local-db:sessions:get" -> localSessionRow()
                else -> error("Unexpected RPC $channel")
            }
        }
        val ordinaryError = runCatching {
            TaskApi(ordinary).send("worker-local", "not allowed")
        }.exceptionOrNull()
        assertTrue(ordinaryError is IOException)
        assertEquals(listOf("local-db:sessions:get"), ordinary.channels)
        assertFalse(ordinary.channels.contains("maker:input:enqueue"))

        val conflict = FakeRpc { channel, _ ->
            when (channel) {
                "local-db:sessions:get" -> localSessionRow().put("remoteHostId", "ssh-host")
                else -> error("Unexpected RPC $channel")
            }
        }
        val rejected = runCatching {
            TaskApi(conflict).sendWorker(verified, "worker-local", "not sent", lead, leadDevice)
        }.exceptionOrNull()
        assertTrue(rejected is IOException)
        assertFalse(conflict.channels.contains("maker:input:enqueue"))
    }
}
