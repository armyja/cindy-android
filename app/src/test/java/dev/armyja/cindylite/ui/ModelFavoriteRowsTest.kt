package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelFavoriteRowsTest : LocalizedTest() {
    private fun source(providerId: String, meta: JSONObject = JSONObject()): FavoriteSource? =
        catalogFavoriteSource(providerId, meta)

    private fun baseOption(
        providerId: String = "openai",
        providerName: String = "OpenAI",
        model: String = "gpt-5",
        agent: String = "codex",
        current: Boolean = false,
        pending: Boolean = false,
        pendingEffort: String? = null,
        favoriteSource: FavoriteSource? = null,
        favoriteFast: FavoriteFast? = null
    ) = ModelOption(
        model = model, label = "GPT-5", efforts = listOf("low", "high"), defaultEffort = "low",
        pending = pending, pendingEffort = pendingEffort, providerId = providerId,
        providerName = providerName, current = current, agent = agent,
        favoriteSource = favoriteSource, favoriteFast = favoriteFast
    )

    @Test fun buddyAndTeamConversionsPreserveFavoriteSourceAndFast() {
        val devSrc = source("openai", JSONObject().put("deviceId", "dev-1"))
        val invalidSrc = source("provider-share-favorite:broken")
        val buddyChoice = BuddyModelChoice(
            harness = "codex", agent = "codex", model = "gpt-5", label = "GPT-5",
            providerId = "openai", providerName = "OpenAI", efforts = listOf("low", "high"),
            defaultEffort = "low", plugin = false, providerIcon = providerIconInfo("openai", "OpenAI"),
            favoriteSource = devSrc, favoriteFast = FavoriteFast.FAST
        )
        val buddyProfile = BuddyModelProfile(
            target = BuddyModelTarget("dev-1", "bot-1"),
            revision = "rev-1",
            followsDefault = false,
            modelChain = "codex:gpt-5",
            primary = null,
            choices = listOf(buddyChoice),
            actionId = "act-1"
        )
        val mappedBuddy = buddyProfile.options().single()
        assertEquals(devSrc, mappedBuddy.favoriteSource)
        assertEquals(FavoriteFast.FAST, mappedBuddy.favoriteFast)

        val localTeam = TeamModel("codex", "openai", "OpenAI", "gpt-5", "GPT-5", "pc", "low",
            listOf("low", "high"), favoriteSource = null, favoriteFast = null)
        val remoteTeam = localTeam.copy(favoriteSource = devSrc, favoriteFast = FavoriteFast.ULTRAFAST)
        val badTeam = localTeam.copy(favoriteSource = invalidSrc)
        val teamOptions = listOf(localTeam, remoteTeam, badTeam).options(remoteTeam)
        assertFalse(teamOptions[0].current)
        assertTrue(teamOptions[1].current)
        assertFalse(teamOptions[2].current)
        assertEquals(devSrc, teamOptions[1].favoriteSource)
        assertEquals(FavoriteFast.ULTRAFAST, teamOptions[1].favoriteFast)
        assertEquals(invalidSrc, teamOptions[2].favoriteSource)
        assertEquals(localTeam.copy(effort = "high"), listOf(localTeam, remoteTeam).resolveWorkerModel(teamOptions[0], "high"))
        assertEquals(remoteTeam.copy(effort = "low"), listOf(localTeam, remoteTeam).resolveWorkerModel(teamOptions[1], "low"))
    }

    @Test fun simultaneousFastTiersStayDistinctAndMismatchCanOnlyUnstar() {
        val stdOpt = baseOption(current = true)
        val fastOpt = baseOption(favoriteFast = FavoriteFast.FAST)
        val stdFav = SavedModel("u-std", requireNotNull(stdOpt.favoriteConfig("low")))
        val fastFav = SavedModel("u-fast", requireNotNull(fastOpt.favoriteConfig("low")))
        val ultraFav = SavedModel("u-ultra", FavoriteConfig("openai", "gpt-5", "codex", "low", FavoriteFast.ULTRAFAST))

        val rows = pickerLines(listOf(stdOpt, fastOpt), listOf(stdFav, fastFav, ultraFav), stdOpt, "low", "low")
        assertEquals(3, rows.size)
        assertEquals(3, rows.distinctBy { it.key }.size)

        val stdRow = rows.single { it.favorite?.uid == "u-std" }
        val fastRow = rows.single { it.favorite?.uid == "u-fast" }
        val ultraRow = rows.single { it.favorite?.uid == "u-ultra" }
        assertTrue(stdRow.selectable && stdRow.isCurrent("low") && stdRow.selected && !stdRow.speedMismatch)
        assertTrue(fastRow.selectable && !fastRow.isCurrent("low") && !fastRow.speedMismatch)
        assertEquals(FavoriteFast.FAST, fastRow.fast)
        assertFalse(ultraRow.selectable)
        assertTrue(ultraRow.speedMismatch)
        assertFalse(ultraRow.isCurrent("low"))
        assertFalse(ultraRow.isPending)
        assertFalse(ultraRow.selected)
        assertEquals(ultraFav.config, ultraRow.favorite?.config)

        val mismatchHint = modelPickerRowHint(ultraRow, "OpenAI", showStandardSpeed = true)
        val mismatchNotice = modelPickerRowNotice(ultraRow, unsupportedRowReason = null)
        assertNotNull(mismatchHint)
        assertTrue(mismatchHint!!.contains("极速"))
        assertEquals("速度不符，仅可取消", mismatchNotice)
        val stdHint = modelPickerRowHint(stdRow, "OpenAI", showStandardSpeed = true)
        val fastHint = modelPickerRowHint(fastRow, "OpenAI", showStandardSpeed = true)
        assertTrue(stdHint!!.contains("标准"))
        assertTrue(fastHint!!.contains("快速"))
        assertEquals(1, Regex("快速").findAll(fastHint).count())
        assertEquals(speedGroupKey(stdRow), speedGroupKey(fastRow))
        assertEquals(speedGroupKey(stdRow), speedGroupKey(ultraRow))
    }

    @Test fun mismatchedFavoriteKeepsNormalSelectableRowAndBlocksPendingClaim() {
        val normal = baseOption(current = false, pending = true, pendingEffort = "low", favoriteFast = null)
        val fastFav = SavedModel("u-paid", FavoriteConfig("openai", "gpt-5", "codex", "low", FavoriteFast.FAST))
        val rows = pickerLines(listOf(normal), listOf(fastFav), normal, "low", "low")
        assertEquals(2, rows.size)
        val starRow = rows.single { it.favorite?.uid == "u-paid" }
        val normalRow = rows.single { it.favorite == null }
        assertFalse(starRow.selectable)
        assertFalse(starRow.isPending)
        assertFalse(starRow.selected)
        assertTrue(normalRow.selectable)
        assertTrue(normalRow.isPending)
        assertTrue(normalRow.selected)
    }

    @Test fun sameProviderAndModelAcrossDifferentSourcesStaySeparateAndUnique() {
        val devA = source("openai", JSONObject().put("deviceId", "dev-a"))
        val devB = source("openai", JSONObject().put("deviceId", "dev-b"))
        val optA = baseOption(favoriteSource = devA)
        val optB = baseOption(favoriteSource = devB)
        val favA = SavedModel("u-a", requireNotNull(optA.favoriteConfig("low")))
        assertNotEquals(modelPickerOptionKey(optA), modelPickerOptionKey(optB))
        assertEquals(listOf(optA), listOf(optA, optB).harnessesFor(optA))
        assertEquals(listOf(optB), listOf(optA, optB).harnessesFor(optB))

        val rows = pickerLines(listOf(optA, optB), listOf(favA), optB, "low", "low")
        assertEquals(2, rows.size)
        assertEquals(2, rows.distinctBy { it.key }.size)
        assertSame(optA, rows.first().option)
        assertSame(optB, rows.last().option)
        assertTrue(rows.last().selected)

        // Duplicate uids or identical invalid-source options never crash LazyColumn keys.
        val dupFav = favA.copy()
        val bad1 = baseOption(favoriteSource = source("provider-share-favorite:bad"))
        val bad2 = baseOption(favoriteSource = source("provider-share-favorite:bad"))
        val safeRows = pickerLines(listOf(optA, bad1, bad2), listOf(favA, dupFav), null, "", null)
        assertEquals(safeRows.size, safeRows.distinctBy { it.key }.size)
    }

    @Test fun favoriteStarStateCoversAllUiStates() {
        assertEquals(FavoriteStarState.READ_ONLY,
            favoriteStarState(hasFavorites = true, connected = true, readOnly = true, loading = false, failed = false, supported = true))
        assertEquals(FavoriteStarState.READ_ONLY,
            favoriteStarState(hasFavorites = true, connected = false, readOnly = false, loading = false, failed = false, supported = true))
        assertEquals(FavoriteStarState.UNSUPPORTED,
            favoriteStarState(hasFavorites = false, connected = true, readOnly = false, loading = false, failed = false, supported = true))
        assertEquals(FavoriteStarState.LOADING,
            favoriteStarState(hasFavorites = true, connected = true, readOnly = false, loading = true, failed = false, supported = true))
        assertEquals(FavoriteStarState.FAILED,
            favoriteStarState(hasFavorites = true, connected = true, readOnly = false, loading = false, failed = true, supported = true))
        assertEquals(FavoriteStarState.UNSUPPORTED,
            favoriteStarState(hasFavorites = true, connected = true, readOnly = false, loading = false, failed = false, supported = false))
        assertEquals(FavoriteStarState.READY,
            favoriteStarState(hasFavorites = true, connected = true, readOnly = false, loading = false, failed = false, supported = true))
    }

    @Test fun buddyChainRouteAndSharedConverterKeepFastOnlyOnMatchedOption() {
        val devSrc = source("openai", JSONObject().put("deviceId", "dev-1"))
        val first = BuddyModelChoice(
            harness = "codex", agent = "codex", model = "gpt-5", label = "GPT-5",
            providerId = "openai", providerName = "OpenAI", efforts = listOf("low", "high"),
            defaultEffort = "low", plugin = false, providerIcon = providerIconInfo("openai", "OpenAI"),
            favoriteSource = devSrc, favoriteFast = null
        )
        val second = first.copy(model = "gpt-5-mini", label = "GPT-5 Mini", favoriteFast = null)
        val fastRoute = BuddyChainRoute(
            JSONObject("""{"harness":"codex","model":"gpt-5","providerId":"openai","effort":"low","fastMode":true}"""),
            "codex", "gpt-5", "openai", "low", true
        )
        val ultraRoute = fastRoute.copy(fastMode = "ultrafast")
        assertEquals(FavoriteFast.FAST, fastRoute.toModelRoute().fast)
        assertEquals(FavoriteFast.ULTRAFAST, ultraRoute.toModelRoute().fast)
        assertNull(fastRoute.copy(fastMode = false).toModelRoute().fast)

        val fastOptions = listOf(first, second).toBuddyModelOptions(fastRoute.toModelRoute())
        assertTrue(fastOptions[0].current)
        assertEquals(FavoriteFast.FAST, fastOptions[0].favoriteFast)
        assertEquals(devSrc, fastOptions[0].favoriteSource)
        assertFalse(fastOptions[1].current)
        assertNull(fastOptions[1].favoriteFast)

        val ultraOptions = listOf(first, second).toBuddyModelOptions(ultraRoute.toModelRoute())
        assertEquals(FavoriteFast.ULTRAFAST, ultraOptions[0].favoriteFast)
        assertNull(ultraOptions[1].favoriteFast)
    }

    @Test fun optionKeyRedactsWireIdentifiersAndKeepsSameSourceStable() {
        val share = source(
            "openai",
            JSONObject().put("shareId", "share-secret").put("memberId", "member-secret")
                .put("region", "cn")
        )
        val device = source("openai", JSONObject().put("deviceId", "device-secret"))
        val shareOpt = baseOption(favoriteSource = share)
        val shareOptAgain = baseOption(favoriteSource = share)
        val devOpt = baseOption(favoriteSource = device)
        val shareKey = modelPickerOptionKey(shareOpt)
        val favorite = SavedModel("private-uid", requireNotNull(shareOpt.favoriteConfig("low")))
        val starred = pickerLines(listOf(shareOpt), listOf(favorite), null, "", null).single()
        assertSame(favorite, starred.favorite)
        assertFalse(starred.key.contains(favorite.uid))
        assertFalse(starred.key.contains("member-secret"))
        assertEquals(shareKey, modelPickerOptionKey(shareOptAgain))
        assertNotEquals(shareKey, modelPickerOptionKey(devOpt))
        for (secret in listOf("share-secret", "member-secret", "device-secret", "provider-share-favorite:", "agent-device-favorite:")) {
            assertFalse("$secret leaked in $shareKey", shareKey.contains(secret))
            assertFalse("$secret leaked in ${modelPickerOptionKey(devOpt)}", modelPickerOptionKey(devOpt).contains(secret))
        }
        val encodedProvider = baseOption(providerId = "agent-device-favorite:[\"device-secret\",\"openai\"]")
        val encodedKey = modelPickerOptionKey(encodedProvider)
        assertFalse(encodedKey.contains("device-secret"))
        assertFalse(encodedKey.contains("agent-device-favorite:"))
    }
}
