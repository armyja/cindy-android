package dev.armyja.cindylite.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UnifiedModelPickerTest : LocalizedTest() {
    private val base = ModelOption("m", "Model", listOf("low", "high"), "low", providerId = "a",
        providerName = "A", agent = "codex", current = true)
    private val alternate = base.copy(agent = "claude-code", current = false)
    private val other = base.copy(providerId = "b", providerName = "B", current = false)
    private val options = listOf(base, alternate, other)
    private val preset = SavedModel("123", requireNotNull(other.favoriteConfig("high")))

    @Test fun scrollBelongsToTheListAndOnlyUnusedVerticalMotionIsBlocked() = runBlocking {
        val boundary = ModelPickerScrollBoundary
        for (source in listOf(NestedScrollSource.UserInput, NestedScrollSource.SideEffect)) {
            val drag = Offset(14f, 92f)
            assertEquals(Offset.Zero, boundary.onPreScroll(drag, source))
            assertEquals(Offset.Zero, boundary.onPostScroll(drag, Offset.Zero, source))
            assertEquals(Offset(0f, 32f), boundary.onPostScroll(Offset(0f, 60f), Offset(14f, 32f), source))
            assertEquals(Offset(0f, -92f), boundary.onPostScroll(Offset.Zero, -drag, source))
            assertEquals(Offset.Zero, boundary.onPostScroll(Offset.Zero, Offset(14f, 0f), source))
        }
        val fling = Velocity(350f, 2700f)
        assertEquals(Velocity.Zero, boundary.onPreFling(fling))
        assertEquals(Velocity(0f, 2700f), boundary.onPostFling(Velocity.Zero, fling))
        assertEquals(Velocity.Zero, boundary.onPostFling(fling, Velocity.Zero))
    }

    @Test fun favoritesAreFirstAndKeepProviderHarnessAndEffort() {
        val rows = pickerLines(options, listOf(preset), base, "low", "low")
        assertSame(other, rows.first().option)
        assertEquals("high", rows.first().effort)
        assertEquals(2, rows.size)
        assertSame(base, rows.single { it.selected }.option)
        assertEquals(listOf(base, alternate), options.harnessesFor(base))
        assertEquals("cc", alternate.favoriteConfig("low")?.agent)
        assertEquals(1, pickerLines(options, listOf(preset), other, "high", "low").count { it.selected })
        val custom = pickerLines(options, listOf(preset), other, "low", "low")
        assertEquals(3, custom.size)
        assertNull(custom.single { it.selected }.favorite)
        assertEquals(custom.size, custom.distinctBy { it.key }.size)
    }

    @Test fun presetsWithDifferentEffortsNeverBothClaimToBeCurrentOrPending() {
        val pending = base.copy(pending = true, pendingEffort = "high")
        val saved = SavedModel("high", requireNotNull(pending.favoriteConfig("high")))
        val rows = pickerLines(listOf(pending), listOf(saved), pending, "low", "low")
        assertEquals(2, rows.size)
        assertSame(saved, rows.single { it.isPending }.favorite)
        assertNull(rows.single { it.isCurrent("low") }.favorite)
    }

    @Test fun staleEffortsAndUnavailableHarnessesDoNotCreatePhantomOptions() {
        val blocked = base.copy(unavailable = "offline")
        val variants = listOf(blocked, alternate)
        assertSame(alternate, pickerLines(variants, emptyList(), null, "", null).single().option)
        assertEquals(listOf(alternate), variants.harnessesFor(blocked))
        val stale = preset.copy(config = preset.config.copy(effort = "xhigh"))
        assertTrue(pickerLines(options, listOf(stale), null, "", null).none { it.favorite != null })
        assertTrue(pickerLines(listOf(base), listOf(preset), base, "low", null).none { it.favorite != null })
        assertEquals(listOf(base), listOf(base, alternate.copy(unavailable = "offline")).harnessesFor(base))
        assertNull(base.copy(unavailable = "off").favoriteConfig("high"))
        assertNull(base.copy(agent = "acp").favoriteConfig("high"))
        assertNull(base.favoriteConfig("medium"))
        val plugin = base.copy(agent = "acp", providerId = "acp-plugin:sample:one")
        assertEquals("cc", plugin.favoriteConfig("high")?.agent)
    }

    @Test fun buddyLabelUsesTheCurrentRouteAndRespectsFollowingTheDefault() {
        val route = BuddyModelRoute("codex", "buddy-model", "a", "high")
        assertEquals("buddy-model · " + effortName("high"), buddyModelLabel(route, false))
        assertEquals("Buddy · " + effortName("high"), buddyModelLabel(route, false, "Buddy"))
        assertFalse(buddyModelLabel(route, true).contains("buddy-model"))
    }

    @Test fun workerModelKeepsExecutorAndCanChooseNonDefaultEffort() {
        val model = TeamModel("codex", "a", "A", "m", "Model", "pc", "low", base.efforts)
        val choices = listOf(model)
        val rows = choices.options(model)
        assertTrue(rows.single().current)
        assertEquals(model.copy(effort = "high"), choices.resolveWorkerModel(rows.single(), "high"))
        assertNull(choices.resolveWorkerModel(rows.single(), "max"))
        assertNull(choices.resolveWorkerModel(other, "low"))
        assertFalse(choices.options(model.copy(deviceId = "other")).single().current)
    }

    @Test fun favoriteMutationsAreExactAndRequireReceipt() = runBlocking {
        val requests = mutableListOf<String>()
        var stored = JSONArray()
        val rpc = TaskRpc { channel, args ->
            requests.add(channel)
            when (channel) {
                "maker:model-favorites:get" -> assertEquals(0, args.length())
                "maker:model-favorites:apply" -> {
                    val request = args.getJSONObject(0)
                    when (request.getString("kind")) {
                        "add" -> {
                            val item = request.getJSONObject("item")
                            assertFalse(item.has("uid"))
                            assertEquals("b", item.getString("providerId"))
                            assertEquals("m", item.getString("modelId"))
                            assertEquals("high", item.getString("effort"))
                            stored = JSONArray().put(item.put("uid", "123"))
                        }
                        "remove" -> {
                            val item = request.getJSONObject("expected")
                            assertEquals("123", item.getString("uid"))
                            assertEquals("codex", item.getString("agent"))
                            assertEquals("high", item.getString("effort"))
                            stored = JSONArray()
                        }
                        else -> fail()
                    }
                }
                else -> fail()
            }
            stored
        }
        assertTrue(rpc.modelFavorites(null).isEmpty())
        assertEquals(preset, rpc.modelFavorites(FavoriteChange(preset.config)).single())
        assertTrue(rpc.modelFavorites(FavoriteChange(preset.config, preset)).isEmpty())
        assertTrue(runCatching {
            rpc.modelFavorites(FavoriteChange(preset.config.copy(agent = "pi"), preset))
        }.isFailure)
        assertEquals(3, requests.size)
        var attempts = 0
        val lost = TaskRpc { _, _ -> attempts++; JSONArray() }
        assertTrue(runCatching { lost.modelFavorites(FavoriteChange(preset.config)) }.isFailure)
        assertEquals(1, attempts)
    }

    @Test fun invalidSnapshotsNeverOverwriteOrConfusePaidPresets() = runBlocking {
        val row = JSONObject("""{"uid":"a","providerId":"a","modelId":"m","agent":"codex","fast":true}""")
        val rpc = TaskRpc { _, _ -> JSONArray().put(row) }
        assertTrue(rpc.modelFavorites(null).isEmpty())
        val duplicate = TaskRpc { _, _ -> JSONArray().put(row).put(row) }
        assertTrue(runCatching { duplicate.modelFavorites(null) }.isFailure)
    }
}
