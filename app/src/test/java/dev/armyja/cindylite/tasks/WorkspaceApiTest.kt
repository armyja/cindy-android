package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkspaceApiTest : LocalizedTest() {
    private val task = Task("child", "同名", null, "codex", "model", 1L, false, "")
    private val bot = Buddy("A", "同名", "", "room-A", "🦊")

    @Test fun fullBoardUsesTwoCompactReadsAndNeverFetchesHistoryForUnreadResults() = runBlocking {
        val page = List(80) { task.copy(id = "s$it") } + task.copy(id = "room-A")
        val channels = mutableListOf<String>()
        val api = WorkspaceApi { channel, args ->
            channels.add(channel)
            when (channel) {
                "maker:list-active" -> {
                    assertTrue(args.getJSONObject(0).getBoolean("summary"))
                    JSONObject("""{"format":"active-sessions-v2","sessions":[
                        {"sessionId":"s0","activityAttention":true,"activityPhase":"completed",
                         "activityCompletionToken":"manual:new","completionToken":"old"},
                        {"sessionId":"s1","activityAttention":true,"activityPhase":"completed","completionToken":"v:1"},
                        {"sessionId":"s2","activityAttention":true,"activityPhase":"completed","completionToken":"v:2"},
                        {"sessionId":"s2","activityAttention":true,"activityPhase":"error","completionToken":"old"},
                        {"sessionId":"s3","activityAttention":true,"activityPhase":"error"},
                        {"sessionId":"s3","activityPhase":"needs-interaction","completionToken":"old"},
                        {"sessionId":"offpage","activityAttention":true,"activityPhase":"completed"},
                        {"sessionId":"room-A","activityAttention":true,"activityPhase":"completed"}
                    ]}""")
                }
                "maker:schedule:list-sidebar-index-runs" -> {
                    assertEquals("""[{"compact":true}]""", args.toString())
                    val runs = JSONArray()
                    for (id in page.map { it.id } + "offpage") {
                        runs.put(JSONObject().put("runId", "run-$id").put("scheduleId", "daily-$id")
                            .put("sessionId", id).put("status", "success"))
                    }
                    JSONObject().put("runs", runs)
                }
                else -> fail("unexpected request $channel")
            }
        }
        val alerts = api.boardAlerts(page, listOf(bot), null)
        assertEquals(listOf("maker:list-active", "maker:schedule:list-sidebar-index-runs"), channels.sorted())
        assertFalse(alerts.incomplete)
        assertTrue(alerts.extraTasks.isEmpty())
        assertEquals((0 until 80).map { "s$it" }.toSet(), alerts.unreadRuns.keys)
        assertEquals(mapOf("s0" to "manual:new", "s1" to "v:1", "s2" to null, "s3" to null),
            alerts.items.associate { it.taskId to it.completionToken })
        assertEquals(listOf("needs-interaction", "completed", "completed", "error"), alerts.items.map { it.kind })
    }

    @Test fun noPhantomTaskFromBuddyCompletionAndNoLossOfDelegatedTasks() = runTest {
        val checked = mutableListOf<String>()
        val api = WorkspaceApi { channel, args ->
            when (channel) {
                "maker:list-active" -> JSONArray("""[
                    {"sessionId":"room-A","activityPhase":"completed","activityAttention":true,
                     "activityCurrentActionSummary":"运行已正常结束"},
                    {"sessionId":"unknown","activityPhase":"completed","activityAttention":true},
                    {"sessionId":"room-B","activityPhase":"error","activityAttention":true},
                    {"sessionId":"child","activityPhase":"needs-interaction"},
                    {"sessionId":"offpage","activityPhase":"needs-interaction"}
                ]""")
                "local-db:sessions:get" -> {
                    val id = args.getString(0)
                    checked.add(id)
                    if (id == "room-B") JSONObject("""{"id":"room-B","source":"bot",
                        "companion":{"role":"home","id":"other"}}""")
                    else JSONObject("""{"id":"offpage","source":"desktop","status":"active","title":"真实任务",
                        "workingDir":"/project","updatedAt":1234}""")
                }
                else -> error("unexpected request")
            }
        }
        val delegated = task.copy(buddyId = bot.id, title = "运行已正常结束")
        val result = api.taskAlerts(listOf(delegated), listOf(bot))
        assertEquals(setOf("child", "offpage"), result.items.map { it.taskId }.toSet())
        assertFalse(result.incomplete)
        val extra = result.extraTasks.single()
        assertEquals("offpage", extra.id)
        assertEquals("真实任务", extra.title)
        assertEquals("/project", extra.workingDir)
        assertEquals(1234L, extra.updatedAt)
        assertEquals(setOf("room-B", "offpage"), checked.toSet())
        val pc = dev.armyja.cindylite.net.Computer("desktop", "Desktop", "linux", true, true, false)
        val room = task.copy(id = "room-A")
        val board = BoardSnapshot(pc, listOf(room, delegated), result.items + Attention(room.id, "等待回复", "needs-interaction"))
            .withoutPrivateRooms(listOf(bot))
        assertEquals(listOf(delegated), board.tasks)
        assertEquals(result.items, board.attention)
    }

    private fun waiting(count: Int) = JSONArray().apply {
        repeat(count) { put(JSONObject().put("sessionId", it.toString()).put("activityPhase", "needs-interaction")) }
    }

    private fun desktop(id: String) = JSONObject().put("id", id).put("status", "active")
        .put("source", "desktop").put("title", "任务 $id")

    @Test fun knownTaskWithoutAlertSurvivesAndNoCompletionOverridesAnOpenQuestion() = runTest {
        val api = WorkspaceApi { channel, args ->
            when (channel) {
                "maker:list-active" -> JSONArray("""[
                    {"sessionId":"waiting","activityPhase":"completed","activityAttention":true},
                    {"sessionId":"fail","activityPhase":"completed","activityAttention":true},
                    {"sessionId":"fail","activityPhase":"error","activityAttention":true},
                    {"sessionId":"fail","activityPhase":"error","activityAttention":true},
                    {"sessionId":"child","activityPhase":"needs-interaction"},
                    {"sessionId":"room-A","activityPhase":"needs-interaction"}
                ]""")
                "local-db:sessions:get" -> {
                    assertEquals("fail", args.getString(0))
                    desktop("fail").put("source", "bot")
                        .put("companion", JSONObject().put("role", "routine").put("id", "A"))
                }
                else -> error("Unexpected request")
            }
        }
        val page = listOf(task, task.copy(id = "no-alert"), task.copy(id = "waiting", needsInput = true))
        val result = api.taskAlerts(page, listOf(bot))
        assertEquals(listOf("child", "fail"), result.items.map { it.taskId })
        assertEquals("error", result.items.last().kind)
        assertEquals("A", result.extraTasks.single().buddyId)
        assertEquals(listOf("child", "no-alert", "waiting", "fail"), (page + result.extraTasks).map { it.id })
        assertFalse(result.incomplete)
    }

    @Test fun verificationTimeoutDoesNotIncludeWaitingForASlot() = runTest {
        var active = 0
        var peak = 0
        val api = WorkspaceApi { channel, args ->
            if (channel == "maker:list-active") waiting(8) else {
                peak = maxOf(peak, ++active)
                delay(1600)
                active--
                desktop(args.getString(0))
            }
        }
        val result = api.taskAlerts(emptyList(), emptyList())
        assertFalse(result.incomplete)
        assertEquals(List(8) { it.toString() }, result.extraTasks.map { it.id })
        assertEquals(4, peak)
    }

    @Test fun failedLookupsLeaveOnlyVerifiedTasksAndExistingAlerts() = runTest {
        val api = WorkspaceApi { channel, args ->
            if (channel == "maker:list-active") waiting(9) else when (val id = args.getString(0)) {
                "0" -> error("The listed task must not be fetched again")
                "1", "2", "3", "4" -> awaitCancellation()
                "5" -> throw IOException("temporary")
                "6" -> desktop("different-session")
                "7" -> desktop(id).put("source", "review")
                else -> desktop(id)
            }
        }
        val result = api.taskAlerts(listOf(task.copy(id = "0")), emptyList())
        assertTrue(result.incomplete)
        assertEquals(listOf("0", "8"), result.items.map { it.taskId })
        assertEquals("8", result.extraTasks.single().id)
    }

    @Test fun overallDeadlineRetainsResultsAndStopsUnboundedLookups() = runTest {
        var calls = 0
        val api = WorkspaceApi { channel, args ->
            if (channel == "maker:list-active") waiting(80) else {
                calls++
                if (args.getString(0) == "0") desktop("0") else awaitCancellation()
            }
        }
        val result = api.taskAlerts(emptyList(), emptyList())
        assertTrue(result.incomplete)
        assertEquals("0", result.extraTasks.single().id)
        assertEquals("0", result.items.single().taskId)
        assertTrue(calls in 2..79)
        assertTrue(testScheduler.currentTime < 12_000L)
    }

    @Test fun activityFailureAndTimeoutAreReportedAsPartial() = runTest {
        for (timeout in listOf(false, true)) {
            val api = WorkspaceApi { _, _ -> if (timeout) awaitCancellation() else throw IOException() }
            val result = api.taskAlerts(listOf(task), emptyList())
            assertTrue(result.incomplete)
            assertTrue(result.items.isEmpty())
            assertTrue(result.extraTasks.isEmpty())
        }
    }

    @Test fun neverSuppressesCallerCancellationOrRevocationDuringVerification() = runTest {
        val slow = WorkspaceApi { channel, _ -> if (channel == "maker:list-active") waiting(1) else awaitCancellation() }
        assertNull(withTimeoutOrNull(100) { slow.taskAlerts(emptyList(), emptyList()) })
        for (error in listOf(LoginRequired(), LinkError("ACCESS_REVOKED"), LinkError("REMOTE_DISABLED"),
            LinkError("DEVICE_REVOKED"), CancellationException("cancelled"))) {
            val api = WorkspaceApi { channel, _ -> if (channel == "maker:list-active") waiting(1) else throw error }
            val failure = runCatching { api.taskAlerts(emptyList(), emptyList()) }.exceptionOrNull()
            assertEquals(error.javaClass, failure?.javaClass)
            if (error is LinkError) assertEquals(error.code, (failure as LinkError).code)
        }
    }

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
