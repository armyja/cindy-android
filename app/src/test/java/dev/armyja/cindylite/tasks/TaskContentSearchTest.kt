package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskContentSearchTest : LocalizedTest() {
    private fun hit(id: String = "s", status: String = "active") = JSONObject()
        .put("session", JSONObject().put("id", id).put("title", "Older task")
            .put("agentKind", "cc").put("status", status).put("source", "desktop"))
        .put("matchKind", "content")
        .put("contentHit", JSONObject().put("messageClientId", " c1 ").put("messageId", "database-id")
            .put("preview", "[客户端说明] environment\n\nEarlier\n  answer"))

    private fun page(vararg rows: JSONObject) = JSONObject().put("query", "Earlier")
        .put("results", JSONArray(rows.toList()))

    private suspend fun search(response: JSONObject) =
        TaskRpc { _, _ -> response }.searchTaskContent("Earlier", "computer", "member")

    @Test fun usesTheOfficialIndexOnceWithoutTransmittingLocalAccountOrDeviceIdentifiers() = runTest {
        var calls = 0
        val rpc = TaskRpc { channel, args ->
            calls++
            assertEquals("local-db:conversations:search", channel)
            assertEquals(1, args.length())
            val request = args.getJSONObject(0)
            assertEquals(setOf("query", "limit", "semanticMode", "sortBy", "filters"), request.keys().asSequence().toSet())
            assertEquals("Earlier", request.getString("query"))
            assertEquals(24, request.getInt("limit"))
            assertEquals("keyword", request.getString("semanticMode"))
            assertEquals("relevance", request.getString("sortBy"))
            val filters = request.getJSONObject("filters")
            assertEquals(setOf("status"), filters.keys().asSequence().toSet())
            assertEquals("active", filters.getString("status"))
            page(hit().apply {
                getJSONObject("session").put("deviceLinkDeviceId", "computer").put("memberId", "member")
            }, hit(), hit("archived", "archived"))
        }
        val match = rpc.searchTaskContent("  Earlier  ", "computer", "member").single()
        assertEquals(1, calls)
        assertEquals("s", match.task.id)
        assertEquals("claude-code", match.task.agent)
        assertEquals("", match.task.preview)
        assertEquals("Earlier answer", match.snippet)
        assertEquals("c1", match.clientId)
    }

    @Test fun archiveSearchKeepsTitleOnlyAndIndexedHitsInOrder() = runTest {
        val results = TaskRpc { _, args ->
            assertEquals("archived", args.getJSONObject(0).getJSONObject("filters").getString("status"))
            page(hit("live"), hit("name", "archived").put("matchKind", "title")
                .put("contentHit", JSONObject.NULL), hit("text", "archived").apply {
                put("contentHits", JSONArray().put(remove("contentHit")))
            })
        }.searchTaskContent("Earlier", "computer", "member", archived = true)
        assertEquals(listOf("name", "text"), results.map { it.task.id })
        assertTrue(results.all { it.task.archived })
        assertEquals("", results.first().snippet)
        assertNull(results.first().clientId)
        assertEquals("Earlier answer", results.last().snippet)
    }

    @Test fun distinguishesValidEmptyPagesFromInvalidResponsesWithoutEchoingTheQuery() = runTest {
        assertTrue(search(page()).isEmpty())
        for (broken in listOf(page(hit()).put("query", "stale"), page(hit()).put("accountId", "other"),
            page(hit()).put("deviceId", "elsewhere"), page().put("results", "Earlier"),
            page().put("ok", false), JSONObject())) {
            val error = runCatching { search(broken) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertNull(error?.message)
        }
    }

    @Test fun rejectsConflictingScopeEvenWithinAnIndividualExcerpt() = runTest {
        val mixed = page(hit("a").put("canonicalDeviceId", "elsewhere"),
            hit("b").apply { getJSONObject("session").put("userId", "other") },
            hit("c").apply { getJSONObject("session").put("deviceLinkDeviceId", "elsewhere") },
            hit("d").apply { getJSONObject("contentHit").put("sessionId", "a") },
            hit("e").apply { getJSONObject("contentHit").put("memberId", "other") },
            hit("ok"))
        assertEquals("ok", search(mixed).single().task.id)
    }

    @Test fun explicitNullSourceIsAnOrdinaryTaskOnlyWhenUnambiguous() = runTest {
        fun plain(id: String) = hit(id).apply { getJSONObject("session").put("source", JSONObject.NULL) }
        val results = search(page(plain("normal"),
            plain("unknown").apply { getJSONObject("session").put("companion", JSONObject()) },
            plain("worker").apply { getJSONObject("session").put("orcaRole", "worker") },
            plain("bot").apply { getJSONObject("session").put("botId", "private") }))
        assertEquals("normal", results.single().task.id)
    }

    @Test fun skipsPrivateCompanionRoomsWorkersHiddenRowsAndMalformedSummaries() = runTest {
        fun row(id: String, change: JSONObject.() -> Unit) = hit(id).apply { getJSONObject("session").change() }
        val mixed = page(
            row("private") { put("source", "bot") },
            row("home") { put("companion", JSONObject().put("role", "home").put("id", "bot")) },
            row("worker") { put("orcaRole", "worker") },
            row("lead") { put("orcaRemoteLead", JSONObject()) },
            row("hidden") { put("hiddenAt", 1234) },
            row("shared") { put("sharedTaskId", "shared") },
            row("review") { put("source", "review") },
            row("pending") { put("source", "side-chat") },
            row("deleted") { put("status", "deleted") },
            row("missing") { remove("source") },
            row("invalid") { put("status", JSONObject.NULL) },
            row("bad\nid") {},
            row("task") { put("taskTeammate", JSONObject().put("id", "bot").put("name", "Teammate")) }
        )
        val result = search(mixed).single()
        assertEquals("task", result.task.id)
        assertEquals("bot", result.task.buddyId)
    }

    @Test fun limitsRowsAndSnippetsAndSkipsUnusableAddresses() = runTest {
        val invalid = TaskRpc { _, _ -> error("Must not invoke a device") }
        assertTrue(invalid.searchTaskContent("   ", "computer", "member").isEmpty())
        assertTrue(invalid.searchTaskContent("x".repeat(513), "computer", "member").isEmpty())
        assertTrue(invalid.searchTaskContent("Earlier", "computer", "").isEmpty())
        assertTrue(invalid.searchTaskContent("Earlier", "share:guest", "member").isEmpty())
        val page = page()
        repeat(28) { index ->
            page.getJSONArray("results").put(hit(index.toString()).apply {
                getJSONObject("contentHit").put("preview", "x".repeat(1800)).put("messageClientId", "bad\nid")
            })
        }
        val matches = search(page)
        assertEquals(24, matches.size)
        assertTrue(matches.all { it.snippet.length == 300 && it.clientId == null })
    }

    @Test fun showsTheKeywordWindowInsteadOfAnUnrelatedMessagePrefix() = runTest {
        val result = search(page(hit().apply {
            getJSONObject("contentHit").put("preview", "prefix ".repeat(120))
                .put("snippet", "...discussed <mark>Earlier</mark> in this task...")
        })).single()
        assertEquals("...discussed Earlier in this task...", result.snippet)
        assertEquals("", result.task.preview)
    }

    @Test fun outOfPageHitsAreRecheckedWhenOpened() = runTest {
        val row = hit().getJSONObject("session")
        val rpc = TaskRpc { channel, args ->
            assertEquals("local-db:sessions:get", channel)
            assertEquals("s", args.getString(0))
            row
        }
        val api = TaskApi(rpc)
        assertEquals("s", api.searchTask("s", false).id)
        row.put("status", "archived")
        assertTrue(runCatching { api.searchTask("s", false) }.exceptionOrNull() is IOException)
        assertTrue(api.searchTask("s", true).archived)
        row.put("companion", JSONObject().put("role", "home"))
        assertTrue(runCatching { api.searchTask("s", true) }.exceptionOrNull() is IOException)
    }

    @Test fun unsupportedDevicesAndCancellationDoNotTriggerHistoryScans() = runTest {
        for (failure in listOf(IOException("unavailable"), CancellationException("closed"))) {
            var calls = 0
            val rpc = TaskRpc { _, _ -> calls++; throw failure }
            val result = runCatching { rpc.searchTaskContent("Earlier", "computer", "member") }
            assertSame(failure, result.exceptionOrNull())
            assertEquals(1, calls)
        }
    }
}
