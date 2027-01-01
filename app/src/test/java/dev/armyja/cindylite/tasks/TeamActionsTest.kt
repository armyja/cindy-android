package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TeamActionsTest : LocalizedTest() {
    private class Fake(agent: String = "codex") {
        val row = JSONObject().put("id", "lead").put("agentKind", agent)
            .put("workingDir", "/project").put("workspaceKind", "project")
            .put("status", "active").put("orcaRole", "lead")
            .put("userSendAt", 1700000000000L)
        val members = JSONArray()
        val writes = mutableListOf<Pair<String, String>>()
        var caps = JSONObject("""{"supportsOrcaWorkerPermissionMode":true,"supportsOrcaWorkerUpdate":true,
            "supportsOrcaWorkerAgentDevice":true}""")
        var settings = JSONObject("""{"workerSoftLimit":5,"workerHardLimit":8}""")
        var availableAgents = JSONArray().put("codex").put("pi")
        val capsAgents = mutableListOf<String>()

        fun member(id: String = "worker-1", sessionId: String = "member-1",
            role: String = "developer", label: String = "worker", status: String = "idle"): JSONObject {
            val item = JSONObject().put("id", id).put("teamId", "team").put("leadSessionId", "lead")
                .put("sessionId", sessionId).put("role", role).put("label", label).put("status", status)
                .put("session", JSONObject().put("id", sessionId).put("orcaLeadSessionId", "lead")
                    .put("agentKind", "codex").put("model", "example"))
            members.put(item)
            return item
        }

        fun findWorker(id: String): JSONObject? = (0 until members.length())
            .map { members.getJSONObject(it) }
            .firstOrNull { it.optString("id") == id }

        fun record(channel: String, args: JSONArray) {
            writes += channel to args.toString()
        }

        var idle: (JSONObject) -> Any? = { body ->
            findWorker(body.getString("workerId"))?.put("status", "idle")
            JSONObject().put("ok", true).put("workerId", body.getString("workerId"))
        }
        var archive: (JSONObject) -> Any? = { body ->
            val id = body.getString("workerId")
            val index = (0 until members.length()).firstOrNull { members.getJSONObject(it).optString("id") == id }
            if (index != null) members.remove(index)
            JSONObject().put("ok", true).put("workerId", id)
        }
        var update: (JSONObject) -> Any? = { body ->
            val id = body.getString("workerId")
            val item = findWorker(id)
            val role = body.getString("role")
            item?.put("role", role)
            if (body.has("label")) item?.put("label", body.getString("label"))
            JSONObject().put("ok", true).put("workerId", id).put("role", role)
                .put("label", item?.opt("label") ?: JSONObject.NULL)
        }
        var disable: (JSONObject?) -> Any? = { _ ->
            row.remove("orcaRole")
            JSONObject().put("ok", true)
        }

        val rpc = TaskRpc { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> {
                    assertEquals("lead", args.getString(0))
                    JSONObject(row.toString())
                }
                "maker:get-capabilities" -> {
                    capsAgents += args.getString(0)
                    JSONObject(caps.toString())
                }
                "maker:list-available-agents" -> JSONArray(availableAgents.toString())
                "maker:plugins:get-state" -> JSONObject().put("effectiveEnabled", true)
                "maker:worker-roles:get" -> JSONObject().put("roles", JSONArray())
                "maker:orca:remote-worker:caps" -> JSONObject().put("version", 1)
                    .put("workerBridge", true).put("companionWorker", true)
                "maker:collaboration-settings:get" -> JSONObject(settings.toString())
                "local-db:orca-workflows:list-workers-by-lead" -> {
                    assertEquals("lead", args.getString(0))
                    JSONArray(members.toString())
                }
                "maker:worker:idle" -> {
                    val body = args.getJSONObject(0)
                    record(channel, args)
                    idle(body)
                }
                "maker:worker:archive" -> {
                    val body = args.getJSONObject(0)
                    record(channel, args)
                    archive(body)
                }
                "maker:worker:update" -> {
                    val body = args.getJSONObject(0)
                    record(channel, args)
                    update(body)
                }
                "maker:session:disable-orca" -> {
                    val body = JSONObject().put("leadSessionId", args.getString(0))
                    record(channel, args)
                    disable(body)
                }
                "maker:worker:dispatch-ui-assignment" -> {
                    val sessionId = args.getString(1)
                    val item = (0 until members.length()).map { members.getJSONObject(it) }
                        .firstOrNull { it.optString("sessionId") == sessionId }
                    record(channel, args)
                    JSONObject().put("ok", true)
                        .put("workerId", item?.optString("id") ?: "missing")
                        .put("workerSessionId", sessionId)
                }
                else -> error("Unexpected RPC $channel")
            }
        }

        fun payload(channel: String): JSONObject =
            JSONArray(writes.last { it.first == channel }.second).getJSONObject(0)
    }

    private fun task(fake: Fake): Task = fake.row.task()

    @Test fun acpLeadProbesAvailableAgentAndExposesUpdateAndLimits() = runBlocking {
        val fake = Fake(agent = "acp")
        fake.settings = JSONObject("""{"workerSoftLimit":2,"workerHardLimit":3}""")
        fake.member("worker-1", "member-1")
        fake.member("worker-2", "member-2")
        val state = TeamApi(fake.rpc).load(task(fake))!!
        assertTrue(state.enabled)
        assertTrue(state.canEndTeam)
        assertTrue(state.canUpdateWorker)
        assertTrue(state.canCreate)
        assertTrue(state.softLimitReached)
        assertTrue(state.hint!!.contains("2"))
        assertEquals(listOf("codex"), fake.capsAgents)
        fake.settings = JSONObject("""{"workerSoftLimit":2,"workerHardLimit":2}""")
        val full = TeamApi(fake.rpc).load(task(fake))!!
        assertFalse(full.canCreate)
        assertTrue(full.canEndTeam)
        assertFalse(full.softLimitReached)
        assertTrue(full.hint!!.contains("2"))
    }

    @Test fun workersUseActualSessionAndProviderFieldsAndReachability() = runBlocking {
        val fake = Fake()
        val local = fake.member("worker-1", "member-1", status = "running")
        local.getJSONObject("session").put("agentKind", "pi").put("model", "fast")
            .put("providerId", "vendor")
        val fallback = fake.member("worker-2", "member-2")
        fallback.put("modelIdentity", JSONObject().put("providerId", "ignored"))
        fallback.getJSONObject("session").put("agentKind", "cc")
        val remote = fake.member("worker-3", "member-3")
        remote.put("executionDevice", JSONObject().put("deviceId", "pc-2")
            .put("remoteSessionId", "remote-1").put("deviceName", "Other").put("reachable", true))
            .put("modelIdentity", JSONObject().put("agentKind", "codex")
                .put("model", "remote-model").put("providerId", "remote-vendor"))
        val offline = fake.member("worker-4", "member-4")
        offline.put("executionDevice", JSONObject().put("deviceId", "pc-3")
            .put("remoteSessionId", "remote-2").put("reachable", false))
            .put("modelIdentity", JSONObject().put("agentKind", "pi")
                .put("model", "m").put("providerId", "p"))
        val workers = TeamApi(fake.rpc).load(task(fake))!!.workers
        val first = workers.single { it.id == "worker-1" }
        assertEquals("pi", first.agent)
        assertEquals("fast", first.model)
        assertEquals("vendor", first.providerId)
        assertEquals("running", first.status)
        assertTrue(first.reachable && first.canDispatch)
        val second = workers.single { it.id == "worker-2" }
        assertEquals("claude-code", second.agent)
        assertEquals("example", second.model)
        assertEquals("developer", second.role)
        assertTrue(second.reachable && second.canDispatch)
        val third = workers.single { it.id == "worker-3" }
        assertEquals("Other", third.deviceName)
        assertTrue(third.reachable && third.canDispatch)
        val fourth = workers.single { it.id == "worker-4" }
        assertFalse(fourth.reachable)
        assertFalse(fourth.canDispatch)
    }

    @Test fun readOnlyLeadDisplaysButRejectsEveryWrite() = runBlocking {
        val fake = Fake()
        val member = fake.member("worker-1", "member-1", status = "running")
        fake.row.put("source", "bot")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val state = api.load(task)!!
        assertTrue(state.enabled)
        assertFalse(state.canEndTeam)
        assertFalse(state.canCreate)
        assertTrue(state.hint!!.isNotBlank())
        assertEquals(1, state.workers.size)
        assertTrue(runCatching { api.idleWorker(task, state.workers.single()) }.exceptionOrNull() is TeamIssue)
        assertTrue(runCatching { api.archiveWorker(task, state.workers.single()) }.exceptionOrNull() is TeamIssue)
        assertTrue(runCatching { api.updateWorker(task, state.workers.single(), "reviewer", "qa") }
            .exceptionOrNull() is TeamIssue)
        assertTrue(runCatching { api.endTeam(task) }.exceptionOrNull() is TeamIssue)
        assertTrue(runCatching { api.dispatch(task, state.workers.single(), "task") }
            .exceptionOrNull() is TeamIssue)
        assertTrue(fake.writes.isEmpty())
        fake.row.remove("source")
        fake.row.put("agentDeviceId", "another-pc")
        val remoteAgent = api.load(task)!!
        assertTrue(remoteAgent.enabled)
        assertFalse(remoteAgent.canEndTeam)
        assertTrue(runCatching { api.idleWorker(task, remoteAgent.workers.single()) }
            .exceptionOrNull() is TeamIssue)
        assertTrue(fake.writes.isEmpty())
        assertTrue(member.optString("status") == "running")
    }

    @Test fun idleSuccessWritesOnceAndConfirmsReadBack() = runBlocking {
        val fake = Fake()
        val member = fake.member("worker-1", "member-1", status = "running")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val worker = api.load(task)!!.workers.single()
        val state = api.idleWorker(task, worker)
        assertEquals("idle", state.workers.single().status)
        assertEquals("maker:worker:idle", fake.writes.single().first)
        val body = fake.payload("maker:worker:idle")
        assertEquals("lead", body.getString("leadSessionId"))
        assertEquals("worker-1", body.getString("workerId"))
        assertEquals("idle", member.getString("status"))
    }

    @Test fun archiveSuccessRemovesMemberAfterReadBack() = runBlocking {
        val fake = Fake()
        fake.member("worker-1", "member-1")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val worker = api.load(task)!!.workers.single()
        val state = api.archiveWorker(task, worker)
        assertTrue(state.workers.isEmpty())
        assertTrue(state.canCreate)
        assertEquals("maker:worker:archive", fake.writes.single().first)
        val body = fake.payload("maker:worker:archive")
        assertEquals("lead", body.getString("leadSessionId"))
        assertEquals("worker-1", body.getString("workerId"))
    }

    @Test fun updateSuccessNormalizesAndVerifiesReadBack() = runBlocking {
        val fake = Fake()
        fake.member("worker-1", "member-1", role = "developer", label = "worker")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val worker = api.load(task)!!.workers.single()
        val state = api.updateWorker(task, worker, " reviewer ", "QA_1 ")
        val updated = state.workers.single()
        assertEquals("reviewer", updated.role)
        assertEquals("qa_1", updated.label)
        val body = fake.payload("maker:worker:update")
        assertEquals("lead", body.getString("leadSessionId"))
        assertEquals("worker-1", body.getString("workerId"))
        assertEquals("reviewer", body.getString("role"))
        assertEquals("qa_1", body.getString("label"))
        assertEquals(1, fake.writes.size)
    }

    @Test fun updateValidatesInputsAndCapabilityBeforeWriting() = runBlocking {
        val fake = Fake()
        fake.member("worker-1", "member-1")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val worker = api.load(task)!!.workers.single()
        assertTrue(runCatching { api.updateWorker(task, worker, "", "qa") }.isFailure)
        assertTrue(runCatching { api.updateWorker(task, worker, "reviewer", "bad label") }.isFailure)
        assertTrue(runCatching { api.updateWorker(task, worker, "reviewer", "x".repeat(33)) }.isFailure)
        assertTrue(fake.writes.isEmpty())
        fake.caps.remove("supportsOrcaWorkerUpdate")
        val state = api.load(task)!!
        assertFalse(state.canUpdateWorker)
        val error = runCatching { api.updateWorker(task, worker, "reviewer", "qa") }.exceptionOrNull()
        assertTrue(error is TeamIssue)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun endTeamCallsDisableAndConfirmsLeadCleared() = runBlocking {
        val fake = Fake()
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        api.load(task)
        api.endTeam(task)
        assertEquals("maker:session:disable-orca", fake.writes.single().first)
        assertEquals("lead", JSONArray(fake.writes.single().second).getString(0))
        assertNull(fake.row.optString("orcaRole").takeIf { it == "lead" })
    }

    @Test fun staleViewMissingMemberAndExpiredHostAreRejectedWithoutWrites() = runBlocking {
        val fake = Fake()
        val member = fake.member("worker-1", "member-1")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val worker = api.load(task)!!.workers.single()
        member.put("role", "reviewer")
        assertTrue(runCatching { api.idleWorker(task, worker) }.exceptionOrNull() is TeamIssue)
        assertTrue(runCatching { api.updateWorker(task, worker, "tester", "qa") }
            .exceptionOrNull() is TeamIssue)
        assertTrue(fake.writes.isEmpty())
        member.put("role", "developer")
        fake.members.remove(0)
        assertTrue(runCatching { api.archiveWorker(task, worker) }.exceptionOrNull() is TeamIssue)
        assertTrue(fake.writes.isEmpty())
        fake.member("worker-1", "member-1")
        val fresh = api.load(task)!!.workers.single()
        fake.row.put("orcaRole", "worker")
        assertTrue(runCatching { api.idleWorker(task, fresh) }.exceptionOrNull() is TeamIssue)
        assertTrue(runCatching { api.endTeam(task) }.exceptionOrNull() is TeamIssue)
        fake.row.put("orcaRole", "lead").put("status", "archived")
        assertTrue(runCatching { api.archiveWorker(task, fresh) }.exceptionOrNull() is TeamIssue)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun serverErrorsAndTimeoutsAreMappedAndNeverRetried() = runBlocking {
        val fake = Fake()
        fake.member("worker-1", "member-1", status = "running")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val worker = api.load(task)!!.workers.single()
        fake.idle = { throw LinkError("PERMISSION_DENIED") }
        val denied = runCatching { api.idleWorker(task, worker) }.exceptionOrNull()
        assertTrue(denied is TeamIssue)
        assertEquals(1, fake.writes.size)
        fake.idle = { throw LinkError("TIMEOUT") }
        val timeout = runCatching { api.idleWorker(task, worker) }.exceptionOrNull()
        assertTrue(timeout is TeamIssue && timeout.message!!.contains("未确认"))
        assertEquals(2, fake.writes.size)
        assertTrue(runCatching { api.idleWorker(task, worker) }.exceptionOrNull() is TeamIssue)
        assertEquals(3, fake.writes.size)

        fake.caps.put("supportsOrcaWorkerUpdate", true)
        fake.update = { _ -> JSONObject().put("ok", false).put("errorCode", "DUPLICATE_LABEL") }
        val duplicate = runCatching { api.updateWorker(task, worker, "reviewer", "qa") }.exceptionOrNull()
        assertTrue(duplicate is TeamIssue && duplicate.message!!.isNotBlank())
        assertEquals(4, fake.writes.size)
    }

    @Test fun unconfirmedResponsesAreNotReportedAsSuccess() = runBlocking {
        val fake = Fake()
        fake.member("worker-1", "member-1", status = "running")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val worker = api.load(task)!!.workers.single()
        fake.archive = { body -> JSONObject().put("ok", true).put("workerId", body.getString("workerId")) }
        val archive = runCatching { api.archiveWorker(task, worker) }.exceptionOrNull()
        assertTrue(archive is TeamIssue && archive.message!!.contains("未确认"))
        assertEquals(1, fake.writes.size)

        fake.update = { body ->
            JSONObject().put("ok", true).put("workerId", body.getString("workerId"))
                .put("role", "other").put("label", "other")
        }
        val update = runCatching { api.updateWorker(task, worker, "reviewer", "qa") }.exceptionOrNull()
        assertTrue(update is TeamIssue && update.message!!.contains("未确认"))
        assertEquals(2, fake.writes.size)

        fake.disable = { _ -> JSONObject().put("ok", true) }
        val end = runCatching { api.endTeam(task) }.exceptionOrNull()
        assertTrue(end is TeamIssue && end.message!!.contains("未确认"))
        assertEquals(3, fake.writes.size)
    }

    @Test fun reachableRemoteWorkerDispatchesButOfflineOneIsBlocked() = runBlocking {
        val fake = Fake()
        val member = fake.member("worker-1", "member-1")
        member.put("executionDevice", JSONObject().put("deviceId", "pc-2")
            .put("remoteSessionId", "remote-1").put("deviceName", "Other").put("reachable", true))
            .put("modelIdentity", JSONObject().put("agentKind", "codex")
                .put("model", "remote-model").put("providerId", "vendor"))
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        val remote = api.load(task)!!.workers.single()
        assertTrue(remote.reachable && remote.canDispatch)
        api.dispatch(task, remote, " 处理 ")
        assertEquals("maker:worker:dispatch-ui-assignment", fake.writes.single().first)
        val args = JSONArray(fake.writes.single().second)
        assertEquals("lead", args.getString(0))
        assertEquals("member-1", args.getString(1))
        assertEquals("处理", args.getString(2))
        member.getJSONObject("executionDevice").put("reachable", false)
        val offline = api.load(task)!!.workers.single()
        assertFalse(offline.reachable)
        assertFalse(offline.canDispatch)
        assertTrue(runCatching { api.dispatch(task, remote, "再次") }.exceptionOrNull() is TeamIssue)
        assertTrue(runCatching { api.dispatch(task, offline, "再次") }.exceptionOrNull() is TeamIssue)
        assertEquals(1, fake.writes.size)
    }

    @Test fun missingPermissionCapabilityStillReturnsNoTeam() = runBlocking {
        val fake = Fake()
        fake.member("worker-1", "member-1")
        fake.caps.remove("supportsOrcaWorkerPermissionMode")
        val api = TeamApi(fake.rpc)
        val task = task(fake)
        assertNull(api.load(task))
        assertTrue(runCatching { api.idleWorker(task, TeamWorker("worker-1", "member-1", "developer", "worker",
            "idle", "example", "codex", true)) }.isFailure)
        assertTrue(fake.writes.isEmpty())
    }
}
