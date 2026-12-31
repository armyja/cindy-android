package dev.armyja.cindylite.im

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CompanionsTest : LocalizedTest() {
    private val first = "aaaaaaaa-1234-4567-89ab-aaaaaaaaaaaa"
    private val second = "bbbbbbbb-1234-4567-89ab-bbbbbbbbbbbb"
    private val room = "cccccccc-1234-4567-89ab-cccccccccccc"
    private val actor = CompanionActor(first, "cindy-default", "测试伙伴", "my-mac")

    private fun row(id: String = first) = JSONObject().put("id", id).put("kind", "bot")
        .put("externalId", "cindy-default").put("name", " 测试伙伴 ").put("homeDeviceId", "my-mac")

    @Test fun rosterIncludesOnlyEnabledBotsWithAnActiveHome() {
        val rows = JSONArray().put(row())
            .put(row(second).put("disabled", true))
            .put(row(second).put("retired", true))
            .put(row(second).put("kind", "human"))
            .put(row(second).put("externalId", JSONObject.NULL))
            .put(row(second).put("homeDeviceId", " "))
            .put(row(second).put("homeDeviceId", JSONObject.NULL))
            .put(row("bad-id")).put(JSONObject.NULL)
        assertEquals(listOf(actor), parseCompanions(rows))
        assertThrows(IOException::class.java) { parseCompanions(JSONObject()) }
    }

    @Test fun migratedBotKeepsOnlyItsLastEnabledHome() {
        val migrated = row(second).put("homeDeviceId", "new-device").put("name", JSONObject.NULL)
        val rows = JSONArray().put(row()).put(migrated).put(row().put("disabled", true))
        assertEquals(listOf(CompanionActor(second, "cindy-default", "伙伴", "new-device")),
            parseCompanions(rows))
    }

    @Test fun onlyTheCurrentActorsOwnStringAvatarIsUsed() {
        val cloud = row().put("avatar", " 🦊 ")
        assertEquals("🦊", parseCompanions(JSONArray().put(cloud)).single().avatar)
        for (bad in listOf(JSONObject.NULL, " ", JSONObject().put("value", "🐱"))) {
            val rows = JSONArray().put(cloud).put(row(second).put("avatar", bad))
            assertNull(parseCompanions(rows).single().avatar)
        }
    }

    @Test fun directRoomUsesActorUuidAndStableOperationWithNameConflictFallback() = runTest {
        val calls = mutableListOf<JSONObject>()
        val id = resolveCompanionRoom(actor.copy(name = "  测试伙伴  ")) { request ->
            calls.add(request)
            if (calls.size == 1) throw ChatError(409, "OPERATION_CONFLICT")
            JSONObject().put("id", room)
        }
        assertEquals(room, id)
        assertEquals(listOf("companion-room:$first", "companion-room:$first:99f26cf0fb0d"),
            calls.map { it.getString("operationId") })
        for (body in calls) {
            assertEquals("direct", body.getString("kind"))
            assertEquals("测试伙伴", body.getString("name"))
            assertEquals(first, body.getString("sourceId"))
            assertEquals(1, body.getJSONArray("participants").length())
            assertEquals(first, body.getJSONArray("participants").getString(0))
        }
    }

    @Test fun roomCreationRejectsInvalidIdsAndDoesNotRepeatUnrelatedFailures() = runTest {
        var calls = 0
        val invalid = runCatching {
            resolveCompanionRoom(actor.copy(id = "invalid")) { error("unexpected request") }
        }
        assertTrue(invalid.exceptionOrNull() is IOException)
        val badReply = runCatching {
            resolveCompanionRoom(actor) { JSONObject().put("id", "not-a-uuid") }
        }
        assertTrue(badReply.exceptionOrNull() is IOException)
        for (cause in listOf(ChatError(409, "REVISION_CONFLICT"), ChatError(403, "OPERATION_CONFLICT"))) {
            val failure = runCatching {
                resolveCompanionRoom(actor) { calls++; throw cause }
            }.exceptionOrNull()
            assertSame(cause, failure)
        }
        assertEquals(2, calls)
    }

    @Test fun clearBoundaryRequiresTheCorrectKeyAndPositiveIntegerMilliseconds() {
        fun rows(time: Any): JSONArray = JSONArray()
            .put(JSONObject().put("key", "other").put("value", JSONObject().put("clearedAtMs", 1234)))
            .put(JSONObject().put("key", "companion.session-clear.v1")
                .put("value", JSONObject().put("clearedAtMs", time)))
        val time = 1_769_000_000_000L
        assertEquals(time, parseCompanionClearBoundary(rows(time)))
        assertEquals(0L, parseCompanionClearBoundary(JSONArray()))
        for (bad in listOf(JSONObject.NULL, -1, 0, 0.5, "123", 9_007_199_254_740_992L)) {
            assertEquals(0L, parseCompanionClearBoundary(rows(bad)))
        }
    }
}
