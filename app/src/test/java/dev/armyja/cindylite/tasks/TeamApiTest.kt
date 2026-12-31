package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TeamApiTest {
    private val row = JSONObject("""{"id":"lead","agentKind":"codex","workingDir":"/project",
        "workspaceKind":"project","status":"active","userSendAt":1700000000000}""")
    private val task = row.task()
    private val caps = JSONObject("""{"supportsOrcaWorkerPermissionMode":true,"supportsOrcaWorkerAgentDevice":true}""")
    private val policy = JSONObject("""{"effectiveEnabled":true}""")
    private val members = JSONArray()
    private val writes = mutableListOf<Pair<String, JSONArray>>()
    private var hardLimit = 8
    private var persist = true
    private var delivered = true
    private var timeout = false
    private var wrongTarget = false
    private val api = TeamApi { channel, args ->
        when (channel) {
            "local-db:sessions:get" -> {
                assertEquals("lead", args.getString(0))
                JSONObject(row.toString())
            }
            "maker:get-capabilities" -> {
                assertEquals("codex", args.getString(0))
                caps
            }
            "maker:plugins:get-state" -> {
                assertEquals("collab", args.getString(0))
                assertEquals(row.opt("workingDir") ?: JSONObject.NULL, args.get(1))
                assertEquals(row.getString("workspaceKind"), args.getString(2))
                policy
            }
            "maker:worker-roles:get" -> JSONObject("""{"roles":[{"role":"校对"},{"role":"tester"},{"role":""}]}""")
            "maker:collaboration-settings:get" -> JSONObject().put("workerHardLimit", hardLimit)
            "local-db:orca-workflows:list-workers-by-lead" -> {
                assertEquals("lead", args.getString(0))
                members
            }
            "maker:session:enable-orca", "maker:worker:create" -> {
                writes += channel to args
                val enable = channel == "maker:session:enable-orca"
                val body = args.getJSONObject(if (enable) 1 else 0)
                val index = members.length() + 1
                if (persist) {
                    row.put("orcaRole", "lead")
                    members.put(JSONObject().put("id", "worker-$index").put("sessionId", "member-$index")
                        .put("role", body.getString("role")).put("label", body.getString("label"))
                        .put("status", "idle").put("session", JSONObject("""{"agentKind":"codex","model":"example"}""")))
                }
                JSONObject().put("workerId", "worker-$index").put("workerSessionId", "member-$index")
                    .put("dispatched", delivered).apply {
                        if (enable) put("teamId", "team").put("workerPermissionMode", "auto") else put("ok", true)
                    }
            }
            "maker:worker:dispatch-ui-assignment" -> {
                writes += channel to args
                if (timeout) throw LinkError("TIMEOUT")
                JSONObject().put("ok", true).put("workerId", if (wrongTarget) "another" else "worker-1")
                    .put("workerSessionId", "member-1")
            }
            else -> error("Unexpected RPC $channel")
        }
    }

    @Test fun requiresCurrentLocalEligibleSessionAndPermissionSupport() = runBlocking {
        for ((key, value) in listOf("orcaRole" to "worker", "orcaRemoteLead" to "other", "remoteHostId" to "ssh",
            "agentDeviceId" to "remote", "source" to "review", "status" to "archived")) {
            val old = row.opt(key)
            row.put(key, value)
            assertNull(api.load(task))
            assertTrue(runCatching { api.enable(task, "developer", "") }.exceptionOrNull() is TeamIssue)
            row.put(key, old)
        }
        policy.put("effectiveEnabled", false)
        assertFalse(api.load(task)!!.canCreate)
        assertTrue(runCatching { api.enable(task, "developer", "") }.isFailure)
        caps.remove("supportsOrcaWorkerPermissionMode")
        assertNull(api.load(task))
        row.put("id", "other")
        assertTrue(runCatching { api.load(task) }.exceptionOrNull() is TeamIssue)
        assertTrue(writes.isEmpty())
    }

    @Test fun dialogueRequiresAnExplicitDialoguePolicy() = runBlocking {
        row.put("workspaceKind", "dialogue").remove("workingDir")
        assertNull(api.load(row.task()))
        policy.put("collabWorkspaceKind", "dialogue")
        assertTrue(api.load(row.task())!!.canCreate)
        hardLimit = 0
        assertFalse(api.load(row.task())!!.canCreate)
        assertTrue(writes.isEmpty())
    }

    @Test fun createsOnLocalEngineWithAutomaticPermissionsAndVerifiesBothMembers() = runBlocking {
        val state = api.load(task)!!
        assertEquals(listOf("reviewer", "developer", "tester", "校对"), state.roles)
        assertFalse(state.enabled)
        hardLimit = 2
        val started = api.enable(task, " 校对 ", " 初审 ")
        assertTrue(started.enabled)
        assertEquals("example", started.workers.single().model)
        val first = writes.single().second
        assertEquals("lead", first.getString(0))
        val enable = first.getJSONObject(1)
        assertEquals("初审", enable.getString("delegateTask"))
        assertEquals("codex", enable.getString("workerAgent"))
        val updated = api.create(task, "校对", "")
        val create = writes.last().second.getJSONObject(0)
        assertEquals("lead", create.getString("leadSessionId"))
        assertEquals("codex", create.getString("agent"))
        assertFalse(create.has("initialTask"))
        for (body in listOf(enable, create)) {
            assertEquals("auto", body.getString("workerPermissionMode"))
            assertTrue(body.has("agentDeviceId") && body.isNull("agentDeviceId"))
            assertFalse(body.has("executionDeviceId") || body.has("model") || body.has("providerId"))
        }
        assertEquals(listOf("worker", "worker-2"), updated.workers.map { it.label })
        assertFalse(updated.canCreate)
        assertTrue(runCatching { api.create(task, "tester", "继续") }.isFailure)
        assertEquals(2, writes.size)
    }

    @Test fun missingMemberAndUnconfirmedAssignmentAreNotReportedAsSuccess() = runBlocking {
        assertTrue(runCatching { api.enable(task, "a".repeat(33), "") }.isFailure)
        assertTrue(writes.isEmpty())
        caps.remove("supportsOrcaWorkerAgentDevice")
        delivered = false
        val state = api.enable(task, "tester", "检查")
        assertTrue(state.enabled && state.hint!!.contains("未确认"))
        assertFalse(writes.single().second.getJSONObject(1).has("agentDeviceId"))
        persist = false
        assertTrue(runCatching { api.create(task, "developer", "实现") }.exceptionOrNull() is TeamIssue)
        assertEquals("实现", writes.last().second.getJSONObject(0).getString("initialTask"))
        assertEquals(2, writes.size)
    }

    @Test fun dispatchChecksMembershipBeforeWritingAndVerifiesReceipt() = runBlocking {
        val target = api.enable(task, "tester", "").workers.single()
        wrongTarget = true
        assertTrue(runCatching { api.dispatch(task, target, "检查") }.exceptionOrNull() is TeamIssue)
        val worker = members.getJSONObject(0)
        worker.put("executionDevice", JSONObject().put("deviceId", "other"))
        assertFalse(api.load(task)!!.workers.single().canDispatch)
        assertTrue(runCatching { api.dispatch(task, target, "检查") }.isFailure)
        worker.remove("executionDevice")
        worker.put("sessionId", "different")
        assertTrue(runCatching { api.dispatch(task, target, "检查") }.isFailure)
        worker.put("leadSessionId", "different-lead")
        assertTrue(runCatching { api.load(task) }.isFailure)
        assertEquals(2, writes.size)
    }

    @Test fun uncertainRetryReusesTheSameSnapshotButANewAssignmentDoesNot() = runBlocking {
        val target = api.enable(task, "developer", "").workers.single()
        timeout = true
        assertTrue(runCatching { api.dispatch(task, target, " 处理 ") }.exceptionOrNull() is TeamIssue)
        assertEquals(2, writes.size)
        val request = writes.last().second
        assertEquals("lead", request.getString(0))
        assertEquals(target.sessionId, request.getString(1))
        assertEquals("处理", request.getString(2))
        assertTrue(request.getLong(3) in 1699999940001L..1700000000000L)
        assertFalse(request.getBoolean(4))
        timeout = false
        api.dispatch(task, target, "处理")
        assertEquals(request.getLong(3), writes.last().second.getLong(3))
        api.dispatch(task, target, "处理")
        assertNotEquals(request.getLong(3), writes.last().second.getLong(3))
    }
}
