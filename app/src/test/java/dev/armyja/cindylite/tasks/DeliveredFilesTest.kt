package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class DeliveredFilesTest : LocalizedTest() {
    private val url = "xdt-file://open?path=%2Fbuild%2FLite%20%281%29%23%26%2B.apk"
    private val file = DeliveredFile(url, "Lite (1)#&+.apk", 11_500_000L, "Preview")
    private fun entry(link: String = url, size: Any = file.size) =
        JSONObject().put("url", link).put("size", size).put("title", file.title)
    private fun receipt(vararg files: JSONObject) = JSONObject().put("ok", true)
        .put("xdt_delivered_files", if (files.isEmpty()) JSONArray().put(entry()) else JSONArray(files.toList()))
    private fun row(id: String, role: String, content: Any) =
        JSONObject().put("id", id).put("role", role).put("sessionId", "task").put("content", content)
            .put("toolUseId", "call").put("agentMeta", JSONObject())
    private fun envelope() = JSONObject().put("name", "deliver_files")
        .put("args", JSONObject().put("files", JSONArray().put(JSONObject().put("path", "input.apk"))))
    private fun use(name: String = "mcp__cindy__deliver_files", input: Any = JSONObject(), machine: String? = null) =
        row("use", "tool_use", JSONObject().put("toolName", name).put("input", input).put("mcpToolName", machine))
    private fun result(content: Any = receipt().toString()) = row("result", "tool_result", content)
    private fun cards(request: JSONObject = use(), output: JSONObject = result()) =
        visibleMessages(listOf(request, output)).flatMap { it.deliveredFiles }

    @Test fun officialMachineNamesCallToolAndOneLevelMcpGatewayResolveRealFileMetadata() {
        val gateway = JSONObject().put("server", "cindy").put("tool", "call_tool").put("args", envelope())
        for (call in listOf(use(), use("deliver_files"), use("mcp:cindy:deliver_files"),
            use("mcp.cindy.deliver_files"), use("localized tool", machine = "mcp__cindy__deliver_files"),
            use("mcp__cindy__call_tool", envelope()), use("mcp:cindy:call_tool", envelope().toString()),
            use("cindy_mcp_call_tool", gateway))) {
            assertEquals(listOf(file), cards(call))
        }
        assertEquals("/build/Lite (1)#&+.apk", deliveredFilePath(url))
        assertTrue(file.validForSession("task"))
        assertFalse(file.copy(name = "document.pdf").validForSession("task"))
        assertFalse(file.toString().contains("build"))
    }

    @Test fun structuredLegacyAndProjectedReceiptsPreserveOnlyExplicitTopLevelFiles() {
        val old = "xdt-file:///tmp/%E5%9B%BE%20%2B.pdf"
        val windows = "xdt-file://open?path=D%3A%5Creleases%5Cbuild.apk"
        val payload = receipt(entry(), entry(old, 1), entry(windows, 2), entry())
            .put("_remote_content_truncated", true)
        for (content in listOf(payload, payload.toString(),
            JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))) {
            val output = result(content)
            output.getJSONObject("agentMeta").put("mobileToolResultProjected", true)
            val files = cards(output = output)
            assertEquals(listOf(file.name, "图 +.pdf", "build.apk"), files.map { it.name })
            assertEquals("/tmp/图 +.pdf", deliveredFilePath(files[1].url))
            assertTrue(files[1].url.startsWith("xdt-file://open?path="))
            assertEquals("D:\\releases\\build.apk", deliveredFilePath(files[2].url))
        }
        val legacy = listOf(use(), result()).onEach { it.remove("toolUseId") }
        assertEquals(listOf(file), visibleMessages(legacy).single().deliveredFiles)
        val long = receipt().put("extra", "x".repeat(16000))
        assertEquals(listOf(file), cards(output = result(long.toString())))
    }

    @Test fun neverTurnsTextArgumentsCodeOrAnotherToolsOutputIntoAFile() {
        for (role in listOf("user", "assistant", "system", "error")) {
            assertTrue(visibleMessages(listOf(row("note", role, receipt().toString()))).all { it.deliveredFiles.isEmpty() })
        }
        for (fake in listOf(use("Bash", receipt()), use("other__deliver_files"), use("mcp__external__deliver_files"),
            use("deliver_files", machine = "mcp__other__run"), use("mcp__cindy__call_tool", envelope().put("extra", true)),
            use("mcp__cindy__call_tool", envelope().put("name", "ghost_call")),
            use("cindy_mcp_call_tool", JSONObject().put("server", "foreign").put("tool", "deliver_files")))) {
            assertTrue(cards(fake).isEmpty())
        }
        val code = "\u0060\u0060\u0060json\n" + receipt() + "\n\u0060\u0060\u0060"
        for (bad in listOf(code, "example " + receipt(), receipt().toString() + " extra",
            JSONObject().put("ok", true).put("result", receipt()), receipt().put("ok", false),
            receipt().put("success", false), receipt().put("isError", true),
            receipt().put("type", "tool_result_compacted"), receipt().apply { remove("ok") },
            JSONObject().put("ok", true).put("_xdt_model_files", JSONArray().put(entry())),
            JSONObject().put("ok", true).put("xdt_saved_files", JSONArray().put(entry())))) {
            assertTrue(cards(output = result(bad)).isEmpty())
        }
    }

    @Test fun checksToolPairAndRejectsFailedNestedForeignOrAmbiguousResults() {
        val failed = result().put("agentMeta", JSONObject().put("toolResultIsError", true))
        for (bad in listOf(failed, result().put("sessionId", "other"), result().put("toolUseId", "other"),
            result(receipt().put("toolUseId", "other")), result().put("isStreaming", true),
            result().put("agentMeta", JSONObject().put("parentUuid", "nested")))) {
            assertTrue(cards(output = bad).isEmpty())
        }
        val duplicate = listOf(use(), use().put("id", "second"), result())
        assertTrue(visibleMessages(duplicate).all { it.deliveredFiles.isEmpty() })
        val parallel = listOf(use(), use("Bash").put("id", "other").put("toolUseId", "parallel"), result())
        assertEquals(listOf(file), visibleMessages(parallel).first().deliveredFiles)
    }

    @Test fun validatesPathsNamesTypesCountsAndSizeBeforeAnyPeerAccess() {
        for (bad in listOf("file:///tmp/a", "xdt-file://evil?path=%2Ftmp%2Fa", url + "&path=%2Ftmp%2Fb",
            url + "#part", url + "&unknown=1", "xdt-file:///tmp/../bad", "xdt-file:////server/share",
            "xdt-file:///tmp/.env.production", "xdt-file:///etc/hosts", "xdt-file:///tmp/%E2%80%AEabc.apk",
            "xdt-file://open?path=relative", "xdt-file://open?path=%2Ftmp%2F%252e%252e%2Fa",
            "xdt-file://open?path=%2FUsers%2Fme%2F.ssh%2Fconfig", "xdt-file://open?path=%2Ftmp%2Fbad%00",
            "xdt-file://open?path=%2Ftmp%2F%ZZ", "xdt-file://open?path=C%3A%5Ctmp%5Capp.apk%3Astream",
            "xdt-file://open?path=%2Fvar%2Froot%2Fsecret",
            "xdt-file://open?path=%2Fprivate%2Fvar%2Fdb%2Fsecret",
            "xdt-file://open?path=%2FUsers%2Fme%2F.config%2Fgcloud%2Fcredentials.db",
            "xdt-file://open?path=%2Fhome%2Fme%2F.config%2Fgh%2Fhosts.yml",
            "xdt-file://open?path=%2Fhome%2Fme%2F.local%2Fshare%2Fkeyrings%2Flogin.keyring",
            "xdt-file://open?path=C%3A%5CUsers%5Cme%5C.config%5Cgcloud%5Ccreds")) {
            assertNull(bad, deliveredFilePath(bad))
        }
        for (size in listOf(0, -1, 0.1, 1.5, "5", MAX_DELIVERED_FILE_BYTES + 1L, Long.MAX_VALUE)) {
            assertTrue(cards(output = result(receipt(entry(size = size)))).isEmpty())
        }
        assertTrue(cards(output = result(receipt(*Array(21) { entry() }))).isEmpty())
    }

    @Test fun sshRequiresCurrentSessionAndExactWorkdirContainment() {
        val full = url + "&sessionId=task&remoteHostId=server&workdir=%2Fbuild"
        val remote = cards(output = result(receipt(entry(full)))).single()
        assertEquals(full, remote.url)
        assertTrue(remote.validForSession("task"))
        assertFalse(remote.validForSession("other"))
        for (bad in listOf(url + "&sessionId=task", full.replace("=task", "=other"),
            full.replace("workdir=%2Fbuild", "workdir=%2Fbuil"), full + "&sessionId=task")) {
            assertTrue(cards(output = result(receipt(entry(bad)))).isEmpty())
        }
    }

    @Test fun projectedGatewayWithLocalizedLabelRecoversClippedOrPagedReceipts() = runBlocking {
        suspend fun read(older: Boolean): Message {
            val full = use("本地工具", envelope(), machine = "mcp__cindy__call_tool")
            val projected = use("本地工具", JSONObject.NULL, machine = "mcp__cindy__call_tool")
                .apply { getJSONObject("content").put("mobilePayloadProjected", true) }
            val clipped = result("truncated").put("agentMeta", JSONObject().put("mobileToolResultProjected", true))
            val api = TaskApi { channel, args ->
                assertEquals("task", args.getString(0))
                when (channel) {
                    "local-db:messages:list" ->
                        if (older) JSONArray().put(projected) else JSONArray().put(clipped).put(projected)
                    "local-db:messages:around" -> {
                        assertEquals("use", args.getString(1))
                        assertEquals(16, args.getJSONObject(2).getInt("radius"))
                        JSONArray().put(full).put(result())
                    }
                    else -> error("unexpected RPC")
                }
            }
            return api.history("task", if (older) "cursor" else null).messages.single()
        }
        for (older in listOf(false, true)) assertEquals(listOf(file), read(older).deliveredFiles)
    }

    @Test fun clippedAndPagedDeliveriesUseBoundedSessionScopedRecoveryWithoutBlockingHistoryOnFailure() = runBlocking {
        suspend fun read(older: Boolean, restored: JSONObject?, plain: Boolean = false): Message {
            val call = if (plain) use("Bash") else use()
            val clipped = result("truncated").put("agentMeta", JSONObject().put("mobileToolResultProjected", true))
            val api = TaskApi { channel, args ->
                assertEquals("task", args.getString(0))
                when (channel) {
                    "local-db:messages:list" -> if (older) JSONArray().put(call) else JSONArray().put(clipped).put(call)
                    "local-db:messages:around" -> {
                        assertFalse(plain)
                        assertEquals(if (older) "use" else "result", args.getString(1))
                        if (restored == null) throw IOException()
                        if (older) JSONArray().put(call).put(restored) else JSONArray().put(restored)
                    }
                    else -> error("unexpected RPC")
                }
            }
            return api.history("task", if (older) "cursor" else null).messages.single()
        }
        for (older in listOf(false, true)) {
            assertEquals(listOf(file), read(older, result()).deliveredFiles)
            assertTrue(read(older, result().put("sessionId", "other")).deliveredFiles.isEmpty())
            assertTrue(read(older, null).deliveredFiles.isEmpty())
            assertTrue(read(older, null, plain = true).deliveredFiles.isEmpty())
        }
    }
}
