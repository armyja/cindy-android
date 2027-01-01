package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class AutomationTriggerTest {
    private val expected = Automation("daily", "Reminder", AutomationStatus.ACTIVE,
        nextAt = null, lastAt = null, updatedAt = 42L, manual = true, webhook = false)

    private fun summary() = JSONObject().put("id", expected.id).put("name", expected.name)
        .put("status", "active").put("updatedAt", expected.updatedAt).put("manual", true)

    private fun runRow(status: String, id: String = "one") = JSONObject()
        .put("scheduleId", expected.id).put("id", id).put("status", status)

    private inner class Host : TaskRpc {
        var current = true
        var schedules = JSONArray().put(summary())
        var afterList: () -> Unit = {}
        var history: () -> Any? = { JSONArray() }
        var response: suspend () -> Any? = { null }
        var lists = 0
        var checks = 0
        var dispatches = 0

        override suspend fun invoke(channel: String, args: JSONArray): Any? = when (channel) {
            "maker:schedule:list" -> {
                assertTrue(current)
                assertEquals(2, args.length())
                assertTrue(args.isNull(0))
                assertTrue(args.getJSONObject(1).getBoolean("summaryOnly"))
                lists++
                afterList()
                schedules
            }
            "maker:schedule:list-runs" -> {
                assertTrue(current)
                assertEquals(expected.id, args.getString(0))
                assertEquals(AutomationApi.MAX, args.getInt(1))
                checks++
                history()
            }
            "maker:schedule:run-now" -> {
                assertTrue(current)
                assertTrue(lists > 0)
                assertTrue(checks > 0)
                assertEquals(1, args.length())
                assertEquals(expected.id, args.getString(0))
                dispatches++
                response()
            }
            else -> error("Unexpected channel $channel")
        }

        suspend fun submit(item: Automation = expected) = AutomationApi(this).runNow(item) { current }
    }

    @Test fun voidOrPositiveAcknowledgementMeansSubmittedOnce() = runTest {
        for (reply in listOf(null, JSONObject.NULL, Unit, true, JSONObject().put("ok", true),
            JSONObject().put("accepted", true))) {
            val host = Host()
            host.response = { reply }
            assertEquals(TriggerResult.SUBMITTED, host.submit())
            assertEquals(1, host.dispatches)
        }
    }

    @Test fun explicitRejectionTakesPrecedenceOverConflictingPositiveFields() = runTest {
        for (reply in listOf(false, JSONObject().put("accepted", false).put("ok", true),
            JSONObject().put("ok", false).put("accepted", true), JSONObject().put("ok", true).put("error", "denied"))) {
            val host = Host()
            host.response = { reply }
            assertEquals(TriggerResult.REJECTED, host.submit())
            assertEquals(1, host.dispatches)
        }
    }

    @Test fun unknownAcknowledgementIsNeverRetried() = runTest {
        for (reply in listOf("success", 1, JSONArray(), JSONObject(), JSONObject().put("ok", "true"))) {
            val host = Host()
            host.response = { reply }
            assertEquals(TriggerResult.UNCONFIRMED, host.submit())
            assertEquals(1, host.dispatches)
        }
    }

    @Test fun lostReplyCancelsWithoutReplayingTheWrite() = runTest {
        val host = Host()
        host.response = { awaitCancellation() }
        val result = withTimeoutOrNull(30_000L) { host.submit() } ?: TriggerResult.UNCONFIRMED
        assertEquals(TriggerResult.UNCONFIRMED, result)
        assertEquals(1, host.dispatches)
    }

    @Test fun closingThePanelDuringReviewCancelsBeforeTheWrite() = runTest {
        val host = Host()
        val action = launch(start = CoroutineStart.LAZY) { host.submit() }
        host.afterList = { action.cancel() }
        action.start()
        action.join()
        assertTrue(action.isCancelled)
        assertEquals(1, host.lists)
        assertEquals(0, host.dispatches)
    }

    @Test fun revokedBeforeOrDuringReviewPreventsDispatchButRevokedAfterItIsUnconfirmed() = runTest {
        val before = Host().apply { current = false }
        assertEquals(TriggerResult.STALE, before.submit())
        assertEquals(0, before.lists)
        assertEquals(0, before.dispatches)

        val reviewing = Host().apply { afterList = { current = false } }
        assertEquals(TriggerResult.STALE, reviewing.submit())
        assertEquals(1, reviewing.lists)
        assertEquals(0, reviewing.dispatches)

        val after = Host().apply { response = { current = false; true } }
        assertEquals(TriggerResult.UNCONFIRMED, after.submit())
        assertEquals(1, after.dispatches)
    }

    @Test fun invalidSelectionDoesNotContactTheHost() = runTest {
        val host = Host()
        for (item in listOf(expected.copy(status = AutomationStatus.UNKNOWN), expected.copy(id = " "),
            expected.copy(id = "bad\nid"), expected.copy(id = "x".repeat(257)))) {
            assertEquals(TriggerResult.STALE, host.submit(item))
        }
        assertEquals(0, host.lists)
        assertEquals(0, host.dispatches)
    }

    @Test fun missingReplacedEditedOrExpiredScheduleNeverRuns() = runTest {
        for (rows in listOf(JSONArray(), JSONArray().put(summary().put("id", "other")),
            JSONArray().put(summary().put("updatedAt", 43L)), JSONArray().put(summary().put("name", "Other")),
            JSONArray().put(summary().put("status", "expired")), JSONArray().put(summary().put("manual", false)))) {
            val host = Host().apply { schedules = rows }
            assertEquals(TriggerResult.STALE, host.submit())
            assertEquals(0, host.dispatches)
        }
    }

    @Test fun sameConfirmationCannotReplayAfterHostRecordsTheFirstRun() = runTest {
        val host = Host()
        host.response = {
            host.schedules = JSONArray().put(summary().put("lastFiredAt", 100L))
            null
        }
        assertEquals(TriggerResult.SUBMITTED, host.submit())
        assertEquals(TriggerResult.STALE, host.submit())
        assertEquals(1, host.dispatches)
    }

    @Test fun duplicatesOfTheTargetAreUnsafeEvenWhenTheFirstMatches() = runTest {
        val host = Host()
        for (duplicate in listOf(summary(), summary().put("updatedAt", 43L))) {
            host.schedules = JSONArray().put(summary()).put(duplicate)
            assertEquals(expected, AutomationApi(host).list().single())
            assertEquals(TriggerResult.STALE, host.submit())
        }
        assertEquals(0, host.checks)
        assertEquals(0, host.dispatches)
    }

    @Test fun incompleteOrBusyHistoryBlocksTheActionAtConfirmation() = runTest {
        val success = runRow("success")
        val oversized = JSONArray().apply {
            repeat(AutomationApi.MAX + 1) { put(runRow("success", it.toString())) }
        }
        for (rows in listOf(null, JSONObject(), JSONArray().put(runRow("running")),
            JSONArray().put(runRow("unknown")), JSONArray().put(success).put(JSONObject()),
            JSONArray().put(success).put(runRow("running")),
            JSONArray().put(success).put(runRow("success", "two").put("scheduleId", "other")), oversized)) {
            val host = Host().apply { history = { rows } }
            assertEquals(TriggerResult.STALE, host.submit())
            assertEquals(0, host.dispatches)
        }
    }

    @Test fun runHistoryMustBeAvailableAndIdleBeforeTheButtonCanBeUsed() {
        val active = AutomationStatus.ACTIVE
        val finished = AutomationRun("one", RunStatus.SUCCESS, 1L, 2L)
        assertFalse(canTriggerAutomation(active, null))
        assertFalse(canTriggerAutomation(active, listOf(finished.copy(status = RunStatus.RUNNING))))
        assertFalse(canTriggerAutomation(active, listOf(finished.copy(status = RunStatus.UNKNOWN))))
        assertFalse(canTriggerAutomation(AutomationStatus.UNKNOWN, emptyList()))
        assertTrue(canTriggerAutomation(active, listOf(finished)))
        assertTrue(canTriggerAutomation(active, emptyList()))
    }

    @Test fun historyFailureOrRevocationStopsBeforeDispatch() = runTest {
        val host = Host()
        host.history = { throw IOException() }
        assertEquals(TriggerResult.STALE, host.submit())
        host.history = { host.current = false; JSONArray() }
        assertEquals(TriggerResult.STALE, host.submit())
        assertEquals(2, host.checks)
        assertEquals(0, host.dispatches)
    }

    @Test fun lostTransportDuringDispatchIsUnconfirmedAndNotRetried() = runTest {
        val host = Host()
        host.response = { throw IOException() }
        assertEquals(TriggerResult.UNCONFIRMED, host.submit())
        assertEquals(1, host.dispatches)
    }

    @Test fun concurrentTapCannotQueueAnotherDispatchOrBlockAnotherHost() = runTest {
        val host = Host()
        val response = CompletableDeferred<Unit>()
        host.response = { response.await() }
        val first = async(start = CoroutineStart.UNDISPATCHED) { host.submit() }
        try {
            assertEquals(1, host.dispatches)
            assertEquals(TriggerResult.STALE, host.submit())
            assertEquals(1, host.lists)
            assertEquals(1, host.dispatches)
            assertEquals(TriggerResult.SUBMITTED, Host().submit())
        } finally {
            response.complete(Unit)
        }
        assertEquals(TriggerResult.SUBMITTED, first.await())
    }
}
