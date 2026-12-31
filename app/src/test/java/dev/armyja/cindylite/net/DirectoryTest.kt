package dev.armyja.cindylite.net

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.Proxy
import java.util.concurrent.TimeUnit

class DirectoryTest : LocalizedTest() {
    @get:Rule val server = MockWebServer()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .callTimeout(5, TimeUnit.SECONDS).build()

    private fun directory(token: suspend (Boolean) -> String?) =
        Directory(client, token, server.url("/api/device-link").toString())

    @Test fun listsDistinctComputersAndPrefersAvailableOnes() = runBlocking {
        server.enqueue(MockResponse().setBody("""
            {"devices":[
                {"isSelf":true,"deviceId":"self","platform":"macos"},
                {"deviceId":"a","platform":"Android"},
                {"deviceId":"b","platform":"iOS"},
                {"deviceId":"c","platform":"HarmonyOS"},
                {"deviceId":"d","platform":"Harmony"},
                {"deviceId":" ","platform":"linux"},
                {"deviceId":"off","platform":"Linux","remoteControlEnabled":true},
                {"deviceId":"disabled","platform":"Windows","online":true},
                {"deviceId":"desk","platform":"macOS","name":"书房","online":true,"remoteControlEnabled":true,"busy":true},
                {"deviceId":"desk","name":"duplicate"}
            ]}
        """.trimIndent()))
        val computers = directory { "token" }.computers()
        assertEquals(listOf(
            Computer("desk", "书房", "macos", online = true, enabled = true, busy = true),
            Computer("off", "linux", "linux", online = false, enabled = true, busy = false),
            Computer("disabled", "windows", "windows", online = true, enabled = false, busy = false)
        ), computers)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals("/api/device-link/devices", request.path)
        assertEquals("Bearer token", request.getHeader("Authorization"))
        assertEquals("no-store", request.getHeader("Cache-Control"))
    }

    @Test fun unauthorizedRequestRefreshesOnceAndUsesTheNewToken() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("""{"devices":[]}"""))
        val devices = directory { refresh -> if (refresh) "fresh" else "stale" }.computers()
        assertTrue(devices.isEmpty())
        assertEquals(2, server.requestCount)
        assertEquals("Bearer stale", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer fresh", server.takeRequest().getHeader("Authorization"))
    }

    @Test fun absentOrRejectedTokensRequireLogin() = runBlocking {
        assertTrue(runCatching { directory { null }.computers() }.exceptionOrNull() is LoginRequired)
        assertEquals(0, server.requestCount)
        repeat(2) { server.enqueue(MockResponse().setResponseCode(401)) }
        val error = runCatching { directory { "expired" }.computers() }.exceptionOrNull()
        assertTrue(error is LoginRequired)
        assertEquals(2, server.requestCount)
    }

    @Test fun serviceErrorDoesNotRefreshCredentials() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        val error = runCatching { directory { "token" }.computers() }.exceptionOrNull()
        assertEquals("HTTP 503", (error as LinkError).code)
        assertEquals(1, server.requestCount)
    }
}
