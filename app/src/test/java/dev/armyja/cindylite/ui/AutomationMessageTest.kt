package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AutomationMessageTest : LocalizedTest() {
    private fun row(origin: JSONObject, text: String = "Run daily", role: String = "user") = requireNotNull(
        JSONObject().put("id", "msg/trigger").put("clientId", "origin").put("role", role)
            .put("agentMeta", JSONObject().put("origin", origin)).put("content", text).message()
    )
    private fun trigger() = JSONObject().put("kind", "scheduler").put("scheduleId", "morning")
        .put("scheduleName", "Morning report")

    @Test fun scheduledInputStaysOneDistinctRowEvenWhenSplit() {
        val body = "Daily report\n".repeat(300) + "end"
        val item = row(trigger(), body)
        assertFalse(item.canEdit || item.canFork)
        assertEquals("Morning report", item.automation?.name)
        val rows = listOf(item, row(JSONObject().put("kind", "desktop"), body.take(15)).copy(id = "mine"))
        val parts = historyParts(rows, emptySet(), rows.map { buildList { addParts(it) } }).asReversed()
        assertEquals(listOf("automation", "user"), parts.map { it.role })
        val schedule = parts.first()
        assertEquals("morning", schedule.automation?.id)
        assertNull(parts.last().automation)
        assertEquals("msg/trigger/0", schedule.key)
        assertEquals("msg/trigger", workerReportRevealId(item, "end"))
        assertTrue(schedule.reportParts.size > 1)
        assertEquals(body, workerReportJoinedText(schedule.fullText, schedule.reportParts))
    }

    @Test fun onlyHostOriginCanEnableDetailsAndUnsafeIdsStayUnlinked() {
        assertNull(row(JSONObject(), trigger().toString()).automation)
        assertNull(row(trigger(), role = "assistant").automation)
        assertNull(row(trigger().put("kind", "desktop")).automation)
        assertNull(row(trigger().put("scheduleId", "hook:example")).automation)
        for (bad in listOf("", " bad", "a\nb", "x".repeat(257))) {
            val item = row(trigger().put("scheduleId", bad))
            assertNotNull(item.automation)
            assertNull(item.automation?.id)
            assertFalse(item.canEdit || item.canFork)
        }
        assertNull(row(trigger().put("scheduleName", "a\nb")).automation?.name)
    }

    @Test fun commonRulesHaveAnUnambiguousLabelAndComplexRulesArePreserved() {
        assertEquals("每天 09:05", cadenceLabel("5 9 * * *"))
        assertEquals("周一至周五 23:00", cadenceLabel("0 23 * * 1-5"))
        for (s in listOf(null, "*/10 * * * *", "0 25 * * *", "0 9 1 * *", "0 0 9 * * *")) {
            assertEquals(s, cadenceLabel(s))
        }
    }

    @Test fun configurationIsReadOnlyOnDemandAndNeverAcceptsADifferentSchedule() = runTest {
        val result = JSONObject().put("id", "other").put("prompt", "instruction")
            .put("script", "ignored").put("model", "Demo")
        var calls = 0
        val api = AutomationApi { channel, args ->
            calls++
            assertEquals("maker:schedule:get", channel)
            assertEquals("morning", args.getString(0))
            result
        }
        assertTrue(runCatching { api.configuration("morning") }.isFailure)
        result.put("id", "morning")
        val config = api.configuration("morning")
        assertEquals("Demo", config.model)
        assertEquals("instruction", config.prompt)
        assertFalse(config.toString().contains("instruction"))
        assertTrue(runCatching { api.configuration("hook:local") }.isFailure)
        assertEquals(2, calls)
    }

    @Test fun openingTheBoundScheduleOnlyReadsAndRejectsMissingOrDuplicateIds() = runTest {
        val calls = mutableListOf<String>()
        val row = JSONObject().put("id", "morning").put("name", "Renamed").put("status", "active")
            .put("model", "Example").put("timezone", "UTC").put("cronExpr", "0 9 * * *")
        val summaries = JSONArray().put(row)
        val api = AutomationApi { channel, args ->
            calls.add(channel)
            when (channel) {
                "maker:schedule:list" -> summaries
                "maker:schedule:list-runs" -> {
                    assertEquals("morning", args.getString(0))
                    JSONArray().put(JSONObject().put("scheduleId", "morning").put("id", "r")
                        .put("sessionId", "task").put("status", "success"))
                }
                else -> error("Unexpected request")
            }
        }
        val detail = api.detail("morning")
        assertEquals("Renamed", detail.schedule?.name)
        assertEquals("Example", detail.schedule?.model)
        assertEquals("task", detail.history?.single()?.sessionId)
        assertNull(api.detail("missing").schedule)
        summaries.put(row)
        assertTrue(runCatching { api.detail("morning") }.isFailure)
        assertTrue(runCatching { api.detail("hook:event") }.isFailure)
        assertEquals(listOf("maker:schedule:list", "maker:schedule:list-runs", "maker:schedule:list",
            "maker:schedule:list"), calls)
    }
}
