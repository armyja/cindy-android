package dev.armyja.cindylite.tasks

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkspaceApiTest {
    @Test fun buddiesUseOnlyVisibleBotsAndConversationLinks() = runTest {
        val api = WorkspaceApi { key, args ->
            assertEquals("maker:remote-resources:list", key)
            val input = args.getJSONObject(0)
            val client = input.getJSONObject("client")
            assertEquals(1, client.getInt("protocolVersion"))
            assertEquals("zh-CN", client.getString("locale"))
            assertEquals("teammates", input.getString("collectionId"))
            JSONObject("""
                {"collectionId":"teammates","items":[
                  {"ref":{"id":"first","kind":"bot","collectionId":"teammates"},
                   "display":{"title":"来福","status":{"label":{"translations":{"zh-CN":"在线"},
                       "fallback":"Online"}},"subtitle":"设计伙伴"},
                   "links":[{"rel":"following","target":{"kind":"session","sessionId":"unrelated"}},
                            {"rel":"conversation","target":{"kind":"session","sessionId":"actual"}}]},
                  {"ref":{"id":"second","kind":"bot","collectionId":"teammates"},
                   "display":{"title":"小陈","teammateActivity":{"phase":"running"}},
                   "links":[{"rel":"following","target":{"kind":"session","sessionId":"other"}}]},
                  {"ref":{"id":"third","kind":"plugin","collectionId":"teammates"},"display":{"title":"plugin"}}
                ]}
            """.trimIndent())
        }
        assertEquals(listOf(
            Buddy("first", "来福", "在线 · 设计伙伴", "actual"),
            Buddy("second", "小陈", "进行中")
        ), api.buddies())
    }

    @Test fun oneSnapshotFindsWaitingAndUnreadTasks() = runTest {
        var calls = 0
        val api = WorkspaceApi { key, args ->
            calls++
            assertEquals("maker:list-active", key)
            val input = args.getJSONObject(0)
            assertTrue(input.getBoolean("summary"))
            assertEquals(2, input.getInt("snapshotVersion"))
            JSONObject("""
                {"format":"active-sessions-v2","sessions":[
                  {"sessionId":"done","activityPhase":"completed","activityAttention":true},
                  {"sessionId":"read","activityPhase":"completed","activityAttention":false},
                  {"sessionId":"waiting","activityPhase":"needs-interaction","activityAttention":false,
                   "activityCurrentActionSummary":"请选择"},
                  {"sessionId":"busy","activityPhase":"running","activityAttention":true},
                  {"sessionId":"error","activityPhase":"error","activityAttention":true}
                ]}
            """.trimIndent())
        }
        val result = api.pending()
        assertEquals(listOf("waiting", "done", "error"), result.map { it.taskId })
        assertEquals(Attention("waiting", "请选择", "needs-interaction"), result.first())
        assertEquals(1, calls)
    }

    @Test fun acceptsOlderArrayResponses() = runTest {
        val api = WorkspaceApi { _, _ ->
            JSONArray("""[{"sessionId":"s","activityPhase":"needs-interaction"}]""")
        }
        assertEquals("s", api.pending().single().taskId)
    }

    @Test fun persistedTurnStatusHonorsClearAndInterruptionBoundaries() {
        val row = JSONObject("""{"id":"one","activeTurnStartedAt":10,"lastTurnEndedAt":20}""")
        assertTrue(row.task().completed)
        row.put("clearedAt", 21)
        assertFalse(row.task().completed)
        row.put("activeTurnStartedAt", 23)
        assertTrue(row.task().running)
        row.put("interruptedTurnStartedAt", 23).put("interruptedAwaitingAnswerAt", 23)
        assertFalse(row.task().running)
        assertTrue(row.task().needsInput)
        row.put("activeTurnStartedAt", 25)
        assertFalse(row.task().needsInput)
    }
}
