package dev.armyja.cindylite.auth

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CindyAuthTest : LocalizedTest() {
    private class MemoryVault(var refresh: String? = null) : SessionVault {
        override val deviceId = "f4edb54e-c805-459a-87d4-276978943c91"
        override fun read() = refresh
        override fun write(refreshToken: String?) { refresh = refreshToken }
    }
    private val vault = MemoryVault()
    private val id = "S".repeat(24)
    private val scan = "t".repeat(50)
    private val pair = """{"accessToken":"access","refreshToken":"next","membership":{"id":"user1","displayName":"用户"},"status":"ok"}"""
    private fun url64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun link(region: String = "global", handoff: String = id): String {
        val raw = """{"v":1,"k":"h","r":"$region","i":"$handoff","t":"$scan","n":"测试机"}"""
        return "https://cindy.app/download/?cindy_login=" + url64(raw.toByteArray())
    }

    // Every HTTP call terminates in this interceptor. The tests need no network or credentials.
    private fun fakeAuth(storage: SessionVault = vault,
                         response: (String, JSONObject, String?) -> Pair<Int, String>): CindyAuth {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https", request.url.scheme)
            assertEquals("auth.cindy.app", request.url.host)
            assertEquals("POST", request.method)
            assertNull(request.url.query)
            val body = Buffer().apply { request.body!!.writeTo(this) }
            val (status, json) = response(request.url.encodedPath, JSONObject(body.readUtf8()), request.header("Authorization"))
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request)
                .message("test").code(status).body(json.toResponseBody()).build()
        }.build()
        return CindyAuth(storage, client, "Test Android")
    }

    private fun browserCallback(redirect: HttpUrl, query: String, host: String = "127.0.0.1"): String {
        return Socket("127.0.0.1", redirect.port).use {
            it.soTimeout = 4_000
            val request = "GET ${redirect.encodedPath}?$query HTTP/1.1\r\nHost: $host:${redirect.port}\r\n\r\n"
            it.getOutputStream().write(request.toByteArray())
            it.getInputStream().bufferedReader().readText()
        }
    }

    @Test fun browserLoopbackBindsStateAndProofToTheIssuingInstall() = runBlocking {
        withTimeout(10_000) {
            val browser = CompletableDeferred<HttpUrl>()
            var challenge: String? = null
            val auth = fakeAuth { path, body, bearer ->
                assertEquals("/api/auth/token", path)
                assertNull(bearer)
                assertEquals(vault.deviceId, body.getString("deviceId"))
                assertEquals("authorization_code", body.getString("grantType"))
                assertEquals("short_code", body.getString("code"))
                val verifier = body.getString("codeVerifier")
                assertEquals(challenge, url64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
                200 to pair
            }
            val job = async { auth.loginGoogle { browser.complete(it.toHttpUrl()) } }
            val url = browser.await()
            assertEquals("https://auth.cindy.app/api/auth/social/google/authorize", url.toString().substringBefore('?'))
            assertEquals("S256", url.queryParameter("code_challenge_method"))
            assertEquals("mobile", url.queryParameter("client_type"))
            assertEquals(vault.deviceId, url.queryParameter("device_id"))
            challenge = url.queryParameter("code_challenge")
            val state = url.queryParameter("client_state")!!
            val redirect = url.queryParameter("redirect_uri")!!.toHttpUrl()
            assertEquals("127.0.0.1", redirect.host)
            assertEquals("/auth/callback", redirect.encodedPath)
            val valid = "state=$state&code=short_code"
            assertTrue(browserCallback(redirect, "state=other&code=bad").startsWith("HTTP/1.1 404"))
            assertTrue(browserCallback(redirect, valid, "wrong.invalid").startsWith("HTTP/1.1 404"))
            assertTrue(browserCallback(redirect, "$valid&state=other").startsWith("HTTP/1.1 404"))
            assertNull(vault.refresh)
            val response = browserCallback(redirect, valid)
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertFalse(response.contains("short_code"))
            assertFalse(response.contains(state))
            job.await()
            assertEquals("next", vault.refresh)
            assertEquals("access", auth.accessToken())
        }
    }

    @Test fun cancellingBrowserLoginClosesLocalPort() = runBlocking {
        withTimeout(5_000) {
            val browser = CompletableDeferred<HttpUrl>()
            val auth = fakeAuth { _, _, _ -> error("unexpected token exchange") }
            val job = async { auth.loginGoogle { browser.complete(it.toHttpUrl()) } }
            val redirect = browser.await().queryParameter("redirect_uri")!!.toHttpUrl()
            job.cancelAndJoin()
            assertThrows(java.io.IOException::class.java) { browserCallback(redirect, "state=old") }
            assertNull(vault.refresh)
        }
    }

    @Test fun qrUsesIndependentVerifierAndWaitsForDesktopApproval() = runBlocking {
        var expectedHash = ""
        var waiting = false
        val auth = fakeAuth { path, body, bearer ->
            assertNull(bearer)
            assertEquals(vault.deviceId, body.getString("deviceId"))
            when (path) {
                "/api/auth/qr-login/handoffs/$id/claim" -> {
                    assertEquals("mobile", body.getString("clientType"))
                    assertEquals("android", body.getString("platform"))
                    assertEquals(scan, body.getString("scanToken"))
                    assertFalse(body.has("pollSecret"))
                    expectedHash = body.getString("pollSecretHash")
                    200 to """{"status":"claimed","expiresAt":"${Instant.now().plusSeconds(90)}"}"""
                }
                "/api/auth/qr-login/handoffs/$id/poll" -> {
                    assertTrue(waiting)
                    val verifier = body.getString("pollSecret")
                    assertFalse(body.has("scanToken"))
                    assertEquals(43, verifier.length)
                    assertEquals(expectedHash, url64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
                    200 to """{"status":"approved","outcome":$pair}"""
                }
                else -> error("unexpected path")
            }
        }
        auth.loginQr(link()) { waiting = true }
        assertEquals("用户", auth.account)
        assertEquals("user1", auth.accountId)
        assertEquals("access", auth.accessToken())
        assertEquals("next", vault.refresh)
    }

    @Test fun rejectsWrongRegionOrUntrustedQrBeforeNetwork() {
        val qr = link()
        for (text in listOf(
            link("cn"), link(handoff = "invalid/id"), qr.replace("https:", "http:"),
            qr.replace("cindy.app", "cindy.app.invalid"), qr.replace("/download", "/other"),
            qr + "&cindy_login=duplicate", "https://cindy.app/download/"
        )) assertThrows(AuthException::class.java) { readLoginQr(text) }
    }

    @Test fun captchaTokenAcceptedOnlyFromOfficialChallenge() {
        assertEquals("abc-xyz", challengeResult("$CHALLENGE#cindy-captcha=ok.abc-xyz"))
        assertNull(challengeResult("https://other.invalid/captcha/turnstile#cindy-captcha=ok.abc-xyz"))
        assertThrows(AuthException::class.java) { challengeResult("$CHALLENGE#cindy-captcha=err.load_failed") }
        assertFalse(allowedChallengeRequest("https://challenges.cloudflare.com", true))
        assertTrue(allowedChallengeRequest("https://challenges.cloudflare.com/turnstile/v0/api.js", false))
        assertFalse(allowedChallengeRequest("file:///sdcard/data", false))
    }

    @Test fun emailLoginAndLogout() = runBlocking {
        val auth = fakeAuth { path, body, bearer ->
            when (path) {
                "/api/auth/email/request-code" -> {
                    assertEquals("demo@example.com", body.getString("email"))
                    assertEquals("test-captcha", body.getString("captchaToken"))
                    200 to """{"status":"sent"}"""
                }
                "/api/auth/email/verify-code" -> {
                    assertEquals("001122", body.getString("code"))
                    assertEquals(vault.deviceId, body.getString("deviceId"))
                    assertEquals("mobile", body.getString("clientType"))
                    200 to pair
                }
                "/api/auth/logout" -> {
                    assertEquals("Bearer access", bearer)
                    assertNull(vault.refresh)
                    200 to """{"status":"ok"}"""
                }
                else -> error("unexpected path")
            }
        }
        auth.requestEmailCode(" demo@example.com ", "test-captcha")
        auth.loginEmail("demo@example.com", "001122")
        assertEquals("access", auth.accessToken())
        auth.logout()
        assertNull(auth.accessToken())
        assertNull(auth.accountId)
    }

    @Test fun cancelledLogoutStillClearsConcurrentRefresh() = runBlocking {
        withTimeout(10_000) {
            vault.refresh = "original"
            val refreshing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val auth = fakeAuth { path, _, _ ->
                when (path) {
                    "/api/auth/refresh" -> {
                        refreshing.complete(Unit)
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        200 to pair
                    }
                    "/api/auth/logout" -> 200 to "{}"
                    else -> error("unexpected path")
                }
            }
            val refresh = async { auth.accessToken() }
            refreshing.await()
            val logout = async(start = CoroutineStart.UNDISPATCHED) { auth.logout() }
            logout.cancel()
            release.countDown()
            refresh.await()
            logout.join()
            assertNull(vault.refresh)
            assertNull(auth.accountId)
            assertNull(auth.accessToken())
        }
    }

    @Test fun restoresSessionOnceAndRotatesRefreshToken() = runBlocking {
        vault.refresh = "original"
        var calls = 0
        val auth = fakeAuth { path, body, _ ->
            assertEquals("/api/auth/refresh", path)
            assertEquals("original", body.getString("refreshToken"))
            assertEquals(vault.deviceId, body.getString("deviceId"))
            calls++
            200 to pair
        }
        val results = List(8) { async { auth.accessToken() } }.awaitAll()
        assertEquals(List(8) { "access" }, results)
        assertEquals("next", vault.refresh)
        assertEquals(1, calls)
    }

    @Test fun restoredMembershipPublishesOnlyItsOwnValidatedPortrait() = runBlocking {
        val accounts = AccountVault(vault)
        accounts.save("user1", "One", "refresh-one")
        val profile = JSONObject(pair)
        val member = profile.getJSONObject("membership")
        val picture = "https://oss.cindy.app/cindy/public/avatar/user1/profile.png"
        member.put("avatarUrl", picture).put("orgName", "Team")
        val auth = fakeAuth(accounts) { _, _, _ -> 200 to profile.toString() }
        assertNull(auth.portrait.value)
        auth.accessToken()
        val original = auth.portrait.value!!
        assertEquals("user1", original.owner)
        assertEquals("用户", original.name)
        assertEquals(picture, original.url.toString())
        assertFalse(original.toString().contains("user1"))
        assertFalse(vault.read()!!.contains("profile.png"))
        member.remove("avatarUrl")
        auth.accessToken(forceRefresh = true)
        assertEquals(original, auth.portrait.value)
        member.put("avatarUrl", JSONObject.NULL)
        auth.accessToken(forceRefresh = true)
        assertEquals(original, auth.portrait.value)
        member.put("avatarUrl", "https://lh3.googleusercontent.com/a/default-user=s96-c")
        auth.accessToken(forceRefresh = true)
        assertEquals("lh3.googleusercontent.com", auth.portrait.value?.url?.host)
        assertFalse(vault.read()!!.contains("googleusercontent"))
        auth.pauseAccount()
        assertNull(auth.portrait.value)
        member.put("id", "user2").put("avatarUrl", JSONObject.NULL)
        auth.loginEmail("demo@example.com", "001122")
        assertEquals("user2", auth.portrait.value?.owner)
        assertNull(auth.portrait.value?.url)
        member.put("avatarUrl", "$picture?signature=invalid")
        auth.accessToken(forceRefresh = true)
        assertNull(auth.portrait.value?.url)
        assertFalse(vault.read()!!.contains("signature"))
        auth.logout()
        assertNull(auth.portrait.value)
    }

    @Test fun serverFailureRetainsSessionButExplicitRevocationClearsIt() = runBlocking {
        vault.refresh = "keep"
        var status = 503
        val auth = fakeAuth { _, _, _ -> status to """{"error":{"code":"INVALID_REFRESH_TOKEN"}}""" }
        val error = runCatching { auth.accessToken() }.exceptionOrNull()
        assertTrue(error is AuthException)
        assertEquals("keep", vault.refresh)
        status = 401
        assertNull(auth.accessToken())
        assertNull(vault.refresh)
    }
}
