package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SearchContextTest : LocalizedTest() {
    private fun row(id: String = "db", client: String = "match", role: String = "assistant") =
        JSONObject().put("id", id).put("clientId", client).put("sessionId", "task")
            .put("role", role).put("createdAt", 1000).put("content", "Message $id")

    private suspend fun read(vararg rows: JSONObject) =
        TaskRpc { _, _ -> JSONArray(rows.toList()) }.searchContext("task", "match")

    @Test fun oneScopedClientIdRequestPreservesOrderForTimestampTiesAndExcludesInternalRows() = runTest {
        var requests = 0
        val rpc = TaskRpc { channel, args ->
            requests++
            assertEquals("local-db:messages:around-client-id", channel)
            assertEquals(3, args.length())
            assertEquals("task", args.getString(0))
            assertEquals("match", args.getString(1))
            assertEquals(4, args.getJSONObject(2).getInt("radius"))
            assertEquals(1, args.getJSONObject(2).length())
            JSONArray().put(row("z", "first", "user").put("content", "[客户端说明] device\n\nQuestion"))
                .put(row("hidden", "trace", "thinking"))
                .put(row("tool", "output", "tool_result"))
                .put(row("child", "worker").put("agentMeta", JSONObject().put("parentUuid", "p")))
                .put(row("a").put("content", JSONArray()
                    .put(JSONObject().put("type", "thinking").put("text", "hidden"))
                    .put(JSONObject().put("type", "text").put("text", "**Result**"))))
                .put(row("m", "last"))
        }
        val context = rpc.searchContext("task", "match")
        assertEquals(1, requests)
        assertEquals(listOf("z", "a", "m"), context.rows.map { it.message.id })
        assertEquals(1, context.focus)
        assertEquals(listOf("Question", "**Result**", "Message m"), context.rows.map { it.message.text })
        assertTrue(context.rows.none { it.message.canEdit || it.message.canFork || it.partial })
    }

    @Test fun refusesCrossSessionUnknownDuplicateOrInvisibleAnchorsInsteadOfDisplayingANeighbour() = runTest {
        val invalid = listOf(
            listOf(row("match", "wrong")),
            listOf(row(), row("wrong", "next").put("sessionId", "other")),
            listOf(row().put("sessionId", JSONObject.NULL)),
            listOf(row(), row("second")),
            listOf(row(), row("db", "duplicate")),
            listOf(row().put("rewindAt", 33)),
            listOf(row().put("hiddenAt", 33)),
            listOf(row().put("deleted", true)),
            listOf(row().put("agentMeta", JSONObject().put("parentUuid", "p"))),
            listOf(row(role = "tool_result")),
            listOf(row(role = "user").put("content", "[客户端说明] metadata only")),
            listOf(row()) + List(5) { row("far$it", "client$it") },
            List(10) { row("row$it", if (it == 4) "match" else "client$it") }
        )
        for (rows in invalid) {
            val failure = runCatching { read(*rows.toTypedArray()) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertNull(failure?.message)
        }
    }

    @Test fun usesSmallBoundedExcerptsAndKeepsHostTruncationVisible() = runTest {
        val context = read(
            row("before", "older").put("content", "A".repeat(5000)),
            row().put("content", "x".repeat(32767) + "😀more"),
            row("after", "newer").put("agentMeta", JSONObject().put("remoteContentTruncated", true))
        )
        assertTrue(context.rows.all { it.partial })
        assertEquals(4096, context.rows.first().message.text.length)
        assertEquals("x".repeat(32767), context.rows[context.focus].message.text)
    }

    @Test fun retriesOversizedWindowsOnlyOnceWithTheExactMessage() = runTest {
        val radii = mutableListOf<Int>()
        val rpc = TaskRpc { _, args ->
            radii.add(args.getJSONObject(2).getInt("radius"))
            if (radii.size == 1) throw LinkError("PAYLOAD_TOO_LARGE")
            JSONArray().put(row())
        }
        val context = rpc.searchContext("task", "match")
        assertEquals(listOf(4, 0), radii)
        assertEquals(0, context.focus)
        assertEquals("db", context.rows.single().message.id)
        for (error in listOf(LinkError("NOT_FOUND"), LinkError("PERMISSION_DENIED"), CancellationException())) {
            var calls = 0
            val failing = TaskRpc { _, _ -> calls++; throw error }
            val result = runCatching { failing.searchContext("task", "match") }
            assertSame(error, result.exceptionOrNull())
            assertEquals(1, calls)
        }
    }

    @Test fun invalidAddressesDoNotReadAnyHistory() = runTest {
        val rpc = TaskRpc { _, _ -> error("Unexpected read") }
        for (invalid in listOf(" ", "bad\nid", "x".repeat(513))) {
            assertTrue(runCatching { rpc.searchContext(invalid, "match") }.exceptionOrNull() is IOException)
            assertTrue(runCatching { rpc.searchContext("task", invalid) }.exceptionOrNull() is IOException)
        }
    }
}
