package dev.armyja.cindylite.im

import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RosterRefreshTest : LocalizedTest() {
    @Test fun manualRefreshReusesActiveDirectoryAndCompanionReadsAndAllowsRetryAfterFailure() = runBlocking {
        val actors = AtomicInteger()
        val directories = AtomicInteger()
        val waiting = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            var status = 200
            val body = when (request.url.encodedPath) {
                "/v1/me" -> """{"actor":{"id":"00000000-0000-0000-0000-000000000001","kind":"human"}}"""
                "/v1/actors" -> {
                    actors.incrementAndGet()
                    "[]"
                }
                "/v1/conversations" -> {
                    if (directories.incrementAndGet() == 1) {
                        waiting.complete(Unit)
                        check(release.await(5, TimeUnit.SECONDS))
                        status = 503
                        """{"error":"UNAVAILABLE"}"""
                    } else "[]"
                }
                else -> error("Unexpected mock request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(body.toResponseBody()).build()
        }.build()
        val state = Conversations(this, ChatApi(client, { "fixture" }) { "fixture" })
        try {
            state.refreshRoster()
            withTimeout(5_000) { waiting.await() }
            val joiner = launch(start = CoroutineStart.UNDISPATCHED) { state.refreshRosterAndWait() }
            assertTrue(state.rosterLoading)
            assertTrue(joiner.isActive)
            release.countDown()
            withTimeout(5_000) { joiner.join() }
            assertNotNull(state.rosterError)
            assertFalse(state.rosterLoading)
            assertEquals(1, actors.get())
            assertEquals(1, directories.get())
            state.refreshRosterAndWait()
            assertNull(state.rosterError)
            assertFalse(state.rosterLoading)
            assertEquals(2, actors.get())
            assertEquals(2, directories.get())
        } finally {
            release.countDown()
            state.clear()
        }
    }
}
