package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskModesTest : LocalizedTest() {
    private val row = JSONObject("""{"id":"task","agentKind":"codex","model":"model","permissionMode":"ask",
        "status":"active","planModeEnabled":false}""")
    private val task = row.task()
    private var capabilities = JSONObject("""{"planMode":{"supported":true}}""")
    private var goal: JSONObject? = null
    private var goalAvailable = true
    private var applyWrites = true
    private val writes = mutableListOf<Pair<String, JSONArray>>()
    private val service = TaskModes { channel, args ->
        when (channel) {
            "local-db:sessions:get" -> {
                assertEquals(task.id, args.getString(0))
                JSONObject(row.toString())
            }
            "maker:get-capabilities" -> {
                assertEquals(task.agent, args.getString(0))
                capabilities
            }
            "maker:goal:get-status" -> {
                if (!goalAvailable) throw IOException("unsupported")
                assertEquals(task.id, args.getString(0))
                goal
            }
            else -> {
                writes += channel to args
                if (applyWrites) when (channel) {
                    "maker:set-plan-mode" -> row.put("planModeEnabled", args.getBoolean(1))
                    "maker:goal:set" -> goal = active(args.getJSONObject(0).getString("objective"))
                    "maker:goal:pause" -> goal!!.put("status", "paused")
                    "maker:goal:resume" -> goal!!.put("status", "active")
                    "maker:goal:clear" -> goal = null
                    else -> fail("Unexpected write to $channel")
                }
                if (channel == "maker:set-plan-mode") JSONObject() else JSONObject().put("ok", true)
            }
        }
    }

    private fun active(text: String) = JSONObject().put("sessionId", task.id).put("objective", text)
        .put("status", "active").put("startedAt", 100L).put("turnsUsed", 1).put("tokensUsed", 42)

    @Test fun probesFeaturesSeparatelyAndNeverUsesLegacyPermissions() = runBlocking {
        goalAvailable = false
        assertEquals(TaskModes.Options(plan = false), service.load(task))
        capabilities = JSONObject("""{"permissionModes":[{"id":"plan"}]}""")
        goalAvailable = true
        assertEquals(TaskModes.Options(supportsGoal = true), service.load(task))
        assertTrue(runCatching { service.setPlan(task, true) }.exceptionOrNull() is IOException)
        assertTrue(writes.isEmpty())
    }

    @Test fun planSwitchRequiresPersistedResultAndKeepsPermissions() = runBlocking {
        service.setPlan(task, true)
        assertEquals("maker:set-plan-mode", writes.single().first)
        val args = writes.single().second
        assertEquals(2, args.length())
        assertEquals(task.id, args.getString(0))
        assertTrue(args.getBoolean(1))
        assertEquals(true, service.load(task).plan)
        assertEquals("ask", row.getString("permissionMode"))
        applyWrites = false
        assertTrue(runCatching { service.setPlan(task, false) }.exceptionOrNull() is IOException)
    }

    @Test fun managedOrStaleTasksCannotBeModified() = runBlocking {
        for ((name, value) in listOf("source" to "bot", "status" to "archived", "model" to "different",
            "agentDeviceId" to "remote", "orcaRole" to "worker")) {
            val old = row.opt(name)
            row.put(name, value)
            assertEquals(TaskModes.Options(), service.load(task))
            assertTrue(runCatching { service.setPlan(task, true) }.isFailure)
            assertTrue(runCatching { service.start(task, "目标", null) }.isFailure)
            row.put(name, old)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun fullGoalLifecyclePreservesComputerDefaults() = runBlocking {
        val running = service.start(task, "  运行检查  ", null)
        val payload = writes.single().second.getJSONObject(0)
        assertEquals(task.id, payload.getString("sessionId"))
        assertEquals("运行检查", payload.getString("objective"))
        assertFalse(payload.has("limits"))
        assertTrue(running.canPause)
        goal!!.put("turnsUsed", 3)
        val paused = service.change(task, running, TaskModes.Action.PAUSE)!!
        assertEquals(3L, paused.turns)
        assertTrue(paused.canResume)
        val resumed = service.change(task, paused, TaskModes.Action.RESUME)!!
        assertTrue(resumed.canPause)
        assertNull(service.change(task, resumed, TaskModes.Action.CLEAR))
        assertEquals(listOf("maker:goal:set", "maker:goal:pause", "maker:goal:resume", "maker:goal:clear"),
            writes.map { it.first })
        writes.drop(1).forEach { assertEquals(task.id, it.second.getString(0)) }
    }

    @Test fun explicitLimitsIncludeNullableFieldsAndBlockUnconfirmedStarts() = runBlocking {
        assertTrue(runCatching { service.start(task, " ", null) }.isFailure)
        assertTrue(runCatching { service.start(task, "目标", TaskModes.Limits(maxTurns = 0)) }.isFailure)
        applyWrites = false
        val limits = TaskModes.Limits(10, 500_000, null)
        assertTrue(runCatching { service.start(task, "目标", limits) }.exceptionOrNull() is IOException)
        val sent = writes.single().second.getJSONObject(0).getJSONObject("limits")
        assertEquals(10, sent.getInt("maxTurns"))
        assertEquals(500_000, sent.getInt("budgetTokens"))
        assertTrue(sent.has("noProgressLimit") && sent.isNull("noProgressLimit"))
    }

    @Test fun neverReplacesAnExistingGoalOrChangesAStaleOne() = runBlocking {
        goal = active("原目标")
        val snapshot = service.load(task).goal!!
        assertTrue(runCatching { service.start(task, "新目标", null) }.isFailure)
        assertTrue(runCatching { service.change(task, snapshot, TaskModes.Action.RESUME) }.isFailure)
        goal!!.put("startedAt", 200L)
        assertTrue(runCatching { service.change(task, snapshot, TaskModes.Action.CLEAR) }.isFailure)
        goal!!.put("sessionId", "another")
        assertFalse(service.load(task).supportsGoal)
        assertTrue(runCatching { service.start(task, "新目标", null) }.isFailure)
        assertTrue(writes.isEmpty())
    }
}
