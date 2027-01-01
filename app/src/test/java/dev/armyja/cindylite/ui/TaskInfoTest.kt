package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.UsageSource
import dev.armyja.cindylite.tr
import org.junit.Assert.*
import org.junit.Test

class TaskInfoTest : LocalizedTest() {
    private val task = Task(
        id = "demo", title = "整理项目说明", workingDir = "/workspace/cindy-lite-demo",
        agent = "codex", model = "gpt-5", updatedAt = 0L, running = false, preview = "",
        providerId = "openai", effort = "high", contextTokens = 12_345L, contextWindow = 200_000L
    )
    private val model = ModelOption(
        model = "gpt-5", label = "GPT-5", efforts = listOf("high"), defaultEffort = "high",
        providerId = "openai", providerName = "OpenAI", current = true, agent = "codex"
    )
    private val computer = Computer("pc", "Desktop", "linux", online = true, enabled = true, busy = false)
    private val plan = UsageSource(
        computer = computer, name = "Plan", value = "5h 82% · 7d 65%",
        kind = "subscription", updatedAtMs = null, resetLabel = "2h / 3d"
    )

    @Test fun matchedModelRequiresCurrentTaskRouteAndAgent() {
        assertSame(model, matchedModelForTask(task, model))
        assertEquals("GPT-5", taskInfoModelName(task, model))
        assertEquals("OpenAI", taskInfoProviderName(task, model))
        assertNull(matchedModelForTask(task, model.copy(current = false)))
        assertNull(matchedModelForTask(task, model.copy(model = "other")))
        assertNull(matchedModelForTask(task, model.copy(providerId = "other")))
        assertNull(matchedModelForTask(task, model.copy(agent = "pi")))
    }

    @Test fun missingInfoNeverInventsModelProviderEffortOrWorkingDir() {
        assertEquals("gpt-5", taskInfoModelName(task, null))
        assertEquals("openai", taskInfoProviderName(task, null))
        assertNull(taskInfoModelName(task.copy(model = ""), null))
        assertNull(taskInfoProviderName(task.copy(providerId = null), null))
        assertEquals("high", taskInfoEffort(task))
        assertNull(taskInfoEffort(task.copy(effort = null)))
        assertNull(taskInfoEffort(task.copy(effort = "   ")))
        assertNull(taskInfoWorkingDir(task.copy(workingDir = null)))
        assertNull(taskInfoWorkingDir(task.copy(workingDir = "   ")))
        assertEquals("/workspace/cindy-lite-demo", taskInfoWorkingDir(task))
        val blank = task.copy(model = "", providerId = null, effort = null, contextTokens = null, contextWindow = null, workingDir = null)
        assertNull(taskInfoModelName(blank, null))
        assertNull(taskInfoProviderName(blank, null))
        assertNull(taskInfoWorkingDir(blank))
        assertNull(validContextUsage(blank))
    }

    @Test fun contextShowsAbsoluteTokensAndCapacityWithoutPercent() {
        val pair = validContextUsage(task)
        assertNotNull(pair)
        assertEquals(12_345L, pair!!.first)
        assertEquals(200_000L, pair.second)
        val text = tr(R.string.task_info_context_tokens, pair.first, pair.second)
        assertFalse(text.contains("%"))
        assertTrue(text.startsWith("Tokens "))
        assertTrue(text.contains("12,345 / 200,000"))
        assertNull(validContextUsage(task.copy(contextTokens = -1)))
        assertNull(validContextUsage(task.copy(contextWindow = 0)))
        assertNull(validContextUsage(task.copy(contextTokens = null)))
        assertNull(validContextUsage(task.copy(contextWindow = null)))
        assertEquals(0L to 200_000L, validContextUsage(task.copy(contextTokens = 0)))
    }

    @Test fun quotaRequiresMatchedFreshSingleAccountValue() {
        assertSame(plan, matchedTaskQuota(plan))
        assertNull(matchedTaskQuota(null))
        assertNull(matchedTaskQuota(plan.copy(stale = true)))
        assertNull(matchedTaskQuota(plan.copy(reserve = true)))
        assertNull(matchedTaskQuota(plan.copy(accountCount = 2)))
        assertNull(matchedTaskQuota(plan.copy(value = "  ")))
        assertEquals("2h / 3d", usageResetSummary(plan))
        assertNull(usageResetSummary(null))
        assertNull(usageResetSummary(plan.copy(resetLabel = " ", resetsAtMs = null)))
    }

    @Test fun subpageBackReturnsToParentMenuBeforeNextBackCloses() {
        val first = taskSheetBack(TaskSheetPage.INFO)
        assertFalse(first.close)
        assertEquals(TaskSheetPage.MENU, first.page)
        val second = taskSheetBack(first.page)
        assertTrue(second.close)
        assertEquals(TaskSheetPage.MENU, second.page)
        val fromMenu = taskSheetBack(TaskSheetPage.MENU)
        assertTrue(fromMenu.close)
    }
}
