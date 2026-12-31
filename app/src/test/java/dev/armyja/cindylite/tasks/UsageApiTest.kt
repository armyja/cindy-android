package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class UsageApiTest : LocalizedTest() {
    private val a = Computer("a", "A", "linux", true, true, false)
    private val b = a.copy(id = "b", name = "B")

    private fun plan(id: String, percent: Int = 40) = JSONObject()
        .put("id", id).put("kind", "subscription").put("name", "Plan").put("logo", "claude")
        .put("value", percent.toString()).put("unit", "%").put("fill", percent / 100.0)

    private fun wallet(id: String, value: String) = JSONObject()
        .put("id", id).put("kind", "balance").put("name", "余额").put("value", value)

    private fun snapshot(vararg rows: JSONObject, at: Long = 100) = JSONObject()
        .put("version", 1).put("generatedAtMs", 150L).put("updatedAtMs", at)
        .put("sources", JSONArray(rows.toList()))
        .put("usage", JSONObject().put("days", JSONArray()).put("daily", JSONArray()))

    private suspend fun load(pc: Computer, data: JSONObject): UsageSnapshot {
        val api = UsageApi { channel, args ->
            assertEquals("device-link:usage-widget:snapshot:v1", channel)
            assertEquals(0, args.length())
            JSONObject().put("ok", true).put("snapshot", data)
        }
        return api.load(pc)
    }

    @Test fun remainingFractionsDeadlinesAndCreditsAreNotInterchanged() = runTest {
        val data = snapshot(
            plan("one", 19).put("shortFill", 0.65).put("weekFill", 0.19)
                .put("resetsAtMs", 240000L).put("when", "4 分钟").put("level", "warn"),
            plan("two", 0).put("reserve", true).put("value", "∞").put("unit", "点数")
                .put("shortFill", 0.8).put("weekFill", 0).put("accountCount", 5),
            plan("three").put("shortFill", 0.2).put("stale", true).put("when", "2 小时前")
        )
        val report = UsageApi.aggregate(listOf(load(a, data)))
        assertEquals(1, report.snapshotCount)
        assertTrue(report.balances.isEmpty())
        val (first, credits, stale) = report.plans
        assertEquals("19%", first.value)
        assertEquals(0.19f, first.fill)
        assertEquals(0.65f, first.shortFill)
        assertEquals(0.19f, first.weekFill)
        assertEquals(240000L, first.resetsAtMs)
        assertEquals("warn", first.level)
        assertTrue(credits.reserve)
        assertEquals(5, credits.accountCount)
        assertEquals("∞ 点数", credits.value)
        assertNull(credits.shortFill)
        assertNull(credits.weekFill)
        assertNull(stale.shortFill)
        assertTrue(stale.stale)
        assertEquals("2 小时前", stale.resetLabel)
    }

    @Test fun distinctLocalPlansSurviveCoveredMirrorsDisappearAndLiveCopiesWin() = runTest {
        val first = load(a, snapshot(
            plan("base", 11), plan("remote:b:base", 12), plan("remote:b:extra", 13),
            plan("remote:c:one:two", 14), plan("share:team", 15), at = 100))
        val second = load(b, snapshot(
            plan("base", 21), plan("remote:c:one:two", 22).put("stale", true),
            plan("share:team", 23), at = 200))
        val missing = UsageApi { _, _ -> throw LinkError("CHANNEL_NOT_ALLOWED") }.load(a.copy(id = "c"))
        val report = UsageApi.aggregate(listOf(first, second, missing))
        assertEquals(2, report.snapshotCount)
        assertEquals(200L, report.updatedAtMs)
        assertEquals(listOf("11%", "13%", "14%", "21%", "23%"), report.plans.map { it.value })
        assertEquals(listOf(a, a, a, b, b), report.plans.map { it.computer })
        assertTrue(report.failures.single().error!!.contains("更新"))
    }

    @Test fun accountWalletIsUniqueButDeviceAndCurrencySpecificBalancesRemainSeparate() = runTest {
        val provider = JSONObject().put("providerId", "vendor").put("name", "Vendor")
            .put("currency", "USD").put("totalBalance", "0").put("fetchedAtMs", 130)
        val currencies = JSONArray().put(provider)
            .put(JSONObject(provider.toString()).put("currency", "CNY").put("totalBalance", "12.80"))
        val first = load(a, snapshot(wallet("cindy", "¥0.00"), wallet("other", "¥3"))
            .put("providerBalances", currencies))
        val second = load(b, snapshot(wallet("cindy", "¥9").put("stale", true), wallet("other", "¥4"), at = 200)
            .put("providerBalances", JSONArray().put(provider)))
        val report = UsageApi.aggregate(listOf(first, second))
        assertEquals(listOf("¥0.00", "¥3", "USD 0", "CNY 12.80", "¥4", "USD 0"), report.balances.map { it.value })
        assertEquals(130L, report.balances.last().updatedAtMs)
        assertEquals(b, report.balances.last().computer)
    }

    @Test fun defaultRouteIsOnlyAFallbackAndDoesNotAddToIndividualAccounts() = runTest {
        fun scope(id: String, n: Int) = JSONObject().put("id", id).put("sources", JSONArray().put(plan(id, n)))
        val routing = JSONObject().put("defaultScope", "main")
            .put("scopes", JSONArray().put(scope("aux", 13)).put(scope("main", 55)))
        assertEquals("55%", load(a, snapshot().put("routing", routing)).sources.single().value)
        assertEquals("40%", load(a, snapshot(plan("native")).put("routing", routing)).sources.single().value)
    }

    @Test fun unsafeFieldsDoNotSurviveProjectionOrErrorHandling() = runTest {
        val secret = "placeholder@example.invalid"
        val row = plan(secret).put("name", secret).put("when", "https://example.invalid")
            .put("unit", "Bearer private").put("level", secret).put("apiKey", secret)
        val data = snapshot(row, plan("bad").put("value", "sk-dummy-secret"))
            .put("providerBalances", JSONArray().put(JSONObject().put("currency", "USD").put("totalBalance", secret)))
        val result = load(a, data)
        val only = result.sources.single()
        assertEquals("Claude", only.name)
        assertEquals("40", only.value)
        assertEquals("normal", only.level)
        assertNull(only.resetLabel)
        assertFalse(only.ownerKey!!.contains(secret))
        assertFalse(result.toString().contains(secret))
        assertFalse(only.toString().contains(secret))
        for (failure in listOf(IOException(secret), LinkError("UNKNOWN", secret))) {
            val error = UsageApi { _, _ -> throw failure }.load(a).error
            assertNotNull(error)
            assertFalse(error!!.contains(secret))
        }
    }

    @Test fun emptyAndUnavailableAreDifferentAndOfflineNeverInvokesRpc() = runTest {
        val empty = load(a, snapshot().put("updatedAtMs", JSONObject.NULL))
        assertTrue(empty.sources.isEmpty())
        assertNull(empty.error)
        assertEquals(150L, empty.updatedAtMs)
        assertNotNull(load(a, snapshot().put("version", 2)).error)
        assertNotNull(load(a, snapshot().put("usage", JSONObject())).error)
        assertNotNull(UsageApi { _, _ -> JSONObject().put("ok", false) }.load(a).error)
        val offline = UsageApi { _, _ -> throw AssertionError() }.load(a.copy(online = false))
        assertNotNull(offline.error)
    }

    @Test fun authenticationRevocationAndCancellationAreNeverPartialSuccesses() = runTest {
        for (failure in listOf(LoginRequired(), LinkError("ACCESS_REVOKED"), LinkError("DEVICE_REVOKED"),
            LinkError("REMOTE_DISABLED"), CancellationException("cancelled"))) {
            val thrown = runCatching { UsageApi { _, _ -> throw failure }.load(a) }.exceptionOrNull()
            assertEquals(failure.javaClass, thrown?.javaClass)
            if (failure is LinkError) assertEquals(failure.code, (thrown as LinkError).code)
        }
    }
}
