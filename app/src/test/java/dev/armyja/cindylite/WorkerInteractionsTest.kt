package dev.armyja.cindylite

import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerPreview
import dev.armyja.cindylite.tasks.WorkerTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

private fun TestScope.settle() {
    testScheduler.advanceUntilIdle()
}

class WorkerInteractionsTest : LocalizedTest() {
    private val lead = "lead-session"
    private val leadDevice = "lead-device"
    private val owner = "account-owner"
    private val localSession = "worker-local"
    private val remoteProxy = "proxy-remote"
    private val remoteSession = "worker-remote"
    private val remoteDevice = "pc2"

    private class FakeRpc(private val handler: suspend (String, JSONArray) -> Any?) : TaskRpc {
        val channels = CopyOnWriteArrayList<String>()
        override suspend fun invoke(channel: String, args: JSONArray): Any? {
            channels += channel
            return handler(channel, args)
        }
    }

    private fun localMember(id: String = "w1", sessionId: String = localSession): JSONObject = JSONObject()
        .put("id", id).put("sessionId", sessionId).put("role", "developer").put("label", "dev")
        .put("status", "idle").put("leadSessionId", lead)
        .put("session", JSONObject().put("id", sessionId).put("orcaLeadSessionId", lead)
            .put("agentKind", "codex").put("model", "sample").put("title", "Worker task"))

    private fun remoteMember(): JSONObject = JSONObject()
        .put("id", "w2").put("sessionId", remoteProxy).put("role", "reviewer").put("label", "rev")
        .put("status", "running").put("leadSessionId", lead)
        .put("session", JSONObject().put("id", remoteProxy).put("orcaLeadSessionId", lead))
        .put("executionDevice", JSONObject().put("deviceId", remoteDevice).put("deviceName", "Other")
            .put("remoteSessionId", remoteSession))

    private fun localSessionRow(sessionId: String = localSession): JSONObject = JSONObject()
        .put("id", sessionId).put("status", "active").put("agentKind", "codex").put("model", "sample")
        .put("workingDir", "/work").put("orcaRole", "worker").put("orcaLeadSessionId", lead)
        .put("deviceLinkDeviceId", leadDevice)

    private fun remoteSessionRow(): JSONObject = JSONObject()
        .put("id", remoteSession).put("status", "active").put("agentKind", "codex").put("model", "sample")
        .put("workingDir", "/work").put("orcaRole", "worker")
        .put("orcaRemoteLead", JSONObject().put("leadDeviceId", leadDevice).put("leadSessionId", lead))

    private fun localWorker(id: String = "w1", sessionId: String = localSession): WorkerMember =
        WorkerMember(id, sessionId, "developer", "dev", "idle", "codex", "sample", "Worker task",
            null, null, null, WorkerTarget.Local(sessionId))

    private val remoteWorker: WorkerMember
        get() = WorkerMember("w2", remoteProxy, "reviewer", "rev", "running", "codex", "sample", null,
            remoteDevice, remoteSession, "Other", WorkerTarget.Remote(remoteDevice, remoteSession))

    private fun preview(token: Long, worker: WorkerMember, leadSession: String = lead): WorkerPreview =
        WorkerPreview(token, leadSession, worker, worker.target, "Worker task",
            connected = true, loading = false, suspended = false)

    private fun permissionItem(
        id: String,
        sessionId: String? = null,
        deviceId: String? = null
    ): JSONObject {
        val request = JSONObject()
            .put("kind", "permission").put("requestId", id)
            .put("toolName", "Read").put("input", JSONObject().put("file_path", "/work/a"))
            .put("description", "Read file")
        if (sessionId != null) request.put("sessionId", sessionId)
        if (deviceId != null) request.put("sourceDeviceId", deviceId)
        return JSONObject().put("request", request)
    }

    private fun questionItem(id: String, question: String = "Which?"): JSONObject {
        val request = JSONObject()
            .put("kind", "ask_user_question").put("requestId", id)
            .put("questions", JSONArray().put(JSONObject().put("id", "q").put("question", question)))
        return JSONObject().put("request", request)
    }

    private inner class Host(val remote: Boolean) {
        var members: JSONArray = JSONArray()
        var sessionRow: JSONObject = JSONObject()
        var pending: JSONArray = JSONArray()
        val writes = CopyOnWriteArrayList<JSONArray>()
        val pendingSessions = CopyOnWriteArrayList<String>()
        val sessionReads = CopyOnWriteArrayList<String>()
        var listCalls = 0
        var sessionCalls = 0
        var pendingCalls = 0
        var listGate: CompletableDeferred<Unit>? = null
        var onList: (() -> Unit)? = null
        var listError: Exception? = null
        var sessionGate: CompletableDeferred<Unit>? = null
        var onSession: (() -> Unit)? = null
        var sessionError: Exception? = null
        var pendingGate: CompletableDeferred<Unit>? = null
        var onPending: (() -> Unit)? = null
        var pendingError: Exception? = null
        var resolveGate: CompletableDeferred<Unit>? = null
        var onResolve: (() -> Unit)? = null
        var resolveError: Exception? = null
        var receipt: JSONObject = JSONObject().put("accepted", true)

        private suspend fun membersCall(args: JSONArray): Any? {
            assertEquals(1, args.length())
            assertEquals(lead, args.getString(0))
            listCalls++
            val snapshot = JSONArray(members.toString())
            onList?.invoke()
            listGate?.await()
            listError?.let { throw it }
            return snapshot
        }

        private suspend fun teamCall(args: JSONArray): Any? {
            assertEquals(1, args.length())
            return JSONObject().put("leadSessionId", lead)
        }

        private suspend fun handleTarget(channel: String, args: JSONArray): Any? = when (channel) {
            "local-db:sessions:get" -> {
                assertEquals(1, args.length())
                val session = args.getString(0)
                sessionReads += session
                sessionCalls++
                onSession?.invoke()
                sessionGate?.await()
                sessionError?.let { throw it }
                JSONObject(sessionRow.toString())
            }
            "maker:get-pending-interactions" -> {
                assertEquals(1, args.length())
                val session = args.getString(0)
                pendingSessions += session
                pendingCalls++
                val snapshot = JSONArray(pending.toString())
                onPending?.invoke()
                pendingGate?.await()
                pendingError?.let { throw it }
                snapshot
            }
            "maker:resolve-interaction" -> {
                assertEquals(2, args.length())
                writes += JSONArray(args.toString())
                onResolve?.invoke()
                resolveGate?.await()
                resolveError?.let { throw it }
                JSONObject(receipt.toString())
            }
            else -> error("Unexpected target RPC $channel")
        }

        private val localRpc: FakeRpc? = if (remote) null else FakeRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> membersCall(args)
                "local-db:orca-workflows:get-by-worker-session" -> teamCall(args)
                else -> handleTarget(channel, args)
            }
        }

        val leadRpc: FakeRpc = localRpc ?: FakeRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> membersCall(args)
                "local-db:orca-workflows:get-by-worker-session" -> teamCall(args)
                else -> error("Lead RPC must not receive $channel")
            }
        }

        val targetRpc: FakeRpc = localRpc ?: FakeRpc { channel, args -> handleTarget(channel, args) }
    }

    private fun localHost(): Host = Host(remote = false).apply {
        members = JSONArray().put(localMember())
        sessionRow = localSessionRow()
        pending = JSONArray().put(permissionItem("perm-local", localSession, leadDevice))
    }

    private fun remoteHost(): Host = Host(remote = true).apply {
        members = JSONArray().put(remoteMember())
        sessionRow = remoteSessionRow()
        pending = JSONArray().put(permissionItem("perm-remote", remoteSession, remoteDevice))
    }

    @Test fun localWorkerUsesSameRpcAndExecutionSessionScope() = runTest {
        val host = localHost()
        val interactions = WorkerInteractions(this)
        try {
            assertSame(host.leadRpc, host.targetRpc)
            interactions.bind(preview(1, localWorker()), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            assertEquals(localSession, state.sessionId)
            assertEquals(listOf(localSession), host.pendingSessions)
            val card = requireNotNull(state.permission)
            assertEquals("perm-local", card.requestId)
            assertTrue(state.decide(card, false))
            settle()
            assertEquals(1, host.writes.size)
            assertEquals("perm-local", host.writes.single().getString(0))
            assertEquals("deny", host.writes.single().getJSONObject(1).getString("behavior"))
            assertTrue(host.leadRpc.channels.contains("local-db:orca-workflows:list-workers-by-lead"))
            assertTrue(host.leadRpc.channels.contains("local-db:sessions:get"))
            assertTrue(host.leadRpc.channels.contains("maker:get-pending-interactions"))
            assertTrue(host.leadRpc.channels.contains("maker:resolve-interaction"))
            assertTrue(host.pendingSessions.all { it == localSession })
            assertTrue(host.sessionReads.all { it == localSession })
            assertFalse(host.leadRpc.channels.any { it == "local-db:orca-workflows:get-by-worker-session" })
            assertNull(state.permission)
        } finally {
            interactions.close()
        }
    }

    @Test fun remoteWorkerReadsAndWritesOnlyThroughTargetEndpointAndLeadOnlyVerifies() = runTest {
        val host = remoteHost()
        val interactions = WorkerInteractions(this)
        try {
            interactions.bind(preview(2, remoteWorker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            assertTrue(host.leadRpc.channels.isEmpty())
            assertEquals(listOf(remoteSession), host.pendingSessions)
            // Opening an already verified preview only needs the pending snapshot.
            assertTrue(host.sessionReads.isEmpty())
            val card = requireNotNull(state.permission)
            assertEquals("perm-remote", card.requestId)
            assertTrue(state.decide(card, true))
            settle()
            assertEquals(listOf(remoteSession), host.sessionReads)
            assertEquals(1, host.writes.size)
            assertEquals("perm-remote", host.writes.single().getString(0))
            assertEquals("allow", host.writes.single().getJSONObject(1).getString("behavior"))
            assertEquals(listOf("local-db:orca-workflows:list-workers-by-lead"), host.leadRpc.channels)
            assertTrue(host.targetRpc.channels.contains("local-db:sessions:get"))
            assertTrue(host.targetRpc.channels.contains("maker:get-pending-interactions"))
            assertTrue(host.targetRpc.channels.contains("maker:resolve-interaction"))
            assertFalse(host.targetRpc.channels.contains("local-db:orca-workflows:list-workers-by-lead"))
            assertFalse(host.leadRpc.channels.contains("maker:get-pending-interactions"))
            assertFalse(host.leadRpc.channels.contains("maker:resolve-interaction"))
            assertTrue(host.pendingSessions.all { it == remoteSession })
            assertTrue(host.sessionReads.all { it == remoteSession })
        } finally {
            interactions.close()
        }
    }

    @Test fun questionBatchAlsoReverifiesBeforeResolve() = runTest {
        val host = remoteHost().apply {
            pending = JSONArray().put(questionItem("q-remote"))
        }
        val interactions = WorkerInteractions(this)
        try {
            interactions.bind(preview(3, remoteWorker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            val batch = requireNotNull(state.pending)
            assertEquals("q-remote", batch.requestId)
            assertTrue(state.answer(batch, mapOf("q" to dev.armyja.cindylite.tasks.QuestionAnswer(text = "yes"))))
            settle()
            assertEquals(1, host.writes.size)
            assertEquals("q-remote", host.writes.single().getString(0))
            assertEquals("ask_user_question", host.writes.single().getJSONObject(1).getString("kind"))
            assertEquals("yes", host.writes.single().getJSONObject(1).getJSONObject("answers").getString("q"))
            assertEquals(listOf("local-db:orca-workflows:list-workers-by-lead"), host.leadRpc.channels)
            assertTrue(host.targetRpc.channels.contains("local-db:sessions:get"))
            assertTrue(host.targetRpc.channels.contains("maker:resolve-interaction"))
            assertNull(state.pending)
        } finally {
            interactions.close()
        }
    }

    @Test fun bindRejectsMismatchedEndpointsTargetsGuardAndWrongSession() = runTest {
        val local = localHost()
        val remote = remoteHost()
        val interactions = WorkerInteractions(this)
        try {
            val unused = FakeRpc { _, _ -> error("RPC must not be called") }

            // Local must share the Lead RPC; remote must use its own endpoint.
            interactions.bind(preview(1, localWorker()), owner, leadDevice, local.leadRpc, unused) { null }
            assertNull(interactions.state)
            interactions.bind(preview(2, remoteWorker), owner, leadDevice, remote.leadRpc, remote.leadRpc) { null }
            assertNull(interactions.state)

            // Remote target must be a different, valid execution device.
            val leadDeviceTarget = WorkerTarget.Remote(leadDevice, remoteSession)
            val leadDeviceWorker = remoteWorker.copy(target = leadDeviceTarget)
            interactions.bind(preview(3, leadDeviceWorker), owner, leadDevice, remote.leadRpc, remote.targetRpc) { null }
            assertNull(interactions.state)
            val localNameTarget = WorkerTarget.Remote("local", remoteSession)
            val localNameWorker = remoteWorker.copy(target = localNameTarget)
            interactions.bind(preview(4, localNameWorker), owner, leadDevice, remote.leadRpc, remote.targetRpc) { null }
            assertNull(interactions.state)
            val shareTarget = WorkerTarget.Remote("share:other", remoteSession)
            interactions.bind(preview(5, remoteWorker.copy(target = shareTarget)), owner, leadDevice,
                remote.leadRpc, remote.targetRpc) { null }
            assertNull(interactions.state)

            // Unavailable/mismatched worker target and guard are refused before any state exists.
            val unavailable = WorkerTarget.Unavailable(R.string.worker_unavailable_remote_device)
            interactions.bind(preview(6, localWorker().copy(target = unavailable)), owner, leadDevice,
                local.leadRpc, local.targetRpc) { null }
            assertNull(interactions.state)
            interactions.bind(preview(7, localWorker()), owner, leadDevice, local.leadRpc, local.targetRpc) { "blocked" }
            assertNull(interactions.state)
            interactions.bind(preview(8, localWorker()).copy(issue = "stale"), owner, leadDevice,
                local.leadRpc, local.targetRpc) { null }
            assertNull(interactions.state)
            interactions.bind(preview(9, localWorker()).copy(connected = false), owner, leadDevice,
                local.leadRpc, local.targetRpc) { null }
            assertNull(interactions.state)
            interactions.bind(preview(10, localWorker()).copy(suspended = true), owner, leadDevice,
                local.leadRpc, local.targetRpc) { null }
            assertNull(interactions.state)

            // The Worker must never instantiate against the Lead's own session id.
            val leadSessionWorker = localWorker().copy(sessionId = lead, target = WorkerTarget.Local(lead))
            interactions.bind(preview(11, leadSessionWorker), owner, leadDevice,
                local.leadRpc, local.targetRpc) { null }
            assertNull(interactions.state)

            assertTrue(local.leadRpc.channels.isEmpty())
            assertTrue(remote.leadRpc.channels.isEmpty())
            assertTrue(remote.targetRpc.channels.isEmpty())
            assertTrue(unused.channels.isEmpty())

            // A valid bind followed by a same-binding guard revocation revokes the old instance.
            interactions.bind(preview(12, localWorker()), owner, leadDevice, local.leadRpc, local.targetRpc) { null }
            assertNotNull(interactions.state)
            interactions.bind(preview(12, localWorker()), owner, leadDevice, local.leadRpc, local.targetRpc) { "revoked" }
            assertNull(interactions.state)
        } finally {
            interactions.close()
        }
    }

    @Test fun repeatedSameBindingDoesNotResetButOwnerTokenOrSwitchRebinds() = runTest {
        val host = localHost()
        val interactions = WorkerInteractions(this)
        try {
            val worker = localWorker()
            val p = preview(1, worker)
            interactions.bind(p, owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val first = requireNotNull(interactions.state)
            settle()
            assertEquals(1, host.pendingCalls)
            val firstCard = requireNotNull(first.permission)

            // Same stable binding: only refresh the guard holder; no new state and no reset/read.
            interactions.bind(p.copy(title = "Changed title", worker = worker.copy(status = "running")),
                owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            assertSame(first, interactions.state)
            settle()
            assertEquals(1, host.pendingCalls)
            assertSame(firstCard, first.permission)

            // New token is a new generation even with the same member.
            interactions.bind(preview(2, worker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val second = requireNotNull(interactions.state)
            assertNotSame(first, second)
            settle()
            assertEquals(2, host.pendingCalls)
            assertNull(first.permission)
            assertNotNull(second.permission)

            // Owner change also revokes the old instance and refreshes a new one.
            interactions.bind(preview(2, worker), "other-owner", leadDevice, host.leadRpc, host.targetRpc) { null }
            val third = requireNotNull(interactions.state)
            assertNotSame(second, third)
            settle()
            assertEquals(3, host.pendingCalls)
            assertNull(second.permission)
            assertNotNull(third.permission)

            // Same binding with a revoked guard closes it immediately.
            interactions.bind(preview(2, worker), "other-owner", leadDevice, host.leadRpc, host.targetRpc) { "revoked" }
            assertNull(interactions.state)
            assertNull(third.permission)
            assertEquals(3, host.pendingCalls)
        } finally {
            interactions.close()
        }
    }

    @Test fun rapidSwitchCancelsSuspendedOldReadAndCloseStopsNewReads() = runTest {
        val host = Host(remote = false).apply {
            members = JSONArray().put(localMember("w-a", "worker-a"))
            sessionRow = localSessionRow("worker-a")
        }
        val interactions = WorkerInteractions(this)
        try {
            val readGate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            host.pending = JSONArray().put(permissionItem("perm-a", "worker-a", leadDevice))
            host.pendingGate = readGate
            host.onPending = { entered.complete(Unit) }
            val a = localWorker("w-a", "worker-a")
            interactions.bind(preview(1, a), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val stateA = requireNotNull(interactions.state)
            testScheduler.runCurrent()
            assertTrue(entered.isCompleted)
            testScheduler.runCurrent()

            // Switch before the first target read completes.
            host.pendingGate = null
            host.onPending = null
            host.pending = JSONArray().put(permissionItem("perm-b", "worker-b", leadDevice))
            host.sessionRow = localSessionRow("worker-b")
            host.members = JSONArray().put(localMember("w-b", "worker-b"))
            val b = localWorker("w-b", "worker-b")
            interactions.bind(preview(2, b), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val stateB = requireNotNull(interactions.state)
            assertNotSame(stateA, stateB)
            settle()
            assertEquals("perm-b", stateB.permission?.requestId)
            assertNull(stateA.permission)

            // Release the late old response: the old state stays closed and cannot display it.
            readGate.complete(Unit)
            settle()
            assertNull(stateA.permission)
            assertEquals("perm-b", stateB.permission?.requestId)
            assertEquals(setOf("worker-a", "worker-b"), host.pendingSessions.toSet())

            // Close revokes the new state; no further refresh reads or writes occur.
            val readsBeforeClose = host.pendingCalls
            val writesBeforeClose = host.writes.size
            interactions.close()
            assertNull(interactions.state)
            assertNull(stateB.permission)
            stateB.refresh()
            settle()
            assertEquals(readsBeforeClose, host.pendingCalls)
            assertEquals(writesBeforeClose, host.writes.size)
        } finally {
            interactions.close()
        }
    }

    @Test fun wrongSessionDeviceAndWrongEventEndpointDoNotRefreshOrAuthorize() = runTest {
        val host = remoteHost().apply {
            pending = JSONArray()
                .put(permissionItem("wrong-session", "other-session", remoteDevice))
                .put(permissionItem("wrong-device", remoteSession, leadDevice))
        }
        val interactions = WorkerInteractions(this)
        try {
            interactions.bind(preview(4, remoteWorker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            assertEquals(listOf(remoteSession), host.pendingSessions)
            assertNull(state.permission)

            val readsAfterInitial = host.pendingCalls
            fun event(sessionId: String, source: String): JSONObject = JSONObject()
                .put("sessionId", sessionId).put("sourceDeviceId", source)
                .put("request", JSONObject().put("requestId", "perm-remote").put("sessionId", remoteSession))
            // Lead endpoint push must not refresh a remote Worker's interactions.
            interactions.onEvent(host.leadRpc, "maker:interaction-request", event(remoteSession, remoteDevice))
            settle()
            assertEquals(readsAfterInitial, host.pendingCalls)
            // Wrong endpoint object is also ignored.
            val unrelated = FakeRpc { _, _ -> error("Unexpected") }
            interactions.onEvent(unrelated, "maker:interaction-request", event(remoteSession, remoteDevice))
            settle()
            assertEquals(readsAfterInitial, host.pendingCalls)
            // Correct endpoint but mismatched session/source is rejected by QuestionState.
            interactions.onEvent(host.targetRpc, "maker:interaction-request", event("other-session", remoteDevice))
            interactions.onEvent(host.targetRpc, "maker:interaction-request", event(remoteSession, leadDevice))
            interactions.onEvent(host.targetRpc, "maker:interaction-request", event("other-session", leadDevice))
            settle()
            assertEquals(readsAfterInitial, host.pendingCalls)

            // Correct target endpoint/event refreshes only the Worker interaction snapshot.
            host.pending = JSONArray().put(permissionItem("perm-remote", remoteSession, remoteDevice))
            interactions.onEvent(host.targetRpc, "maker:interaction-request", event(remoteSession, remoteDevice))
            settle()
            assertEquals(readsAfterInitial + 1, host.pendingCalls)
            assertEquals("perm-remote", state.permission?.requestId)
            assertTrue(host.pendingSessions.all { it == remoteSession })
            assertTrue(host.leadRpc.channels.isEmpty())
        } finally {
            interactions.close()
        }
    }

    @Test fun guardRevocationDuringVerificationBlocksWriteAndClearsState() = runTest {
        val host = localHost()
        val interactions = WorkerInteractions(this)
        try {
            var guard: String? = null
            interactions.bind(preview(5, localWorker()), owner, leadDevice, host.leadRpc, host.targetRpc) { guard }
            val state = requireNotNull(interactions.state)
            settle()
            val card = requireNotNull(state.permission)

            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            host.onList = { entered.complete(Unit) }
            host.listGate = gate
            val pending = async { state.decide(card, false) }
            testScheduler.runCurrent()
            assertTrue(entered.isCompleted)
            guard = "permission revoked"
            gate.complete(Unit)
            assertFalse(pending.await())
            settle()
            assertTrue(host.writes.isEmpty())
            assertNull(interactions.state)
            assertNull(state.permission)
            // No target session read was started after the Lead list suspension returned.
            assertTrue(host.sessionReads.isEmpty())
        } finally {
            interactions.close()
        }
    }

    @Test fun closeOrMembershipRevocationDuringVerifyAndResolutionNeverWrites() = runTest {
        // Membership/permission verification failure before resolve blocks the write.
        val revoked = remoteHost()
        val interactions = WorkerInteractions(this)
        try {
            interactions.bind(preview(6, remoteWorker), owner, leadDevice, revoked.leadRpc, revoked.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            val card = requireNotNull(state.permission)
            revoked.listError = java.io.IOException("worker revoked")
            assertFalse(state.decide(card, true))
            settle()
            assertTrue(revoked.writes.isEmpty())
            assertNotNull(interactions.state)
        } finally {
            interactions.close()
        }

        // Closing while the verification session read is suspended must not reach resolve.
        val host = remoteHost()
        val interactions2 = WorkerInteractions(this)
        try {
            interactions2.bind(preview(7, remoteWorker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions2.state)
            settle()
            val card = requireNotNull(state.permission)
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            host.onSession = { entered.complete(Unit) }
            host.sessionGate = gate
            val pending = async { state.decide(card, false) }
            testScheduler.runCurrent()
            assertTrue(entered.isCompleted)
            interactions2.close()
            assertNull(interactions2.state)
            gate.complete(Unit)
            assertFalse(pending.await())
            settle()
            assertTrue(host.writes.isEmpty())
            assertEquals(1, host.sessionReads.size)
        } finally {
            interactions2.close()
        }

        // Closing while a read is suspended cancels it and rejects the late result.
        val readHost = localHost()
        val interactions3 = WorkerInteractions(this)
        try {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            readHost.onPending = { entered.complete(Unit) }
            readHost.pendingGate = gate
            interactions3.bind(preview(8, localWorker()), owner, leadDevice, readHost.leadRpc, readHost.targetRpc) { null }
            testScheduler.runCurrent()
            assertTrue(entered.isCompleted)
            interactions3.close()
            gate.complete(Unit)
            settle()
            assertNull(interactions3.state)
            assertEquals(1, readHost.pendingCalls)
            assertTrue(readHost.writes.isEmpty())
        } finally {
            interactions3.close()
        }
    }


    @Test fun withdrawalDuringPreWriteVerifyBlocksResolveAndClearsCard() = runTest {
        val host = remoteHost()
        val interactions = WorkerInteractions(this)
        try {
            interactions.bind(preview(10, remoteWorker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            val card = requireNotNull(state.permission)
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            host.onSession = { entered.complete(Unit) }
            host.sessionGate = gate
            val pending = async { state.decide(card, false) }
            testScheduler.runCurrent()
            assertTrue(entered.isCompleted)
            // The host withdraws the request while WorkerApi.verify is still suspended.
            host.pending = JSONArray()
            gate.complete(Unit)
            assertFalse(pending.await())
            settle()
            assertTrue(host.writes.isEmpty())
            assertNull(state.permission)
            assertNotNull(interactions.state)
        } finally {
            interactions.close()
        }
    }

    @Test fun sameIdMutationDuringPreWriteVerifyBlocksResolve() = runTest {
        val host = remoteHost()
        val interactions = WorkerInteractions(this)
        try {
            interactions.bind(preview(11, remoteWorker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            val card = requireNotNull(state.permission)
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            host.onSession = { entered.complete(Unit) }
            host.sessionGate = gate
            val pending = async { state.decide(card, true) }
            testScheduler.runCurrent()
            assertTrue(entered.isCompleted)
            host.pending = JSONArray().put(permissionItem("perm-remote", remoteSession, remoteDevice).apply {
                getJSONObject("request").getJSONObject("input").put("file_path", "/work/other")
            })
            gate.complete(Unit)
            assertFalse(pending.await())
            settle()
            assertTrue(host.writes.isEmpty())
            assertNull(state.permission)
        } finally {
            interactions.close()
        }
    }


    @Test fun taskInvalidationDuringPreWriteVerifyBlocksResolve() = runTest {
        val host = remoteHost()
        val interactions = WorkerInteractions(this)
        try {
            interactions.bind(preview(12, remoteWorker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            val card = requireNotNull(state.permission)
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            host.onSession = { entered.complete(Unit) }
            host.sessionGate = gate
            val pending = async { state.decide(card, false) }
            testScheduler.runCurrent()
            assertTrue(entered.isCompleted)
            host.sessionRow = remoteSessionRow().put("status", "archived")
            gate.complete(Unit)
            assertFalse(pending.await())
            settle()
            assertTrue(host.writes.isEmpty())
            assertNull(interactions.state)
        } finally {
            interactions.close()
        }
    }

    @Test fun dismissalEventDuringPreWriteVerifyBlocksResolve() = runTest {
        val host = remoteHost()
        val interactions = WorkerInteractions(this)
        try {
            interactions.bind(preview(13, remoteWorker), owner, leadDevice, host.leadRpc, host.targetRpc) { null }
            val state = requireNotNull(interactions.state)
            settle()
            val card = requireNotNull(state.permission)
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            host.onSession = { entered.complete(Unit) }
            host.sessionGate = gate
            val pending = async { state.decide(card, true) }
            testScheduler.runCurrent()
            assertTrue(entered.isCompleted)
            interactions.onEvent(host.targetRpc, "maker:interaction-dismissed", JSONObject()
                .put("sessionId", remoteSession).put("sourceDeviceId", remoteDevice)
                .put("requestId", "perm-remote").put("request", JSONObject().put("requestId", "perm-remote")))
            gate.complete(Unit)
            assertFalse(pending.await())
            settle()
            assertTrue(host.writes.isEmpty())
            assertNull(state.permission)
        } finally {
            interactions.close()
        }
    }

    @Test fun guardRevocationBeforeActionRevokesWithoutAnyRpc() = runTest {
        val host = localHost()
        val interactions = WorkerInteractions(this)
        try {
            var guard: String? = null
            interactions.bind(preview(9, localWorker()), owner, leadDevice, host.leadRpc, host.targetRpc) { guard }
            val state = requireNotNull(interactions.state)
            settle()
            val card = requireNotNull(state.permission)
            val reads = host.pendingCalls
            val sessions = host.sessionReads.size
            guard = "no longer allowed"
            assertFalse(state.decide(card, true))
            settle()
            assertTrue(host.writes.isEmpty())
            assertNull(interactions.state)
            assertEquals(reads, host.pendingCalls)
            assertEquals(sessions, host.sessionReads.size)
        } finally {
            interactions.close()
        }
    }
}
