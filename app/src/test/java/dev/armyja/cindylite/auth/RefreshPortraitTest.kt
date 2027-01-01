package dev.armyja.cindylite.auth

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RefreshPortraitTest : LocalizedTest() {
    private class Memory : SessionVault {
        override val deviceId = "installation"
        var token: String? = "saved"
        override fun read() = token
        override fun write(refreshToken: String?) { token = refreshToken }
    }

    private val storage = Memory()
    private val requests = ConcurrentLinkedQueue<Request>()
    private val picture = "https://hotfix.cindy.app/cindy/public/avatar/a/picture.png"
    private val next = "https://oss.cindy.app/cindy/public/avatar/b/other.jpg"
    private class Reply(val body: String, val status: Int = 200, val length: Long? = null)

    private fun pair(owner: String = "a", key: String = "1") =
        Reply("""{"status":"ok","accessToken":"access-$key","refreshToken":"refresh-$key",
            "membership":{"id":"$owner","displayName":"Name","avatarUrl":null}}""")

    private fun profile(owner: String = "a", url: String = picture) =
        """{"membership":{"id":"$owner","displayName":"Other","avatarUrl":"$url"},
            "identities":[{"id":"a","avatarUrl":"$next"}],"passportId":"account"}"""

    // Terminate every request here. The profile is loaded on OkHttp's worker thread.
    private fun auth(reply: (Request) -> Reply): CindyAuth {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val result = reply(request)
            val source = Buffer().writeUtf8(result.body)
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request)
                .message("test").code(result.status)
                .apply { if (result.status == 302) header("Location", "https://example.invalid/redirect") }
                .body(source.asResponseBody(null, result.length ?: source.size)).build()
        }.build()
        return CindyAuth(storage, client, "Test Android")
    }

    @Test fun profileKeepsFullFieldsAndAnAvatarRefreshCannotOverwriteIdentity() = runBlocking {
        val address = "alex.chen+mobile.workspace.long.address@engineering.example.invalid"
        val auth = auth { request ->
            if (request.method == "POST") Reply("""{"status":"ok","accessToken":"access-1","refreshToken":"refresh-1",
                "membership":{"id":"a","displayName":" Alex · Chen ","orgName":"Design Lab","email":" $address "}}""")
            else Reply(profile())
        }
        assertEquals("access-1", auth.accessToken())
        assertEquals("Design Lab · Alex · Chen · $address", auth.account)
        val initial = requireNotNull(auth.portrait.value)
        assertEquals("Alex · Chen", initial.name)
        assertEquals("Design Lab", initial.organization)
        assertEquals(address, initial.email)
        auth.refreshPortrait()
        val updated = requireNotNull(auth.portrait.value)
        assertEquals(picture, updated.url.toString())
        assertEquals(initial, updated.copy(url = null))
        assertFalse(updated.toString().contains(address))
    }

    @Test fun restoredSessionFetchesTheActiveMembershipAndRetainsItsPhotoAcrossRotation() = runBlocking {
        val caller = Thread.currentThread()
        var worker: Thread? = null
        val auth = auth { request ->
            if (request.method == "POST") pair() else {
                worker = Thread.currentThread()
                Reply(profile(url = "  $picture  "))
            }
        }
        auth.refreshPortrait()
        assertTrue(requests.isEmpty())
        assertEquals("access-1", auth.accessToken())
        assertNull(auth.portrait.value?.url)
        auth.refreshPortrait()
        val request = requests.last()
        assertNotSame(caller, worker)
        assertEquals("https://auth.cindy.app/api/me", request.url.toString())
        assertEquals("GET", request.method)
        assertEquals("Bearer access-1", request.header("Authorization"))
        assertTrue(request.cacheControl.noStore)
        assertNull(request.body)
        val current = checkNotNull(auth.portrait.value)
        assertEquals("a", current.owner)
        assertEquals("Name", current.name)
        assertEquals(picture, current.url.toString())
        assertEquals("access-1", auth.accessToken())
        assertEquals(2, requests.size)
        assertEquals("refresh-1", storage.token)
        auth.accessToken(forceRefresh = true)
        assertEquals(current, auth.portrait.value)
    }

    @Test fun profileLookupAcceptsGooglePhotosForTheActiveMembership() = runBlocking {
        val google = "https://lh3.googleusercontent.com/ogw/AKPQZExample=s96-c"
        val auth = auth { if (it.method == "POST") pair() else Reply(profile(url = google)) }
        auth.accessToken()
        auth.refreshPortrait()
        assertEquals(google, auth.portrait.value?.url?.toString())
        assertEquals("a", auth.portrait.value?.owner)
    }

    @Test fun errorsEmptyPicturesAndOtherIdentitiesNeverReplaceAnExistingPortrait() = runBlocking {
        var result: Reply? = Reply(profile())
        val auth = auth { if (it.method == "POST") pair() else result ?: throw IOException() }
        auth.accessToken()
        auth.refreshPortrait()
        val saved = checkNotNull(auth.portrait.value)
        assertEquals(picture, saved.url.toString())
        val rejected = listOf(null, Reply(profile("b", next)), Reply(profile(url = "")),
            Reply("""{"membership":{"id":"a","avatarUrl":null}}"""),
            Reply("""{"membership":{"id":"a"},"identities":[{"id":"a","avatarUrl":"$next"}]}"""),
            Reply("""{"membership":{"avatarUrl":"$next"}}"""),
            Reply("""{"membership":{"id":"a","avatarUrl":"$next"},"error":"denied"}"""),
            Reply(profile(url = "http://example.invalid/picture.png")),
            Reply(profile(url = next) + " garbage"), Reply("{"), Reply("[]"),
            Reply(profile(url = next), 401), Reply(profile(url = next), 302), Reply("{}", 503))
        for (value in rejected) {
            result = value
            auth.refreshPortrait()
            assertEquals(saved, auth.portrait.value)
            assertEquals("access-1", auth.accessToken())
            assertEquals("refresh-1", storage.token)
        }
        assertEquals(2 + rejected.size, requests.size)
        assertTrue(requests.all { it.url.host == "auth.cindy.app" })
    }

    @Test fun rejectsOversizeDeclaredAndStreamedProfilesWithoutLockingOutRetries() = runBlocking {
        var result = Reply(profile(), length = 262_145)
        val auth = auth { if (it.method == "POST") pair() else result }
        auth.accessToken()
        auth.refreshPortrait()
        assertNull(auth.portrait.value?.url)
        result = Reply(profile() + " ".repeat(262_144), length = -1)
        auth.refreshPortrait()
        assertNull(auth.portrait.value?.url)
        result = Reply(profile(), length = -1)
        auth.refreshPortrait()
        assertEquals(picture, auth.portrait.value?.url.toString())
    }

    private inner class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        fun hold(): Reply {
            entered.complete(Unit)
            if (!release.await(5, TimeUnit.SECONDS)) throw IOException("test timeout")
            return Reply(profile())
        }
    }

    @Test fun overlappingCallsShareOneReadAndACancelledWaiterDoesNotCancelTheOwner() = runBlocking {
        withTimeout(5_000) {
            val gate = Gate()
            val auth = auth { if (it.method == "POST") pair() else gate.hold() }
            auth.accessToken()
            val leader = async { auth.refreshPortrait() }
            try {
                gate.entered.await()
                val waiters = List(6) { async(start = CoroutineStart.UNDISPATCHED) { auth.refreshPortrait() } }
                assertTrue(waiters.none { it.isCompleted })
                waiters.first().cancelAndJoin()
                assertFalse(leader.isCompleted)
                gate.release.countDown()
                waiters.drop(1).awaitAll()
                leader.await()
                assertEquals(1, requests.count { it.method == "GET" })
                assertEquals(picture, auth.portrait.value?.url.toString())
            } finally {
                gate.release.countDown()
            }
        }
    }

    @Test fun cancellingTheLookupReleasesWaitersAndAllowsANewRead() = runBlocking {
        withTimeout(5_000) {
            val gate = Gate()
            val calls = AtomicInteger()
            val auth = auth {
                if (it.method == "POST") pair()
                else if (calls.incrementAndGet() == 1) gate.hold()
                else Reply(profile(url = next))
            }
            auth.accessToken()
            val leader = async { auth.refreshPortrait() }
            try {
                gate.entered.await()
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { auth.refreshPortrait() }
                leader.cancelAndJoin()
                waiting.await()
                assertNull(auth.portrait.value?.url)
                auth.refreshPortrait()
                assertEquals(next, auth.portrait.value?.url.toString())
            } finally {
                gate.release.countDown()
            }
        }
    }

    @Test fun lateRepliesCannotCrossTokenRotationsOrAccountSwitches() = runBlocking {
        for (sameOwner in listOf(true, false)) withTimeout(5_000) {
            val gate = Gate()
            val owner = if (sameOwner) "a" else "b"
            val rotations = AtomicInteger()
            val auth = auth {
                when {
                    it.url.encodedPath == "/api/auth/logout" -> Reply("{}")
                    it.method == "POST" -> if (rotations.incrementAndGet() == 1) pair() else pair(owner, "2")
                    it.header("Authorization") == "Bearer access-1" -> gate.hold()
                    else -> Reply(profile(owner, next))
                }
            }
            auth.accessToken()
            val old = async { auth.refreshPortrait() }
            try {
                gate.entered.await()
                if (sameOwner) auth.accessToken(forceRefresh = true) else {
                    auth.logout()
                    assertNull(auth.portrait.value)
                    auth.loginEmail("demo@example.com", "001122")
                }
                auth.refreshPortrait()
                assertEquals(next, auth.portrait.value?.url.toString())
            } finally {
                gate.release.countDown()
            }
            old.await()
            assertEquals(owner, auth.accountId)
            assertEquals("access-2", auth.accessToken())
            assertEquals("refresh-2", storage.token)
            assertEquals(next, auth.portrait.value?.url.toString())
        }
    }
}
