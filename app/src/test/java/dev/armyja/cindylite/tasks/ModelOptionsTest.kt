package dev.armyja.cindylite.tasks

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ModelOptionsTest {
    private val row = JSONObject("""{"id":"current","model":"first","agentKind":"codex",
        "providerId":"chosen","effort":"low","permissionMode":"ask","fastMode":true}""")
    private val task = row.task()
    private val providers = JSONObject("""{"providers":[
        {"id":"another","connected":true,"routing":{"codex":{}},"models":{"codex":[{"id":"wrong"}]}},
        {"id":"chosen","connected":true,"routing":{"codex":{}},"models":{
        "pi":[{"id":"wrong-engine"}],"codex":[
            {"id":"first","name":"First","efforts":["low","high"],"defaultEffort":"low"},
            {"id":"second","efforts":["high"],"supportsFastMode":true},
            {"id":"hidden","defaultEnabled":false},{"id":"removed","disabled":true},
            {"id":"not-chat","mode":"embedding"}]}}]}""")
    private val caps = JSONObject().put("supportsModelWindowSwitchGuard", true).put("hasFastMode", true)
    private val writes = mutableListOf<Pair<String, JSONArray>>()
    private var result = JSONObject()
    private var persist = true
    private val api = ModelOptions { channel, args ->
        when (channel) {
            "local-db:sessions:get" -> JSONObject(row.toString())
            "maker:provider:list" -> providers
            "maker:get-capabilities" -> caps
            else -> {
                writes.add(channel to args)
                if (persist) when (channel) {
                    "maker:set-effort" -> row.put("effort", args.getString(1))
                    "maker:set-model" -> row.put("model", args.getString(1))
                        .put("effort", args.getJSONObject(4).getString("effort"))
                    "maker:switch-session-agent" -> row.put("model", args.getString(2)).put("effort", args.getString(4))
                }
                result
            }
        }
    }

    @Test fun filtersRoutesAndVerifiesGuardedWrite() = runBlocking {
        val choices = api.list(task)
        assertEquals(listOf("first", "second"), choices.map { it.model })
        val updated = api.select(task, choices.last(), "high")
        assertEquals("second", updated.model)
        assertEquals("high", updated.effort)
        val (channel, args) = writes.single()
        assertEquals("maker:set-model", channel)
        assertEquals("chosen", args.getString(2))
        assertTrue(args.isNull(3))
        assertTrue(args.getJSONObject(4).getBoolean("fastMode"))
        assertFalse(args.getJSONObject(4).has("permissionMode"))
    }

    @Test fun sameEngineRebuildKeepsProviderAndNeverChangesPermission() = runBlocking {
        caps.put("supportsRemoteModelWindowRebuild", true).put("supportsSessionAgentSwitch", true)
        api.select(task, api.list(task).last(), "high")
        val (channel, args) = writes.single()
        assertEquals("maker:switch-session-agent", channel)
        assertEquals("codex", args.getString(1))
        assertEquals("chosen", args.getString(3))
        assertEquals(6, args.length())
    }

    @Test fun effortOnlyIsSingleScopedOperation() = runBlocking {
        val updated = api.select(task, api.list(task).first(), "high")
        assertEquals("high", updated.effort)
        assertEquals("maker:set-effort", writes.single().first)
        assertTrue(writes.single().second.getJSONObject(2).getBoolean("taskChoice"))
    }

    @Test fun rejectsForgedOrStaleChoicesBeforeWriting() = runBlocking {
        val choice = api.list(task).last()
        assertTrue(runCatching { api.select(task, choice, "not-supported") }.exceptionOrNull() is IOException)
        assertTrue(runCatching { api.select(task, choice.copy(model = "wrong"), "high") }.exceptionOrNull() is IOException)
        row.put("providerId", "another")
        assertTrue(runCatching { api.select(task, choice, "high") }.exceptionOrNull() is IOException)
        assertTrue(writes.isEmpty())
    }

    @Test fun noSuccessWhenHostDidNotApply() = runBlocking {
        val choice = api.list(task).last()
        persist = false
        for (key in listOf("deferred", "superseded", "contextWindowConfirmationRequired", "ignored")) {
            result = JSONObject().put(key, true)
            assertTrue(runCatching { api.select(task, choice, "high") }.exceptionOrNull() is IOException)
        }
        assertEquals(4, writes.size)
    }
}
