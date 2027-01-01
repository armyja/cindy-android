package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.TeamState
import dev.armyja.cindylite.tasks.TeamWorker
import org.junit.Assert.*
import org.junit.Test

class TeamPanelTest : LocalizedTest() {
    @Test fun rosterHeightReservesOneRowAndBoundsLargeTeams() {
        fun height(count: Int) = teamRosterHeightDp(count, 1f, true)
        assertEquals(height(1), height(0), 0f)
        assertEquals(56f, height(2) - height(1), 0f)
        assertEquals(height(6), height(100), 0f)
        assertTrue(teamRosterHeightDp(2, 1.4f, true) > height(2))
        assertTrue(teamRosterHeightDp(2, 1f, false) < height(2))
    }

    private fun worker(
        id: String = "worker-1",
        role: String = "developer",
        label: String = "developer",
        status: String = "running",
        canDispatch: Boolean = true,
        reachable: Boolean = true
    ) = TeamWorker(
        id = id, sessionId = "session-$id", role = role, label = label, status = status,
        model = "sample-model", agent = "codex", canDispatch = canDispatch, reachable = reachable
    )

    private fun state(
        enabled: Boolean = true,
        workers: List<TeamWorker> = listOf(worker()),
        canCreate: Boolean = true,
        canUpdateWorker: Boolean = false,
        canEndTeam: Boolean = true,
        softLimitReached: Boolean = false
    ) = TeamState(
        enabled = enabled, workers = workers, roles = listOf("developer", "reviewer", "tester"),
        canCreate = canCreate, canUpdateWorker = canUpdateWorker, canEndTeam = canEndTeam,
        softLimitReached = softLimitReached
    )

    @Test fun managementWritesRequireEnabledCanEndTeamAssociationAndConnection() {
        val ready = state()
        assertTrue(teamPanelWritesAllowed(ready, associated = true, connected = true))
        assertFalse(teamPanelWritesAllowed(ready, associated = false, connected = true))
        assertFalse(teamPanelWritesAllowed(ready, associated = true, connected = false))
        assertFalse(teamPanelWritesAllowed(ready.copy(enabled = false), associated = true, connected = true))
        assertFalse(teamPanelWritesAllowed(ready.copy(canEndTeam = false), associated = true, connected = true))
        assertFalse(teamPanelWritesAllowed(null, associated = true, connected = true))
        assertFalse(teamPanelCanEnd(ready.copy(canEndTeam = false), associated = true, connected = true))

        // An enabled empty team can still create a worker.
        val empty = state(workers = emptyList(), canCreate = true, softLimitReached = false)
        assertTrue(teamPanelCanCreate(empty, associated = true, connected = true))
        assertFalse(teamPanelCanCreate(empty.copy(canCreate = false), associated = true, connected = true))
        // A soft limit hint keeps creation available until the hard limit is reached.
        assertTrue(teamPanelCanCreate(empty.copy(softLimitReached = true), associated = true, connected = true))
    }

    @Test fun updateDispatchIdleAndArchiveFollowWorkerCapabilitiesAndReachability() {
        val dispatchable = worker()
        val blocked = worker(canDispatch = false)
        val offline = worker(reachable = false)
        val ready = state(canUpdateWorker = true)

        assertTrue(teamPanelCanUpdate(ready, associated = true, connected = true))
        assertFalse(teamPanelCanUpdate(ready.copy(canUpdateWorker = false), associated = true, connected = true))
        assertFalse(teamPanelCanUpdate(ready.copy(canEndTeam = false), associated = true, connected = true))

        assertTrue(teamPanelCanDispatch(ready, dispatchable, associated = true, connected = true))
        assertFalse(teamPanelCanDispatch(ready, blocked, associated = true, connected = true))
        assertFalse(teamPanelCanDispatch(ready, offline, associated = true, connected = true))
        assertFalse(teamPanelCanDispatch(ready.copy(enabled = false), dispatchable, associated = true, connected = true))

        assertTrue(teamPanelCanIdle(ready, dispatchable, associated = true, connected = true))
        assertFalse(teamPanelCanIdle(ready, worker(status = "idle"), associated = true, connected = true))
        assertFalse(teamPanelCanIdle(ready, offline, associated = true, connected = true))
        assertFalse(teamPanelCanIdle(ready, worker(canDispatch = false), associated = true, connected = true))

        // Archiving is a host-side lifecycle action; unreachable remote workers can still be archived.
        assertTrue(teamPanelCanArchive(ready, associated = true, connected = true))
        assertTrue(teamPanelCanArchive(ready.copy(workers = listOf(offline)), associated = true, connected = true))
        assertFalse(teamPanelCanArchive(ready.copy(canEndTeam = false), associated = true, connected = true))
        assertFalse(teamPanelCanArchive(ready, associated = false, connected = true))
    }

    @Test fun editDraftValidatesRoleAndLabelAndDetectsChanges() {
        val current = worker(role = "developer", label = "frontend")
        val unchanged = teamEditResult(current, " developer ", " FRONTEND ")
        assertFalse(unchanged.valid)
        assertFalse(unchanged.changed)
        assertEquals("frontend", unchanged.label)

        val changed = teamEditResult(current, " reviewer ", " API-Fix ")
        assertTrue(changed.valid)
        assertTrue(changed.changed)
        assertEquals("reviewer", changed.role)
        assertEquals("api-fix", changed.label)

        val blankLabelKeepsCurrent = teamEditResult(current, "developer", "   ")
        assertFalse(blankLabelKeepsCurrent.changed)
        assertFalse(blankLabelKeepsCurrent.valid)

        val badRole = teamEditResult(current, "", "api")
        assertFalse(badRole.valid)
        val badLabel = teamEditResult(current, "reviewer", "bad label!")
        assertFalse(badLabel.valid)
        assertTrue(teamEditResult(current, "reviewer", "").let { it.role == "reviewer" && it.label == "frontend" })
    }
}
