package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkspaceApiTest {
    private val task = Task("child", "同名", null, "codex", "model", 1L, false, "")
    private val bot = Buddy("A", "同名", "", "room-A", "🦊")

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
                   "display":{"title":"来福","avatar":{"kind":"asset","value":"cindy://avatar/cat","fallbackText":"来"},
                       "status":{"label":{"translations":{"zh-CN":"在线"},
                       "fallback":"Online"}},"subtitle":"设计伙伴"},
                   "links":[{"rel":"following","target":{"kind":"session","sessionId":"unrelated"}},
                            {"rel":"conversation","target":{"kind":"session","sessionId":"actual"}}]},
                  {"ref":{"id":"second","kind":"bot","collectionId":"teammates"},
                   "display":{"title":"小陈","avatar":{"value":null},"teammateActivity":{"phase":"running"}},
                   "links":[{"rel":"following","target":{"kind":"session","sessionId":"other"}}]},
                  {"ref":{"id":"third","kind":"plugin","collectionId":"teammates"},"display":{"title":"plugin"}}
                ]}
            """.trimIndent())
        }
        assertEquals(listOf(
            Buddy("first", "来福", "在线 · 设计伙伴", "actual", "cindy://avatar/cat"),
            Buddy("second", "小陈", "进行中")
        ), api.buddies())
    }

    @Test fun directAttributionNeedsNoDelegationLookups() = runTest {
        val api = WorkspaceApi { _, _ -> error("unexpected history request") }
        val input = listOf(task.copy(buddyId = "A"), task.copy(id = "other", buddyId = "B"))
        val enriched = api.attribute(input, listOf(bot))
        assertEquals(input.first().copy(buddyName = bot.name, avatar = bot.avatar), enriched.first())
        assertEquals(input.last(), enriched.last())
    }

    @Test fun delegatedTasksRequireMatchingRequesterAndAnUnambiguousChild() = runTest {
        val roster = listOf(bot, bot.copy(id = "B", sessionId = "room-B", avatar = "🐱"),
            bot.copy(id = "C", sessionId = null))
        val input = listOf(task, task.copy(id = "ambiguous"), task.copy(id = "foreign"),
            task.copy(id = "owned", buddyId = "B"), task.copy(id = "same-name"))
        val requests = mutableListOf<String>()
        val api = WorkspaceApi { channel, args ->
            assertEquals("maker:bot-delegations:list", channel)
            assertEquals(1, args.length())
            val session = args.getString(0)
            requests.add(session)
            when (session) {
                "room-A" -> JSONObject("""{"ok":true,"delegations":[
                  {"requestingBotId":"A","childSessionId":"child","targetBotId":"B"},
                  {"requestingBotId":"A","childSessionId":"ambiguous"},
                  {"requestingBotId":"B","childSessionId":"foreign"},
                  {"requestingBotId":"A","childSessionId":"owned"}]}""")
                "room-B" -> JSONObject("""{"ok":true,"delegations":[
                  {"requestingBotId":"B","childSessionId":"ambiguous"}]}""")
                else -> error("unknown conversation")
            }
        }
        repeat(2) {
            val result = api.attribute(input, roster)
            assertEquals(listOf("A", null, null, "B", null), result.map { it.buddyId })
            assertEquals(listOf("🦊", null, null, "🐱", null), result.map { it.avatar })
            assertEquals(input.map { it.id }, result.map { it.id })
        }
        assertEquals(listOf("room-A", "room-B"), requests.sorted())
        assertEquals(input, api.attribute(input, emptyList()))
    }

    @Test fun largeRostersAreBoundedAndSlowOrUnavailableHistoriesDoNotHideSuccess() = runTest {
        val roster = (1..100).map { bot.copy(id = "bot-$it", sessionId = "room-$it") }
        val requests = mutableListOf<String>()
        var concurrent = 0
        var peak = 0
        val api = WorkspaceApi { _, args ->
            val room = args.getString(0)
            requests.add(room)
            concurrent++
            peak = maxOf(peak, concurrent)
            try {
                delay(5)
                when (room) {
                    "room-1" -> awaitCancellation()
                    "room-2" -> throw IOException("unavailable")
                    "room-3" -> JSONObject("""{"ok":true,"delegations":[
                      {"requestingBotId":"bot-3","childSessionId":"child"}]}""")
                    "room-4" -> JSONObject("""{"ok":false,"delegations":[
                      {"requestingBotId":"bot-4","childSessionId":"child"}]}""")
                    else -> JSONObject()
                }
            } finally { concurrent-- }
        }
        assertEquals("bot-3", api.attribute(listOf(task), roster).single().buddyId)
        assertEquals(12, requests.size)
        assertEquals(4, peak)
        assertEquals(0, concurrent)
        assertEquals(1_800L, testScheduler.currentTime)
        api.attribute(listOf(task), roster)
        assertEquals(24, requests.distinct().size)
    }

    @Test fun delegationReadsRespectCancellationAndRevocation() = runTest {
        for (failure in listOf(LoginRequired(), CancellationException("stop"), LinkError("ACCESS_REVOKED"))) {
            val api = WorkspaceApi { _, _ -> throw failure }
            val result = runCatching { api.attribute(listOf(task), listOf(bot)) }
            assertEquals(failure.javaClass, result.exceptionOrNull()?.javaClass)
        }
        val slow = WorkspaceApi { _, _ -> awaitCancellation() }
        assertNull(withTimeoutOrNull(100L) { slow.attribute(listOf(task), listOf(bot)) })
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
