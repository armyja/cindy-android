package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.Instant

class TaskApiTest : LocalizedTest() {
    @Test fun listsActiveTasksAndConvertsTimestamps() = runBlocking {
        val rows = JSONArray("""[
            {"id":"x","agentKind":"cc","title":"会话","workingDir":"/dialogues/x",
             "workspaceKind":"dialogue","providerId":null,"activeTurnStartedAt":46,
             "updatedAt":"2026-09-20T05:00:00Z"},
            {"id":"y","status":"archived"},
            {"id":"z","orcaRole":"worker"},
            {"id":"b","status":"active","activeTurnStartedAt":20,"lastTurnEndedAt":23}
        ]""")
        var legacy = false
        val api = TaskApi { channel, args ->
            assertEquals("local-db:sessions:list", channel)
            assertEquals("active", args.getString(1))
            assertTrue(args.getJSONObject(2).getBoolean("taskPage"))
            if (legacy) rows else JSONObject().put("sessions", rows)
        }
        val tasks = api.list()
        assertEquals(listOf("x", "b"), tasks.map { it.id })
        assertEquals("claude-code", tasks.first().agent)
        assertEquals(Instant.parse("2026-09-20T05:00:00Z").toEpochMilli(), tasks.first().updatedAt)
        assertNull(tasks.first().workingDir)
        assertNull(tasks.first().providerId)
        assertTrue(tasks.first().running)
        assertFalse(tasks.last().running)
        legacy = true
        assertEquals(tasks, api.list())
    }

    @Test fun includesBotTasksButKeepsDirectConversationsOutOfTheList() = runBlocking {
        val api = TaskApi { _, _ ->
            JSONArray("""[
              {"id":"schedule","source":"bot","companion":{"id":"A","role":"routine"}},
              {"id":"chat","source":"bot","companion":{"id":"A","role":"home"}},
              {"id":"chan","source":"bot","companion":{"id":"B","role":"channel"}},
              {"id":"group","source":"bot","companion":{"id":"B","role":"group"}},
              {"id":"missing","source":"bot","companion":{"id":" ","role":"group"}},
              {"id":"orphan","source":"bot","createdBySession":{"botId":"B"}},
              {"id":"archived","source":"bot","companion":{"id":"B","role":"group"},"status":"archived"},
              {"id":"worker","source":"bot","companion":{"id":"A","role":"routine"},"orcaRole":"worker"}
            ]""")
        }
        val tasks = api.list()
        assertEquals(listOf("schedule", "chan", "group"), tasks.map { it.id })
        assertEquals(listOf("A", "B", "B"), tasks.map { it.buddyId })
    }

    @Test fun directAlertLookupsAndPagesExcludeAuxiliarySessionsAndKeepPromotedTasks() = runBlocking {
        val rows = JSONArray("""[
            {"id":"ordinary","source":"desktop","status":"active","hiddenAt":null},
            {"id":"hidden","source":"desktop","status":"active","hiddenAt":"2026-01-08T10:01:23Z"},
            {"id":"review","source":"review","status":"active"},
            {"id":"side","source":"side-chat","status":"active"},
            {"id":"promoted","source":"side-chat","sideChatPromoted":true,"status":"active"},
            {"id":"worker","source":"desktop","status":"active","orcaRole":"worker"},
            {"id":"remote","source":"desktop","status":"active","orcaRemoteLead":{"leadSessionId":"lead"}},
            {"id":"private","source":"desktop","status":"active","companion":{"id":"bot","role":"home"}},
            {"id":"old","source":"desktop","status":"archived"},
            {"id":"room","source":"bot","status":"active","companion":{"id":"bot","role":"thread"}},
            {"id":"assigned","source":"bot","status":"active","companion":{"id":"bot","role":"channel"}}
        ]""")
        val api = TaskApi { channel, args ->
            when (channel) {
                "local-db:sessions:list" -> JSONObject().put("sessions", rows)
                "local-db:sessions:get" -> rows.objects().single { it.string("id") == args.getString(0) }
                else -> error("Unexpected request")
            }
        }
        val expected = listOf("ordinary", "promoted", "assigned")
        assertEquals(expected, api.list().map { it.id })
        val ids = rows.objects().map { it.getString("id") }.toList()
        assertEquals(expected, ids.mapNotNull { api.visibleTask(it)?.id })
    }

    @Test fun directAlertLookupRequiresIdentitySourceAndActiveStatus() = runBlocking {
        for (raw in listOf("""{"id":"other","status":"active","source":"desktop"}""",
            """{"id":"t","status":"active"}""", """{"id":"t","source":"desktop"}""")) {
            val api = TaskApi { _, _ -> JSONObject(raw) }
            assertTrue(runCatching { api.visibleTask("t") }.exceptionOrNull() is IOException)
        }
    }

    @Test fun taskAttributionUsesExplicitIdsAndKeepsMatchingMetadataTogether() {
        val row = JSONObject("""{
          "id":"task",
          "taskTeammate":{"id":"A","name":"阿明","avatar":{"kind":"emoji","value":"🐱","fallbackText":"阿"}},
          "companion":{"id":"B","role":"routine"},
          "createdBySession":{"botId":"C","botName":"小陈"}
        }""")
        val enriched = row.task()
        assertEquals("A", enriched.buddyId)
        assertEquals("阿明", enriched.buddyName)
        assertEquals("🐱", enriched.avatar)
        row.getJSONObject("taskTeammate").remove("id")
        val owned = row.task()
        assertEquals("B", owned.buddyId)
        assertNull(owned.buddyName)
        assertNull(owned.avatar)
        row.remove("companion")
        val delegated = row.task()
        assertEquals("C", delegated.buddyId)
        assertEquals("小陈", delegated.buddyName)
        row.getJSONObject("createdBySession").put("botId", JSONObject.NULL)
        val anonymous = row.task()
        assertNull(anonymous.buddyId)
        assertNull(anonymous.buddyName)
        assertNull(anonymous.avatar)
    }

    @Test fun historyMaintainsRowOrderAndOnlyShowsVisibleBlocks() = runBlocking {
        val api = TaskApi { channel, args ->
            assertEquals("local-db:messages:list", channel)
            assertEquals("sess", args.getString(0))
            assertEquals("row7", args.getJSONObject(1).getString("before"))
            JSONArray("""[
              {"sessionId":"sess","id":"row6","role":"assistant","content":[
                {"type":"thinking","text":"internal"},{"type":"text","text":"OK"}],"createdAt":1},
              {"sessionId":"other","id":"row5","role":"user","content":"unrelated"},
              {"sessionId":"sess","id":"row4","role":"tool_result","content":"verbose"},
              {"sessionId":"sess","id":"row3","role":"tool_use","content":{"toolName":"Read","input":{"text":"args"}}},
              {"sessionId":"sess","id":"row2","role":"thinking","content":"hidden"},
              {"sessionId":"sess","id":"row1","clientId":"msg","role":"user","content":{"text":"Hi"},"createdAt":1}
            ]""")
        }
        val result = api.history("sess", "row7")
        assertFalse(result.hasOlder)
        val history = result.messages
        assertEquals(listOf("row1", "row3", "row6"), history.map { it.id })
        assertEquals(listOf("Hi", "使用工具 · Read", "OK"), history.map { it.text })
        assertEquals("msg", history.first().clientId)
    }

    @Test fun trimmedHistoryProvidesAnOlderPageEvenForShortResults() = runBlocking {
        val api = TaskApi { _, _ ->
            JSONArray("""[{"sessionId":"s","id":"tail","role":"user","content":"ok",
                     "agentMeta":{"remoteRowsTrimmed":true}}]""")
        }
        assertTrue(api.history("s").hasOlder)
    }

    @Test fun pagesContinueFromTheOldestDatabaseRowAndStopAtRepeatedCursors() = runBlocking {
        val api = TaskApi { _, _ ->
            JSONArray("""[
                {"sessionId":"s","id":"visible","role":"user","content":"Hi","agentMeta":{"remoteRowsTrimmed":true}},
                {"sessionId":"s","id":"hidden","role":"tool_result","content":"internal"}
            ]""")
        }
        val page = api.history("s")
        assertEquals("visible", page.messages.single().id)
        assertEquals("hidden", page.before)
        assertFalse(api.history("s", page.before).hasOlder)
    }

    @Test fun aRunOfInternalPagesYieldsAndCanContinueToOlderVisibleMessages() = runBlocking {
        var calls = 0
        val api = TaskApi { _, args ->
            val cursor = args.getJSONObject(1).optString("before")
            if (calls != 0) assertEquals("row-$calls", cursor)
            calls++
            if (calls <= 7) JSONArray().put(JSONObject().put("sessionId", "s")
                .put("id", "row-$calls").put("role", "tool_result")
                .put("agentMeta", JSONObject().put("remoteRowsTrimmed", true)))
            else JSONArray("""[{"sessionId":"s","id":"old","role":"user","content":"Hello"}]""")
        }
        val first = api.history("s")
        assertTrue(first.hasOlder)
        assertTrue(first.messages.isEmpty())
        val second = api.history("s", first.before)
        assertEquals("old", second.messages.single().id)
        assertFalse(second.hasOlder)
    }

    @Test fun olderPagesUseSmallerLimitsAndTheSameCursorForOversizedTools() = runBlocking {
        val limits = mutableListOf<Int>()
        val api = TaskApi { _, args ->
            val request = args.getJSONObject(1)
            limits += request.getInt("limit")
            assertEquals("opaque", request.getString("before"))
            if (limits.last() > 1) throw LinkError("PAYLOAD_TOO_LARGE")
            JSONArray().put(JSONObject().put("sessionId", "s").put("id", "next")
                .put("role", "assistant").put("content", "ok"))
        }
        val page = api.history("s", "opaque")
        assertEquals("next", page.before)
        assertEquals("ok", page.messages.single().text)
        assertEquals(listOf(20, 10, 5, 1), limits)
    }

    @Test fun prependingDoesNotOverwriteNewerLocalCorrectionsOrDuplicateIds() {
        val current = listOf(Message("new", "assistant", "updated", 5))
        val stale = current.first().copy(text = "older text")
        val old = Message("old", "user", "hello", 1)
        assertSame(current, prependHistory(listOf(stale), current))
        val merged = prependHistory(listOf(old, old, stale), current)
        assertEquals(listOf(old, current.first()), merged)
        assertSame(current.first(), merged.last())
    }

    @Test fun payloadTooLargeOnlyRetriesBoundedReads() = runBlocking {
        val limits = mutableListOf<Int>()
        val api = TaskApi { _, args ->
            limits.add(args.getJSONObject(1).getInt("limit"))
            if (limits.last() > 12) throw LinkError("PAYLOAD_TOO_LARGE")
            JSONArray()
        }
        assertTrue(api.history("s").messages.isEmpty())
        assertEquals(listOf(48, 24, 12), limits)
    }

    @Test fun compactPagesUseServerCursorEvenWhenTheEntirePageIsHidden() = runBlocking {
        val api = TaskApi { _, args ->
            val opts = args.getJSONObject(1)
            if (!opts.has("before")) {
                JSONArray("""[{"sessionId":"s","id":"new","role":"tool_result",
                    "agentMeta":{"remoteRowsTrimmed":true}}]""")
            } else {
                assertEquals("new", opts.getString("before"))
                JSONArray("""[{"sessionId":"s","id":"earlier","role":"user","content":"Hi"}]""")
            }
        }
        assertEquals("earlier", api.history("s").messages.single().id)
    }

    @Test fun followupResumesDesktopSessionAndKeepsTheCurrentPermissions() = runBlocking {
        val api = TaskApi { channel, args ->
            assertEquals("s", args.getString(0))
            when (channel) {
                "local-db:sessions:get" -> JSONObject("""{"id":"s","status":"active",
                    "permissionMode":"ask","model":"model-A","providerId":"p","agentKind":"codex",
                    "workingDir":"/w","sdkSessionId":"resume-42","clearedAt":null}""")
                "maker:input:enqueue" -> {
                    val item = args.getJSONObject(1)
                    val options = item.getJSONObject("createOpts")
                    assertEquals("resume-42", options.getString("resumeSessionId"))
                    assertEquals("model-A", options.getString("model"))
                    assertEquals("/w", item.getString("workingDir"))
                    assertEquals("ask", item.getString("permissionMode"))
                    assertEquals("ask", options.getString("permissionMode"))
                    assertEquals("c1", item.getJSONObject("chatMessage").getString("clientId"))
                    assertEquals("c1", item.getString("clientId"))
                    assertEquals("hello", JSONObject(item.getString("persistedContent")).getString("text"))
                    assertTrue(args.getJSONObject(2).has("expectedClearBoundaryMs"))
                    assertTrue(args.getJSONObject(2).isNull("expectedClearBoundaryMs"))
                    JSONObject("""{"sessionId":"s","pendingQueue":[]}""")
                }
                else -> error("Unexpected RPC " + channel)
            }
        }
        api.send("s", "  hello ", "c1")
    }

    @Test fun existingLocalPluginTasksResumeViaTheMobileUserQueue() = runBlocking {
        for ((provider, model) in listOf(
            "acp-plugin:antigravity:agy" to "default",
            "acp-plugin:gemini:cli~account" to "gemini-model",
            "acp-plugin:example:engine@byok-team" to "custom-model"
        )) {
            val calls = mutableListOf<String>()
            val api = TaskApi { channel, args ->
                calls.add(channel)
                assertEquals("s", args.getString(0))
                when (channel) {
                    "local-db:sessions:get" -> JSONObject("""{"id":"s","status":"active",
                        "agentKind":"acp","providerId":"$provider","model":"$model","effort":"high",
                        "workingDir":"/project","projectDir":"/root","permissionMode":"ask",
                        "sdkSessionId":"plugin-session","planModeEnabled":true,"clearedAt":1234,
                        "remoteHostId":null,"agentDeviceId":null}""")
                    "maker:input:enqueue" -> {
                        val item = args.getJSONObject(1)
                        val opts = item.getJSONObject("createOpts")
                        assertEquals("claude-code", opts.getString("agentKind"))
                        assertEquals(provider, opts.getString("providerId"))
                        assertEquals("plugin-session", opts.getString("resumeSessionId"))
                        assertEquals("/project", opts.getString("workingDir"))
                        assertEquals("/root", opts.getString("projectDir"))
                        assertTrue(opts.getBoolean("planMode"))
                        assertFalse(opts.has("agentDeviceId"))
                        assertFalse(opts.has("remoteHostId"))
                        for (record in listOf(item, opts)) {
                            assertEquals(model, record.getString("model"))
                            assertEquals("high", record.getString("effort"))
                            assertEquals("ask", record.getString("permissionMode"))
                        }
                        assertEquals("next", item.getString("text"))
                        assertEquals("c2", item.getString("clientId"))
                        assertEquals(1234L, args.getJSONObject(2).getLong("expectedClearBoundaryMs"))
                        JSONObject("""{"sessionId":"s","accepted":true}""")
                    }
                    else -> error("Unexpected RPC $channel")
                }
            }
            api.send("s", "next", "c2")
            assertEquals(listOf("local-db:sessions:get", "maker:input:enqueue"), calls)
        }
    }

    @Test fun rejectsInvalidOrNonlocalPluginRoutesBeforeSending() {
        fun local() = JSONObject("""{"id":"s","status":"active","agentKind":"acp",
            "providerId":"acp-plugin:gemini:cli","model":"default"}""")
        val invalid = listOf("other", "acp-plugin:gemini", "acp-plugin::cli", "acp-plugin:p:",
            "acp-plugin:p:h@", "acp-plugin:p:h@one@two", "acp-plugin:p:h~account@host",
            "acp-plugin:p:h@bad host", "acp-plugin:p:h@" + "x".repeat(129))
        val rows = invalid.map { local().put("providerId", it) } + listOf(
            local().put("providerId", JSONObject.NULL),
            local().put("agentDeviceId", "another-computer"),
            local().put("remoteHostId", "ssh-host"),
            local().put("agentSwitchIntent", JSONObject().put("targetAgentDeviceId", "peer")),
            local().put("pluginEngineSwitchIntent", JSONObject().put("agentDeviceId", "peer")),
            local().put("orcaRole", "worker"),
            local().put("source", "bot").put("companion", JSONObject().put("id", "b").put("role", "canonical"))
        )
        for (row in rows) {
            val api = TaskApi { channel, _ ->
                assertEquals("local-db:sessions:get", channel)
                row
            }
            assertThrows(IOException::class.java) { runBlocking { api.send("s", "next") } }
        }
    }

    @Test fun pluginFollowUpDoesNotEnablePluginTaskCreation() {
        val api = TaskApi { channel, _ -> error("Unexpected RPC $channel") }
        val template = Task("old", "old", null, "acp", "default", 0, false, "",
            providerId = "acp-plugin:gemini:cli")
        assertThrows(IOException::class.java) { runBlocking { api.create("first", agent = "acp") } }
        assertThrows(IOException::class.java) { runBlocking { api.create("first", template = template) } }
    }

    @Test fun unrelatedAndArchivedSessionsCannotAcceptMessages() {
        for (row in listOf("""{"id":"else"}""", """{"id":"s","status":"archived"}""")) {
            val api = TaskApi { channel, _ ->
                assertEquals("local-db:sessions:get", channel)
                JSONObject(row)
            }
            assertThrows(IOException::class.java) { runBlocking { api.send("s", "hi") } }
        }
    }

    @Test fun createsDialogueWithoutPreviousTasksUsingDesktopDefaults() = runBlocking {
        val api = TaskApi { channel, args ->
            when (channel) {
                "maker:get-new-maker-defaults" -> {
                    assertEquals("codex", args.getString(0))
                    JSONObject("""{"model":"M","providerId":"P","permissionMode":"bypassPermissions"}""")
                }
                "maker:session:create-and-enqueue" -> {
                    val request = args.getJSONObject(0)
                    assertEquals("dialogue", request.getString("workspaceKind"))
                    assertFalse(request.has("workingDir"))
                    assertEquals("M", request.getString("model"))
                    assertEquals("P", request.getString("providerId"))
                    assertEquals("auto", request.getString("permissionMode"))
                    val first = request.getJSONObject("firstMessage")
                    assertEquals("first", first.getString("text"))
                    assertNotEquals(request.getString("id"), first.getString("clientId"))
                    assertEquals("", first.getString("workingDir"))
                    JSONObject().put("status", "accepted").put("sessionId", request.getString("id"))
                }
                else -> error("Unexpected RPC " + channel)
            }
        }
        val task = api.create("first")
        assertEquals("first", task.title)
        assertTrue(task.running)
        assertNull(task.workingDir)
    }

    @Test fun ambiguousWriteDoesNotCreateAgain() {
        val template = Task("old", "old", "/old", "claude-code", "model", 0, false, "")
        var writes = 0
        val api = TaskApi { channel, args ->
            assertEquals("maker:session:create-and-enqueue", channel)
            writes++
            val request = args.getJSONObject(0)
            assertEquals("project", request.getString("workspaceKind"))
            assertEquals("/new", request.getString("workingDir"))
            assertEquals("/new", request.getJSONObject("firstMessage").getString("workingDir"))
            assertNotEquals("old", request.getString("id"))
            throw IOException("disconnected")
        }
        assertThrows(IOException::class.java) { runBlocking { api.create("message", "/new", template) } }
        assertEquals(1, writes)
    }

    @Test fun projectsTopicsAndStopRespectTheSelectedTask() = runBlocking {
        val calls = mutableListOf<String>()
        val api = TaskApi { channel, args ->
            if (channel == "local-db:recent-workdirs:list") {
                JSONArray("""[{"path":"/one"},{"path":"/gone","exists":false},{"path":"/one"}]""")
            } else if (channel == "maker:input:stop") {
                assertEquals("s", args.getString(0))
                val opts = args.getJSONObject(1)
                assertTrue(opts.getBoolean("keepQueue"))
                assertTrue(opts.getBoolean("pauseQueue"))
                assertEquals(8, opts.getString("stopRequestId").length)
                JSONObject()
            } else {
                calls.add(channel + "/" + args.getJSONObject(0).getJSONArray("topics").getString(0))
                JSONObject().put("ok", true)
            }
        }
        assertEquals(listOf("/one"), api.projects())
        api.subscribe()
        api.subscribe("s")
        api.unsubscribe("s")
        api.stop("s")
        assertEquals(listOf("device-link:subscribe/sessions", "device-link:subscribe/session:s",
            "device-link:unsubscribe/session:s"), calls)
    }

    @Test fun batchTextDealsWithChunksSnapshotsFinalDataAndForeignEvents() {
        val updates = TaskPush.parse("maker:event:batch", JSONObject("""{"sessionId":"s","events":[
          {"sessionId":"s","persistId":"m","event":{"type":"text","data":{"isFinal":false,"text":"A"}}},
          {"sessionId":"s","persistId":"m","event":{"type":"text","data":{"isFinal":false,"text":" "}}},
          {"sessionId":"s","event":{"type":"thinking","data":{"text":"internal"}}},
          {"sessionId":"other","event":{"type":"text","data":{"text":"foreign"}}},
          {"sessionId":"s","event":{"type":"text","data":{"isFullText":true,"isFinal":false,"text":"A B"}}},
          {"sessionId":"s","event":{"type":"text","data":{"isFinal":true,"text":"A B C"}}},
          {"sessionId":"s","event":{"type":"done"}}
        ]}"""))
        assertEquals(5, updates.size)
        assertTrue(updates.first().append)
        assertEquals("m", updates.first().messageId)
        assertEquals(" ", updates[1].text)
        assertFalse(updates[2].append)
        assertFalse(updates[2].refresh)
        assertEquals("A B", updates[2].text)
        assertFalse(updates[3].append)
        assertTrue(updates[3].refresh)
        assertEquals(false, updates.last().running)
    }

    @Test fun partialSyncFallsBackToARead() {
        val change = TaskPush.parse("maker:session-sync", JSONObject("""{"sessionId":"s",
          "resyncRequired":true,"event":{"type":"text","data":{"text":"cut","__deviceLinkTruncated":true}}}""")).single()
        assertTrue(change.refresh)
        assertNull(change.text)
    }
}
