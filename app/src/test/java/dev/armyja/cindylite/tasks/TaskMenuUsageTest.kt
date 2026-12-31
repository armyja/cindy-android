package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskMenuUsageTest : LocalizedTest() {
    private val pc = Computer("pc", "PC", "mac", true, true, false)
    private val now = System.currentTimeMillis()
    private val reset = now / 1000 + 7200
    private val limits = "maker:usage:codex-rate-limits"
    private val providers = "maker:provider:list"
    private val legacy = "maker:usage:account"

    private fun session(provider: String? = "openai", agent: String = "codex", model: String = "gpt-5.4-mini") =
        JSONObject().put("id", "private-session").put("title", "Private title").put("source", "desktop")
            .put("agentKind", agent).put("model", model).put("status", "active")
            .put("providerId", provider ?: JSONObject.NULL)

    private fun scopedProvider(id: String, native: String = "codex") = JSONObject().put("id", id)
        .put("auth", JSONObject().put("method", "oauth").put("native", native))

    private fun catalog(provider: JSONObject) = JSONObject().put("providers", JSONArray().put(provider))

    private fun quota(used: Int, minutes: Int = 300, end: Long = reset) =
        JSONObject().put("usedPercent", used).put("windowMinutes", minutes).put("resetsAt", end)

    private fun bucket(used: Int, name: String? = null) =
        JSONObject().put("primary", quota(used)).put("limitName", name)

    private fun rpc(row: JSONObject, call: (String, JSONArray) -> Any?) = TaskRpc { channel, args ->
        if (channel == "local-db:sessions:get") {
            assertEquals("""["private-session"]""", args.toString())
            row
        } else call(channel, args)
    }

    @Test fun readsDefaultAccountUsingTheGenericAndLongestMatchingModelLimitsOnly() = runTest {
        for (id in listOf("openai", null)) {
            val row = session(id)
            val usage = rpc(row) { channel, args ->
                assertEquals(limits, channel)
                assertEquals(0, args.length())
                val table = JSONObject()
                    .put("__default__", bucket(1))
                    .put("codex", bucket(13).put("secondary", quota(39, 10080, reset + 190000)))
                    .put("other", bucket(4, "unrelated"))
                    .put("short", bucket(6, "GPT-5"))
                    .put("model", bucket(55, "GPT 5.4").put("secondary", quota(100, 10080, 1)))
                JSONObject().put("rateLimitsByLimitId", table)
                    .put("appServerBuckets", JSONObject().put("codex", bucket(10))).put("rateLimits", bucket(9))
            }.readMenuUsage(row.task(), pc)!!
            assertEquals(listOf("87%", "61%", "45%"), Regex("[0-9]+%").findAll(usage.value).map { it.value }.toList())
            assertEquals(reset * 1000, usage.resetsAtMs)
            assertTrue(usage.resetLabel.orEmpty().contains("天"))
            assertNull(usage.shortFill)
            assertEquals(pc, usage.computer)
        }
    }

    @Test fun scopedCodexUsesOnlyTheMatchingOAuthAccountAndRequiresAScopedReply() = runTest {
        val row = session("account2")
        for (id in listOf(null, "openai", "account2")) {
            val calls = mutableListOf<String>()
            val usage = rpc(row) { channel, args ->
                calls += channel
                when (channel) {
                    providers -> catalog(scopedProvider("account2"))
                    limits -> {
                        assertEquals("""["account2"]""", args.toString())
                        JSONObject().put("providerId", id).put("rateLimits", bucket(90)
                            .put("secondary", quota(0, 10080, reset + 100)))
                    }
                    else -> error("Unexpected account fallback")
                }
            }.readMenuUsage(row.task(), pc)
            assertEquals(id == "account2", usage != null)
            if (usage != null) {
                assertEquals(0.1f, usage.shortFill)
                assertEquals(1.0f, usage.weekFill)
            }
            assertEquals(listOf(providers, limits), calls)
        }
    }

    @Test fun unverifiedAndPooledProvidersNeverReadUsage() = runTest {
        val row = session("account2")
        for (entry in listOf(
            scopedProvider("account3"),
            scopedProvider("account2").put("subscriptionPool", "openai"),
            scopedProvider("account2").put("subscriptionPoolAlias", true),
            scopedProvider("account2").put("auth", JSONObject().put("method", "apiKey")),
            scopedProvider("account2").put("suspended", true),
            scopedProvider("account2").put("connected", false)
        )) {
            val remote = rpc(row) { channel, _ -> assertEquals(providers, channel); catalog(entry) }
            assertNull(remote.readMenuUsage(row.task(), pc))
        }
    }

    @Test fun defaultLegacyFallbackIsBoundToTheSameAccountAndNeverUsesAnotherModelsQuota() = runTest {
        val row = session()
        for (name in listOf("unrelated", "gpt-5-4 mini")) {
            val usage = rpc(row) { channel, args ->
                when (channel) {
                    limits -> throw LinkError("CHANNEL_NOT_ALLOWED")
                    legacy -> {
                        assertEquals("""["codex"]""", args.toString())
                        bucket(0).put("appServerBuckets", JSONObject().put("custom", bucket(72, name)))
                    }
                    else -> error("Unexpected fallback")
                }
            }.readMenuUsage(row.task(), pc)
            if (name == "unrelated") assertNull(usage) else assertTrue(usage!!.value.contains("28%"))
        }
    }

    @Test fun accountChangesAndScopedErrorsNeverFallBack() = runTest {
        for ((row, failure) in listOf(
            session() to LinkError("PRECONDITION_FAILED"),
            session() to LinkError("IPC_ERROR", "[PRECONDITION_FAILED] Account changed"),
            session("account2") to LinkError("CHANNEL_NOT_ALLOWED")
        )) {
            val remote = rpc(row) { channel, _ ->
                when (channel) {
                    providers -> catalog(scopedProvider("account2"))
                    limits -> throw failure
                    else -> error("Account switched")
                }
            }
            assertNull(remote.readMenuUsage(row.task(), pc))
        }
    }

    @Test fun gatewaySharedUnknownAndStaleRoutesAreSkipped() = runTest {
        for (row in listOf(
            session("xd"), session("sroute:gateway"), session(model = "OpenAI-Codex/test"),
            session(model = "codex/test"), session(model = "chatgpt/gpt-5"), session(model = "xai/grok"),
            session().put("remoteHostId", "host"), session().put("sharedTaskId", "shared"),
            session().put("agentDeviceId", "share:provider"), session(null).put("agentDeviceId", "other"),
            session().put("agentSwitchIntent", JSONObject()), session().put("isSharedTask", true)
        )) {
            val remote = rpc(row) { _, _ -> error("Not the current account") }
            assertNull(remote.readMenuUsage(row.task(), pc) { _, _ -> error("Unexpected device connection") })
        }
        val before = session().task()
        for (row in listOf(session("changed"), session().put("id", "other"), session(model = "different"))) {
            assertNull(rpc(row) { _, _ -> error("Outdated route") }.readMenuUsage(before, pc))
        }
    }

    @Test fun readsFromTheExecutionDeviceWithoutForwardingTheSession() = runTest {
        val row = session("account2").put("agentDeviceId", "other")
        val host = rpc(row) { _, _ -> error("Wrong device") }
        assertNull(host.readMenuUsage(row.task(), pc))
        val device = pc.copy(id = "other")
        val execution = TaskRpc { channel, args ->
            assertFalse(args.toString().contains("private-session"))
            assertFalse(args.toString().contains("Private title"))
            when (channel) {
                providers -> catalog(scopedProvider("account2"))
                limits -> JSONObject().put("providerId", "account2").put("rateLimits", bucket(20))
                else -> error("Unexpected request")
            }
        }
        assertNull(host.readMenuUsage(row.task(), pc) { _, read -> read(execution, pc) })
        val usage = host.readMenuUsage(row.task(), pc) { target, read ->
            assertEquals("other", target)
            read(execution, device)
        }
        assertEquals(device, usage!!.computer)
        assertTrue(usage.value.contains("80%"))
    }

    @Test fun claudeDefaultRequiresSubscriptionAndIgnoresExpiredAndUnrelatedWindows() = runTest {
        val row = session(null, "cc", "claude-opus-4")
        for (route in listOf("gateway", "subscription")) {
            val result = rpc(row) { channel, args ->
                when (channel) {
                    "maker:claude-session-route:get" -> {
                        assertEquals("private-session", args.getString(0))
                        route
                    }
                    "maker:usage:claude-subscription" -> {
                        assertEquals("subscription", route)
                        assertEquals(0, args.length())
                        JSONObject("""{"fiveHour":{"utilization":90},"sevenDay":{"utilization":68,"resetsAt":1},
                            "scoped":[{"modelDisplayName":"Sonnet","utilization":83},
                            {"modelDisplayName":"Opus","utilization":6}]}""")
                    }
                    else -> error("Unexpected route")
                }
            }.readMenuUsage(row.task(), pc)
            if (route == "gateway") assertNull(result) else {
                assertTrue(result!!.value.contains("10%"))
                assertTrue(result.value.contains("94%"))
                assertFalse(result.value.contains("17%"))
                assertFalse(result.value.contains("32%"))
            }
        }
    }

    @Test fun xaiHandlesFreshWeeklyLimitsOnly() = runTest {
        val row = session("xai", "pi", "xai/grok")
        for (time in listOf(now, now - 31 * 60_000)) {
            val usage = rpc(row) { channel, args ->
                assertEquals("maker:usage:xai-subscription", channel)
                assertEquals(0, args.length())
                JSONObject().put("creditUsagePercent", 65).put("updatedAt", time).put("resetsAt", reset)
            }.readMenuUsage(row.task(), pc)
            if (time == now) assertTrue(usage!!.value.contains("35%")) else assertNull(usage)
        }
    }

    @Test fun pluginQuotaResolvesModelGroupAndUsesMillisecondResets() = runTest {
        val row = session("acp-plugin:antigravity:agy", "acp", "gemini-4-neon")
        val data = JSONObject().put("updatedAt", now).put("windows", JSONArray("""[
            {"label":"Claude and GPT models · weekly","remainingPercent":17},
            {"label":"Gemini Models · weekly","remainingPercent":95},
            {"label":"Gemini Models · 5h","remainingPercent":80,"resetsAt":${reset * 1000}}]"""))
        val usage = rpc(row) { channel, args ->
            assertEquals("maker:get-plugin-engine-usage", channel)
            assertEquals("antigravity:agy", args.getString(0))
            assertEquals("private-session", args.getJSONObject(1).getString("sessionId"))
            data
        }.readMenuUsage(row.task(), pc)!!
        assertEquals(0.8f, usage.shortFill)
        assertEquals(0.95f, usage.weekFill)
        assertEquals(reset * 1000, usage.resetsAtMs)
        val remote = row.put("agentDeviceId", "other")
        val host = rpc(remote) { _, _ -> error("Wrong route") }
        val execution = TaskRpc { _, args ->
            assertEquals(1, args.length())
            data.put("windows", JSONArray("""[{"label":"Week","models":["other"],"remainingPercent":9}]"""))
        }
        assertNull(host.readMenuUsage(remote.task(), pc) { _, read -> read(execution, pc.copy(id = "other")) })
    }

    @Test fun cancellationAndAccessLossNeverTriggerFallback() = runTest {
        val row = session()
        for (failure in listOf(LoginRequired(), CancellationException(), LinkError("ACCESS_REVOKED"))) {
            val result = runCatching {
                rpc(row) { channel, _ -> assertEquals(limits, channel); throw failure }.readMenuUsage(row.task(), pc)
            }
            assertSame(failure, result.exceptionOrNull())
        }
    }
}
