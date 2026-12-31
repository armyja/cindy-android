package dev.armyja.cindylite.tasks

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.Instant

class AutomationsTest {
    @Test fun onlyReadsSummariesAndRunsOnDemand() = runBlocking {
        val calls = mutableListOf<String>()
        val api = AutomationApi { channel, args ->
            calls.add(channel)
            when (channel) {
                "maker:schedule:list" -> {
                    assertEquals(2, args.length())
                    assertTrue(args.isNull(0))
                    assertEquals(1, args.getJSONObject(1).length())
                    assertTrue(args.getJSONObject(1).getBoolean("summaryOnly"))
                    JSONArray("""[{"id":"schedule","name":"Reminder","status":"active",
                        "nextFireAt":"2026-12-13T14:00:00.000Z","lastFiredAt":12345,
                        "prompt":"hidden prompt","script":"hidden script"}]""")
                }
                "maker:schedule:list-runs" -> {
                    assertEquals(2, args.length())
                    assertEquals("schedule", args.getString(0))
                    assertEquals(15, args.getInt(1))
                    JSONArray("""[{"id":"run","scheduleId":"schedule","status":"success","firedAt":"12345",
                        "finishedAt":12400,"resultText":"hidden output","errorMsg":"hidden details"}]""")
                }
                else -> error("Unexpected channel")
            }
        }
        val row = api.list().single()
        assertEquals(listOf("maker:schedule:list"), calls)
        assertEquals(Automation("schedule", "Reminder", AutomationStatus.ACTIVE,
            Instant.parse("2026-12-13T14:00:00Z").toEpochMilli(), 12345L, null, false, false), row)
        assertFalse(row.toString().contains("Reminder"))
        assertEquals(AutomationRun("run", RunStatus.SUCCESS, 12345L, 12400L), api.runs(row.id).single())
        assertEquals(listOf("maker:schedule:list", "maker:schedule:list-runs"), calls)
    }

    @Test fun sortsActiveFirstAndIgnoresStaleNextTimes() = runBlocking {
        val api = AutomationApi { _, _ ->
            JSONArray("""[
                {"id":"expired","status":"expired","nextFireAt":1000},
                {"id":"paused","status":"paused","nextFireAt":1000},
                {"id":"old","status":"active","lastFiredAt":5,"updatedAt":9},
                {"id":"bad","status":"unknown","lastFiredAt":"now","nextFireAt":1000},
                {"id":"new","status":"active","lastFiredAt":5,"updatedAt":10,"nextFireAt":0},
                {"id":"manual","status":"active","lastFiredAt":6,"manual":true,"nextFireAt":1000,
                   "webhookTrigger":{"endpointId":"hidden"}},
                {"id":"old","name":"Duplicate"},null,{},{"id":"  "}
            ]""")
        }
        val rows = api.list()
        assertEquals(listOf("manual", "new", "old", "paused", "expired", "bad"), rows.map { it.id })
        assertTrue(rows.all { it.nextAt == null })
        assertTrue(rows.first().manual && rows.first().webhook)
        assertEquals(AutomationStatus.UNKNOWN, rows.last().status)
        assertNull(rows.last().lastAt)
    }

    @Test fun rejectsForeignRunsAndDeduplicatesBeforeLimiting() = runBlocking {
        val api = AutomationApi { _, args ->
            assertEquals(3, args.getInt(1))
            JSONArray("""[
                {"id":"same","scheduleId":"elsewhere","status":"success","firedAt":50},
                {"id":"missing","status":"success","firedAt":60},
                {"id":"same","scheduleId":"here","status":"failed","firedAt":3},
                {"id":"same","scheduleId":"here","status":"success","firedAt":4},
                {"id":"first","scheduleId":"here","status":"skipped","firedAt":1},
                {"id":"last","scheduleId":"here","status":"running","firedAt":5},
                {"id":"middle","scheduleId":"here","status":"interrupted","firedAt":2}
            ]""")
        }
        val rows = api.runs("here", 3)
        assertEquals(listOf("last", "same", "middle"), rows.map { it.id })
        assertEquals(listOf(RunStatus.RUNNING, RunStatus.FAILED, RunStatus.INTERRUPTED), rows.map { it.status })
    }

    @Test fun sameIdsOnDifferentHostsStaySeparate() = runBlocking {
        fun host(state: String) = AutomationApi { _, _ ->
            JSONArray().put(JSONObject().put("scheduleId", "shared").put("id", "r").put("status", state))
        }
        val a = host("skipped")
        val b = host("aborted")
        assertEquals(RunStatus.SKIPPED, a.runs("shared").single().status)
        assertEquals(RunStatus.ABORTED, b.runs("shared").single().status)
        assertEquals(RunStatus.SKIPPED, a.runs("shared").single().status)
    }

    @Test fun enforcesReadBoundsBeforeAnyRequest() {
        assertEquals(listOf(15, 40, 65, 90, 100, 100),
            generateSequence(AutomationApi.INITIAL) { AutomationApi.nextLimit(it) }.take(6).toList())
        val api = AutomationApi { _, _ -> error("Unexpected request") }
        for ((id, size) in listOf(" " to 15, "a\nb" to 15, "x" to 0, "x" to 101)) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { api.runs(id, size) } }
        }
    }

    @Test fun distinguishesEmptyFromInvalidReplies() {
        val empty = AutomationApi { _, _ -> JSONArray() }
        assertTrue(runBlocking { empty.list().isEmpty() && empty.runs("a").isEmpty() })
        for (invalid in listOf(null, JSONObject(), JSONArray("[{}]"), JSONArray("[null]"))) {
            val api = AutomationApi { _, _ -> invalid }
            assertThrows(IOException::class.java) { runBlocking { api.list() } }
            assertThrows(IOException::class.java) { runBlocking { api.runs("a") } }
        }
    }
}
