package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.util.Base64
import java.util.zip.GZIPOutputStream

class UsageHistoryTest : LocalizedTest() {
    private val end = LocalDate.of(2026, 4, 30)
    private val computer = Computer("pc", "Device", "linux", true, true, false)
    private fun widget(n: Int) = JSONObject().apply {
        put("scope", "local")
        put("days", JSONArray((n - 1 downTo 0).map { end.minusDays(it.toLong()).toString() }))
        put("models", JSONArray("""[{"name":"Alpha"},{"name":"Beta"}]"""))
        put("daily", JSONArray(List(n) {
            JSONObject("""{"tokens":[10,20,30,5,5],"models":[1000,2000,3000],"modelTokens":[40,20,10]}""")
        }))
        put("otherModelTokens", JSONArray("""[{"name":"Gamma","tokens":300}]"""))
    }

    @Test fun widgetSumsAllHarnessesAndNeverAddsModelCostsOrRollups() = runTest {
        val rpc = TaskRpc { channel, args ->
            assertEquals("device-link:usage-widget:snapshot:v1", channel)
            assertEquals(0, args.length())
            JSONObject().put("ok", true).put("snapshot", JSONObject().put("version", 1)
                .put("sources", JSONArray()).put("usage", widget(30)))
        }
        val history = requireNotNull(UsageApi(rpc).load(computer).history)
        assertEquals(2100L, history.days.sumOf { it.tokens })
        assertEquals(490L, history.range(7).sumOf { it.tokens })
        assertEquals(listOf("Alpha" to 1200L, "Beta" to 600L, "Gamma" to 300L),
            history.ranking(history.range(30)))
        assertEquals(listOf("Alpha" to 280L, "Beta" to 140L), history.ranking(history.range(7)))
        assertEquals(listOf("Alpha" to 40L, "Beta" to 20L), history.ranking(listOf(history.days.first())))
    }

    @Test fun sparseDatesAreNotFilledWithZerosAndInvalidRowsAreNotCounted() {
        val data = widget(4)
        data.getJSONArray("days").put(0, end.minusDays(8).toString())
        data.getJSONArray("daily").getJSONObject(1).put("tokens", JSONArray("[1,2,-1]"))
        data.getJSONArray("daily").getJSONObject(2).put("modelTokens", JSONArray("[200,30]"))
        data.getJSONArray("models").getJSONObject(0).put("name", "Bearer fake")
        val parsed = requireNotNull(readWidgetHistory(data))
        assertEquals(3, parsed.days.size)
        assertEquals(2, parsed.range(7).size)
        assertTrue(parsed.days[1].models.isEmpty())
        assertEquals(mapOf("Beta" to 20L), parsed.days.last().models)
        assertNull(readWidgetHistory(widget(2).put("scope", "unknown")))
        assertNull(readWidgetHistory(widget(2).put("daily", JSONArray())))
        assertNull(readWidgetHistory(widget(2).apply { getJSONArray("days").put(0, end.toString()) }))
    }

    private fun snapshot(id: String, scope: String, amount: Long, at: Long) =
        UsageSnapshot(computer.copy(id = id), updatedAtMs = at, history = UsageHistory(scope,
            listOf(UsageDay(end, amount, mapOf("Alpha" to amount)))))

    @Test fun onlyOneAllDevicesSnapshotWinsEvenAlongsideLocals() {
        val old = snapshot("a", "all", 9, 100)
        val active = snapshot("b", "all", 11, 200)
        val local = snapshot("c", "local", 5, 250)
        val combined = combinedUsageHistory(listOf(old, local, active, active))
        assertEquals(active.history, combined)
    }

    @Test fun newestLocalPerDeviceIsMergedByDate() {
        val one = snapshot("a", "local", 11, 200)
        val two = snapshot("b", "local", 5, 250)
        val old = snapshot("a", "local", 9, 100)
        val history = requireNotNull(combinedUsageHistory(listOf(one, old, two, one)))
        assertEquals(16L, history.days.single().tokens)
        assertEquals(listOf("Alpha" to 16L), history.ranking(history.days))
    }

    private fun response(data: JSONObject): JSONObject {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(data.toString().toByteArray()) }
        return JSONObject().put("format", "usage-device-rows-v1").put("todayKey", end.toString())
            .put("sinceDay", end.minusDays(90).toString()).put("rowsGz", Base64.getEncoder().encodeToString(bytes.toByteArray()))
    }

    @Test fun deviceHistoryRequestsOnlyModelsAndIncludesReadAndWriteCacheTokens() = runTest {
        val rows = JSONArray()
        for (offset in listOf(-90, -89, -10, 0, 1)) {
            rows.put(JSONObject().put("day", end.plusDays(offset.toLong()).toString()).put("agentKind", "codex")
                .put("model", "Alpha#billing=subscription").put("inputTokens", 10).put("outputTokens", 20)
                .put("cacheReadTokens", 30).put("cacheCreateTokens", 40))
        }
        val rpc = TaskRpc { channel, args ->
            assertEquals("maker:usage:device-rows", channel)
            assertEquals(1, args.length())
            assertTrue(args.getJSONObject(0).getBoolean("modelsOnly"))
            assertEquals(end.minusDays(90).toString(), args.getJSONObject(0).getString("sinceDay"))
            response(JSONObject().put("modelRows", rows).put("tasks", JSONArray()))
        }
        val history = requireNotNull(readDeviceUsageHistory(rpc, end))
        assertEquals("local", history.scope)
        assertEquals(3, history.days.size)
        assertEquals(100L, history.range(7).single().tokens)
        assertEquals(listOf("Alpha" to 300L), history.ranking(history.range(90)))
    }

    @Test fun oldDesktopPrivateRowsInvalidEnvelopeAndWrongDateAreIgnored() = runTest {
        val data = JSONObject().put("modelRows", JSONArray()).put("tasks", JSONArray("[{}]"))
        for (bad in listOf(response(data), response(data).put("rowsGz", "not-gzip"),
            response(data).put("oversize", true), response(data).put("sinceDay", "invalid"))) {
            assertNull(readDeviceUsageHistory(TaskRpc { _, _ -> bad }, end))
        }
    }
}
