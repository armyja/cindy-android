package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class GroupCreationTest : LocalizedTest() {
    private val host = Computer("mac", "Mac", "darwin", true, true, false)
    private val remote = CompanionActor("actor", "second", "Name", "pc")
    private val choices = groupBuddies(host.id, listOf(Buddy("first", "Name", "")), listOf(remote))
    private val receipt = """{"effects":[{"kind":"refresh-collection","collectionId":"bot-groups"},
        {"kind":"navigate","target":{"kind":"resource","ref":{
        "collectionId":"bot-groups","kind":"bot-group","id":"confirmed"}}}]}"""

    private inner class Devices(val submit: suspend (JSONObject) -> Any) : BuddyDevices {
        override val computers = listOf(host)
        var writes = 0
        var online = true
        var supported = true
        override suspend fun <T> withBuddyDevice(
            pc: Computer, target: BuddyModelTarget?, call: suspend (TaskRpc) -> T
        ): T {
            assertEquals(host, pc)
            assertNull(target)
            check(online)
            return call(TaskRpc { channel, args ->
                assertTrue(allowedCreationResource(channel, args))
                val request = args.getJSONObject(0)
                when (channel) {
                    "maker:remote-resources:manifest" -> {
                        assertTrue(request.getJSONObject("client").getJSONArray("primitives")
                            .toString().contains("bot-group-chat-read-only"))
                        JSONObject("""{"collections":[{"id":"bot-groups","resourceKind":"bot-group",
                            "actions":[{"id":"create","disabled":${!supported}}]}]}""")
                    }
                    "maker:remote-resources:list" -> JSONObject("""{"collectionId":"teammates","items":[
                        {"ref":{"collectionId":"teammates","kind":"bot","id":"first"},"display":{"title":"Name"}}]}""")
                    "maker:remote-resources:invoke" -> {
                        writes++
                        submit(request)
                    }
                    else -> error("unexpected RPC")
                }
            })
        }
        override suspend fun buddyDestinations(pc: Computer, target: BuddyModelTarget) = error("unexpected")
        override suspend fun switchBuddyHome(pc: Computer, target: BuddyModelTarget, destination: BuddyDestination,
            choice: BuddyBusyChoice?, verifyOnly: Boolean) = error("unexpected")
    }

    @Test fun creationIsScopedToOneActionAndNeverMutatesAnExistingGroup() = runBlocking {
        val channel = "maker:remote-resources:invoke"
        val rpc = TaskRpc { _, args ->
            val request = args.getJSONObject(0)
            fun accepts() = allowedCreationResource(channel, args)
            assertTrue(accepts())
            request.put("resourceRef", JSONObject().put("id", "existing"))
            assertFalse(accepts())
            request.remove("resourceRef")
            request.put("actionId", "add-member")
            assertFalse(accepts())
            request.put("actionId", "create")
            val input = request.getJSONObject("input")
            input.put("botIds", JSONArray(listOf("a", "a")))
            assertFalse(accepts())
            input.put("botIds", JSONArray(List(7) { "m" + it }))
            assertFalse(accepts())
            input.put("botIds", JSONArray(listOf(123)))
            assertFalse(accepts())
            input.put("botIds", JSONArray()).put("other", "unknown")
            assertFalse(accepts())
            JSONObject(receipt)
        }
        assertEquals("confirmed", rpc.createBuddyGroup("  Group  ", emptyList()))
    }

    @Test fun listsHomeAndCloudOnceAndSendsBotIdsInRosterOrder() = runBlocking {
        assertEquals(choices, groupBuddies(host.id, listOf(Buddy("first", "Name", "")),
            listOf(remote.copy(externalId = "first"), remote.copy(externalId = "missing", homeDeviceId = "mac"), remote)))
        val devices = Devices {
            assertEquals("create", it.getString("actionId"))
            assertEquals("bot-groups", it.getString("collectionId"))
            assertFalse(it.has("resourceRef"))
            val input = it.getJSONObject("input")
            assertEquals("Group", input.getString("name"))
            assertEquals(listOf("first", "second"), List(2) { i -> input.getJSONArray("botIds").getString(i) })
            JSONObject(receipt)
        }
        val creator = GroupCreator()
        assertFalse(creator.submit(devices, host, "  Group  ", choices.reversed(), { listOf(remote) }) { false })
        assertTrue(creator.submit(devices, null, "", emptyList(), { emptyList() }) { it == "confirmed" })
        assertEquals(1, devices.writes)
    }

    @Test fun blankLargeOfflineDisabledAndMovedDoNotSubmit() = runBlocking {
        val devices = Devices { error("write") }
        suspend fun attempt(name: String, selected: List<GroupBuddy> = emptyList()) {
            assertFalse(GroupCreator().submit(devices, host, name, selected, { listOf(remote.copy(homeDeviceId = "new")) }) {
                error("open")
            })
        }
        attempt("  ")
        attempt("x".repeat(41))
        attempt("a\nb")
        attempt("Room", List(7) { choices.first().copy(id = "m" + it) })
        attempt("Room", choices)
        devices.supported = false
        attempt("Room")
        devices.online = false
        attempt("Room")
        assertEquals(0, devices.writes)
    }

    @Test fun noRetryAfterWriteTimeoutOrForeignReceipt() = runBlocking {
        for (response in listOf(null, receipt.replace("bot-groups", "teammates"), receipt.replace("bot-group\"", "bot\""),
            receipt.replace("\"effects\"", "\"ok\":false,\"effects\""))) {
            val devices = Devices { if (response == null) throw IOException() else JSONObject(response) }
            val creator = GroupCreator()
            repeat(2) {
                assertFalse(creator.submit(devices, host, "Room", emptyList(), { emptyList() }) { error("open") })
            }
            assertTrue(creator.sent)
            assertNull(creator.receipt)
            assertEquals(1, devices.writes)
        }
    }

    @Test fun noDoubleTapAndEmptyGroupsAllowed() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val creator = GroupCreator()
        val devices = Devices {
            started.complete(Unit)
            resume.await()
            assertEquals(0, it.getJSONObject("input").getJSONArray("botIds").length())
            JSONObject(receipt)
        }
        suspend fun attempt() = creator.submit(devices, host, "x".repeat(40), emptyList(), { emptyList() }) { true }
        val first = async { attempt() }
        started.await()
        assertFalse(attempt())
        resume.complete(Unit)
        assertTrue(first.await())
        assertFalse(creator.busy)
        assertEquals(1, devices.writes)
    }
}
