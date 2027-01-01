package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.Task
import org.junit.Assert.*
import org.junit.Test

class SessionModelPickerTest : LocalizedTest() {
    private val task = Task(
        id = "task", title = "Task", workingDir = null, agent = "codex", model = "current",
        updatedAt = 0, running = false, preview = "", providerId = "a", effort = "medium"
    )

    private fun option(
        providerId: String = "a",
        providerName: String = "Provider A",
        agent: String = "codex",
        model: String = "current",
        label: String = "Current",
        efforts: List<String> = listOf("low", "medium", "high"),
        defaultEffort: String = "medium",
        current: Boolean = false,
        pending: Boolean = false,
        pendingEffort: String? = null,
        unavailable: String? = null
    ) = ModelOption(
        model = model, label = label, efforts = efforts, defaultEffort = defaultEffort,
        pending = pending, pendingEffort = pendingEffort,
        providerId = providerId, providerName = providerName, current = current,
        agent = agent, unavailable = unavailable
    )

    @Test fun viewportKeepsWindowFractionAndRemainsScrollableOnShortOrLargeTextScreens() {
        val portrait = modelPickerViewport(800f, 24f, 24f, 1f)
        assertEquals(448f, portrait.sheetHeightDp, 0.01f)
        assertEquals(376f, portrait.contentHeightDp, 0.01f)

        val landscape = modelPickerViewport(360f, 24f, 24f, 1f)
        assertTrue(landscape.sheetHeightDp <= 360f - 36f)
        assertTrue(landscape.sheetHeightDp > 360f * 0.56f)
        assertTrue(landscape.contentHeightDp >= modelPickerChromeHeightDp(1f) + MODEL_PICKER_MIN_SCROLL_DP)

        assertEquals(48f + 12f + 48f, modelPickerChromeHeightDp(1f), 0.01f)
        assertTrue(modelPickerChromeHeightDp(2.5f) > modelPickerChromeHeightDp(1f))
        val largeText = modelPickerViewport(360f, 24f, 24f, 2.5f)
        assertEquals(landscape.sheetHeightDp, largeText.sheetHeightDp, 0.01f)
        assertEquals(landscape.contentHeightDp, largeText.contentHeightDp, 0.01f)
        assertTrue(largeText.contentHeightDp >= modelPickerChromeHeightDp(2.5f) + MODEL_PICKER_MIN_SCROLL_DP)

        val insetHeavy = modelPickerViewport(800f, 100f, 40f, 1f)
        assertTrue(insetHeavy.sheetHeightDp <= 800f - 100f - 12f)
        assertTrue(insetHeavy.contentHeightDp >= modelPickerChromeHeightDp(1f))
        // Invalid dimensions fall back to a sane positive viewport.
        val fallback = modelPickerViewport(Float.NaN, -1f, -1f, 0f)
        assertTrue(fallback.contentHeightDp > 0f)
        assertTrue(fallback.sheetHeightDp > fallback.contentHeightDp)
    }

    @Test fun pendingWinsAsInitialChoiceAndEffortFollowsOptionRules() {
        val current = option(current = true, model = "current", label = "Current")
        val pending = option(model = "next", label = "Next", pending = true, pendingEffort = "high",
            efforts = listOf("low", "high"), defaultEffort = "low")
        val options = listOf(current, pending)
        assertEquals(pending, modelPickerInitialChoice(options))
        assertEquals("high", modelPickerInitialEffort(task.effort, pending))
        assertEquals("medium", modelPickerInitialEffort(task.effort, current))
        assertEquals("", modelPickerInitialEffort("medium", option(efforts = emptyList(), defaultEffort = "")))
        assertEquals("low", modelPickerInitialEffort("medium", option(efforts = listOf("low"), defaultEffort = "low")))

        val selected = modelPickerAfterSelect(option(model = "other", current = false, efforts = listOf("low", "high"),
            defaultEffort = "low"), "high", task.effort)
        assertEquals("high", selected.effort)
        assertEquals("low", modelPickerAfterSelect(option(efforts = listOf("low", "high")), "unused", task.effort).effort)
        assertEquals("", modelPickerAfterSelect(option(efforts = emptyList(), defaultEffort = ""), "high", task.effort).effort)
    }

    @Test fun invalidOrMissingDefaultCannotEnableAWriteByItself() {
        val current = option(current = true, efforts = listOf("low", "high"), defaultEffort = "medium")
        assertEquals("low", modelPickerInitialEffort(null, current))
        assertFalse(modelPickerCanConfirm(current, "a", current, null, null, "low", true, false))
        assertFalse(modelPickerCanConfirm(current, "a", current, null, null, "medium", true, false))
        assertTrue(modelPickerCanConfirm(current, "a", current, null, null, "high", true, false))
        val noEffort = current.copy(efforts = emptyList())
        assertEquals("", modelPickerInitialEffort("high", noEffort))
        assertFalse(modelPickerCanConfirm(noEffort, "a", current, "high", null, "high", true, false))
    }

    @Test fun providerSwitchPicksMatchingCurrentOrPendingAndResetsEffortSafely() {
        val current = option(providerId = "a", current = true)
        val pending = option(providerId = "a", model = "next", pending = true, pendingEffort = "high", label = "Next")
        val other = option(providerId = "b", model = "b1", label = "B1", efforts = listOf("low"), defaultEffort = "low")
        val options = listOf(current, pending, other)
        assertEquals(listOf("a", "b"), modelPickerProviders(options).map { it.providerId })
        val backToA = modelPickerAfterProvider(options, "a", task.effort)
        assertEquals(pending, backToA.choice)
        assertEquals("high", backToA.effort)
        val toB = modelPickerAfterProvider(options, "b", task.effort)
        assertNull(toB.choice)
        assertEquals("", toB.effort)
        val noPending = listOf(current, other)
        val toBWithCurrent = modelPickerAfterProvider(noPending, "b", task.effort)
        assertNull(toBWithCurrent.choice)
        val activeB = other.copy(current = true, pending = false)
        assertEquals(activeB, modelPickerAfterProvider(listOf(option(current = false), activeB), "b", task.effort).choice)
    }

    @Test fun confirmRequiresChangeConnectionAndAvailableSelection() {
        val current = option(current = true)
        val next = option(model = "next", label = "Next", efforts = listOf("low", "high"), defaultEffort = "low")
        assertFalse(modelPickerCanConfirm(current, "a", current, "medium", null, "medium", true, false))
        assertTrue(modelPickerCanConfirm(current, "a", current, "medium", null, "high", true, false))
        assertTrue(modelPickerCanConfirm(next, "a", current, "medium", null, "low", true, false))
        assertFalse(modelPickerCanConfirm(next, "a", current, "medium", null, "low", false, false))
        assertFalse(modelPickerCanConfirm(next, "a", current, "medium", null, "low", true, true))
        assertFalse(modelPickerCanConfirm(next, "b", current, "medium", null, "low", true, false))
        assertFalse(modelPickerCanConfirm(next.copy(unavailable = "offline"), "a", current, "medium", null, "low", true, false))
        val pendingCurrent = current.copy(pending = true, pendingEffort = "high")
        assertFalse(modelPickerCanConfirm(pendingCurrent, "a", pendingCurrent, "medium", pendingCurrent, "high", true, false))
        assertTrue(modelPickerCanConfirm(pendingCurrent, "a", pendingCurrent, "medium", pendingCurrent, "low", true, false))
    }

    @Test fun actionStatePreservesCrossEnginePluginPendingAndUnavailableLabels() {
        val current = option(current = true)
        val switch = option(agent = "pi", model = "pi", label = "Pi")
        assertEquals(ModelPickerAction.UNAVAILABLE,
            modelPickerActionState(null, "a", listOf(option(unavailable = "offline")), "codex", "a", false, false).action)
        assertEquals(ModelPickerAction.CHOOSE,
            modelPickerActionState(null, "a", listOf(current), "codex", "a", false, false).action)
        assertEquals(ModelPickerActionState(ModelPickerAction.SWITCH, "pi"),
            modelPickerActionState(switch, "a", listOf(current, switch), "codex", "a", false, false))
        val plugin = option(providerId = "acp-plugin:x:y", agent = "acp", model = "acp-model", label = "Plugin")
        assertEquals(ModelPickerAction.PLUGIN,
            modelPickerActionState(plugin, plugin.providerId, listOf(plugin), "codex", "a", false, false).action)
        val pluginSameEngine = plugin.copy(providerId = "acp-plugin:other:z")
        assertEquals(ModelPickerAction.PLUGIN,
            modelPickerActionState(pluginSameEngine, pluginSameEngine.providerId, listOf(pluginSameEngine), "acp",
                "acp-plugin:x:y", false, false).action)
        assertEquals(ModelPickerAction.SUBMIT,
            modelPickerActionState(current, "a", listOf(current), "codex", "a", false, true).action)
        assertEquals(ModelPickerAction.SUBMIT,
            modelPickerActionState(current, "a", listOf(current), "codex", "a", true, false).action)
        assertEquals(ModelPickerAction.APPLY,
            modelPickerActionState(current, "a", listOf(current), "codex", "a", false, false).action)
    }

    @Test fun duplicateNamesGetCompactSourceOrEngineAndUniqueNamesStayClean() {
        val aCodex = option(providerId = "a", providerName = "One", agent = "codex", model = "m1", label = "Shared")
        val aPi = option(providerId = "a", providerName = "One", agent = "pi", model = "m2", label = "Shared")
        val bCodex = option(providerId = "b", providerName = "Two", agent = "codex", model = "m3", label = "Shared")
        val unique = option(providerId = "a", providerName = "One", agent = "codex", model = "m4", label = "Unique")
        val labels = modelPickerSourceLabels(listOf(aCodex, aPi, bCodex, unique))
        assertEquals(3, labels.size)
        assertTrue(labels.getValue(modelPickerOptionKey(aCodex)).contains("One"))
        assertTrue(labels.getValue(modelPickerOptionKey(aCodex)).contains("Codex"))
        assertTrue(labels.getValue(modelPickerOptionKey(aPi)).contains("Pi"))
        assertTrue(labels.getValue(modelPickerOptionKey(bCodex)).contains("Two"))
        assertFalse(unique.label in labels.values)
        assertNull(labels[modelPickerOptionKey(unique)])
        // Same provider, different engines: engine disambiguates without repeating the provider name twice.
        val sameProvider = modelPickerSourceLabels(listOf(
            aCodex.copy(label = "Dup", model = "x"), aPi.copy(label = "Dup", model = "y")))
        assertFalse(sameProvider.getValue(modelPickerOptionKey(aCodex.copy(label = "Dup", model = "x"))).contains("One"))
        assertTrue(sameProvider.values.any { it.contains("Codex") })
        assertTrue(sameProvider.values.any { it.contains("Pi") })
    }
}
