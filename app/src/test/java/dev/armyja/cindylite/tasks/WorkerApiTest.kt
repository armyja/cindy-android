package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkerApiTest : LocalizedTest() {
    private val lead = "lead-session"
    private val leadDevice = "lead-device"

    private fun localMember(): JSONObject = JSONObject()
        .put("id", "w1").put("sessionId", "s1").put("role", "developer").put("label", "dev")
        .put("status", "idle").put("leadSessionId", lead)
        .put("session", JSONObject().put("id", "s1").put("orcaLeadSessionId", lead)
            .put("agentKind", "codex").put("model", "sample").put("title", "Worker task"))

    private fun remoteMember(): JSONObject = JSONObject()
        .put("id", "w2").put("sessionId", "proxy2").put("role", "reviewer").put("label", "rev")
        .put("status", "running").put("leadSessionId", lead)
        .put("session", JSONObject().put("id", "proxy2").put("orcaLeadSessionId", lead))
        .put("executionDevice", JSONObject().put("deviceId", "pc2").put("deviceName", "Other")
            .put("remoteSessionId", "remote2"))

    private fun memberRpc(rows: JSONArray, onList: () -> Unit = {}): TaskRpc = TaskRpc { channel, args ->
        when (channel) {
            "local-db:orca-workflows:list-workers-by-lead" -> {
                assertEquals(lead, args.getString(0))
                onList()
                rows
            }
            else -> error("Unexpected RPC $channel")
        }
    }

    private fun localRow(
        status: String = "active", role: String? = "worker", leadSession: String? = lead,
        device: String? = leadDevice, extra: JSONObject.() -> Unit = {}
    ): JSONObject = JSONObject().put("id", "s1").put("status", status)
        .apply {
            if (role != null) put("orcaRole", role)
            if (leadSession != null) put("orcaLeadSessionId", leadSession)
            if (device != null) put("deviceLinkDeviceId", device)
            extra()
        }

    private fun remoteRow(
        status: String = "active",
        remoteLead: JSONObject? = JSONObject().put("leadDeviceId", leadDevice).put("leadSessionId", lead),
        role: String? = "worker", extra: JSONObject.() -> Unit = {}
    ): JSONObject = JSONObject().put("id", "remote2").put("status", status).put("title", "Worker task")
        .apply {
            if (role != null) put("orcaRole", role)
            if (remoteLead != null) put("orcaRemoteLead", remoteLead)
            extra()
        }

    private val localWorker = WorkerMember(
        "w1", "s1", "developer", "dev", "idle", "codex", "sample", "Worker task",
        null, null, null, WorkerTarget.Local("s1")
    )
    private val remoteWorker = WorkerMember(
        "w2", "proxy2", "reviewer", "rev", "running", "codex", "sample", null,
        "pc2", "remote2", "Other", WorkerTarget.Remote("pc2", "remote2")
    )

    @Test fun workerModelPickerNeverWritesToProxyOrLeadAndRechecksBeforeApply() = runBlocking {
        val members = JSONArray().put(remoteMember())
        val api = memberRpc(members)
        val preview = WorkerPreview(1L, lead, remoteWorker, remoteWorker.target, "Worker")
        val resource = remoteRow().put("model", "sample").put("agentKind", "codex")
            .put("providerId", "p").put("effort", "low")
        var writes = 0
        var valid = true
        val target = TaskRpc { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> {
                    assertEquals("remote2", args.getString(0))
                    JSONObject(resource.toString())
                }
                "maker:provider:list" -> JSONObject("""{"providers":[{"id":"p","connected":true,
                    "routing":{"codex":{}},"models":{"codex":[{"id":"sample","efforts":["low","high"]}]}}]}""")
                "maker:get-capabilities" -> JSONObject().put("supportsModelWindowSwitchGuard", true)
                "maker:get-session-agent-switch-intent" -> null
                "maker:set-effort" -> {
                    assertEquals("remote2", args.getString(0))
                    writes++
                    resource.put("effort", args.getString(1))
                    JSONObject()
                }
                "maker:model-favorites:get" -> JSONArray()
                else -> error("Unexpected request: " + channel)
            }
        }
        val opened = WorkerModels.open(preview, leadDevice, api, target) { valid }
        assertTrue(opened.favorites.request(null).isEmpty())
        assertEquals("high", opened.select(opened.options().single(), "high").task.effort)
        val second = WorkerModels.open(preview, leadDevice, api, target) { valid }
        val option = second.options().single()
        members.remove(0)
        assertTrue(runCatching { second.select(option, "low") }.isFailure)
        valid = false
        assertTrue(runCatching { second.favorites.request(null) }.isFailure)
        assertEquals(1, writes)
    }

    @Test fun membersExcludeLeadArchivedHiddenAndDescribeTargets() = runBlocking {
        val rows = JSONArray()
            .put(localMember())
            .put(localMember().put("id", "lead-row").put("sessionId", lead))
            .put(localMember().put("id", "w-arch").put("sessionId", "s-arch")
                .put("session", JSONObject().put("id", "s-arch").put("status", "archived")))
            .put(localMember().put("id", "w-hidden").put("sessionId", "s-hidden")
                .put("session", JSONObject().put("id", "s-hidden").put("hiddenAt", 10)))
            .put(localMember().put("id", "w-deleted").put("sessionId", "s-deleted").put("archivedAt", 5))
            .put(localMember().put("id", "w-lead-role").put("sessionId", "s-role")
                .put("session", JSONObject().put("id", "s-role").put("orcaRole", "lead")))
            .put(localMember().put("id", "w-model").put("sessionId", "s-model")
                .put("modelIdentity", JSONObject().put("agentKind", "codex").put("model", "sample")
                    .put("agentDeviceId", "model-device"))
                .put("session", JSONObject().put("id", "s-model").put("orcaLeadSessionId", lead)
                    .put("agentDeviceId", "model-device")))
            .put(remoteMember())
            .put(JSONObject().put("id", "w3").put("sessionId", "proxy3").put("status", "idle")
                .put("leadSessionId", lead)
                .put("executionDevice", JSONObject().put("deviceId", "pc2")))
        val members = WorkerApi(memberRpc(rows)).members(lead)
        assertEquals(listOf("w1", "w-model", "w2", "w3"), members.map { it.id })
        assertEquals(WorkerTarget.Local("s1"), members[0].target)
        // Model placement alone does not turn a local Worker into a cross-device Worker.
        assertEquals(WorkerTarget.Local("s-model"), members[1].target)
        assertEquals(null, members[1].deviceId)
        assertEquals(WorkerTarget.Remote("pc2", "remote2"), members[2].target)
        assertEquals("Other", members[2].deviceName)
        assertEquals(WorkerTarget.Unavailable(R.string.worker_unavailable_remote_session), members[3].target)
    }

    @Test fun malformedOrCrossLeadMemberRowsAreRejected() = runBlocking {
        for (rows in listOf(
            JSONArray().put(localMember().put("leadSessionId", "other")),
            JSONArray().put(localMember()).put(localMember()),
            JSONArray().put(localMember().put("session", JSONObject().put("id", "s-other")))
        )) {
            val error = runCatching { WorkerApi(memberRpc(rows)).members(lead) }.exceptionOrNull()
            assertTrue(error is WorkerIssue)
        }
    }

    private fun assertIssue(reason: Int? = null, block: suspend () -> Unit) {
        val issue = try {
            runBlocking { block() }
            fail("Expected WorkerIssue")
            return
        } catch (e: WorkerIssue) {
            e
        }
        if (reason != null) assertEquals(reason, issue.reason)
    }

    private fun localApi(row: JSONObject): WorkerApi {
        val rows = JSONArray().put(localMember())
        return WorkerApi(TaskRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> rows
                "local-db:sessions:get" -> {
                    assertEquals("s1", args.getString(0))
                    row
                }
                else -> error("Unexpected RPC $channel")
            }
        })
    }

    @Test fun localSessionAssociationIsStrict() {
        val validRows = JSONArray().put(localMember())
        fun verify(
            row: JSONObject,
            team: Any? = JSONObject().put("leadSessionId", lead),
            calls: MutableList<String> = mutableListOf()
        ): WorkerIssue? {
            val target = TaskRpc { channel, args ->
                when (channel) {
                    "local-db:orca-workflows:list-workers-by-lead" -> validRows
                    "local-db:sessions:get" -> {
                        assertEquals("s1", args.getString(0))
                        row
                    }
                    "local-db:orca-workflows:get-by-worker-session" -> {
                        assertEquals("s1", args.getString(0))
                        calls.add(channel)
                        if (team is Exception) throw team else team
                    }
                    else -> error("Unexpected RPC $channel")
                }
            }
            return try {
                runBlocking { WorkerApi(target).verify(lead, leadDevice, localWorker, target) }
                null
            } catch (e: WorkerIssue) {
                e
            }
        }
        val direct = mutableListOf<String>()
        assertNull(verify(localRow(), calls = direct))
        assertTrue(direct.isEmpty())

        // Real sessions:get may omit orcaLeadSessionId; resolve the team bind through the official lookup.
        val lookup = mutableListOf<String>()
        assertNull(verify(localRow(leadSession = null), calls = lookup))
        assertEquals(1, lookup.size)

        // Model execution placement (agentDeviceId) is not a remote execution device.
        val placed = mutableListOf<String>()
        assertNull(verify(localRow(leadSession = null) {
            put("agentDeviceId", "model-device")
        }, calls = placed))
        assertEquals(1, placed.size)
        assertNull(verify(localRow { put("agentDeviceId", "model-device") }))

        // Team lookup results must be present and match this Lead strictly.
        val wrongGroup = mutableListOf<String>()
        assertEquals(R.string.worker_wrong_host,
            verify(localRow(leadSession = null), JSONObject().put("leadSessionId", "other"), wrongGroup)?.reason)
        assertEquals(1, wrongGroup.size)
        for (bad in listOf(null, JSONObject.NULL, "string", JSONObject(),
            JSONObject().put("leadSessionId", ""), JSONObject().put("leadSessionId", 42),
            JSONObject().put("leadSessionId", "  "))) {
            assertEquals(R.string.worker_unsupported,
                verify(localRow(leadSession = null), bad)?.reason)
        }
        assertEquals(R.string.worker_load_error,
            verify(localRow(leadSession = null), IllegalStateException("offline"))?.reason)

        // Active local Worker rows may omit both orcaRole and orcaLeadSessionId when the fresh
        // member table, session/host row and team lookup all agree.
        val missingBoth = mutableListOf<String>()
        assertNull(verify(localRow(role = null, leadSession = null, device = null), calls = missingBoth))
        assertEquals(1, missingBoth.size)
        val missingBothWrongTeam = mutableListOf<String>()
        assertEquals(R.string.worker_wrong_host,
            verify(localRow(role = null, leadSession = null, device = null),
                JSONObject().put("leadSessionId", "other"), missingBothWrongTeam)?.reason)
        assertEquals(1, missingBothWrongTeam.size)

        // Explicit conflicts, wrong host, deleted/inactive or non-worker sessions never query the team lookup.
        val none = mutableListOf<String>()
        assertEquals(R.string.worker_changed, verify(localRow(role = null), calls = none)?.reason)
        assertEquals(R.string.worker_changed, verify(localRow(leadSession = "other"), calls = none)?.reason)
        assertEquals(R.string.worker_wrong_host, verify(localRow(leadSession = null, device = "other-host"), calls = none)?.reason)
        assertEquals(R.string.worker_wrong_host, verify(localRow(role = null, leadSession = null, device = "other-host"), calls = none)?.reason)
        assertEquals(R.string.worker_wrong_host, verify(localRow(device = "other-host"), calls = none)?.reason)
        assertEquals(R.string.worker_changed, verify(localRow(leadSession = null, status = "archived"), calls = none)?.reason)
        assertEquals(R.string.worker_changed, verify(localRow(leadSession = null, role = "lead"), calls = none)?.reason)
        assertEquals(R.string.worker_changed, verify(localRow(leadSession = null) { put("remoteHostId", "ssh") }, calls = none)?.reason)
        assertEquals(R.string.worker_changed, verify(localRow(leadSession = null) { put("orcaRemoteLead", JSONObject()) }, calls = none)?.reason)
        assertTrue(none.isEmpty())
    }

    @Test fun sessionOutsideFreshMemberTableIsNeverOpened() = runBlocking {
        var sessionRead = false
        val target = TaskRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(
                    localMember().put("id", "w-other").put("sessionId", "s-other")
                        .put("leadSessionId", lead)
                        .put("session", JSONObject().put("id", "s-other").put("orcaLeadSessionId", lead)))
                "local-db:sessions:get" -> {
                    sessionRead = true
                    error("Must not read an unlisted session")
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val issue = runCatching {
            runBlocking { WorkerApi(target).verify(lead, leadDevice, localWorker, target) }
        }.exceptionOrNull()
        assertTrue(issue is WorkerIssue)
        assertEquals(R.string.worker_missing, (issue as WorkerIssue).reason)
        assertFalse(sessionRead)
    }

    @Test fun teamLookupCancellationIsNotConvertedToAnIssue() {
        val rows = JSONArray().put(localMember())
        val target = TaskRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> rows
                "local-db:sessions:get" -> {
                    assertEquals("s1", args.getString(0))
                    localRow(leadSession = null)
                }
                "local-db:orca-workflows:get-by-worker-session" -> {
                    assertEquals("s1", args.getString(0))
                    throw CancellationException("cancelled")
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val result = runCatching {
            runBlocking { WorkerApi(target).verify(lead, leadDevice, localWorker, target) }
        }.exceptionOrNull()
        assertTrue(result is CancellationException)
    }

    @Test fun remoteVerificationUsesOnlyRemoteDeviceAndRemoteSession() = runBlocking {
        val listCalls = mutableListOf<String>()
        val leadRpc = TaskRpc { channel, args ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> {
                    listCalls += channel
                    assertEquals(lead, args.getString(0))
                    JSONArray().put(remoteMember())
                }
                "local-db:sessions:get" -> error("Remote member must not read the local session")
                else -> error("Unexpected RPC $channel")
            }
        }
        val remoteCalls = mutableListOf<String>()
        val remoteRpc = TaskRpc { channel, args ->
            assertEquals("local-db:sessions:get", channel)
            remoteCalls += args.getString(0)
            remoteRow()
        }
        val verified = WorkerApi(leadRpc).verify(lead, leadDevice, remoteWorker, remoteRpc)
        assertEquals("w2", verified.member.id)
        assertEquals("Worker task", verified.task.title)
        assertEquals(listOf("remote2"), remoteCalls)
        assertEquals(listOf("local-db:orca-workflows:list-workers-by-lead"), listCalls)
    }

    @Test fun remoteAssociationRequiresMatchingLeadDeviceUnreleasedAndActive() {
        fun verifyRow(row: JSONObject, leadDeviceId: String = leadDevice): WorkerIssue? {
            val leadRpc = TaskRpc { channel, _ ->
                when (channel) {
                    "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(remoteMember())
                    else -> error("Unexpected RPC $channel")
                }
            }
            val remoteRpc = TaskRpc { channel, args ->
                when (channel) {
                    "local-db:sessions:get" -> {
                        assertEquals("remote2", args.getString(0))
                        row
                    }
                    else -> error("Unexpected RPC $channel")
                }
            }
            return try {
                runBlocking { WorkerApi(leadRpc).verify(lead, leadDeviceId, remoteWorker, remoteRpc) }
                null
            } catch (e: WorkerIssue) {
                e
            }
        }
        assertNull(verifyRow(remoteRow()))
        assertNull(verifyRow(remoteRow(role = null)))
        assertEquals(R.string.worker_wrong_host,
            verifyRow(remoteRow(remoteLead = JSONObject().put("leadDeviceId", "wrong").put("leadSessionId", lead)))?.reason)
        assertEquals(R.string.worker_wrong_host,
            verifyRow(remoteRow(remoteLead = JSONObject().put("leadDeviceId", leadDevice).put("leadSessionId", "wrong")))?.reason)
        assertEquals(R.string.worker_changed,
            verifyRow(remoteRow(remoteLead = JSONObject().put("leadDeviceId", leadDevice)
                .put("leadSessionId", lead).put("releasedAt", 123)))?.reason)
        assertNull(verifyRow(remoteRow(remoteLead = JSONObject().put("leadDeviceId", leadDevice)
            .put("leadSessionId", lead).put("releasedAt", JSONObject.NULL))))
        assertEquals(R.string.worker_changed, verifyRow(remoteRow(status = "archived"))?.reason)
        assertEquals(R.string.worker_changed, verifyRow(remoteRow(role = "lead"))?.reason)
        assertEquals(R.string.worker_unsupported, verifyRow(remoteRow(remoteLead = null, role = null))?.reason)
        assertEquals(R.string.worker_unsupported, verifyRow(remoteRow(remoteLead = null))?.reason)
        // A local-style worker marker without the remote lead binding is not enough for a remote target.
        assertEquals(R.string.worker_changed,
            verifyRow(remoteRow(remoteLead = null) { put("orcaLeadSessionId", lead) })?.reason)
        assertEquals(R.string.worker_unsupported, verifyRow(remoteRow(), leadDeviceId = "")?.reason)
    }

    @Test fun changedTargetDuringVerificationIsRejectedBeforeAnySessionRead() = runBlocking {
        var read = false
        val target = TaskRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(
                    localMember().put("executionDevice", JSONObject().put("deviceId", "pc2")
                        .put("remoteSessionId", "remote-other"))
                )
                "local-db:sessions:get" -> {
                    read = true
                    error("Must not read a changed target")
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val issue = runCatching { WorkerApi(target).verify(lead, leadDevice, localWorker, target) }.exceptionOrNull()
        assertTrue(issue is WorkerIssue)
        assertEquals(R.string.worker_changed, (issue as WorkerIssue).reason)
        assertFalse(read)
    }

    @Test fun missingRemoteSessionNeverFallsBackToTheLocalProxySession() {
        val missing = WorkerMember(
            "w2", "proxy2", "reviewer", "rev", "running", "codex", null, null,
            "pc2", null, "Other", WorkerTarget.Unavailable(R.string.worker_unavailable_remote_session)
        )
        var remoteTouched = false
        val leadRpc = TaskRpc { channel, _ ->
            when (channel) {
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray().put(
                    remoteMember().put("executionDevice", JSONObject().put("deviceId", "pc2"))
                )
                else -> error("Unexpected RPC $channel")
            }
        }
        val remoteRpc = TaskRpc { _, _ ->
            remoteTouched = true
            error("Must not read anything")
        }
        val issue = runCatching {
            runBlocking { WorkerApi(leadRpc).verify(lead, leadDevice, missing, remoteRpc) }
        }.exceptionOrNull()
        assertTrue(issue is WorkerIssue)
        assertEquals(R.string.worker_unavailable_remote_session, (issue as WorkerIssue).reason)
        assertFalse(remoteTouched)
    }

    @Test fun trackerDropsStaleResponsesAndPollingStopsInBackgroundOrWhenIdle() {
        val tracker = WorkerPreviewTracker()
        val token = tracker.open(lead, localWorker)
        assertTrue(tracker.current(token, lead, "w1", "s1"))
        assertFalse(tracker.current(token, lead, "w1", "other"))
        val next = tracker.invalidate()
        assertFalse(tracker.current(token, lead, "w1", "s1"))
        assertTrue(tracker.current(next, lead, "w1", "s1"))
        assertNull(tracker.sameMember(emptyList(), "w1", "s1", localWorker.target))
        assertNull(tracker.sameMember(listOf(localWorker.copy(target = WorkerTarget.Remote("pc2", "remote2"))),
            "w1", "s1", localWorker.target))
        assertEquals(localWorker, tracker.sameMember(listOf(localWorker), "w1", "s1", localWorker.target))
        tracker.close()
        assertFalse(tracker.current(next, lead, "w1", "s1"))

        assertNull(workerPollInterval(visible = false, foreground = true, running = true, subscribed = false))
        assertNull(workerPollInterval(visible = true, foreground = false, running = true, subscribed = false))
        assertNull(workerPollInterval(visible = true, foreground = true, running = false, subscribed = false))
        assertNull(workerPollInterval(visible = true, foreground = true, running = true, subscribed = true))
        assertEquals(WORKER_POLL_INTERVAL_MS,
            workerPollInterval(visible = true, foreground = true, running = true, subscribed = false))
        assertTrue(WORKER_POLL_INTERVAL_MS >= 10_000L)
    }

    @Test fun workerChangedSignalOnlyCarriesTheLeadWithoutTriggeringHistoryRefresh() {
        val change = TaskPush.parse("maker:orca:worker-changed",
            JSONObject("""{"leadSessionId":"lead-session","deviceId":"lead-device"}""")).single()
        assertEquals(lead, change.sessionId)
        assertTrue(change.workerChanged)
        assertFalse(change.refresh)
        assertTrue(TaskPush.parse("maker:orca:worker-changed", JSONObject("{}")).isEmpty())
        assertTrue(TaskPush.parse("maker:orca:worker-changed", JSONObject.NULL).isEmpty())
    }

    @Test fun ordinaryTaskSourcesExplicitlyExcludeWorkersAndRemoteWorkers() {
        assertFalse(JSONObject("""{"id":"w","status":"active","source":"desktop","orcaRole":"worker"}""").isTaskSource())
        assertFalse(JSONObject("""{"id":"w","status":"active","source":"desktop","orcaRemoteLead":{"leadSessionId":"lead"}}""")
            .isTaskSource())
        assertTrue(JSONObject("""{"id":"t","status":"active","source":"desktop"}""").isTaskSource())
    }
}
