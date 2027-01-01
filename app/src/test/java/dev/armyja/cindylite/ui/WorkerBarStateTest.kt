package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerBarStateTest : LocalizedTest() {
    private fun worker(
        id: String,
        status: String,
        target: WorkerTarget,
        deviceId: String? = null,
        deviceName: String? = null,
        model: String? = "sample",
        agent: String = "codex"
    ) = WorkerMember(
        id = id, sessionId = "session-$id", role = "developer", label = id,
        status = status, agent = agent, model = model, title = null,
        deviceId = deviceId, remoteSessionId = null, deviceName = deviceName, target = target
    )

    @Test fun summaryCountsEmptyStateErrorPriorityAndBilingualLabels() {
        // Loading, empty, disconnected or degraded teams keep the collaboration entry available.
        assertTrue(workerBarVisible(emptyList(), true))
        assertFalse(workerBarVisible(emptyList(), false))
        assertEquals("协同 0 · 运行 0", workerBarLabel(workerBarSummary(emptyList())))
        val one = worker("dev", "idle", WorkerTarget.Local("session-dev"))
        assertTrue(workerBarVisible(listOf(one), true))
        assertFalse(workerBarVisible(listOf(one), false))
        assertEquals(WorkerBarSummary(0, 0, 0, 0), workerBarSummary(emptyList()))

        val workers = listOf(
            worker("run", "running", WorkerTarget.Remote("pc2", "remote-1"),
                deviceId = "pc2", deviceName = "Other PC"),
            worker("err", "error", WorkerTarget.Remote("pc3", "remote-2"),
                deviceId = "pc3", deviceName = "Build PC"),
            worker("done", "done", WorkerTarget.Local("session-done")),
            worker("idle", "idle", WorkerTarget.Local("session-idle"))
        )
        val summary = workerBarSummary(workers)
        assertEquals(4, summary.total)
        assertEquals(1, summary.running)
        assertEquals(1, summary.errors)
        assertEquals(2, summary.remote)
        val zh = workerBarLabel(summary)
        assertEquals("协同 4 · 运行 1", zh)
        assertFalse(zh.contains("出错"))
        val zhFull = workerBarDescription(summary)
        assertTrue(zhFull.contains(zh))
        assertTrue(zhFull.contains("1 个出错"))
        assertTrue(zhFull.contains("2 台跨机"))
        assertEquals("展开", dev.armyja.cindylite.tr(dev.armyja.cindylite.R.string.worker_report_expand))
        assertEquals("收起", dev.armyja.cindylite.tr(dev.armyja.cindylite.R.string.worker_report_collapse))

        val remoteOnly = workerBarDescription(workerBarSummary(listOf(workers.first())))
        assertTrue(remoteOnly.contains(workerBarLabel(workerBarSummary(listOf(workers.first())))))
        assertTrue(remoteOnly.contains("1 台跨机"))
        assertFalse(remoteOnly.contains("出错"))

        try {
            dev.armyja.cindylite.catalogue = LocalizedTest.loadLanguage("en", "values-en")
            val en = workerBarLabel(summary)
            assertEquals("Team 4 · Active 1", en)
            assertFalse(en.contains("Failed"))
            val enFull = workerBarDescription(summary)
            assertTrue(enFull.contains(en))
            assertTrue(enFull.contains("Failed 1"))
            assertTrue(enFull.contains("Remote 2"))
            assertEquals("Expand", dev.armyja.cindylite.tr(dev.armyja.cindylite.R.string.worker_report_expand))
            assertEquals("Collapse", dev.armyja.cindylite.tr(dev.armyja.cindylite.R.string.worker_report_collapse))
        } finally {
            dev.armyja.cindylite.catalogue = LocalizedTest.chinese
        }
    }

    @Test fun memberRowsDescribeActualModelAndDevice() {
        val local = worker("dev", "running", WorkerTarget.Local("session-dev"), model = "my-model")
        assertEquals("my-model", workerModelLabel(local))
        assertEquals("Desktop", workerDeviceLabel(local, "Desktop"))
        assertEquals("本机", workerDeviceLabel(local, null))

        val remote = worker("rev", "error", WorkerTarget.Remote("pc2", "remote-2"),
            deviceId = "pc2", deviceName = "Other PC", model = null, agent = "cc")
        assertEquals("Claude Code", workerModelLabel(remote))
        assertTrue(workerDeviceLabel(remote, "Desktop").contains("Other PC"))

        val unavailable = worker("bad", "idle", WorkerTarget.Unavailable(1),
            deviceId = "raw-device-id", deviceName = null, model = null, agent = "")
        // Unavailable targets are still summarized as remote; raw device IDs are never shown.
        assertEquals("其他电脑", workerDeviceLabel(unavailable, null))
        assertEquals("其他电脑", workerDeviceLabel(unavailable, "Desktop"))
    }
}
