package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TeamApiTest : LocalizedTest() {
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
    private var roleData = JSONObject("""{"roles":[{"role":"校对"},{"role":"tester"},{"role":""}]}""")
    private val workerCaps = JSONObject("""{"version":1,"workerBridge":true,"companionWorker":true}""")
    private val buddyRef = JSONObject("""{"collectionId":"teammates","kind":"bot","id":"bot"}""")
    private val device = JSONObject("""{"deviceId":"remote","name":"Other","supported":true,"supportsAgentDevice":true}""")
    private val vendor = JSONObject("""{"id":"provider","name":"Vendor","connected":true,
        "agents":["pi"],"routing":{"pi":{}},"models":{"pi":[{"id":"fast","mode":"chat","displayName":"Fast"},
        {"id":"music","mode":"audio"},{"id":"disabled","disabled":true},{"id":"hidden","defaultEnabled":false}]}}""")
    private var assignmentMismatch = false
    private var wrongModel = false
    private val rpc = TaskRpc { channel, args ->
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
            "maker:worker-roles:get" -> roleData
            "maker:worker-roles:apply" -> {
                writes += channel to args
                val mutation = args.getJSONObject(0)
                val rows = roleData.getJSONArray("roles")
                val name = mutation.getString("role")
                val index = (0 until rows.length()).firstOrNull { rows.getJSONObject(it).getString("role") == name }
                if (persist && mutation.getString("kind") == "remember") {
                    val entry = index?.let { rows.getJSONObject(it) } ?: JSONObject().put("role", name).also { rows.put(it) }
                    entry.put("task", mutation.opt("task"))
                } else if (persist && index != null) rows.remove(index)
                JSONObject().put("ok", true)
            }
            "maker:orca:remote-worker:caps" -> workerCaps
            "maker:remote-resources:list" -> JSONObject().put("collectionId", "teammates")
                .put("items", JSONArray().put(JSONObject().put("ref", buddyRef)
                    .put("display", JSONObject().put("title", JSONObject().put("fallback", "Buddy")))))
            "maker:orca:execution-devices" -> JSONObject().put("devices", JSONArray().put(device)
                .put(JSONObject("""{"deviceId":"host","name":"Main","supported":true}""")))
            "maker:list-available-agents" -> JSONArray().put("pi").put("codex")
            "maker:provider:list" -> {
                assertTrue(args.getJSONObject(0).getJSONArray("capabilities").toString().contains("provider-picker-v1"))
                JSONObject().put("providers", JSONArray().put(vendor))
            }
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
                    val member = members.getJSONObject(index - 1)
                    if (body.has("botId") && !assignmentMismatch)
                        member.put("bot", JSONObject().put("id", body.getString("botId")))
                    if (body.has("executionDeviceId")) member.put("executionDevice", JSONObject()
                        .put("deviceId", if (assignmentMismatch) "another" else body.getString("executionDeviceId"))
                        .put("deviceName", "Other").put("remoteSessionId", "remote-session"))
                    if (body.has("model")) member.put("modelIdentity", JSONObject()
                        .put("agentKind", body.getString(if (enable) "workerAgent" else "agent"))
                        .put("model", body.getString("model"))
                        .put("providerId", if (wrongModel) "changed" else body.getString("providerId")))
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

    private val api = TeamApi(rpc)
    private val multi = TeamApi(rpc, "host") { id -> readTeamModelsForDevice(rpc, id) }

    private fun delayedModel(project: (JSONObject) -> Unit) = TeamApi(TaskRpc { channel, args ->
        val result = rpc.invoke(channel, args)
        if (channel != "local-db:orca-workflows:list-workers-by-lead") result else {
            val copy = JSONArray((result as JSONArray).toString())
            copy.optJSONObject(0)?.let { worker ->
                worker.put("session", JSONObject("""{"agentKind":"pi","model":"fast"}"""))
                project(worker)
            }
            copy
        }
    }, "host") { id -> readTeamModelsForDevice(rpc, id) }

    @Test fun waitsForTheLeadToPollRemoteIdentityAndSendsExactlyOnce() = runTest {
        val delayed = delayedModel { worker ->
            if (testScheduler.currentTime < 15_000) {
                assertEquals(listOf("maker:session:enable-orca"), writes.map { it.first })
                worker.remove("modelIdentity")
            }
        }
        val pc = delayed.devices(task).single()
        val state = delayed.enable(task, "reviewer", "check", pc, delayed.models(task, pc).single())
        assertEquals("provider", state.workers.single().providerId)
        assertTrue(testScheduler.currentTime in 15_000L..22_000L)
        assertEquals(listOf("maker:session:enable-orca", "maker:worker:dispatch-ui-assignment"), writes.map { it.first })
    }

    @Test fun missingRemoteProviderTimesOutWithoutCreatingAgainOrSending() = runTest {
        val delayed = delayedModel { it.getJSONObject("modelIdentity").remove("providerId") }
        val pc = delayed.devices(task).single()
        val error = runCatching {
            delayed.enable(task, "reviewer", "check", pc, delayed.models(task, pc).single())
        }.exceptionOrNull()
        assertTrue(error is TeamIssue && error.message!!.contains("已创建"))
        assertTrue(testScheduler.currentTime in 15_000L..22_000L)
        assertEquals("maker:session:enable-orca", writes.single().first)
    }

    @Test fun changingTheRemoteSessionDuringTheWaitImmediatelyBlocksAssignment() = runTest {
        val delayed = delayedModel { worker ->
            if (testScheduler.currentTime == 0L) worker.remove("modelIdentity")
            else worker.getJSONObject("executionDevice").put("remoteSessionId", "replaced")
        }
        val pc = delayed.devices(task).single()
        val error = runCatching {
            delayed.enable(task, "reviewer", "check", pc, delayed.models(task, pc).single())
        }.exceptionOrNull()
        assertTrue(error is TeamIssue && error.message!!.contains("未能核实"))
        assertTrue(testScheduler.currentTime in 1L..2_000L)
        assertEquals("maker:session:enable-orca", writes.single().first)
    }

    @Test fun rolePreferencesAreVerifiedAndDoNotRewritePermissionsOrRoutes() = runBlocking {
        roleData = JSONObject("""{"roles":[{"role":"developer","permission":"auto","task":"first","modelGroup":"g"}]}""")
        val before = api.load(task)!!
        assertTrue(before.rolesEditable)
        assertEquals("first", before.roleTasks["developer"])
        val saved = api.saveRole(task, "developer", "next")
        assertEquals("next", saved.roleTasks["developer"])
        val mutation = writes.single().second.getJSONObject(0)
        assertEquals(setOf("kind", "role", "task"), mutation.keys().asSequence().toSet())
        assertEquals("remember", mutation.getString("kind"))
        assertTrue("翻译" in api.saveRole(task, " 翻译 ", "").roles)
        assertFalse("翻译" in api.removeRole(task, "翻译").roles)
        assertEquals("forget", writes.last().second.getJSONObject(0).getString("kind"))
        assertEquals("g", roleData.getJSONArray("roles").getJSONObject(0).getString("modelGroup"))
        assertTrue(runCatching { api.saveRole(task, "bad", "z".repeat(2001)) }.isFailure)
        roleData.getJSONArray("roles").getJSONObject(0).put("task", "other")
        assertTrue(runCatching { api.removeRole(task, "developer") }.isFailure)
        assertEquals(3, writes.size)
    }

    @Test fun preferenceLimitAndUnconfirmedWritesDoNotEvictOrRepeat() = runBlocking {
        roleData = JSONObject().put("roles", JSONArray(List(12) { JSONObject().put("role", "custom-$it") }))
        api.load(task)
        assertTrue(runCatching { api.saveRole(task, "extra", "") }.isFailure)
        assertTrue(writes.isEmpty())
        persist = false
        assertTrue(runCatching { api.removeRole(task, "custom-0") }.isFailure)
        assertTrue(runCatching { api.removeRole(task, "custom-0") }.isFailure)
        assertEquals(1, writes.size)
    }

    @Test fun buddyIdentityIsRequiredBeforeCreationAndBeforeAssignment() = runBlocking {
        val buddy = api.buddies(task).single()
        buddyRef.put("id", "changed")
        assertTrue(runCatching { api.enable(task, "tester", "test", buddy = buddy) }.isFailure)
        buddyRef.put("id", "bot")
        workerCaps.remove("companionWorker")
        assertFalse(api.load(task)!!.canAddBuddy)
        assertTrue(runCatching { api.enable(task, "tester", "test", buddy = buddy) }.isFailure)
        assertTrue(writes.isEmpty())
        workerCaps.put("companionWorker", true)
        assignmentMismatch = true
        assertTrue(runCatching { api.enable(task, "tester", "test", buddy = buddy) }.isFailure)
        val request = writes.single().second.getJSONObject(1)
        assertEquals("bot", request.getString("botId"))
        assertFalse(request.has("delegateTask") || request.has("model") || request.has("leadBotId"))
    }

    @Test fun verifiedBuddyGetsAnAssignmentOnceAndCannotBeAddedTwice() = runBlocking {
        row.put("orcaRole", "lead")
        val buddy = api.buddies(task).single()
        val state = api.create(task, "tester", "test", buddy = buddy)
        assertEquals("bot", state.workers.single().buddyId)
        assertEquals(listOf("maker:worker:create", "maker:worker:dispatch-ui-assignment"), writes.map { it.first })
        assertFalse(writes.first().second.getJSONObject(0).has("initialTask"))
        assertTrue(api.buddies(task).isEmpty())
        assertTrue(runCatching { api.create(task, "tester", "", buddy = buddy) }.isFailure)
        assertEquals(2, writes.size)
    }

    @Test fun remoteExecutionRequiresTheExactDeviceAndModelAndNeverSendsALocalPath() = runBlocking {
        val pc = multi.devices(task).single()
        val model = multi.models(task, pc).single()
        assertEquals("Fast", model.label)
        assertEquals("Vendor", model.providerName)
        assertTrue(runCatching { multi.enable(task, "reviewer", "", pc) }.isFailure)
        assertTrue(runCatching { multi.enable(task, "reviewer", "", model = model) }.isFailure)
        device.put("supported", false)
        assertTrue(runCatching { multi.enable(task, "reviewer", "", pc, model) }.isFailure)
        device.put("supported", true)
        vendor.put("connected", false)
        assertTrue(runCatching { multi.enable(task, "reviewer", "", pc, model) }.isFailure)
        assertTrue(writes.isEmpty())
        vendor.put("connected", true)
        val state = multi.enable(task, "reviewer", "test", pc, model)
        assertEquals("Other", state.workers.single().deviceName)
        val input = writes.first().second.getJSONObject(1)
        assertEquals("remote", input.getString("executionDeviceId"))
        assertEquals("pi", input.getString("workerAgent"))
        assertEquals("fast", input.getString("model"))
        assertEquals("provider", input.getString("providerId"))
        assertFalse(input.has("workingDir") || input.has("delegateTask"))
        assertEquals("maker:worker:dispatch-ui-assignment", writes.last().first)
    }

    @Test fun changedDeviceOrProviderBlocksInitialAssignment() = runBlocking {
        val pc = multi.devices(task).single()
        assignmentMismatch = true
        assertTrue(runCatching { multi.enable(task, "reviewer", "test", pc, multi.models(task, pc).single()) }.isFailure)
        assignmentMismatch = false
        wrongModel = true
        assertTrue(runCatching { multi.create(task, "developer", "test", model = multi.models(task).single()) }.isFailure)
        assertEquals(listOf("maker:session:enable-orca", "maker:worker:create"), writes.map { it.first })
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
