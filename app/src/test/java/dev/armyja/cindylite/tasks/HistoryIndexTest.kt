package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class HistoryIndexTest : LocalizedTest() {
    private fun turn(id: String) = JSONObject().put("id", id).put("preview", "Title " + id)
        .put("answerExcerpt", "Excerpt").put("sender", JSONObject().put("createdAt", "2026-12-31T01:00:00.000Z"))

    private fun page(older: Boolean = false) = JSONObject()
        .put("entries", JSONArray().put(turn(if (older) "a" else "b")).put(turn(if (older) "b" else "c")))
        .put("clearedAtMs", 150L).put("hasMore", !older)
        .put("nextCursor", if (older) JSONObject.NULL else JSONObject().put("createdAt", 222L).put("rowid", 8L))

    @Test fun newestFirstIndexUsesTimeAndRowTupleAndKeepsClearBoundary() = runBlocking {
        var calls = 0
        val rpc = TaskRpc { channel, args ->
            assertEquals("local-db:messages:nav-index", channel)
            assertEquals("s", args.getString(0))
            val opts = args.getJSONObject(1)
            assertEquals(40, opts.getInt("limit"))
            assertEquals(150L, opts.getLong("clearedAtMs"))
            if (++calls == 1) {
                assertFalse(opts.has("before"))
                page()
            } else {
                assertEquals(222L, opts.getJSONObject("before").getLong("createdAt"))
                assertEquals(8L, opts.getJSONObject("before").getLong("rowid"))
                page(older = true)
            }
        }
        val first = rpc.historyIndex("s", 150L, null, emptyList())
        assertNotNull(first.before)
        assertNotNull(first.turns.first().time)
        val more = rpc.historyIndex("s", 150L, first, emptyList())
        assertEquals(listOf("c", "b", "a"), more.turns.map { it.clientId })
        assertEquals("Excerpt", more.turns.first().answer)
        assertNull(more.before)
        assertFalse(more.local)
    }

    @Test fun noRemoteFallbackOnTimeoutOrChangedBoundaryOrStalledCursor() = runBlocking {
        val first = TaskRpc { _, _ -> page() }.historyIndex("s", 150L, null, emptyList())
        for (bad in listOf(page(), page(true).put("clearedAtMs", 151L),
            page().put("nextCursor", JSONObject.NULL))) {
            val failure = runCatching { TaskRpc { _, _ -> bad }.historyIndex("s", 150L, first, emptyList()) }
            assertTrue(failure.exceptionOrNull() is IOException)
        }
        val failed = runCatching { TaskRpc { _, _ -> throw LinkError("TIMEOUT") }.historyIndex("s", 0L, null, emptyList()) }
        assertTrue(failed.exceptionOrNull() is LinkError)
    }

    @Test fun supportsArrayAndExplicitlyUnavailableIndexUsesLoadedTurnsOnly() = runBlocking {
        val simple = TaskRpc { _, _ -> JSONArray().put(turn("q")) }.historyIndex("s", 0L, null, emptyList())
        assertEquals("q", simple.turns.single().clientId)
        assertNull(simple.before)
        val question = Message("db", "user", "prompt", 123L, clientId = "client")
        val loaded = listOf(question, question.copy(role = "assistant", clientId = "answer"),
            question.copy(id = "pending/1", clientId = "queued"), question.copy(role = "system", clientId = "tool"))
        val fallback = TaskRpc { _, _ -> throw LinkError("CHANNEL_NOT_ALLOWED") }
            .historyIndex("s", 0L, null, loaded)
        assertTrue(fallback.local)
        assertEquals("client", fallback.turns.single().clientId)
    }
}
