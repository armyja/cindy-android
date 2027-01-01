package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TeamPluginTest : LocalizedTest() {
    private val lead = "lead"
    private val caps = JSONObject("""{"supportsOrcaWorkerPermissionMode":true,"supportsOrcaWorkerAgentDevice":true}""")

    private fun antigravity() = JSONObject("""{
        "providerId":"acp-plugin:_root__cindy-antigravity-acp:agy",
        "name":"Google Gemini","availability":{"state":"available"},
        "permissionModes":[{"id":"ask"},{"id":"auto"},{"id":"bypassPermissions"}],
        "models":[{"id":"gemini-3-pro","displayName":"Gemini Pro","efforts":["low","high"],"defaultEffort":"high"}]
    }""")

    private fun gemini() = JSONObject("""{
        "providerId":"acp-plugin:google-gemini:gemini-cli",
        "name":"Google Gemini","availability":{"state":"available"},
        "permissionModes":[{"id":"auto"}],
        "models":[{"id":"gemini-2.5","displayName":"Gemini 2.5"}]
    }""")

    private fun pluginEngines() = JSONArray()
        .put(antigravity())
        .put(gemini())
        .put(JSONObject("""{"providerId":"acp-plugin:no-auto:eng","name":"No Auto",
            "availability":{"state":"available"},"permissionModes":[{"id":"ask"}],
            "models":[{"id":"m"}]}"""))
        .put(JSONObject("""{"providerId":"acp-plugin:disabled:eng","name":"Disabled",
            "availability":{"state":"unavailable"},"permissionModes":[{"id":"auto"}],
            "models":[{"id":"m"}]}"""))
        .put(JSONObject("""{"providerId":"acp-plugin:hidden:eng","name":"Hidden","hidden":true,
            "availability":{"state":"available"},"permissionModes":[{"id":"auto"}],
            "models":[{"id":"m"}]}"""))
        .put(JSONObject("""{"providerId":"acp-plugin:remote:eng","name":"Remote","deviceId":"other",
            "availability":{"state":"available"},"permissionModes":[{"id":"auto"}],
            "models":[{"id":"m"}]}"""))

    private fun builtinCatalog() = JSONObject("""{
        "providers":[{"id":"provider","name":"Vendor","connected":true,"agents":["pi"],
            "routing":{"pi":{}},"models":{"pi":[{"id":"fast","mode":"chat","displayName":"Fast"}]}}]
    }""")

    private fun readRpc(
        engines: Any = pluginEngines(), capsValue: JSONObject = caps
    ) = TaskRpc { channel, _ ->
        when (channel) {
            "maker:list-available-agents" -> JSONArray().put("pi").put("codex")
            "maker:list-plugin-engines" -> if (engines is Exception) throw engines else engines
            "maker:get-capabilities" -> capsValue
            "maker:provider:list" -> builtinCatalog()
            else -> error("Unexpected RPC $channel")
        }
    }

    @Test fun devicePluginModelsRequireAvailableAutoEngineModelsAndCapability() = runBlocking {
        val models = readTeamModelsForDevice(readRpc(), "host")
        val plugins = models.filter { it.agent == "acp" }
        assertEquals(2, plugins.size)
        val anti = plugins.single { it.providerId == "acp-plugin:_root__cindy-antigravity-acp:agy" }
        assertEquals("Antigravity", anti.providerName)
        assertEquals("Gemini Pro", anti.label)
        assertEquals("gemini-3-pro", anti.model)
        assertEquals("host", anti.deviceId)
        assertEquals("high", anti.defaultEffort)
        assertTrue(plugins.any { it.providerId == "acp-plugin:google-gemini:gemini-cli" && it.label == "Gemini 2.5" })
        assertTrue(models.any { it.agent == "pi" && it.model == "fast" })

        // A device that cannot grant Worker permissions or a failed plugin catalog keeps built-ins intact.
        val noCapability = readTeamModelsForDevice(readRpc(capsValue = JSONObject()), "host")
        assertTrue(noCapability.none { it.agent == "acp" })
        assertTrue(noCapability.any { it.agent == "pi" && it.model == "fast" })

        val noPlugins = readTeamModelsForDevice(
            readRpc(engines = IllegalStateException("CHANNEL_NOT_ALLOWED")), "host")
        assertTrue(noPlugins.none { it.agent == "acp" })
        assertTrue(noPlugins.any { it.agent == "pi" })
    }

    @Test fun workerCreationAndDispatchValidateLocalPluginEngineAndReadBack() = runBlocking {
        val writes = mutableListOf<Pair<String, JSONArray>>()
        val members = JSONArray()
        // Real enable flow starts from a non-Lead session; the desktop marks it lead on success.
        val row = JSONObject().put("id", lead).put("agentKind", "codex")
            .put("workingDir", "/project").put("workspaceKind", "project")
            .put("status", "active").put("userSendAt", 1700000000000L)
        fun member(id: String, sessionId: String, body: JSONObject) = JSONObject()
            .put("id", id).put("teamId", "team").put("leadSessionId", lead).put("sessionId", sessionId)
            .put("role", body.getString("role")).put("label", body.getString("label"))
            .put("status", "idle")
            .put("session", JSONObject().put("id", sessionId).put("orcaLeadSessionId", lead)
                .put("title", "Plugin task").put("agentKind", "acp")
                .put("model", body.getString("model")).put("providerId", body.getString("providerId")))
            .put("modelIdentity", JSONObject().put("agentKind", "acp")
                .put("model", body.getString("model")).put("providerId", body.getString("providerId")))
        val rpc = TaskRpc { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> {
                    assertEquals(lead, args.getString(0))
                    JSONObject(row.toString())
                }
                "maker:get-capabilities" -> caps
                "maker:plugins:get-state" -> JSONObject().put("effectiveEnabled", true)
                "maker:worker-roles:get" -> JSONObject("""{"roles":[]}""")
                "maker:list-available-agents" -> JSONArray().put("pi").put("codex")
                "maker:list-plugin-engines" -> pluginEngines()
                "maker:provider:list" -> builtinCatalog()
                "maker:orca:execution-devices" -> JSONObject().put("devices",
                    JSONArray().put(JSONObject("""{"deviceId":"remote","name":"Other","supported":true}""")))
                "local-db:orca-workflows:list-workers-by-lead" -> JSONArray(members.toString())
                "maker:session:enable-orca", "maker:worker:create" -> {
                    writes += channel to args
                    val enable = channel == "maker:session:enable-orca"
                    val body = args.getJSONObject(if (enable) 1 else 0)
                    val index = members.length() + 1
                    val workerId = "worker-$index"
                    val sessionId = "session-$index"
                    if (enable) row.put("orcaRole", "lead")
                    members.put(member(workerId, sessionId, body))
                    JSONObject().put("workerId", workerId).put("workerSessionId", sessionId)
                        .put("workerPermissionMode", "auto").put("dispatched", true).apply {
                            if (enable) put("teamId", "team") else put("ok", true)
                        }
                }
                "maker:worker:dispatch-ui-assignment" -> {
                    writes += channel to args
                    val sessionId = args.getString(1)
                    val id = (0 until members.length()).map { members.getJSONObject(it) }
                        .single { it.getString("sessionId") == sessionId }.getString("id")
                    JSONObject().put("ok", true).put("workerId", id).put("workerSessionId", sessionId)
                }
                else -> error("Unexpected RPC $channel")
            }
        }
        val task = row.task()
        val api = TeamApi(rpc)
        val plugin = api.models(task).single {
            it.agent == "acp" && it.providerId == "acp-plugin:_root__cindy-antigravity-acp:agy" &&
                it.model == "gemini-3-pro"
        }
        // The same option list feeds TeamOptionsMenu's provider/model picker during creation.
        assertEquals("Antigravity", plugin.providerName)
        assertEquals("Gemini Pro", plugin.label)
        assertEquals("high", plugin.defaultEffort)
        val started = api.enable(task, "developer", "执行插件任务", model = plugin)
        assertTrue(started.enabled)
        assertEquals("acp", started.workers.single().agent)
        assertEquals("gemini-3-pro", started.workers.single().model)
        assertEquals("acp-plugin:_root__cindy-antigravity-acp:agy", started.workers.single().providerId)
        assertEquals("developer", started.workers.single().role)
        assertEquals("idle", started.workers.single().status)
        val enableBody = writes.first().second.getJSONObject(1)
        assertEquals("acp", enableBody.getString("workerAgent"))
        assertEquals("gemini-3-pro", enableBody.getString("model"))
        assertEquals("acp-plugin:_root__cindy-antigravity-acp:agy", enableBody.getString("providerId"))
        assertEquals("high", enableBody.getString("effort"))
        assertEquals("auto", enableBody.getString("workerPermissionMode"))
        assertTrue(enableBody.has("agentDeviceId") && enableBody.isNull("agentDeviceId"))
        assertFalse(enableBody.has("executionDeviceId"))
        assertEquals("maker:worker:dispatch-ui-assignment", writes.last().first)
        assertEquals("执行插件任务", writes.last().second.getString(2))

        assertEquals(listOf("low", "high"), plugin.efforts)
        val beforeInvalid = writes.size
        assertTrue(runCatching { api.create(task, "reviewer", "", model = plugin.copy(effort = "max")) }.isFailure)
        assertEquals(beforeInvalid, writes.size)
        val created = api.create(task, "reviewer", "复核插件任务", model = plugin.copy(effort = "low"))
        assertEquals(2, created.workers.size)
        val createBody = writes.filter { it.first == "maker:worker:create" }.single().second.getJSONObject(0)
        assertEquals("acp", createBody.getString("agent"))
        assertEquals("low", createBody.getString("effort"))
        assertEquals("gemini-3-pro", createBody.getString("model"))
        assertEquals("acp-plugin:_root__cindy-antigravity-acp:agy", createBody.getString("providerId"))
        assertEquals("auto", createBody.getString("workerPermissionMode"))
        assertEquals(lead, createBody.getString("leadSessionId"))

        // Execution-device workers never offer plugin engines.
        val multi = TeamApi(rpc, "host") { id -> readTeamModelsForDevice(rpc, id) }
        val remote = multi.devices(task).single()
        assertTrue(multi.models(task, remote).none { it.agent == "acp" })
        val before = writes.size
        assertTrue(runCatching {
            multi.enable(task, "developer", "", remote, plugin.copy(deviceId = remote.id))
        }.isFailure)
        assertEquals(before, writes.size)
    }
}
