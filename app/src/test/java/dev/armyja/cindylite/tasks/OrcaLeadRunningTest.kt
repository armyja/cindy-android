package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OrcaLeadRunningTest : LocalizedTest() {
    private fun row(
        id: String,
        role: String? = null,
        status: String = "active",
        device: String? = null,
        leadSessionId: String? = null,
        remoteLead: JSONObject? = null,
        startedAt: Long? = null,
        endedAt: Long? = null,
        clearedAt: Long? = null,
        isTurnRunning: Boolean? = null,
        canonical: String? = null,
        extra: JSONObject.() -> Unit = {}
    ) = JSONObject().put("id", id).put("status", status).apply {
        role?.let { put("orcaRole", it) }
        device?.let { put("deviceLinkDeviceId", it) }
        leadSessionId?.let { put("orcaLeadSessionId", it) }
        remoteLead?.let { put("orcaRemoteLead", it) }
        startedAt?.let { put("activeTurnStartedAt", it) }
        endedAt?.let { put("lastTurnEndedAt", it) }
        clearedAt?.let { put("clearedAt", it) }
        isTurnRunning?.let { put("isTurnRunning", it) }
        canonical?.let { put("canonicalDeviceId", it) }
        extra()
    }

    private fun remoteLead(leadDevice: String, leadSession: String, releasedAt: Any? = null) =
        JSONObject().put("leadDeviceId", leadDevice).put("leadSessionId", leadSession).apply {
            if (releasedAt != null) put("releasedAt", releasedAt)
        }

    private fun rows(vararg values: JSONObject) = values.toList()

    private fun api(page: List<JSONObject>, deviceId: String? = "mac"): TaskApi {
        val array = JSONArray().apply { page.forEach { put(it) } }
        return TaskApi(TaskRpc { channel, args ->
            when (channel) {
                "local-db:sessions:list" -> {
                    assertEquals("active", args.getString(1))
                    JSONObject().put("sessions", array)
                }
                "device-link:subscribe" -> {
                    val caps = args.getJSONObject(0).getJSONArray("capabilities")
                    assertTrue((0 until caps.length()).any { caps.getString(it) == "orca-worker-activity-v1" })
                    JSONObject().put("ok", true)
                }
                else -> error("Unexpected channel $channel")
            }
        }, deviceId)
    }

    @Test fun snapshotMarksOnlyIdleLeadsWithRunningWorkersAndKeepsWorkerRowsFiltered() = runBlocking {
        val list = rows(
            row("lead", role = "lead", device = "mac", endedAt = 100, startedAt = 50),
            row("worker", role = "worker", device = "mac", leadSessionId = "lead", startedAt = 200),
            row("ordinary", device = "mac", startedAt = 300),
            row("other-lead", role = "lead", device = "mac")
        )
        val taskApi = api(list)
        taskApi.subscribe()
        val tasks = taskApi.list()
        assertEquals(listOf("lead", "ordinary", "other-lead"), tasks.map { it.id })
        val lead = tasks.single { it.id == "lead" }
        assertTrue(lead.workerRunning)
        assertFalse(lead.running)
        assertNull(lead.startedAt)
        assertFalse(tasks.single { it.id == "ordinary" }.workerRunning)
        assertFalse(tasks.single { it.id == "other-lead" }.workerRunning)
        // Converted worker rows never re-enter the visible task list.
        assertTrue(tasks.none { it.id == "worker" })
    }

    @Test fun lastWorkerStopArchivedEntriesAndBusyLeadStayIndependent() = runBlocking {
        val lead = row("lead", role = "lead", device = "mac", endedAt = 100, startedAt = 50)
        val busyLead = row("busy", role = "lead", device = "mac", startedAt = 500, endedAt = 100)
        val activeWorker = row("w1", role = "worker", device = "mac", leadSessionId = "lead", startedAt = 200)
        val secondWorker = row("w2", role = "worker", device = "mac", leadSessionId = "lead", startedAt = 250)
        val stoppedWorker = row("w3", role = "worker", device = "mac", leadSessionId = "lead",
            startedAt = 200, endedAt = 300)
        val archivedWorker = row("aw", role = "worker", status = "archived", device = "mac",
            leadSessionId = "lead", startedAt = 200)
        val archivedLead = row("old", role = "lead", status = "archived", device = "mac")
        val rows = rows(lead, busyLead, activeWorker, secondWorker, stoppedWorker, archivedWorker, archivedLead)
        val tasks = api(rows).list()
        assertTrue(tasks.single { it.id == "lead" }.workerRunning)
        val busyOnly = tasks.single { it.id == "busy" }
        assertFalse(busyOnly.workerRunning)
        assertTrue(busyOnly.running)
        assertEquals(500L, busyOnly.startedAt)
        val busyWorker = row("bw", role = "worker", device = "mac", leadSessionId = "busy", startedAt = 600)
        val busyWithWorker = api(rows(busyLead, busyWorker)).list().single { it.id == "busy" }
        assertTrue(busyWithWorker.workerRunning)
        assertTrue(busyWithWorker.running)
        assertEquals(500L, busyWithWorker.startedAt)

        // One of two workers stopping still leaves the Lead active.
        val afterOne = api(rows(lead, busyLead, secondWorker)).list()
        assertTrue(afterOne.single { it.id == "lead" }.workerRunning)
        // The last stop clears it without changing the Lead's own busy fields.
        val afterStop = api(rows(lead, busyLead, stoppedWorker, archivedWorker, archivedLead)).list()
        val idleLead = afterStop.single { it.id == "lead" }
        assertFalse(idleLead.workerRunning)
        assertFalse(idleLead.running)
        assertNull(idleLead.startedAt)
        val stillBusy = afterStop.single { it.id == "busy" }
        assertFalse(stillBusy.workerRunning)
        assertTrue(stillBusy.running)
        assertEquals(500L, stillBusy.startedAt)
        assertFalse(afterStop.any { it.archived || it.id.startsWith("w") })
    }

    @Test fun crossDeviceNamesAndUnreleasedRemoteBindingsStayIsolated() = runBlocking {
        val lead = row("lead", role = "lead", device = "mac", endedAt = 100, startedAt = 50)
        val sameIdWorkerOnWin = row("worker", role = "worker", device = "win",
            leadSessionId = "lead", startedAt = 200)
        val winTask = api(rows(lead, sameIdWorkerOnWin), "mac").list().single { it.id == "lead" }
        assertFalse(winTask.workerRunning)

        val remote = row("remote", status = "active", device = "win",
            remoteLead = remoteLead("mac", "lead"), startedAt = 200)
        val withRemote = api(rows(lead, remote), "mac").list().single { it.id == "lead" }
        assertTrue(withRemote.workerRunning)

        val released = row("remote", status = "active", device = "win",
            remoteLead = remoteLead("mac", "lead", releasedAt = 1), startedAt = 200)
        assertFalse(api(rows(lead, released), "mac").list().single { it.id == "lead" }.workerRunning)

        val otherLeadDevice = row("remote-other", status = "active", device = "win",
            remoteLead = remoteLead("linux", "lead"), startedAt = 200)
        assertFalse(api(rows(lead, otherLeadDevice), "mac").list().single { it.id == "lead" }.workerRunning)

        val canonicalLead = row("lead", role = "lead", device = "mac", canonical = "canonical", endedAt = 100)
        // A worker bound via the Lead's canonical device also matches when devices differ.
        val canonicalRows = rows(
            canonicalLead,
            row("worker", role = "worker", device = "canonical", leadSessionId = "lead", startedAt = 200)
        )
        assertTrue(api(canonicalRows, "mac").list().single { it.id == "lead" }.workerRunning)
    }

    @Test fun explicitTurnFlagOverridesStaleSnapshotStartTime() = runBlocking {
        val lead = row("lead", role = "lead", device = "mac", endedAt = 100)
        val stale = row("worker", role = "worker", device = "mac", leadSessionId = "lead",
            startedAt = 999_999, isTurnRunning = false)
        assertFalse(api(rows(lead, stale)).list().single { it.id == "lead" }.workerRunning)
        val current = row("worker", role = "worker", device = "mac", leadSessionId = "lead",
            startedAt = null, isTurnRunning = true)
        assertTrue(api(rows(lead, current)).list().single { it.id == "lead" }.workerRunning)
    }

    @Test fun archivedPageNeverLightsLeadWorkerState() = runBlocking {
        val archivedLead = row("lead", role = "lead", status = "archived", device = "mac")
        val archivedWorker = row("worker", role = "worker", status = "archived", device = "mac",
            leadSessionId = "lead", startedAt = 200)
        val api = TaskApi(TaskRpc { channel, _ ->
            assertEquals("local-db:sessions:list", channel)
            JSONObject().put("sessions", JSONArray().put(archivedLead).put(archivedWorker))
        }, "mac")
        val tasks = api.archived()
        val lead = tasks.single { it.id == "lead" }
        assertTrue(lead.archived)
        assertFalse(lead.workerRunning)
        assertEquals(emptySet<OrcaLeadKey>(), indexOrcaWorkers(rows(archivedLead, archivedWorker), "mac").activeLeadKeys())
    }

    @Test fun activityPushesStartAndStopAndNeverCrossDeviceState() {
        val macLead = JSONObject().put("id", "lead").put("status", "active").put("orcaRole", "lead")
            .put("deviceLinkDeviceId", "mac")
        val winLead = JSONObject().put("id", "lead").put("status", "active").put("orcaRole", "lead")
            .put("deviceLinkDeviceId", "win")
        val macWorker = JSONObject().put("id", "worker").put("status", "active").put("orcaRole", "worker")
            .put("deviceLinkDeviceId", "mac").put("orcaLeadSessionId", "lead")
            .put("activeTurnStartedAt", 1)
        val winWorker = JSONObject().put("id", "worker").put("status", "active").put("orcaRole", "worker")
            .put("deviceLinkDeviceId", "win").put("orcaLeadSessionId", "lead")
            .put("activeTurnStartedAt", 1)
        val store = OrcaWorkerActivityStore()
        store.updateSnapshot("mac", indexOrcaWorkers(rows(macLead, macWorker), "mac"), 0, 10)
        store.updateSnapshot("win", indexOrcaWorkers(rows(winLead, winWorker), "win"), 0, 10)
        val macTask = Task("lead", "Lead", null, "codex", "model", 1, false, "", orcaRole = "lead")
        val winTask = macTask.copy(title = "Win Lead")
        assertTrue(store.applyTasks("mac", listOf(macTask)).single().workerRunning)
        assertTrue(store.applyTasks("win", listOf(winTask)).single().workerRunning)

        assertTrue(store.applyActivity("mac", OrcaWorkerActivityEvent("worker", false), 20))
        assertFalse(store.applyTasks("mac", listOf(macTask)).single().workerRunning)
        // Same session ID on another computer is untouched.
        assertTrue(store.applyTasks("win", listOf(winTask)).single().workerRunning)
        assertTrue(store.activeLeadKeys().contains(OrcaLeadKey("win", "lead")))
        assertTrue(store.applyActivity("win", OrcaWorkerActivityEvent("worker", false), 21))
        assertTrue(store.applyTasks("win", listOf(winTask)).single().workerRunning.not())
        assertTrue(store.applyActivity("mac", OrcaWorkerActivityEvent("worker", true), 22))
        assertTrue(store.applyTasks("mac", listOf(macTask)).single().workerRunning)
        assertFalse(store.applyTasks("win", listOf(winTask)).single().workerRunning)
        store.clearDevice("win")
        assertTrue(store.applyTasks("mac", listOf(macTask)).single().workerRunning)
        store.clear()
        assertTrue(store.activeLeadKeys().isEmpty())
        assertFalse(store.applyTasks("mac", listOf(macTask)).single().workerRunning)
    }

    @Test fun snapshotRefreshClearsRemovedOrReleasedWorkersButKeepsNewerPush() {
        val lead = JSONObject().put("id", "lead").put("status", "active").put("orcaRole", "lead")
            .put("deviceLinkDeviceId", "mac")
        val worker = JSONObject().put("id", "worker").put("status", "active").put("orcaRole", "worker")
            .put("deviceLinkDeviceId", "mac").put("orcaLeadSessionId", "lead")
            .put("activeTurnStartedAt", 1)
        val stopped = JSONObject().put("id", "worker").put("status", "active").put("orcaRole", "worker")
            .put("deviceLinkDeviceId", "mac").put("orcaLeadSessionId", "lead")
            .put("activeTurnStartedAt", 1).put("lastTurnEndedAt", 2)
        val store = OrcaWorkerActivityStore()
        val task = Task("lead", "Lead", null, "codex", "model", 1, false, "", orcaRole = "lead")
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, worker), "mac"), 0, 10)
        assertTrue(store.applyTasks("mac", listOf(task)).single().workerRunning)

        // The host snapshot newly says stopped, and no newer push exists.
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, stopped), "mac"), 30, 40)
        assertFalse(store.applyTasks("mac", listOf(task)).single().workerRunning)

        // A push that arrived after the snapshot read began wins over the older snapshot.
        assertTrue(store.applyActivity("mac", OrcaWorkerActivityEvent("worker", true), 55))
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, stopped), "mac"), 50, 60)
        assertTrue(store.applyTasks("mac", listOf(task)).single().workerRunning)

        // A fresh release removes the binding completely and clears the display.
        val released = JSONObject(worker.toString()).put("orcaRemoteLead",
            remoteLead("mac", "lead", releasedAt = 7))
        released.remove("orcaLeadSessionId")
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, released), "mac"), 70, 80)
        assertFalse(store.applyTasks("mac", listOf(task)).single().workerRunning)
        store.clear()
        assertTrue(store.activeLeadKeys().isEmpty())
    }

    @Test fun activityPayloadParserUsesOnlyExplicitSessionPhases() {
        assertEquals(OrcaWorkerActivityEvent("w", true), parseOrcaWorkerActivity(
            JSONObject().put("sessionId", "w").put("phase", "running")))
        assertEquals(OrcaWorkerActivityEvent("w", false), parseOrcaWorkerActivity(
            JSONObject().put("sessionId", "w").put("phase", "completed")))
        assertEquals(OrcaWorkerActivityEvent("w", false), parseOrcaWorkerActivity(
            JSONObject().put("sessionId", "w").put("phase", "needs-interaction").put("isTurnRunning", false)))
        assertEquals(OrcaWorkerActivityEvent("w", true), parseOrcaWorkerActivity(
            JSONObject().put("sessionId", "w").put("phase", "needs-interaction")))
        assertEquals(OrcaWorkerActivityEvent("w", false), parseOrcaWorkerActivity(
            JSONObject().put("sessionId", "w").put("phase", "idle")))
        assertNull(parseOrcaWorkerActivity(JSONObject().put("phase", "running")))
        assertNull(parseOrcaWorkerActivity(JSONObject().put("sessionId", "w")))
        assertNull(parseOrcaWorkerActivity("plain"))
    }

    @Test fun aRoundTripDuringAReadKeepsTheNewestWorkerEventUntilTheNextFreshRead() {
        val lead = row("lead", role = "lead", device = "mac")
        fun snapshot(active: Boolean) = indexOrcaWorkers(rows(lead,
            row("worker", role = "worker", device = "mac", leadSessionId = "lead", isTurnRunning = active)
        ), "mac")
        for (initial in listOf(false, true)) {
            val store = OrcaWorkerActivityStore()
            store.updateSnapshot("mac", snapshot(initial), 1, 2)
            assertTrue(store.applyActivity("mac", OrcaWorkerActivityEvent("worker", !initial), 3))
            // A read starts at 4, then the worker switches back before the response.
            assertTrue(store.applyActivity("mac", OrcaWorkerActivityEvent("worker", initial), 5))
            store.updateSnapshot("mac", snapshot(!initial), 4, 6)
            assertEquals(initial, store.activeLeadKeys().isNotEmpty())
            store.updateSnapshot("mac", snapshot(!initial), 7, 8)
            assertEquals(!initial, store.activeLeadKeys().isNotEmpty())
        }
    }

    @Test fun pendingActivityBeforeFirstSnapshotIsBoundedBySnapshotStart() {
        val lead = JSONObject().put("id", "lead").put("status", "active").put("orcaRole", "lead")
            .put("deviceLinkDeviceId", "mac")
        val worker = JSONObject().put("id", "worker").put("status", "active").put("orcaRole", "worker")
            .put("deviceLinkDeviceId", "mac").put("orcaLeadSessionId", "lead")
            .put("activeTurnStartedAt", 1)
        val task = Task("lead", "Lead", null, "codex", "model", 1, false, "", orcaRole = "lead")
        val store = OrcaWorkerActivityStore()
        assertFalse(store.hasSnapshot("mac"))
        assertEquals(
            OrcaWorkerActivityResult.NEEDS_SNAPSHOT,
            store.applyActivityResult("mac", OrcaWorkerActivityEvent("worker", false), 15)
        )
        // The event arrived after this read began, so it overrides the stale running snapshot.
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, worker), "mac"), 10, 20)
        assertTrue(store.hasSnapshot("mac"))
        assertFalse(store.applyTasks("mac", listOf(task)).single().workerRunning)

        // An event older than the read began is not allowed to override the fresh snapshot.
        store.clearDevice("mac")
        store.applyActivityResult("mac", OrcaWorkerActivityEvent("worker", false), 5)
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, worker), "mac"), 10, 20)
        assertTrue(store.applyTasks("mac", listOf(task)).single().workerRunning)

        // An event older than the snapshot read is ignored even if it disagrees with the snapshot.
        val stoppedWorker = JSONObject(worker.toString()).put("lastTurnEndedAt", 2)
        store.clearDevice("mac")
        store.applyActivityResult("mac", OrcaWorkerActivityEvent("worker", true), 15)
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, stoppedWorker), "mac"), 20, 30)
        assertFalse(store.applyTasks("mac", listOf(task)).single().workerRunning)
    }

    @Test fun unindexedWorkerActivityWaitsForNextSnapshotAndOtherTasksDoNotNeedOne() {
        val lead = JSONObject().put("id", "lead").put("status", "active").put("orcaRole", "lead")
            .put("deviceLinkDeviceId", "mac")
        val oldWorker = JSONObject().put("id", "w1").put("status", "active").put("orcaRole", "worker")
            .put("deviceLinkDeviceId", "mac").put("orcaLeadSessionId", "lead")
            .put("activeTurnStartedAt", 1)
        val newWorker = JSONObject().put("id", "w2").put("status", "active").put("orcaRole", "worker")
            .put("deviceLinkDeviceId", "mac").put("orcaLeadSessionId", "lead")
        val task = Task("lead", "Lead", null, "codex", "model", 1, false, "", orcaRole = "lead")
        val store = OrcaWorkerActivityStore()
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, oldWorker), "mac"), 0, 10)
        assertTrue(store.applyTasks("mac", listOf(task)).single().workerRunning)
        // Another ordinary task's activity is not buffered or treated as a worker event.
        assertEquals(
            OrcaWorkerActivityResult.UNCHANGED,
            store.applyActivityResult("mac", OrcaWorkerActivityEvent("ordinary", false), 15)
        )
        // New worker activity before the worker is indexed arrives while this read is running.
        assertEquals(
            OrcaWorkerActivityResult.UNCHANGED,
            store.applyActivityResult("mac", OrcaWorkerActivityEvent("w2", true), 25)
        )
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, oldWorker, newWorker), "mac"), 20, 30)
        // One worker stopping still leaves the newly active worker keeping the Lead active.
        assertEquals(
            OrcaWorkerActivityResult.UNCHANGED,
            store.applyActivityResult("mac", OrcaWorkerActivityEvent("w1", false), 28)
        )
        assertTrue(store.applyTasks("mac", listOf(task)).single().workerRunning)
        // The last worker stopping clears the Lead.
        assertEquals(
            OrcaWorkerActivityResult.CHANGED,
            store.applyActivityResult("mac", OrcaWorkerActivityEvent("w2", false), 31)
        )
        assertFalse(store.applyTasks("mac", listOf(task)).single().workerRunning)
    }

    @Test fun pendingSnapshotBucketsStayPerDeviceAndBounded() {
        val lead = JSONObject().put("id", "lead").put("status", "active").put("orcaRole", "lead")
            .put("deviceLinkDeviceId", "mac")
        val worker = JSONObject().put("id", "w").put("status", "active").put("orcaRole", "worker")
            .put("deviceLinkDeviceId", "mac").put("orcaLeadSessionId", "lead")
            .put("activeTurnStartedAt", 1)
        val task = Task("lead", "Lead", null, "codex", "model", 1, false, "", orcaRole = "lead")
        val store = OrcaWorkerActivityStore()
        store.applyActivityResult("mac", OrcaWorkerActivityEvent("w", false), 5)
        store.applyActivityResult("win", OrcaWorkerActivityEvent("w", false), 5)
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, worker), "mac"), 0, 10)
        assertFalse(store.applyTasks("mac", listOf(task)).single().workerRunning)
        assertFalse(store.hasSnapshot("win"))
        // Pending map is bounded; old sessions are evicted without affecting snapshots.
        for (i in 0 until 600) {
            store.applyActivityResult("mac", OrcaWorkerActivityEvent("unknown-$i", true), 100L + i)
        }
        store.updateSnapshot("mac", indexOrcaWorkers(rows(lead, worker), "mac"), 100, 1000)
        assertTrue(store.applyTasks("mac", listOf(task)).single().workerRunning)
    }

}
