package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class BuddyHomeTest {
    private val source = BuddyModelTarget("old", "bot_42", "cloud-42")
    private val chosen = BuddyDestination("new", "Laptop", true, false, false)
    private val writes = mutableListOf<JSONArray>()
    private fun row(id: String, online: Any = true) =
        JSONObject().put("deviceId", id).put("online", online).put("name", "Laptop")

    private fun rpc(
        version: Any = 2,
        rows: JSONArray = JSONArray().put(row(chosen.id)),
        respond: () -> Any? = { JSONObject().put("ok", true) }
    ) = TaskRpc { channel, args ->
        when (channel) {
            "maker:companion-cloud:caps" -> JSONObject().put("companionCloud", version)
            "maker:companion-cloud:targets" -> rows
            BUDDY_HAND_OVER -> { writes += args; respond() }
            else -> error("unexpected channel")
        }
    }

    @Test fun candidatesExcludeSelfOriginAndAmbiguousIdsAndKeepOfflineDisabled() {
        val items = JSONArray().put(row("old")).put(row("phone")).put(row(" dup")).put(row(" "))
            .put(row("duplicate")).put(row("duplicate", false)).put(row("offline", "true"))
            .put(row("new")).put(row("next").put("projectAutomationNotice", true).put("outdated", true))
        val options = buddyDestinations(items, "old", "phone")
        assertEquals(listOf("new", "next", "offline"), options.map { it.id })
        assertFalse(options.last().online)
        assertTrue(options[1].projectNotice && options[1].outdated)
    }

    @Test fun refusesMissingOrOutdatedCapabilities() = runBlocking {
        listOf(1, "2", JSONObject.NULL).forEach {
            val result = runCatching { rpc(it).requestBuddyMove(source, "phone", chosen, null) { "old" } }
            assertTrue(result.exceptionOrNull() is BuddyHomeUnsupported)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun bindingAndDeviceRecheckedBeforeWrite() = runBlocking {
        for (home in listOf("other", null, "new")) {
            assertEquals(BuddyMoveResult.CHANGED, rpc().requestBuddyMove(source, "phone", chosen, null) { home })
        }
        for (invalid in listOf(chosen.copy(online = false), chosen.copy(id = "phone"), chosen.copy(id = "old"),
            chosen.copy(name = "Different"), chosen.copy(projectNotice = true), chosen.copy(outdated = true))) {
            assertEquals(BuddyMoveResult.CHANGED, rpc().requestBuddyMove(source, "phone", invalid, null) { "old" })
        }
        for (target in listOf(source.copy(actorId = null), source.copy(botId = "create"), source.copy(botId = "bot/other"))) {
            assertEquals(BuddyMoveResult.CHANGED, rpc().requestBuddyMove(target, "phone", chosen, null) { "old" })
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun confirmedAndLostReceiptsUseOneWriteAndRecheckActualDirectory() = runBlocking {
        for (reply in listOf<() -> Any?>({ JSONObject().put("ok", true) }, { throw IOException() }, { null })) {
            for ((home, expected) in listOf("new" to BuddyMoveResult.MOVED, "other" to BuddyMoveResult.CHANGED,
                null to BuddyMoveResult.UNKNOWN, "old" to BuddyMoveResult.UNKNOWN)) {
                writes.clear()
                val result = rpc(respond = reply).requestBuddyMove(source, "phone", chosen, null) {
                    if (writes.isEmpty()) "old" else home
                }
                assertEquals(expected, result)
                assertEquals("""["bot_42","new"]""", writes.single().toString())
            }
        }
    }

    @Test fun explicitBusyResponsesNeverCauseAutomaticStopsOrRetries() = runBlocking {
        val busy = rpc { JSONObject().put("ok", false).put("code", "BUSY") }
        assertEquals(BuddyMoveResult.BUSY, busy.requestBuddyMove(source, "phone", chosen, null) { "old" })
        assertEquals(2, writes.single().length())
        for (choice in BuddyBusyChoice.entries) {
            assertEquals(BuddyMoveResult.REJECTED, busy.requestBuddyMove(source, "phone", chosen, choice) { "old" })
            assertEquals(choice.wire, writes.last().getJSONObject(2).getString("whenBusy"))
        }
        assertEquals(3, writes.size)
    }

    @Test fun conflictAndUnsupportedAreDefinitiveAndCancellationIsPropagated() = runBlocking {
        for ((code, expected) in listOf("HOME_CONFLICT" to BuddyMoveResult.CHANGED,
            "SKILL_TARGET_OUTDATED" to BuddyMoveResult.UNSUPPORTED, "TARGET_OUTDATED" to BuddyMoveResult.UNSUPPORTED,
            "OTHER" to BuddyMoveResult.REJECTED)) {
            val client = rpc { JSONObject().put("ok", false).put("code", code) }
            assertEquals(expected, client.requestBuddyMove(source, "phone", chosen, null) { "old" })
        }
        val stopped = runCatching {
            rpc { throw CancellationException() }.requestBuddyMove(source, "phone", chosen, null) { "old" }
        }
        assertTrue(stopped.exceptionOrNull() is CancellationException)
        assertEquals(5, writes.size)
    }
}
