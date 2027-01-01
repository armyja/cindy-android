package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OrcaDispatchTest : LocalizedTest() {
    private fun worker(
        id: String,
        sessionId: String,
        role: String = "developer",
        label: String = role,
        remote: Boolean = false
    ): WorkerMember = WorkerMember(
        id = id, sessionId = sessionId, role = role, label = label, status = "running",
        agent = "codex", model = "sample", title = null,
        deviceId = if (remote) "device-fixture" else null,
        remoteSessionId = if (remote) "remote-$sessionId" else null,
        deviceName = null,
        target = if (remote) WorkerTarget.Remote("device-fixture", "remote-$sessionId")
        else WorkerTarget.Local(sessionId)
    )

    private val alpha = worker("worker-fixture-alpha", "session-fixture-alpha", "developer", "alpha")
    private val beta = worker("worker-fixture-beta", "session-fixture-beta", "reviewer", "beta")
    private val roster = listOf(alpha, beta)

    private fun call(
        name: String,
        input: Any?,
        result: String? = null,
        mcpToolName: String? = null,
        inputPartial: Boolean = false,
        failed: Boolean? = null,
        resultPartial: Boolean = false
    ): ToolCall = ToolCall(
        rowId = "row-fixture",
        useId = "use-fixture",
        name = name,
        input = when (input) {
            null -> null
            is String -> input
            else -> input.toString()
        },
        inputPartial = inputPartial,
        result = result?.let { ToolResult("result-fixture", it, partial = resultPartial, failed = failed, createdAt = 5L) },
        mcpToolName = mcpToolName
    )

    private fun sendInput(message: String?, session: String? = "session-fixture-alpha", workerId: String? = null) =
        JSONObject().apply {
            if (message != null) put("message", message)
            if (session != null) put("target_session_id", session)
            if (workerId != null) put("worker_id", workerId)
        }

    @Test fun directOrcaSendSupportsBothPrefixesAndDisplaysOnlySafeNames() {
        for (name in listOf("mcp__cindy_orca__send_to_worker", "mcp:cindy_orca:send_to_worker")) {
            val item = call(name, sendInput("检查发布清单"),
                """{"ok":true,"target_session_id":"session-fixture-alpha"}""").workerDispatches(roster).single()
            assertEquals("开发 #alpha", item.recipient)
            assertEquals("检查发布清单", item.body)
            assertFalse(item.failed)
            assertFalse(item.partial)
            assertFalse(item.toString().contains("session-fixture-alpha"))
        }
        val shell = call("Bash", """{"command":"echo send_to_worker target_session_id=session-fixture-alpha"}""")
        assertTrue(shell.workerDispatches(roster).isEmpty())
        val otherPlugin = call("mcp__other__send_to_worker", sendInput("not ours"))
        assertTrue(otherPlugin.workerDispatches(roster).isEmpty())
        for (unrelated in listOf("interrupt_worker", "list_workers", "Read", "Bash")) {
            assertTrue(call(unrelated, sendInput("x")).workerDispatches(roster).isEmpty())
        }
    }

    @Test fun realMcpToolNameWinsOverStandardToolName() {
        val input = sendInput("真实消息", session = "session-fixture-beta")
        val preferred = call("发送给 Worker", input,
            """{"ok":true,"target_session_id":"session-fixture-beta"}""",
            mcpToolName = "mcp__cindy_orca__send_to_worker").workerDispatches(roster).single()
        assertEquals("审查 #beta", preferred.recipient)
        assertEquals("真实消息", preferred.body)

        // A conflicting receipt must not reassign the dispatch to another worker.
        val conflicting = call("发送给 Worker", sendInput("冲突消息"),
            """{"ok":true,"target_session_id":"session-fixture-beta"}""",
            mcpToolName = "mcp__cindy_orca__send_to_worker").workerDispatches(roster).single()
        assertNull(conflicting.recipient)
        assertTrue(conflicting.partial)
        assertEquals("冲突消息", conflicting.body)

        val wrongMachine = call("mcp__cindy_orca__send_to_worker", input,
            """{"ok":true}""", mcpToolName = "mcp__other__send_to_worker")
        assertTrue(wrongMachine.workerDispatches(roster).isEmpty())

        val bashText = call("Bash", sendInput("消息"), mcpToolName = "Bash")
        assertTrue(bashText.workerDispatches(roster).isEmpty())
    }

    @Test fun rowsPersistMcpToolNameForDispatchWithoutChangingTheVisibleToolName() {
        val content = JSONObject()
            .put("toolName", "发送给 Worker")
            .put("mcpToolName", "mcp__cindy_orca__send_to_worker")
            .put("input", sendInput("来自历史记录"))
        val row = JSONObject().put("id", "row").put("role", "tool_use").put("agentMeta", JSONObject())
            .put("content", content)
        val parsed = requireNotNull(row.toolCall())
        assertEquals("发送给 Worker", parsed.name)
        assertEquals("mcp__cindy_orca__send_to_worker", parsed.mcpToolName)
        val dispatch = parsed.copy(result = ToolResult("r", """{"ok":true,"target_session_id":"session-fixture-alpha"}"""))
            .workerDispatches(roster).single()
        assertEquals("开发 #alpha", dispatch.recipient)
        assertEquals("来自历史记录", dispatch.body)
    }

    @Test fun callToolWrapperAcceptsObjectsEncodedJsonAndRejectsOtherTools() {
        val args = sendInput("包装消息", session = "session-fixture-beta")
        val envelope = JSONObject().put("name", "send_to_worker").put("args", args)
        val direct = call("mcp__cindy_orca__call_tool", envelope,
            """{"ok":true,"target_session_id":"session-fixture-beta"}""").workerDispatches(roster).single()
        assertEquals("审查 #beta", direct.recipient)
        assertEquals("包装消息", direct.body)

        val encodedInput = JSONObject.quote(envelope.toString())
        val encoded = call("mcp:cindy_orca:call_tool", encodedInput,
            """{"ok":true,"target_session_id":"session-fixture-beta"}""").workerDispatches(roster).single()
        assertEquals("审查 #beta", encoded.recipient)
        assertEquals("包装消息", encoded.body)

        val encodedArgs = JSONObject().put("name", "send_to_worker").put("args", args.toString())
        val encodedNested = call("mcp__cindy_orca__call_tool", encodedArgs,
            """{"ok":true,"target_session_id":"session-fixture-beta"}""").workerDispatches(roster).single()
        assertEquals("包装消息", encodedNested.body)

        val gateway = call("cindy_mcp_call_tool", JSONObject().put("server", "cindy_orca")
            .put("tool", "call_tool").put("args", envelope),
            """{"ok":true,"target_session_id":"session-fixture-beta"}""").workerDispatches(roster).single()
        assertEquals("包装消息", gateway.body)

        assertTrue(call("mcp__cindy_orca__call_tool",
            JSONObject().put("name", "list_workers").put("args", JSONObject())).workerDispatches(roster).isEmpty())
        assertTrue(call("mcp__cindy_orca__call_tool",
            JSONObject().put("name", "send_to_worker").put("args", JSONObject()).put("extra", 1))
            .workerDispatches(roster).isEmpty())
        assertTrue(call("mcp__cindy_orca__call_tool", """{"name":"send_to_worker"} trailing""")
            .workerDispatches(roster).isEmpty())
        assertTrue(call("cindy_mcp_call_tool", JSONObject().put("server", "other")
            .put("tool", "call_tool").put("args", envelope)).workerDispatches(roster).isEmpty())
    }

    @Test fun targetRoutingUsesUniqueIdsAndNeverGuessesOnConflictsOrAmbiguity() {
        val bySession = call("mcp__cindy_orca__send_to_worker", sendInput("给甲")).workerDispatches(roster).single()
        assertEquals("开发 #alpha", bySession.recipient)
        val byWorker = call("mcp__cindy_orca__send_to_worker",
            sendInput("给乙", session = null, workerId = "worker-fixture-beta"))
            .workerDispatches(roster).single()
        assertEquals("审查 #beta", byWorker.recipient)

        val conflict = call("mcp__cindy_orca__send_to_worker", sendInput("冲突", session = "session-fixture-alpha"),
            """{"ok":true,"target_session_id":"session-fixture-beta"}""").workerDispatches(roster).single()
        assertNull(conflict.recipient)
        assertTrue(conflict.partial)
        assertEquals("冲突", conflict.body)

        val duplicateSignals = call("mcp__cindy_orca__send_to_worker",
            sendInput("同名").put("worker_id", "worker-fixture-beta")).workerDispatches(roster).single()
        assertNull(duplicateSignals.recipient)
        assertTrue(duplicateSignals.partial)

        val duplicatedRoster = listOf(alpha, alpha.copy(label = "other"))
        val ambiguous = call("mcp__cindy_orca__send_to_worker", sendInput("歧义")).workerDispatches(duplicatedRoster).single()
        assertNull(ambiguous.recipient)
        assertTrue(ambiguous.partial)

        val remote = worker("worker-remote", "session-remote", "tester", "remote", remote = true)
        val byRemote = call("mcp__cindy_orca__send_to_worker",
            sendInput("远程", session = "remote-session-remote")).workerDispatches(listOf(remote)).single()
        assertEquals("测试 #remote", byRemote.recipient)
        val byComposite = call("mcp__cindy_orca__send_to_worker",
            sendInput("远程组合", session = "device-fixture::remote-session-remote")).workerDispatches(listOf(remote)).single()
        assertEquals("测试 #remote", byComposite.recipient)
    }

    @Test fun receiptTitleFallbackIsCleanedAndNeverLeaksInternalIds() {
        val titled = call("mcp__cindy_orca__send_to_worker",
            sendInput("标题兜底", session = "unknown-session"),
            """{"ok":true,"target_session_id":"unknown-session","target_title":"Worker · 质量与门禁"}""")
            .workerDispatches(roster).single()
        assertEquals("质量与门禁", titled.recipient)
        assertFalse(titled.partial)

        val noIdEcho = call("mcp__cindy_orca__send_to_worker",
            sendInput("不要泄露", session = "session-fixture-raw"),
            """{"ok":true,"target_session_id":"session-fixture-raw","target_title":"session-fixture-raw"}""")
            .workerDispatches(roster).single()
        assertNull(noIdEcho.recipient)
        assertEquals("不要泄露", noIdEcho.body)

        val untrustedTitle = call("mcp__cindy_orca__send_to_worker",
            sendInput("失败的结果", session = null),
            """{"ok":false,"errorCode":"NOPE","target_title":"Worker · 不应展示"}""")
            .workerDispatches(roster).single()
        assertNull(untrustedTitle.recipient)
        assertTrue(untrustedTitle.failed)

        val missingMessage = call("mcp__cindy_orca__send_to_worker",
            sendInput(null),
            """{"ok":true,"target_session_id":"session-fixture-alpha"}""").workerDispatches(roster).single()
        assertEquals("开发 #alpha", missingMessage.recipient)
        assertNull(missingMessage.body)
        assertFalse(missingMessage.failed)
    }

    @Test fun createWorkerUsesInitialTaskAndConfirmsDeliveredInitialTask() {
        val createdWorker = worker("worker-new", "session-new", "reviewer", "alpha")
        val input = JSONObject().put("role", "reviewer").put("label", "alpha")
            .put("initial_task", "检查互操作")
            .put("agent", "codex").put("model", "internal-model")
        val success = call("mcp__cindy_orca__create_worker", input,
            """{"ok":true,"worker_id":"worker-new","worker_session_id":"session-new",
                "label":"alpha","role":"reviewer","status":"created","initial_task_state":"delivered"}""")
            .workerDispatches(listOf(createdWorker)).single()
        assertEquals("审查 #alpha", success.recipient)
        assertEquals("检查互操作", success.body)
        assertFalse(success.failed)
        assertFalse(success.partial)

        val missingBody = call("mcp__cindy_orca__create_worker",
            JSONObject().put("label", "alpha").put("role", "reviewer"),
            """{"ok":true,"worker_id":"worker-new","worker_session_id":"session-new",
                "label":"alpha","role":"reviewer","status":"created","initial_task_state":"queued"}""")
            .workerDispatches(listOf(createdWorker)).single()
        assertEquals("审查 #alpha", missingBody.recipient)
        assertNull(missingBody.body)
        assertFalse(missingBody.partial)

        val failed = call("mcp__cindy_orca__create_worker", input,
            """{"ok":false,"errorCode":"DENIED"}""", failed = false)
            .workerDispatches(emptyList()).single()
        assertEquals("alpha", failed.recipient)
        assertEquals("检查互操作", failed.body)
        assertTrue(failed.failed)
        assertFalse(failed.partial)

        val missingReceipt = call("mcp__cindy_orca__create_worker", input,
            """{"ok":true,"worker_id":"worker-new","worker_session_id":"session-new"}""")
            .workerDispatches(listOf(createdWorker)).single()
        assertEquals("审查 #alpha", missingReceipt.recipient)
        assertFalse(missingReceipt.failed)
        assertTrue(missingReceipt.partial)

        val failedState = call("mcp__cindy_orca__create_worker", input,
            """{"ok":true,"worker_id":"worker-new","worker_session_id":"session-new",
                "status":"created","initial_task_state":"failed"}""")
            .workerDispatches(listOf(createdWorker)).single()
        assertTrue(failedState.failed)
        assertFalse(failedState.partial)
    }

    @Test fun createWorkersPairsOutOfOrderResultsAndKeepsPerItemFailure() {
        val gamma = worker("worker-gamma", "session-gamma", "developer", "gamma")
        val delta = worker("worker-delta", "session-delta", "tester", "delta")
        val workers = listOf(gamma, delta)
        val input = JSONObject().put("workers", JSONArray()
            .put(JSONObject().put("role", "developer").put("label", "gamma").put("initial_task", "任务一"))
            .put(JSONObject().put("role", "tester").put("label", "delta").put("initial_task", "任务二")))
        val result = """{"ok":true,"results":[
            {"worker_id":"worker-delta","worker_session_id":"session-delta","label":"delta",
             "role":"tester","status":"created","initial_task_state":"queued"},
            {"worker_id":"worker-gamma","worker_session_id":"session-gamma","label":"gamma",
             "role":"developer","status":"created","initial_task_state":"delivered"}
        ]}"""
        val items = call("mcp__cindy_orca__create_workers", input, result).workerDispatches(workers)
        assertEquals(2, items.size)
        assertEquals("开发 #gamma", items[0].recipient)
        assertEquals("任务一", items[0].body)
        assertFalse(items[0].partial)
        assertEquals("测试 #delta", items[1].recipient)
        assertEquals("任务二", items[1].body)
        assertFalse(items[1].failed)
        assertFalse(items[1].partial)

        val partialFailure = """{"ok":true,"results":[
            {"worker_id":"worker-gamma","worker_session_id":"session-gamma","label":"gamma",
             "role":"developer","status":"created","initial_task_state":"delivered"},
            {"worker_id":"worker-delta","worker_session_id":"session-delta","label":"delta",
             "role":"tester","status":"error","initial_task_state":"failed"}
        ]}"""
        val mixed = call("mcp__cindy_orca__create_workers", input, partialFailure).workerDispatches(workers)
        assertFalse(mixed[0].failed)
        assertFalse(mixed[0].partial)
        assertTrue(mixed[1].failed)

        val missingResults = call("mcp__cindy_orca__create_workers", input, """{"ok":true,"status":"in_progress"}""")
            .workerDispatches(workers)
        assertEquals(2, missingResults.size)
        assertTrue(missingResults.all { !it.failed && it.partial })
        assertEquals(listOf("gamma", "delta"), missingResults.map { it.recipient })

        val failedBatch = call("mcp__cindy_orca__create_workers", input,
            """{"ok":false,"errorCode":"FAILED","data":{"results":[
                {"worker_id":"worker-gamma","worker_session_id":"session-gamma","label":"gamma",
                 "role":"developer","status":"error","initial_task_state":"failed"}
            ]}}""").workerDispatches(workers)
        assertTrue(failedBatch.all { it.failed })
        assertTrue(failedBatch.all { it.body != null })
    }

    @Test fun missingFieldsPartialContentAndDuplicateNamesStayNeutral() {
        val input = JSONObject().put("workers", JSONArray()
            .put(JSONObject().put("role", "developer").put("label", "alpha").put("initial_task", "甲"))
            .put(JSONObject().put("role", "reviewer").put("label", "beta")))
        val result = """{"ok":true,"results":[
            {"worker_id":"worker-fixture-alpha","worker_session_id":"session-fixture-alpha",
             "label":"alpha","role":"developer","status":"created","initial_task_state":"delivered"},
            {"worker_id":"worker-fixture-beta","worker_session_id":"session-fixture-beta",
             "label":"beta","role":"reviewer","status":"created","initial_task_state":"delivered"}
        ]}"""
        val partialBody = call("mcp__cindy_orca__create_workers", input, result).workerDispatches(roster)
        assertEquals("甲", partialBody[0].body)
        assertNull(partialBody[1].body)
        assertFalse(partialBody[0].partial)
        assertFalse(partialBody[1].partial)

        val truncatedInput = call("mcp__cindy_orca__send_to_worker", """{"target_session_id":"session-fixture-alpha","message":"半截""",
            """{"ok":true,"target_session_id":"session-fixture-alpha"}""", inputPartial = true)
            .workerDispatches(roster).single()
        assertNull(truncatedInput.body)
        assertTrue(truncatedInput.partial)
        assertFalse(truncatedInput.failed)

        val partialResult = call("mcp__cindy_orca__send_to_worker", sendInput("结果被截断"),
            """{"ok":true,"target_session_id":"session-fixture-alpha"}""", resultPartial = true)
            .workerDispatches(roster).single()
        assertEquals("结果被截断", partialResult.body)
        assertTrue(partialResult.partial)
        assertFalse(partialResult.failed)

        val duplicateInput = JSONObject().put("workers", JSONArray()
            .put(JSONObject().put("role", "developer").put("initial_task", "一"))
            .put(JSONObject().put("role", "developer").put("initial_task", "二")))
        val duplicateResult = """{"ok":true,"results":[
            {"worker_id":"worker-fixture-alpha","worker_session_id":"session-fixture-alpha",
             "label":"alpha","role":"developer","status":"created","initial_task_state":"delivered"},
            {"worker_id":"worker-fixture-beta","worker_session_id":"session-fixture-beta",
             "label":"beta","role":"developer","status":"created","initial_task_state":"delivered"}
        ]}"""
        val ambiguous = call("mcp__cindy_orca__create_workers", duplicateInput, duplicateResult)
            .workerDispatches(roster)
        assertEquals(2, ambiguous.size)
        assertTrue(ambiguous.all { it.partial && !it.failed })
        assertEquals(listOf("一", "二"), ambiguous.map { it.body })
    }

    @Test fun resultErrorsAndMissingReceiptsAreNotReportedAsSuccess() {
        val okFalse = call("mcp__cindy_orca__send_to_worker", sendInput("错误"),
            """{"ok":false,"errorCode":"DENIED"}""").workerDispatches(roster).single()
        assertTrue(okFalse.failed)
        assertFalse(okFalse.partial)
        val errorFlag = call("mcp__cindy_orca__send_to_worker", sendInput("错误2"),
            """{"ok":true,"target_session_id":"session-fixture-alpha"}""", failed = true)
            .workerDispatches(roster).single()
        assertTrue(errorFlag.failed)
        val toolUseError = call("mcp__cindy_orca__send_to_worker", sendInput("错误3"),
            """<tool_use_error>{"ok":false,"errorCode":"BROKEN"}</tool_use_error>""")
            .workerDispatches(roster).single()
        assertTrue(toolUseError.failed)
        val missing = call("mcp__cindy_orca__send_to_worker", sendInput("未知"))
            .workerDispatches(roster).single()
        assertFalse(missing.failed)
        assertFalse(missing.partial)
        val plain = call("mcp__cindy_orca__send_to_worker", sendInput("未知2"), "plain text")
            .workerDispatches(roster).single()
        assertFalse(plain.failed)
        assertTrue(plain.partial)
        val missingOk = call("mcp__cindy_orca__send_to_worker", sendInput("未知3"),
            """{"target_session_id":"session-fixture-alpha"}""")
            .workerDispatches(roster).single()
        assertFalse(missingOk.failed)
        assertTrue(missingOk.partial)
    }

    @Test fun oversizedOrDeepInputIsBoundedAndLongBodiesStayWhole() {
        val longBody = "开始\n" + "很长的派发正文。".repeat(3000) + "\n结束"
        assertTrue(longBody.length > 20_000)
        val longResult = call("mcp__cindy_orca__send_to_worker", sendInput(longBody),
            """{"ok":true,"target_session_id":"session-fixture-alpha"}""")
            .workerDispatches(roster).single()
        assertEquals(longBody, longResult.body)
        assertFalse(longResult.partial)

        val deep = buildString {
            repeat(40) { append("{\"a\":") }
            append("1")
            repeat(40) { append("}") }
        }
        val deepResult = call("mcp__cindy_orca__send_to_worker", deep).workerDispatches(roster).single()
        assertNull(deepResult.body)
        assertTrue(deepResult.partial)
        assertFalse(deepResult.failed)

        val huge = "{\"message\":\"" + "x".repeat(300_000) + "\"}"
        val hugeResult = call("mcp__cindy_orca__send_to_worker", huge).workerDispatches(roster).single()
        assertNull(hugeResult.body)
        assertTrue(hugeResult.partial)
        assertFalse(hugeResult.failed)
    }
}
